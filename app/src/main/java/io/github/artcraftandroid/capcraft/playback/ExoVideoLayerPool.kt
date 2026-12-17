package io.github.artcraftandroid.capcraft.playback

import android.app.ActivityManager
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import io.github.artcraftandroid.capcraft.core.ClipTiming
import io.github.artcraftandroid.capcraft.core.PerfMonitor
import io.github.artcraftandroid.capcraft.core.ProxyManager
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.core.TimelineState
import io.github.artcraftandroid.capcraft.core.usToSec
import io.github.artcraftandroid.capcraft.playback.gl.Gl20Util
import io.github.artcraftandroid.capcraft.playback.gl.VideoLayerFrame
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/** Pure decoder ranking logic, exposed for JVM unit testing. */
internal object CodecSelectorUtil {
    fun isSoftwareCodec(name: String, isSoftwareOnlyFlag: Boolean? = null): Boolean {
        if (isSoftwareOnlyFlag == true) return true
        val lower = name.lowercase()
        return lower.startsWith("omx.google.") ||
            lower.startsWith("c2.android.") ||
            lower.contains(".sw.") ||
            lower.contains("ffmpeg") ||
            lower.contains("libav")
    }

    fun isC2Codec(name: String): Boolean = name.lowercase().startsWith("c2.")

    fun rankInfos(
        codecs: List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo>,
        preferHardware: Boolean,
        softwareOnly: Boolean,
        preferC2OverOmx: Boolean = true,
        preferOmxOverC2: Boolean = false,
    ): List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> {
        if (codecs.isEmpty()) return codecs
        if (softwareOnly) {
            val swOnly = codecs.filter { isSoftwareCodec(it.name, it.softwareOnly) }
            return swOnly.ifEmpty { codecs }
        }
        if (!preferHardware) {
            return codecs.sortedBy { info ->
                if (isSoftwareCodec(info.name, info.softwareOnly)) 0 else 1
            }
        }
        return codecs.sortedBy { info ->
            val sw = isSoftwareCodec(info.name, info.softwareOnly)
            when {
                sw -> 2
                preferOmxOverC2 -> if (isC2Codec(info.name)) 1 else 0
                preferC2OverOmx -> if (isC2Codec(info.name)) 0 else 1
                else -> 0
            }
        }
    }

    fun rankAndroidCodecInfos(
        codecs: List<MediaCodecInfo>,
        preferHardware: Boolean,
        softwareOnly: Boolean,
    ): List<MediaCodecInfo> {
        if (codecs.isEmpty()) return codecs
        if (softwareOnly) {
            val swOnly = codecs.filter {
                val flag = if (Build.VERSION.SDK_INT >= 29) it.isSoftwareOnly else null
                isSoftwareCodec(it.name, flag)
            }
            return swOnly.ifEmpty { codecs }
        }
        if (!preferHardware) return codecs
        val preferC2 = Build.VERSION.SDK_INT >= 29
        return codecs.sortedBy { info ->
            val flag = if (Build.VERSION.SDK_INT >= 29) info.isSoftwareOnly else null
            val sw = isSoftwareCodec(info.name, flag)
            when {
                sw -> 2
                preferC2 && isC2Codec(info.name) -> 0
                preferC2 -> 1
                else -> 0
            }
        }
    }
}

/** Pure orientation + PAR + SurfaceTexture transform check helper. */
internal object VideoTransformMath {
    data class DisplayInfo(
        val displayWidth: Int,
        val displayHeight: Int,
        val manualRotationDeg: Int,
    )

    fun matrixHas90or270Swap(stMatrix: FloatArray?): Boolean {
        if (stMatrix == null || stMatrix.size < 16) return false
        return abs(stMatrix[1]) > 0.5f || abs(stMatrix[4]) > 0.5f
    }

    fun computeDisplayInfo(
        videoWidth: Int,
        videoHeight: Int,
        unappliedRotationDegrees: Int,
        pixelWidthHeightRatio: Float,
        stMatrix: FloatArray? = null,
    ): DisplayInfo {
        val rawW = videoWidth.coerceAtLeast(2)
        val rawH = videoHeight.coerceAtLeast(2)
        val par = if (pixelWidthHeightRatio.isFinite() && pixelWidthHeightRatio > 0.05f) {
            pixelWidthHeightRatio
        } else 1f
        val parW = (rawW * par).roundToInt().coerceAtLeast(2)
        val rot = ((unappliedRotationDegrees % 360) + 360) % 360
        val (dw, dh) = if (rot == 90 || rot == 270) rawH to parW else parW to rawH
        val manualRot = when {
            rot == 90 || rot == 270 -> if (matrixHas90or270Swap(stMatrix)) 0 else rot
            rot == 180 -> if (stMatrix != null && stMatrix.size >= 16 && stMatrix[0] < -0.5f && stMatrix[5] > 0.5f) 0 else 180
            else -> 0
        }
        return DisplayInfo(dw, dh, manualRot)
    }
}

/** Queries conservative max concurrent video decoder instances per device. */
internal object DecoderBudgetUtil {
    fun queryMaxInstances(context: Context, mimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC): Int {
        var minReported = Int.MAX_VALUE
        runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in list) {
                if (info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }) continue
                val sw = if (Build.VERSION.SDK_INT >= 29) info.isSoftwareOnly else CodecSelectorUtil.isSoftwareCodec(info.name)
                if (sw) continue
                val caps = runCatching { info.getCapabilitiesForType(mimeType) }.getOrNull() ?: continue
                val maxInst = caps.maxSupportedInstances
                if (maxInst > 0 && maxInst < minReported) {
                    minReported = maxInst
                }
            }
        }
        return LowRamBudgetUtil.evaluate(context, minReported).maxConcurrentDecoders
    }
}

@OptIn(UnstableApi::class)
internal class PriorityMediaCodecSelector(
    private val preferHardware: Boolean,
    private val softwareOnly: Boolean,
    private val decoderPreference: io.github.artcraftandroid.capcraft.core.DecoderPreference =
        io.github.artcraftandroid.capcraft.core.DecoderPreference.AUTO,
) : MediaCodecSelector {
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
    ): List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> {
        val raw = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        val effSwOnly = softwareOnly
        val effPreferHw = if (effSwOnly) false else when (decoderPreference) {
            io.github.artcraftandroid.capcraft.core.DecoderPreference.SOFTWARE -> false
            else -> preferHardware
        }
        val preferOmx = decoderPreference == io.github.artcraftandroid.capcraft.core.DecoderPreference.HARDWARE_OMX
        val preferC2 = Build.VERSION.SDK_INT >= 29 || decoderPreference == io.github.artcraftandroid.capcraft.core.DecoderPreference.HARDWARE_C2
        return CodecSelectorUtil.rankInfos(
            codecs = raw,
            preferHardware = effPreferHw,
            softwareOnly = effSwOnly,
            preferC2OverOmx = preferC2,
            preferOmxOverC2 = preferOmx,
        )
    }
}

/**
 * Pool of Media3 [ExoPlayer] video layer decoders (muted, video-only) feeding GL OES [SurfaceTexture]s.
 *
 * Threading invariant:
 * - All [ExoPlayer] calls run exclusively on [exoThread]/[exoHandler].
 * - All OpenGL OES texture creation, deletion, and [SurfaceTexture.updateTexImage] calls run exclusively on the GL thread.
 */
@OptIn(UnstableApi::class)
internal class ExoVideoLayerPool(
    private val context: Context,
    private var softwareOnly: Boolean,
    val maxConcurrentDecoders: Int,
    private val onFrameUpdated: () -> Unit,
    private val onFirstFrameReady: () -> Unit,
    private val onDecoderChanged: (String) -> Unit,
    private val onNotice: (String?) -> Unit,
    private val onFatalError: (String, Throwable?) -> Unit,
) {
    private val exoThread = HandlerThread("flarecut-exo", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val exoHandler = Handler(exoThread.looper)
    private val memBudget = LowRamBudgetUtil.evaluate(context, maxConcurrentDecoders)
    @Volatile private var activeDecoderPref = io.github.artcraftandroid.capcraft.core.AppSettings.decoderPreference
    @Volatile private var glReady = false
    @Volatile private var released = false

    private data class LayerSlot(
        val index: Int,
        var oesTexId: Int = 0,
        var surfaceTexture: SurfaceTexture? = null,
        var surface: Surface? = null,
        val stMatrix: FloatArray = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
        ),
        val frameAvailable: AtomicBoolean = AtomicBoolean(false),
        val hasEverRendered: AtomicBoolean = AtomicBoolean(false),
        @Volatile var clipId: String = "",
        @Volatile var mediaPath: String = "",
        @Volatile var clipSig: String = "",
        @Volatile var clipStartSec: Double = 0.0,
        @Volatile var clipDurationSec: Double = 0.0,
        @Volatile var clipSpeed: Float = 1f,
        @Volatile var trimStartMs: Long = 0L,
        @Volatile var videoWidth: Int = 0,
        @Volatile var videoHeight: Int = 0,
        @Volatile var unappliedRot: Int = 0,
        @Volatile var par: Float = 1f,
        @Volatile var player: ExoPlayer? = null,
        @Volatile var playerPrepared: Boolean = false,
        @Volatile var currentPlayWhenReady: Boolean = false,
        @Volatile var currentSpeedParam: Float = 1f,
        @Volatile var lastKnownPosMs: Long = 0L,
        @Volatile var lastUpdatedTimestampNs: Long = 0L,
    )

    private val slots = ArrayList<LayerSlot>(maxConcurrentDecoders)
    private val slotLock = Any()
    private val layerLimitNoticed = AtomicBoolean(false)
    private val firstFrameReported = AtomicBoolean(false)
    private val activeDecoderRef = AtomicReference("-")
    private val lastFrameProgressNs = AtomicLong(0L)

    init {
        for (i in 0 until maxConcurrentDecoders) {
            slots.add(LayerSlot(index = i))
        }
    }

    fun lastFrameProgressMonoNs(): Long = lastFrameProgressNs.get()

    /** Called on GL render thread whenever GL context is initialized or restored. */
    fun onGlContextReady() {
        val newlyCreated = ArrayList<Pair<LayerSlot, Surface>>()
        synchronized(slotLock) {
            for (slot in slots) {
                if (slot.oesTexId == 0) {
                    val texId = Gl20Util.createOesTexture()
                    val st = SurfaceTexture(texId).apply {
                        setDefaultBufferSize(640, 360)
                        setOnFrameAvailableListener {
                            slot.frameAvailable.set(true)
                            slot.hasEverRendered.set(true)
                            lastFrameProgressNs.set(System.nanoTime())
                            onFrameUpdated()
                        }
                    }
                    val surf = Surface(st)
                    slot.oesTexId = texId
                    slot.surfaceTexture = st
                    slot.surface = surf
                    newlyCreated.add(slot to surf)
                }
            }
            glReady = true
        }
        exoHandler.post {
            if (released) return@post
            for ((slot, surf) in newlyCreated) {
                slot.player?.setVideoSurface(surf)
            }
        }
    }

    /** Called on GL render thread before destroying GL context or releasing engine. */
    fun onGlContextLost() {
        val toDetach = ArrayList<ExoPlayer>()
        synchronized(slotLock) {
            glReady = false
            for (slot in slots) {
                slot.player?.let { toDetach.add(it) }
                slot.surfaceTexture?.setOnFrameAvailableListener(null)
                runCatching { slot.surface?.release() }
                runCatching { slot.surfaceTexture?.release() }
                if (slot.oesTexId != 0) {
                    Gl20Util.deleteTexture(slot.oesTexId)
                    slot.oesTexId = 0
                }
                slot.surfaceTexture = null
                slot.surface = null
                slot.frameAvailable.set(false)
            }
        }
        if (toDetach.isNotEmpty() && Looper.myLooper() != exoLooper()) {
            val latch = CountDownLatch(1)
            exoHandler.post {
                toDetach.forEach { runCatching { it.clearVideoSurface() } }
                latch.countDown()
            }
            runCatching { latch.await(250L, TimeUnit.MILLISECONDS) }
        }
    }

    private fun exoLooper(): Looper = exoThread.looper

    fun reconfigureMode(newSoftwareOnly: Boolean) {
        if (softwareOnly == newSoftwareOnly) return
        softwareOnly = newSoftwareOnly
        releaseAllPlayersSync()
    }

    fun refreshDecoderPreferenceIfChanged(): Boolean {
        val current = io.github.artcraftandroid.capcraft.core.AppSettings.decoderPreference
        if (activeDecoderPref == current) return false
        activeDecoderPref = current
        releaseAllPlayersSync()
        return true
    }

    private fun releaseAllPlayersSync() {
        val latch = CountDownLatch(1)
        exoHandler.post {
            synchronized(slotLock) {
                for (slot in slots) {
                    runCatching { slot.player?.release() }
                    slot.player = null
                    slot.clipId = ""
                    slot.mediaPath = ""
                    slot.clipSig = ""
                    slot.playerPrepared = false
                    slot.currentPlayWhenReady = false
                }
            }
            latch.countDown()
        }
        runCatching { latch.await(400L, TimeUnit.MILLISECONDS) }
    }

    /** Releases idle or non-active ExoPlayer decoder instances under OS memory pressure. */
    fun trimIdleDecoders(releaseAllIfPaused: Boolean) {
        if (released) return
        exoHandler.post {
            if (released) return@post
            synchronized(slotLock) {
                for (slot in slots) {
                    val p = slot.player ?: continue
                    val isIdleOrPaused = !slot.currentPlayWhenReady || !p.isPlaying
                    val shouldRelease = if (releaseAllIfPaused) isIdleOrPaused else (!slot.currentPlayWhenReady && slot.index > 0)
                    if (shouldRelease) {
                        runCatching { p.release() }
                        slot.player = null
                        slot.clipId = ""
                        slot.mediaPath = ""
                        slot.clipSig = ""
                        slot.playerPrepared = false
                        slot.currentPlayWhenReady = false
                        slot.hasEverRendered.set(false)
                    }
                }
            }
        }
    }

    /** Updates decoder slots from timeline snapshot around [timelineUs] and optional conformed paths map. */
    fun prepareForTimeline(
        state: TimelineState,
        timelineUs: Long,
        useProxies: Boolean,
        conformedPaths: Map<String, String>,
        playing: Boolean,
    ) {
        if (released) return
        val activeDescs = collectDesiredLayers(state, timelineUs, useProxies, conformedPaths)
        exoHandler.post {
            if (released) return@post
            applyDesiredLayersOnExoThread(activeDescs, timelineUs, playing)
        }
    }

    private data class DesiredLayer(
        val clipId: String,
        val mediaPath: String,
        val startSec: Double,
        val durSec: Double,
        val trimStartMs: Long,
        val trimEndMs: Long,
        val speed: Float,
        val signature: String,
        val isPreload: Boolean,
    )

    private fun collectDesiredLayers(
        state: TimelineState,
        timelineUs: Long,
        useProxies: Boolean,
        conformedPaths: Map<String, String>,
    ): List<DesiredLayer> {
        val tSec = usToSec(timelineUs)
        val clips = state.clips()
        val tracks = state.tracks()
        val orderedTracks = ArrayList<Pair<Int, String>>()
        for (i in 0 until tracks.length()) {
            val tr = tracks.optJSONObject(i) ?: continue
            if (!tr.optBoolean("visible", true)) continue
            val rk = state.rowKindOf(tr)
            if (rk == RowKind.MAIN) orderedTracks.add(0 to tr.optString("id"))
            else if (rk == RowKind.OVERLAY) orderedTracks.add(1 to tr.optString("id"))
        }
        orderedTracks.sortBy { it.first }

        val active = ArrayList<DesiredLayer>(maxConcurrentDecoders)
        val preloads = ArrayList<DesiredLayer>(2)
        var exceededBudget = false

        for ((rank, tid) in orderedTracks) {
            for (i in 0 until clips.length()) {
                val c = clips.optJSONObject(i) ?: continue
                if (c.optString("trackId") != tid) continue
                if (state.clipKindOf(c) != "video") continue
                val media = state.findMedia(c.optString("mediaId")) ?: continue
                val rawPath = media.optString("path").orEmpty()
                if (rawPath.isBlank()) continue

                val cid = c.optString("id")
                val isReverseOrCurve = c.optBoolean("reversed", false) ||
                    (c.optJSONArray("speedCurve")?.let { it.length() >= 2 } == true)
                val conformed = conformedPaths[cid]
                if (isReverseOrCurve && conformed == null) {
                    // Wait for background ClipConformer; frozen first frame handled gracefully by still fallback.
                    continue
                }

                val resolvedPath = conformed ?: if (useProxies) {
                    ProxyManager.resolvePlaybackPath(state.folder, rawPath)
                } else {
                    rawPath
                }
                if (!File(resolvedPath).isFile) continue

                val startSec = c.optDouble("start", 0.0)
                val durSec = c.optDouble("duration", 0.0).coerceAtLeast(0.05)
                val endSec = startSec + durSec
                val isCurrentlyActive = tSec in startSec..endSec
                val isUpcomingSoon = !isCurrentlyActive && tSec < startSec && (startSec - tSec) <= 2.0

                val effSpeed = if (conformed != null) 1f else c.optDouble("speed", 1.0).toFloat().coerceIn(0.1f, 16f)
                val srcStartMs = if (conformed != null) 0L else (c.optDouble("sourceStart", 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                val srcSpanMs = if (conformed != null) (durSec * 1000.0).toLong() else (durSec * effSpeed * 1000.0).toLong()
                val mediaDurMs = ((media.optDouble("duration", 0.0)) * 1000.0).toLong()
                val trimEndMs = if (mediaDurMs > 100L && srcStartMs + srcSpanMs + 80L < mediaDurMs) {
                    (srcStartMs + srcSpanMs).coerceAtLeast(srcStartMs + 50L)
                } else {
                    C.TIME_END_OF_SOURCE
                }
                val sig = "$cid|$resolvedPath|$srcStartMs|$trimEndMs|${effSpeed}"
                val desc = DesiredLayer(
                    clipId = cid,
                    mediaPath = resolvedPath,
                    startSec = startSec,
                    durSec = durSec,
                    trimStartMs = srcStartMs,
                    trimEndMs = trimEndMs,
                    speed = effSpeed,
                    signature = sig,
                    isPreload = !isCurrentlyActive,
                )

                if (isCurrentlyActive) {
                    if (active.size < maxConcurrentDecoders) {
                        active.add(desc)
                    } else if (rank > 0) {
                        exceededBudget = true
                    }
                } else if (isUpcomingSoon && preloads.size < 2) {
                    preloads.add(desc)
                }
            }
        }

        if (exceededBudget && layerLimitNoticed.compareAndSet(false, true)) {
            onNotice("Overlay layer limit reached (${maxConcurrentDecoders} active decoders)")
        } else if (!exceededBudget && layerLimitNoticed.compareAndSet(true, false)) {
            onNotice(null)
        }

        for (p in preloads) {
            if (active.size >= maxConcurrentDecoders) break
            if (active.none { it.clipId == p.clipId }) active.add(p)
        }
        return active
    }

    private fun applyDesiredLayersOnExoThread(
        desired: List<DesiredLayer>,
        timelineUs: Long,
        playing: Boolean,
    ) {
        val usedIndices = HashSet<Int>(desired.size)
        val unmatchedDesired = ArrayList<DesiredLayer>(desired.size)

        for (d in desired) {
            val match = slots.firstOrNull { it.clipSig == d.signature && it.index !in usedIndices }
            if (match != null) {
                usedIndices.add(match.index)
                updateExistingSlot(match, d, timelineUs, playing)
            } else {
                unmatchedDesired.add(d)
            }
        }

        val freeSlots = slots.filter { it.index !in usedIndices }.sortedBy { it.player != null }
        for ((idx, d) in unmatchedDesired.withIndex()) {
            if (idx >= freeSlots.size) break
            val slot = freeSlots[idx]
            bindSlot(slot, d, timelineUs, playing)
        }
    }

    private fun ensurePlayerForSlot(slot: LayerSlot): ExoPlayer {
        slot.player?.let { return it }
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(
                PriorityMediaCodecSelector(
                    preferHardware = !softwareOnly,
                    softwareOnly = softwareOnly,
                    decoderPreference = activeDecoderPref,
                ),
            )
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                memBudget.exoMinBufferMs,
                memBudget.exoMaxBufferMs,
                memBudget.exoBufferForPlaybackMs,
                memBudget.exoBufferForPlaybackAfterRebufferMs,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val player = ExoPlayer.Builder(context, renderersFactory)
            .setLooper(exoThread.looper)
            .setLoadControl(loadControl)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        player.volume = 0f
        player.repeatMode = Player.REPEAT_MODE_OFF

        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                slot.videoWidth = videoSize.width
                slot.videoHeight = videoSize.height
                slot.unappliedRot = videoSize.unappliedRotationDegrees
                slot.par = videoSize.pixelWidthHeightRatio
                if (videoSize.width > 0 && videoSize.height > 0) {
                    slot.surfaceTexture?.setDefaultBufferSize(videoSize.width, videoSize.height)
                }
            }

            override fun onRenderedFirstFrame() {
                slot.hasEverRendered.set(true)
                lastFrameProgressNs.set(System.nanoTime())
                if (firstFrameReported.compareAndSet(false, true)) {
                    onFirstFrameReady()
                }
                onFrameUpdated()
            }

            override fun onPlayerError(error: PlaybackException) {
                val msg = "ExoPlayer(${if (softwareOnly) "SW" else "HW"}) error=${error.errorCodeName}: ${error.message}"
                PlaybackLog.e(msg, error)
                onFatalError(msg, error)
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                activeDecoderRef.set(decoderName)
                PerfMonitor.lastDecoder = decoderName
                PerfMonitor.recordDecode(initializationDurationMs.toFloat())
                onDecoderChanged(decoderName)
                PlaybackLog.i("Slot[${slot.index}] decoder=$decoderName init=${initializationDurationMs}ms swOnly=$softwareOnly")
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long,
            ) {
                if (droppedFrames > 0) PerfMonitor.recordDroppedFrames(droppedFrames)
            }
        })

        slot.surface?.let { player.setVideoSurface(it) }
        slot.player = player
        return player
    }

    private fun bindSlot(slot: LayerSlot, d: DesiredLayer, timelineUs: Long, playing: Boolean) {
        val player = ensurePlayerForSlot(slot)
        slot.clipId = d.clipId
        slot.mediaPath = d.mediaPath
        slot.clipSig = d.signature
        slot.clipStartSec = d.startSec
        slot.clipDurationSec = d.durSec
        slot.clipSpeed = d.speed
        slot.trimStartMs = d.trimStartMs
        slot.playerPrepared = true

        val clipCfg = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(d.trimStartMs)
            .apply { if (d.trimEndMs != C.TIME_END_OF_SOURCE) setEndPositionMs(d.trimEndMs) }
            .build()
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(File(d.mediaPath)))
            .setClippingConfiguration(clipCfg)
            .build()

        val initialTargetMs = desiredRelativePosMs(d, timelineUs)
        player.setSeekParameters(if (playing) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        player.setMediaItem(mediaItem, initialTargetMs)
        player.playbackParameters = PlaybackParameters(d.speed)
        player.prepare()
        val shouldPlay = playing && !d.isPreload
        player.playWhenReady = shouldPlay
        slot.currentPlayWhenReady = shouldPlay
        slot.currentSpeedParam = d.speed
        slot.lastKnownPosMs = initialTargetMs
    }

    private fun updateExistingSlot(slot: LayerSlot, d: DesiredLayer, timelineUs: Long, playing: Boolean) {
        val player = slot.player ?: return
        val shouldPlay = playing && !d.isPreload
        if (slot.currentPlayWhenReady != shouldPlay) {
            player.playWhenReady = shouldPlay
            slot.currentPlayWhenReady = shouldPlay
            if (shouldPlay) lastFrameProgressNs.set(System.nanoTime())
        }
        if (abs(slot.currentSpeedParam - d.speed) > 0.005f) {
            player.playbackParameters = PlaybackParameters(d.speed)
            slot.currentSpeedParam = d.speed
        }
        if (d.isPreload) {
            val targetMs = desiredRelativePosMs(d, timelineUs)
            if (abs(player.currentPosition - targetMs) > 120L) {
                player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                player.seekTo(targetMs)
            }
        }
    }

    private fun desiredRelativePosMs(d: DesiredLayer, timelineUs: Long): Long {
        val localSec = (usToSec(timelineUs) - d.startSec).coerceIn(0.0, d.durSec)
        return (localSec * d.speed * 1000.0).toLong().coerceAtLeast(0L)
    }

    fun seekAll(timelineUs: Long, mode: SeekMode, isPlaying: Boolean) {
        if (released) return
        val tSec = usToSec(timelineUs)
        exoHandler.post {
            if (released) return@post
            val params = if (mode == SeekMode.SCRUB) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT
            for (slot in slots) {
                val player = slot.player ?: continue
                if (!slot.playerPrepared) continue
                val localSec = (tSec - slot.clipStartSec).coerceIn(0.0, slot.clipDurationSec)
                val targetMs = (localSec * slot.clipSpeed * 1000.0).toLong().coerceAtLeast(0L)
                player.setSeekParameters(params)
                if (player.playWhenReady != isPlaying) {
                    player.playWhenReady = isPlaying
                    slot.currentPlayWhenReady = isPlaying
                }
                player.seekTo(targetMs)
                slot.lastKnownPosMs = targetMs
            }
        }
    }

    fun setPlaying(playing: Boolean, timelineUs: Long) {
        if (released) return
        if (playing) lastFrameProgressNs.set(System.nanoTime())
        val tSec = usToSec(timelineUs)
        exoHandler.post {
            if (released) return@post
            for (slot in slots) {
                val player = slot.player ?: continue
                if (!slot.playerPrepared) continue
                val activeHere = tSec in slot.clipStartSec..(slot.clipStartSec + slot.clipDurationSec + 0.05)
                val targetPlay = playing && activeHere
                if (player.playWhenReady != targetPlay) {
                    player.playWhenReady = targetPlay
                    slot.currentPlayWhenReady = targetPlay
                }
                if (activeHere) {
                    val localSec = (tSec - slot.clipStartSec).coerceIn(0.0, slot.clipDurationSec)
                    val targetMs = (localSec * slot.clipSpeed * 1000.0).toLong().coerceAtLeast(0L)
                    if (abs(player.currentPosition - targetMs) > 80L) {
                        player.setSeekParameters(SeekParameters.EXACT)
                        player.seekTo(targetMs)
                    }
                    slot.lastKnownPosMs = player.currentPosition
                }
            }
        }
    }

    /** Evaluates A/V drift against [masterClockUs] and nudges or seeks video layers cleanly (never slows audio). */
    fun syncAudioVideoDrift(masterClockUs: Long, frameDurationUs: Long) {
        if (released) return
        val tSec = usToSec(masterClockUs)
        exoHandler.post {
            if (released) return@post
            for (slot in slots) {
                val player = slot.player ?: continue
                if (!slot.playerPrepared || !slot.currentPlayWhenReady) continue
                if (tSec < slot.clipStartSec || tSec > slot.clipStartSec + slot.clipDurationSec) continue
                val playerRelMs = player.currentPosition.coerceAtLeast(0L)
                slot.lastKnownPosMs = playerRelMs
                val playerTimelineSec = slot.clipStartSec + (playerRelMs / 1000.0) / slot.clipSpeed.toDouble()
                val videoTimelineUs = (playerTimelineSec * 1_000_000.0).toLong()
                val desiredRelMs = ((tSec - slot.clipStartSec).coerceIn(0.0, slot.clipDurationSec) * slot.clipSpeed * 1000.0).toLong()
                when (val action = DriftController.evaluate(videoTimelineUs, masterClockUs, frameDurationUs, desiredRelMs * 1000L)) {
                    DriftController.Action.KeepNominal -> {
                        if (abs(slot.currentSpeedParam - slot.clipSpeed) > 0.005f) {
                            player.playbackParameters = PlaybackParameters(slot.clipSpeed)
                            slot.currentSpeedParam = slot.clipSpeed
                        }
                    }
                    is DriftController.Action.SpeedNudge -> {
                        val nextSpeed = (slot.clipSpeed * action.multiplier).coerceIn(0.1f, 16f)
                        if (abs(slot.currentSpeedParam - nextSpeed) > 0.005f) {
                            player.playbackParameters = PlaybackParameters(nextSpeed)
                            slot.currentSpeedParam = nextSpeed
                        }
                    }
                    is DriftController.Action.SeekCatchUp -> {
                        player.setSeekParameters(SeekParameters.EXACT)
                        player.seekTo((action.targetSourceUs / 1000L).coerceAtLeast(0L))
                        if (abs(slot.currentSpeedParam - slot.clipSpeed) > 0.005f) {
                            player.playbackParameters = PlaybackParameters(slot.clipSpeed)
                            slot.currentSpeedParam = slot.clipSpeed
                        }
                    }
                }
            }
        }
    }

    /**
     * Must be invoked on the GL thread during [PlaybackGlRenderer.renderFrame].
     * Updates any pending OES [SurfaceTexture] and returns [VideoLayerFrame] if clip is bound to a slot.
     */
    fun resolveOnGlThread(
        clip: JSONObject,
        mediaPath: String,
    ): VideoLayerFrame? {
        if (!glReady || released) return null
        val cid = clip.optString("id")
        val slot = synchronized(slotLock) {
            slots.firstOrNull { it.clipId == cid && it.oesTexId != 0 }
                ?: slots.firstOrNull { it.mediaPath == mediaPath && it.oesTexId != 0 }
        } ?: return null

        val st = slot.surfaceTexture ?: return null
        if (slot.frameAvailable.compareAndSet(true, false)) {
            val u0 = System.nanoTime()
            runCatching {
                st.updateTexImage()
                st.getTransformMatrix(slot.stMatrix)
                slot.lastUpdatedTimestampNs = st.timestamp
            }
            PerfMonitor.recordUpdateTexImage((System.nanoTime() - u0) / 1_000_000f)
        } else if (!slot.hasEverRendered.get()) {
            // Still waiting on first decoded video frame -> allow renderer to fall back cleanly to first-frame thumbnail
            return null
        }

        val info = VideoTransformMath.computeDisplayInfo(
            videoWidth = slot.videoWidth,
            videoHeight = slot.videoHeight,
            unappliedRotationDegrees = slot.unappliedRot,
            pixelWidthHeightRatio = slot.par,
            stMatrix = slot.stMatrix,
        )
        return VideoLayerFrame(
            oesTexId = slot.oesTexId,
            stMatrix = slot.stMatrix,
            displayWidth = info.displayWidth,
            displayHeight = info.displayHeight,
            manualRotationDeg = info.manualRotationDeg,
        )
    }

    fun release() {
        if (released) return
        released = true
        val latch = CountDownLatch(1)
        exoHandler.post {
            synchronized(slotLock) {
                for (slot in slots) {
                    runCatching { slot.player?.release() }
                    slot.player = null
                    slot.playerPrepared = false
                }
            }
            latch.countDown()
        }
        runCatching { latch.await(500L, TimeUnit.MILLISECONDS) }
        runCatching { exoThread.quitSafely() }
    }
}
