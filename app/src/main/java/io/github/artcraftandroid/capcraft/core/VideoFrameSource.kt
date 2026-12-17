package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal fun isPtsAtOrAfterTarget(ptsUs: Long, targetUs: Long, toleranceUs: Long = 30_000L): Boolean =
    ptsUs >= targetUs - toleranceUs

internal data class DecoderCandidateInfo(val name: String, val isHardware: Boolean)

internal fun sortDecoderCandidates(
    candidates: List<DecoderCandidateInfo>,
    preference: DecoderPreference,
): List<DecoderCandidateInfo> {
    if (candidates.size <= 1) return candidates
    return candidates.sortedBy { c ->
        val lower = c.name.lowercase()
        val isC2 = lower.startsWith("c2.")
        val isOmx = lower.startsWith("omx.")
        when (preference) {
            DecoderPreference.AUTO, DecoderPreference.HARDWARE_C2 -> when {
                c.isHardware && isC2 -> 0
                c.isHardware -> 1
                !c.isHardware && isC2 -> 2
                else -> 3
            }
            DecoderPreference.HARDWARE_OMX -> when {
                c.isHardware && isOmx -> 0
                c.isHardware -> 1
                !c.isHardware && isOmx -> 2
                else -> 3
            }
            DecoderPreference.SOFTWARE -> when {
                !c.isHardware && isC2 -> 0
                !c.isHardware -> 1
                c.isHardware && isC2 -> 2
                else -> 3
            }
        }
    }
}

/**
 * Unified, reliable video decode layer used by preview, motion tracking, stabilization, and thumbnails.
 *
 * Decoder preference order:
 * 1. Hardware decoder via [MediaCodecList] (respecting [AppSettings.decoderPreference])
 * 2. Software decoder via [MediaCodecList]
 * 3. [MediaMetadataRetriever.getScaledFrameAtTime] as a slow last resort
 */
internal class VideoFrameSource private constructor(
    val path: String,
    private val outputSurface: Surface?,
    private val targetWidth: Int,
    private val preferImageReader: Boolean,
) : Closeable {

    data class VideoTrackMetadata(
        val mime: String,
        val decoderName: String,
        val codedWidth: Int,
        val codedHeight: Int,
        val displayWidth: Int,
        val displayHeight: Int,
        val rotation: Int,
        val durationUs: Long,
        val fps: Float,
        val profile: Int,
        val colorStandard: Int,
        val colorRange: Int,
        val isHardware: Boolean,
    )

    private data class DecodedFrame(val ptsUs: Long, val bitmap: Bitmap)

    var metadata: VideoTrackMetadata? = null
        private set
    @Volatile var released = false
        private set
    @Volatile var colorStandard: Int = -1
        private set
    @Volatile var colorRange: Int = -1
        private set
    @Volatile var rotationDeg: Int = 0
        private set
    @Volatile var displayWidth: Int = 0
        private set
    @Volatile var displayHeight: Int = 0
        private set
    @Volatile var lastDecodedPtsUs: Long = Long.MIN_VALUE
        private set
    @Volatile var lastError: DecodeException? = null
        private set

    val queueSize: Int get() = queue.size
    val isAsyncMode: Boolean get() = usingSurfaceMode && pipelineEnabled

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var reader: ImageReader? = null
    private var videoTrackIndex = -1
    private var trackFormat: MediaFormat? = null
    private var usingSurfaceMode = outputSurface != null
    private var useAsyncSurface = false
    private var mmrFallbackOnly = false
    private var countedHardwareInstance = false

    private var codedW = 0
    private var codedH = 0
    private var outW = 0
    private var outH = 0
    private var durationUs = 0L
    private var estimatedFrameUs = 33_333L
    @Volatile private var inputEos = false
    @Volatile private var outputEos = false
    private var preferReaderFallback = preferImageReader
    private var nullImagesSeen = 0
    private var lastSurfaceTargetUs = Long.MIN_VALUE
    private var lastBitmapTargetUs = Long.MIN_VALUE

    private val imgLock = Any()
    private val stateLock = Any()
    @Volatile private var pendingImages = 0

    // Single-owner async MediaCodec.Callback pipeline for zero-blocking surface playback on API 29+ c2 codecs
    private data class PendingSurfaceFrame(val outIdx: Int, val ptsUs: Long, val eos: Boolean)
    private val codecRwLock = ReentrantReadWriteLock()
    private val queueLock = Any()
    private val surfaceOutQueue = ArrayDeque<PendingSurfaceFrame>(8)
    private val pendingInputIndices = ArrayDeque<Int>(16)
    private val codecGen = AtomicLong(0L)
    @Volatile private var activeCodecGen = 0L
    private var firstSampleAfterSeekPending = false
    private var seekDiscardBeforeUs = Long.MIN_VALUE
    @Volatile private var queueStarveSinceNs = 0L
    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null
    @Volatile private var highestQueuedPtsUs = Long.MIN_VALUE
    @Volatile private var pipelineEnabled = false

    // Frame cache / buffer pool for BITMAP mode
    private val queue = ArrayDeque<DecodedFrame>(12)
    private val bitmapPool = ArrayDeque<Bitmap>(14)
    private var pxBuf = IntArray(0)
    private var yArr = ByteArray(0)
    private var uArr = ByteArray(0)
    private var vArr = ByteArray(0)
    private var xMap = IntArray(0)
    private var yMap = IntArray(0)
    private var mappedCropW = 0
    private var mappedCropH = 0
    private var mappedRot = -1

    private val info = MediaCodec.BufferInfo()

    private fun openInternal(allowMmrFallback: Boolean) {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) {
            throw DecodeException(DecodeFailureReason.MISSING_FILE, path.substringAfterLast('/'))
        }

        val ext = MediaExtractor()
        extractor = ext
        try {
            ext.setDataSource(path)
        } catch (t: Throwable) {
            throw DecodeException(DecodeFailureReason.UNSUPPORTED_CODEC, t.message.orEmpty(), t)
        }

        var vTrack = -1
        var fmt: MediaFormat? = null
        for (i in 0 until ext.trackCount) {
            val f = ext.getTrackFormat(i)
            val m = f.getString(MediaFormat.KEY_MIME).orEmpty()
            if (m.startsWith("video/")) {
                vTrack = i
                fmt = f
                break
            }
        }
        if (vTrack < 0 || fmt == null) {
            throw DecodeException(DecodeFailureReason.NO_VIDEO_TRACK, path.substringAfterLast('/'))
        }
        videoTrackIndex = vTrack
        trackFormat = fmt
        ext.selectTrack(vTrack)

        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
        codedW = fmt.getInteger(MediaFormat.KEY_WIDTH).coerceAtLeast(2)
        codedH = fmt.getInteger(MediaFormat.KEY_HEIGHT).coerceAtLeast(2)
        var rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
            ((fmt.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
        } else 0
        durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        val fps = readFps(fmt)
        if (fps in 1f..120f) {
            estimatedFrameUs = (1_000_000f / fps).roundToLong().coerceIn(8_000L, 67_000L)
        }
        val profile = if (fmt.containsKey(MediaFormat.KEY_PROFILE)) fmt.getInteger(MediaFormat.KEY_PROFILE) else 0
        colorStandard = if (Build.VERSION.SDK_INT >= 24 && fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
            fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
        } else -1
        colorRange = if (Build.VERSION.SDK_INT >= 24 && fmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
            fmt.getInteger(MediaFormat.KEY_COLOR_RANGE)
        } else -1

        // Fallback check on rotation/duration if missing in extractor format
        if (!fmt.containsKey(MediaFormat.KEY_ROTATION) || durationUs <= 0L) {
            val probeRotDur = readMmrQuickMeta(path)
            if (!fmt.containsKey(MediaFormat.KEY_ROTATION) && probeRotDur.first != 0) {
                rot = probeRotDur.first
            }
            if (durationUs <= 0L && probeRotDur.second > 0L) {
                durationUs = probeRotDur.second
            }
        }
        rotationDeg = rot

        val (dw, dh) = if (rot == 90 || rot == 270) codedH to codedW else codedW to codedH
        displayWidth = dw
        displayHeight = dh

        val tw = if (targetWidth > 0) targetWidth else min(dw, dh)
        val scale = min(1.0, tw.toDouble() / min(dw, dh).coerceAtLeast(1))
        outW = even((dw * scale).roundToInt()).coerceAtLeast(16)
        outH = even((dh * scale).roundToInt()).coerceAtLeast(16)
        if (outputSurface == null) {
            pxBuf = IntArray(outW * outH)
        }

        val candidates = selectDecoders(mime, fmt)
        if (candidates.isEmpty()) {
            if (allowMmrFallback && outputSurface == null) {
                mmrFallbackOnly = true
                metadata = VideoTrackMetadata(
                    mime = mime,
                    decoderName = "MediaMetadataRetriever",
                    codedWidth = codedW,
                    codedHeight = codedH,
                    displayWidth = dw,
                    displayHeight = dh,
                    rotation = rot,
                    durationUs = durationUs,
                    fps = fps,
                    profile = profile,
                    colorStandard = colorStandard,
                    colorRange = colorRange,
                    isHardware = false,
                )
                PerfMonitor.lastDecoder = "MMR"
                CapCraftDecode.logDecoderInit(
                    mode = if (outputSurface != null) "surface" else "bitmap",
                    decoderName = "MediaMetadataRetriever",
                    mime = mime,
                    profile = profile,
                    colorFormat = 0,
                    rotation = rot,
                    width = codedW,
                    height = codedH,
                    fps = fps,
                    colorStandard = colorStandard,
                    colorRange = colorRange,
                )
                return
            }
            val reason = if (CapCraftDecode.isTenBitOrHdr(mime, fmt)) DecodeFailureReason.TEN_BIT_HDR else DecodeFailureReason.NO_DECODER
            val ex = DecodeException(reason, mime)
            CapCraftDecode.logError(path, "codec-select", ex.reason, ex.message.orEmpty())
            throw ex
        }

        var lastCodecError: Throwable? = null
        val hwCap = maxConcurrentVideoDecoders(mime)
        val orderedCandidates = if (activeHardwareDecoders.get() >= hwCap) {
            candidates.filter { !it.isHardware } + candidates.filter { it.isHardware }
        } else {
            candidates
        }
        for (candidate in orderedCandidates) {
            try {
                configureCandidate(candidate, mime, fmt)
                if (candidate.isHardware) {
                    countedHardwareInstance = true
                    activeHardwareDecoders.incrementAndGet()
                }
                val usedFmt = runCatching { codec?.outputFormat ?: fmt }.getOrDefault(fmt)
                updateFormatMetadata(usedFmt)
                val cf = if (usedFmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)) usedFmt.getInteger(MediaFormat.KEY_COLOR_FORMAT) else ImageFormat.YUV_420_888
                metadata = VideoTrackMetadata(
                    mime = mime,
                    decoderName = candidate.name,
                    codedWidth = codedW,
                    codedHeight = codedH,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    rotation = rotationDeg,
                    durationUs = durationUs,
                    fps = fps,
                    profile = profile,
                    colorStandard = colorStandard,
                    colorRange = colorRange,
                    isHardware = candidate.isHardware,
                )
                PerfMonitor.lastDecoder = candidate.name
                CapCraftDecode.logDecoderInit(
                    mode = when {
                        outputSurface != null -> "surface"
                        reader != null -> "reader"
                        else -> "yuv-image"
                    },
                    decoderName = candidate.name,
                    mime = mime,
                    profile = profile,
                    colorFormat = cf,
                    rotation = rotationDeg,
                    width = codedW,
                    height = codedH,
                    fps = fps,
                    colorStandard = colorStandard,
                    colorRange = colorRange,
                )
                if (outputSurface != null) {
                    pipelineEnabled = useAsyncSurface
                    PerfMonitor.asyncMode = useAsyncSurface
                }
                return
            } catch (t: Throwable) {
                lastCodecError = t
                CapCraftDecode.logError(path, "codec-try:${candidate.name}", CapCraftDecode.classifyThrowable(t, mime, fmt).reason, t.message.orEmpty(), t)
                if (countedHardwareInstance) {
                    countedHardwareInstance = false
                    activeHardwareDecoders.decrementAndGet()
                }
                pipelineEnabled = false
                if (outputSurface != null && useAsyncSurface && decodeHandler != null) {
                    runOnCodecThreadSync {
                        pendingInputIndices.clear()
                        synchronized(queueLock) { drainSurfaceQueueLocked(null) }
                        runCatching { codec?.stop() }
                        runCatching { codec?.release() }
                        codec = null
                    }
                } else {
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                    codec = null
                }
                runCatching { reader?.close() }
                reader = null
            }
        }

        if (allowMmrFallback && outputSurface == null) {
            mmrFallbackOnly = true
            metadata = VideoTrackMetadata(
                mime = mime,
                decoderName = "MediaMetadataRetriever",
                codedWidth = codedW,
                codedHeight = codedH,
                displayWidth = dw,
                displayHeight = dh,
                rotation = rot,
                durationUs = durationUs,
                fps = fps,
                profile = profile,
                colorStandard = colorStandard,
                colorRange = colorRange,
                isHardware = false,
            )
            PerfMonitor.lastDecoder = "MMR"
            CapCraftDecode.logDecoderInit("mmr-fallback", "MediaMetadataRetriever", mime, profile, 0, rot, codedW, codedH, fps, colorStandard, colorRange)
            return
        }

        throw CapCraftDecode.classifyThrowable(
            lastCodecError ?: IllegalStateException("No working decoder for $mime"),
            mime = mime,
            format = fmt,
            stage = "init",
        )
    }

    private fun configureCandidate(candidate: DecoderCandidate, mime: String, srcFormat: MediaFormat) {
        val cfg = cloneFormat(srcFormat)
        // Always prevent codec from auto-suppressing rotation when rendering to YUV buffers;
        // on Surface mode we leave KEY_ROTATION intact so SurfaceTexture transform matrix handles it.
        var targetSurface = outputSurface
        if (targetSurface == null && preferImageReader) {
            val ir = ImageReader.newInstance(codedW, codedH, ImageFormat.YUV_420_888, 4).apply {
                setOnImageAvailableListener({
                    synchronized(imgLock) {
                        pendingImages++
                        (imgLock as Object).notifyAll()
                    }
                }, readerHandler)
            }
            reader = ir
            targetSurface = ir.surface
        } else if (targetSurface == null) {
            // Configure without a Surface to read decoded frames cleanly via codec.getOutputImage(outIdx)
            cfg.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        }

        val mc = MediaCodec.createByCodecName(candidate.name)
        codec = mc
        if (outputSurface != null) {
            val isOmx = candidate.name.startsWith("OMX.", ignoreCase = true)
            // Use synchronous MediaCodec on Android 8-9 (API < 29) and OMX.* decoders to avoid vendor async flush/callback stalls.
            useAsyncSurface = Build.VERSION.SDK_INT >= 29 && !isOmx
            pendingInputIndices.clear()
            firstSampleAfterSeekPending = false
            seekDiscardBeforeUs = Long.MIN_VALUE
            inputEos = false
            outputEos = false
            pipelineEnabled = useAsyncSurface
            PerfMonitor.asyncMode = useAsyncSurface
            if (useAsyncSurface) {
                val handler = ensureCodecThread()
                activeCodecGen = codecGen.incrementAndGet()
                mc.setCallback(surfaceCallback, handler)
            }
        }
        mc.configure(cfg, targetSurface, null, 0)
        mc.start()
    }

    private fun updateFormatMetadata(fmt: MediaFormat) {
        if (Build.VERSION.SDK_INT >= 24) {
            if (fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                colorStandard = fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
            }
            if (fmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                colorRange = fmt.getInteger(MediaFormat.KEY_COLOR_RANGE)
            }
        }
        val cw = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
            fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
        } else if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
            fmt.getInteger(MediaFormat.KEY_WIDTH)
        } else codedW
        val ch = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
            fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
        } else if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
            fmt.getInteger(MediaFormat.KEY_HEIGHT)
        } else codedH
        if (cw >= 2 && ch >= 2) {
            codedW = cw
            codedH = ch
            val (dw, dh) = if (rotationDeg == 90 || rotationDeg == 270) ch to cw else cw to ch
            displayWidth = dw
            displayHeight = dh
        }
    }

    /**
     * Seeks cleanly to [toUs] using [MediaExtractor.SEEK_TO_PREVIOUS_SYNC] + [MediaCodec.flush],
     * clearing buffered frames and EOS flags.
     */
    fun seekSync(toUs: Long) {
        if (usingSurfaceMode && pipelineEnabled) {
            runOnCodecThreadSync { seekSurfaceOnCodecThread(toUs) }
            return
        }
        synchronized(stateLock) {
            seekSyncLocked(toUs)
        }
    }

    private fun seekSyncLocked(toUs: Long) {
        if (released || mmrFallbackOnly) return
        val ext = extractor ?: return
        val mc = codec ?: return
        clearBitmapQueue()
        reader?.let { ir ->
            synchronized(imgLock) {
                pendingImages = 0
                while (true) {
                    val img = runCatching { ir.acquireNextImage() }.getOrNull() ?: break
                    img.close()
                }
            }
        }
        try {
            ext.seekTo(toUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        } catch (t: Throwable) {
            val ex = DecodeException(DecodeFailureReason.SEEK_FAILED, "target=${toUs}us", t)
            lastError = ex
            CapCraftDecode.logError(path, "seek", ex.reason, ex.message.orEmpty(), t)
            throw ex
        }
        try {
            mc.flush()
        } catch (t: Throwable) {
            val ex = CapCraftDecode.classifyThrowable(t, metadata?.mime.orEmpty(), trackFormat, "seek")
            lastError = ex
            CapCraftDecode.logError(path, "seek-flush", ex.reason, ex.message.orEmpty(), t)
            throw ex
        }
        inputEos = false
        outputEos = false
        lastDecodedPtsUs = Long.MIN_VALUE
    }

    // ─────────────────────────────── BITMAP / PREVIEW READBACK MODE ───────────────────────────────

    fun frameAt(targetUs: Long, sequentialHint: Boolean): Bitmap? = synchronized(stateLock) {
        if (released) return null
        val clamped = if (durationUs > 20_000L) targetUs.coerceIn(0L, durationUs - 10_000L) else targetUs.coerceAtLeast(0L)
        val prevTarget = lastBitmapTargetUs
        lastBitmapTargetUs = clamped
        val movingBackward = prevTarget != Long.MIN_VALUE && clamped < prevTarget - 15_000L
        if (mmrFallbackOnly) {
            return mmrScaledFrame(path, clamped, outW, outH)
        }

        findClosestInQueue(clamped)?.let { hit ->
            if (sequentialHint && lastDecodedPtsUs < clamped + 80_000L && !outputEos && !released) {
                stepBitmapsUntil(clamped + 75_000L, maxFrames = 3)
            }
            PerfMonitor.setQueueDepth(queue.size)
            return hit.bitmap
        }

        val earliestPts = queue.firstOrNull()?.ptsUs ?: lastDecodedPtsUs
        val backwardLimitUs = if (sequentialHint && !movingBackward) 250_000L else 35_000L
        val needSeek = when {
            lastDecodedPtsUs == Long.MIN_VALUE -> true
            clamped < earliestPts - backwardLimitUs -> true
            clamped > lastDecodedPtsUs + 1_100_000L -> true
            else -> false
        }

        try {
            if (needSeek) {
                val seekTo = if (!sequentialHint && queue.isNotEmpty() && clamped < lastDecodedPtsUs) {
                    (clamped - 500_000L).coerceAtLeast(0L)
                } else clamped
                seekSyncLocked(seekTo)
            }
            stepBitmapsUntil(clamped, maxFrames = 96)
            // If this codec requires a Surface (returned null from getOutputImage()), transparently re-open with ImageReader
            if (!released && queue.isEmpty() && !preferReaderFallback && reader == null && nullImagesSeen > 0) {
                CapCraftDecode.logError(path, "bitmap-switch", DecodeFailureReason.UNSUPPORTED_CODEC, "switching to ImageReader surface")
                runCatching { codec?.stop(); codec?.release() }
                runCatching { extractor?.release() }
                codec = null
                extractor = null
                preferReaderFallback = true
                lastDecodedPtsUs = Long.MIN_VALUE
                nullImagesSeen = 0
                openWithReaderFallback()
                seekSyncLocked(clamped)
                stepBitmapsUntil(clamped, maxFrames = 96)
            }
            if (sequentialHint && !outputEos && !released) {
                stepBitmapsUntil(clamped + 75_000L, maxFrames = 2)
            }
        } catch (t: Throwable) {
            if (released) return null
            val ex = CapCraftDecode.classifyThrowable(t, metadata?.mime.orEmpty(), trackFormat, "bitmap-decode")
            lastError = ex
            CapCraftDecode.logError(path, "bitmap-decode", ex.reason, ex.message.orEmpty(), t)
            // Slow last-resort fallback to MMR
            return mmrScaledFrame(path, clamped, outW, outH)
        }

        if (released) return null
        PerfMonitor.setQueueDepth(queue.size)
        return findClosestInQueue(clamped)?.bitmap
            ?: queue.lastOrNull()?.bitmap
            ?: mmrScaledFrame(path, clamped, outW, outH)
    }

    private fun findClosestInQueue(targetUs: Long): DecodedFrame? {
        if (queue.isEmpty()) return null
        var best: DecodedFrame? = null
        var bestDiff = Long.MAX_VALUE
        for (f in queue) {
            val diff = abs(f.ptsUs - targetUs)
            if (diff < bestDiff) {
                bestDiff = diff
                best = f
            }
        }
        return if (best != null && (bestDiff <= 45_000L || (outputEos && targetUs >= best.ptsUs))) best else null
    }

    private fun stepBitmapsUntil(targetUs: Long, maxFrames: Int) {
        val ext = extractor ?: return
        val mc = codec ?: return
        var decoded = 0
        var emptyLoops = 0
        while (!released && !outputEos && decoded < maxFrames && emptyLoops < 160) {
            var fed = 0
            while (!inputEos && fed < 6) {
                val inIdx = mc.dequeueInputBuffer(if (fed == 0 && emptyLoops > 0) 2000L else 0L)
                if (inIdx < 0) break
                val buf = mc.getInputBuffer(inIdx) ?: break
                val sz = ext.readSampleData(buf, 0)
                if (sz < 0) {
                    mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputEos = true
                    break
                } else {
                    mc.queueInputBuffer(inIdx, 0, sz, ext.sampleTime, 0)
                    ext.advance()
                    fed++
                }
            }
            val outIdx = mc.dequeueOutputBuffer(info, 2500)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    emptyLoops = 0
                    updateFormatMetadata(mc.outputFormat)
                }
                outIdx >= 0 -> {
                    emptyLoops = 0
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val valid = info.size > 0
                    if (!valid) {
                        safeReleaseOutputBuffer(mc, outIdx, false)
                    } else {
                        val pts = info.presentationTimeUs
                        val farBefore = pts < targetUs - 95_000L && !eos
                        if (farBefore && decoded < maxFrames - 1) {
                            safeReleaseOutputBuffer(mc, outIdx, false)
                            lastDecodedPtsUs = pts
                        } else {
                            val bmp = acquireDecodedBitmap(mc, outIdx)
                            if (bmp != null) {
                                pushBitmapFrame(pts, bmp)
                                lastDecodedPtsUs = pts
                                decoded++
                            }
                        }
                    }
                    if (eos) outputEos = true
                    if (lastDecodedPtsUs >= targetUs) break
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    emptyLoops++
                    if (inputEos && emptyLoops > 24) break
                }
                else -> emptyLoops = 0
            }
        }
    }

    private fun safeReleaseOutputBuffer(mc: MediaCodec, outIdx: Int, render: Boolean) {
        if (released) return
        try {
            mc.releaseOutputBuffer(outIdx, render)
        } catch (e: IllegalStateException) {
            if (!released) throw e
        }
    }

    private fun acquireDecodedBitmap(mc: MediaCodec, outIdx: Int): Bitmap? {
        if (released) return null
        val ir = reader
        if (ir != null) {
            safeReleaseOutputBuffer(mc, outIdx, true)
            val img = awaitReaderImage(ir) ?: return null
            return try {
                if (released) null else yuvImageToBitmap(img)
            } finally {
                img.close()
            }
        }
        val img = runCatching { mc.getOutputImage(outIdx) }.getOrNull()
        return if (img != null) {
            try {
                if (released) null else yuvImageToBitmap(img)
            } finally {
                img.close()
                safeReleaseOutputBuffer(mc, outIdx, false)
            }
        } else {
            nullImagesSeen++
            safeReleaseOutputBuffer(mc, outIdx, false)
            null
        }
    }

    private fun openWithReaderFallback() {
        val ext = MediaExtractor()
        ext.setDataSource(path)
        ext.selectTrack(videoTrackIndex)
        extractor = ext
        val fmt = trackFormat ?: return
        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
        val candidates = selectDecoders(mime, fmt)
        val cand = candidates.firstOrNull { it.name == metadata?.decoderName } ?: candidates.firstOrNull() ?: return
        val ir = ImageReader.newInstance(codedW, codedH, ImageFormat.YUV_420_888, 4).apply {
            setOnImageAvailableListener({
                synchronized(imgLock) {
                    pendingImages++
                    (imgLock as Object).notifyAll()
                }
            }, readerHandler)
        }
        reader = ir
        val mc = MediaCodec.createByCodecName(cand.name)
        mc.configure(cloneFormat(fmt), ir.surface, null, 0)
        mc.start()
        codec = mc
    }

    private fun awaitReaderImage(ir: ImageReader): Image? {
        runCatching { ir.acquireLatestImage() }.getOrNull()?.let {
            synchronized(imgLock) { if (pendingImages > 0) pendingImages-- }
            return it
        }
        synchronized(imgLock) {
            if (pendingImages <= 0) runCatching { (imgLock as Object).wait(100) }
            if (pendingImages > 0) pendingImages--
        }
        return runCatching { ir.acquireLatestImage() }.getOrNull()
    }

    private fun pushBitmapFrame(ptsUs: Long, bmp: Bitmap) {
        while (queue.size >= 10) {
            bitmapPool.addLast(queue.removeFirst().bitmap)
        }
        // Keep queue ordered by PTS cleanly (guards rare B-frame edge cases)
        if (queue.isEmpty() || ptsUs >= queue.last().ptsUs) {
            queue.addLast(DecodedFrame(ptsUs, bmp))
        } else {
            val list = queue.toMutableList()
            list.add(DecodedFrame(ptsUs, bmp))
            list.sortBy { it.ptsUs }
            queue.clear()
            list.forEach { queue.addLast(it) }
        }
    }

    private fun clearBitmapQueue() {
        while (queue.isNotEmpty()) bitmapPool.addLast(queue.removeFirst().bitmap)
    }

    private fun borrowBitmap(): Bitmap {
        while (bitmapPool.isNotEmpty()) {
            val b = bitmapPool.removeFirst()
            if (!b.isRecycled && b.width == outW && b.height == outH) return b
        }
        return Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    }

    // ─────────────────────────────── DIRECT SURFACE MODE (SINGLE-OWNER ASYNC CALLBACK) ───────────────────────────────

    data class SurfaceRenderResult(val ptsUs: Long, val frameReleased: Boolean)

    private fun ensureCodecThread(): Handler {
        val existing = decodeHandler
        if (existing != null && decodeThread?.isAlive == true) return existing
        val ht = HandlerThread("flarecut-vfs-codec", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        decodeThread = ht
        return Handler(ht.looper).also { decodeHandler = it }
    }

    private fun runOnCodecThreadSync(timeoutMs: Long = 600L, front: Boolean = false, block: () -> Unit): Boolean {
        val h = decodeHandler ?: return false
        if (Thread.currentThread() === decodeThread) {
            block()
            return true
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val r = Runnable {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        val posted = if (front) h.postAtFrontOfQueue(r) else h.post(r)
        if (!posted) return false
        return runCatching { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    private val surfaceCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
            if (released || mc !== codec) return
            val starveStart = queueStarveSinceNs
            if (starveStart > 0L) {
                queueStarveSinceNs = 0L
                PerfMonitor.recordDecodeInputWait((System.nanoTime() - starveStart) / 1_000_000f)
            }
            pendingInputIndices.addLast(index)
            drainPendingInputsOnCodecThread(mc)
        }

        override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, bufInfo: MediaCodec.BufferInfo) {
            if (released || mc !== codec) {
                safeReleaseOutputBuffer(mc, index, false)
                return
            }
            val eos = (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            if (eos) outputEos = true
            if (bufInfo.size <= 0) {
                safeReleaseOutputBuffer(mc, index, false)
                if (eos) synchronized(queueLock) { (queueLock as Object).notifyAll() }
                return
            }
            val pts = bufInfo.presentationTimeUs
            val discardBefore = seekDiscardBeforeUs
            val tol = frameMatchToleranceUs()
            if (discardBefore != Long.MIN_VALUE && !isPtsAtOrAfterTarget(pts, discardBefore, tol) && !eos) {
                safeReleaseOutputBuffer(mc, index, false)
                drainPendingInputsOnCodecThread(mc)
                return
            }
            if (discardBefore != Long.MIN_VALUE && (isPtsAtOrAfterTarget(pts, discardBefore, tol) || eos)) {
                seekDiscardBeforeUs = Long.MIN_VALUE
            }
            synchronized(queueLock) {
                if (released) {
                    safeReleaseOutputBuffer(mc, index, false)
                } else {
                    if (surfaceOutQueue.isEmpty() || pts >= surfaceOutQueue.last().ptsUs) {
                        surfaceOutQueue.addLast(PendingSurfaceFrame(index, pts, eos))
                    } else {
                        val list = surfaceOutQueue.toMutableList()
                        list.add(PendingSurfaceFrame(index, pts, eos))
                        list.sortBy { it.ptsUs }
                        surfaceOutQueue.clear()
                        list.forEach { surfaceOutQueue.addLast(it) }
                    }
                    if (pts > highestQueuedPtsUs) highestQueuedPtsUs = pts
                    (queueLock as Object).notifyAll()
                }
            }
            drainPendingInputsOnCodecThread(mc)
        }

        override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
            if (released || mc !== codec) return
            val ex = CapCraftDecode.classifyThrowable(e, metadata?.mime.orEmpty(), trackFormat, "async-codec")
            lastError = ex
            CapCraftDecode.logError(path, "async-codec", ex.reason, ex.message.orEmpty(), e)
            synchronized(queueLock) { (queueLock as Object).notifyAll() }
        }

        override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
            if (released || mc !== codec) return
            updateFormatMetadata(format)
        }
    }

    private fun drainPendingInputsOnCodecThread(mc: MediaCodec) {
        if (released || mc !== codec || inputEos) return
        val ext = extractor ?: return
        while (!released && !inputEos && pendingInputIndices.isNotEmpty()) {
            val qNow = synchronized(queueLock) { surfaceOutQueue.size }
            if (qNow >= SURFACE_LOOKAHEAD_CAP) break
            val inIdx = pendingInputIndices.removeFirst()
            val buf = try {
                mc.getInputBuffer(inIdx)
            } catch (_: IllegalStateException) {
                continue
            } ?: continue

            if (firstSampleAfterSeekPending) {
                if (seekDiscardBeforeUs > 35_000L && ext.sampleTime > 35_000L) {
                    var guard = 0
                    while (!released && ext.sampleTime >= 0L &&
                        (ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) == 0 &&
                        guard++ < 150
                    ) {
                        if (!ext.advance()) break
                    }
                }
                firstSampleAfterSeekPending = false
            }

            val sz = ext.readSampleData(buf, 0)
            if (sz < 0) {
                try {
                    mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputEos = true
                } catch (e: IllegalStateException) {
                    if (!released) throw e
                }
                break
            } else {
                val sampleTime = ext.sampleTime.coerceAtLeast(0L)
                val isSync = (ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                val flags = if (isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                try {
                    mc.queueInputBuffer(inIdx, 0, sz, sampleTime, flags)
                    ext.advance()
                } catch (e: IllegalStateException) {
                    if (!released) {
                        val ex = CapCraftDecode.classifyThrowable(e, metadata?.mime.orEmpty(), trackFormat, "async-queue-input")
                        lastError = ex
                        CapCraftDecode.logError(path, "async-queue-input", ex.reason, ex.message.orEmpty(), e)
                    }
                    break
                }
            }
        }
        if (!inputEos && pendingInputIndices.isEmpty() && synchronized(queueLock) { surfaceOutQueue.isEmpty() }) {
            if (queueStarveSinceNs == 0L) queueStarveSinceNs = System.nanoTime()
        } else {
            queueStarveSinceNs = 0L
        }
    }

    private fun trimStaleQueuedFramesOnCodecThread(targetUs: Long) {
        if (released) return
        val mc = codec ?: return
        val tol = frameMatchToleranceUs()
        synchronized(queueLock) {
            if (peekMatchingQueuedFrameLocked(targetUs) != null) return
            while (surfaceOutQueue.size > 1) {
                val head = surfaceOutQueue.first()
                if (isPtsAtOrAfterTarget(head.ptsUs, targetUs, tol) || head.eos) break
                surfaceOutQueue.removeFirst()
                safeReleaseOutputBuffer(mc, head.outIdx, false)
            }
        }
        drainPendingInputsOnCodecThread(mc)
    }

    /** Pre-warms seek and initial lookahead frames asynchronously on the single-owner codec thread. */
    fun primeSurfaceAt(targetUs: Long) {
        if (released || outputSurface == null) return
        if (!useAsyncSurface) {
            // Pre-decode first frame into OES surface synchronously on warmup thread for OMX / API < 29
            synchronized(stateLock) {
                renderToSurfaceSyncLocked(clampTargetUs(targetUs), sequentialHint = false, renderTimestampNs = 0L)
            }
            return
        }
        if (!pipelineEnabled) return
        val clamped = clampTargetUs(targetUs)
        decodeHandler?.post {
            if (released) return@post
            val covered = (lastDecodedPtsUs != Long.MIN_VALUE && abs(lastDecodedPtsUs - clamped) <= frameMatchToleranceUs()) ||
                synchronized(queueLock) { peekMatchingQueuedFrameLocked(clamped) != null }
            if (!covered) seekSurfaceOnCodecThread(clamped)
        }
    }

    private fun drainSurfaceQueueLocked(mc: MediaCodec?) {
        while (surfaceOutQueue.isNotEmpty()) {
            val f = surfaceOutQueue.removeFirst()
            if (mc != null) safeReleaseOutputBuffer(mc, f.outIdx, false)
        }
        highestQueuedPtsUs = Long.MIN_VALUE
    }

    private fun seekSurfaceOnCodecThread(toUs: Long) {
        if (released || mmrFallbackOnly) return
        val ext = extractor ?: return
        val mc = codec ?: return
        activeCodecGen = codecGen.incrementAndGet()
        synchronized(queueLock) {
            drainSurfaceQueueLocked(mc)
            highestQueuedPtsUs = Long.MIN_VALUE
            (queueLock as Object).notifyAll()
        }
        pendingInputIndices.clear()
        try {
            ext.seekTo(toUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        } catch (t: Throwable) {
            val ex = DecodeException(DecodeFailureReason.SEEK_FAILED, "target=${toUs}us", t)
            lastError = ex
            CapCraftDecode.logError(path, "seek", ex.reason, ex.message.orEmpty(), t)
            return
        }
        firstSampleAfterSeekPending = true
        seekDiscardBeforeUs = toUs.coerceAtLeast(0L)
        inputEos = false
        outputEos = false
        lastDecodedPtsUs = Long.MIN_VALUE
        queueStarveSinceNs = System.nanoTime()
        try {
            mc.flush()
            mc.start()
        } catch (t: Throwable) {
            val ex = CapCraftDecode.classifyThrowable(t, metadata?.mime.orEmpty(), trackFormat, "seek")
            lastError = ex
            CapCraftDecode.logError(path, "seek-flush", ex.reason, ex.message.orEmpty(), t)
        }
    }

    private fun clampTargetUs(targetUs: Long): Long =
        if (durationUs > 20_000L) targetUs.coerceIn(0L, durationUs - 10_000L) else targetUs.coerceAtLeast(0L)

    private fun frameMatchToleranceUs(): Long =
        (estimatedFrameUs * 0.9f).toLong().coerceIn(22_000L, 42_000L)

    /**
     * Decodes and renders the frame at [targetUs] directly onto [outputSurface] (`MediaCodec` zero-copy).
     * Uses synchronous dequeue on OMX / API < 29 and async [MediaCodec.Callback] on Codec2 / API 29+.
     */
    fun renderToSurface(
        targetUs: Long,
        sequentialHint: Boolean,
        renderTimestampNs: Long = 0L,
    ): SurfaceRenderResult {
        if (released || outputSurface == null) return SurfaceRenderResult(Long.MIN_VALUE, false)
        val clamped = clampTargetUs(targetUs)
        if (!useAsyncSurface) {
            return synchronized(stateLock) {
                renderToSurfaceSyncLocked(clamped, sequentialHint, renderTimestampNs)
            }
        }
        val prevTarget = lastSurfaceTargetUs
        lastSurfaceTargetUs = clamped
        val movingBackward = prevTarget != Long.MIN_VALUE && clamped < prevTarget - 15_000L
        val tol = frameMatchToleranceUs()
        val halfFrame = (estimatedFrameUs / 2L).coerceIn(10_000L, 20_000L)

        // Keep currently displayed frame if within same frame window or tight forward overshoot
        if (lastDecodedPtsUs != Long.MIN_VALUE && !outputEos) {
            val diff = clamped - lastDecodedPtsUs
            if (diff in -halfFrame..halfFrame) {
                return SurfaceRenderResult(lastDecodedPtsUs, false)
            }
            if (!movingBackward && clamped < lastDecodedPtsUs && lastDecodedPtsUs - clamped <= tol) {
                return SurfaceRenderResult(lastDecodedPtsUs, false)
            }
        }
        val queuedHeadPts: Long
        val queueEmpty: Boolean
        var hasMatching: Boolean
        synchronized(queueLock) {
            queuedHeadPts = surfaceOutQueue.firstOrNull()?.ptsUs ?: Long.MIN_VALUE
            queueEmpty = surfaceOutQueue.isEmpty()
            hasMatching = peekMatchingQueuedFrameLocked(clamped) != null
        }
        val refPts = if (lastDecodedPtsUs != Long.MIN_VALUE) lastDecodedPtsUs else queuedHeadPts
        if (outputEos && refPts != Long.MIN_VALUE && clamped >= refPts && queueEmpty) {
            return SurfaceRenderResult(refPts, false)
        }

        val startNs = System.nanoTime()
        var renderedPts = Long.MIN_VALUE
        var releasedBuf = false
        var fastQueueDepth = 0

        // 1. Fast path: consume already-decoded frame from async lookahead buffer on the single-owner codec thread
        if (hasMatching) {
            runOnCodecThreadSync(front = true) {
                val mc = codec
                if (!released && mc != null) {
                    val picked = synchronized(queueLock) { popBestQueuedFrameLocked(clamped) }
                    if (picked != null) {
                        releaseSurfaceBufferLocked(mc, picked.outIdx, renderTimestampNs)
                        lastDecodedPtsUs = picked.ptsUs
                        renderedPts = picked.ptsUs
                        releasedBuf = true
                    }
                    fastQueueDepth = synchronized(queueLock) { surfaceOutQueue.size }
                    drainPendingInputsOnCodecThread(mc)
                }
            }
            if (releasedBuf) {
                PerfMonitor.recordDecode((System.nanoTime() - startNs) / 1_000_000f, fastQueueDepth)
                return SurfaceRenderResult(renderedPts, true)
            }
        }

        // 2. Check if we need a seek vs waiting briefly for the async lookahead callback
        val backwardLimitUs = if (sequentialHint && !movingBackward) 350_000L else 20_000L
        val needSeek = when {
            refPts == Long.MIN_VALUE -> true
            clamped < refPts - backwardLimitUs -> true
            clamped > max(refPts, highestQueuedPtsUs) + 1_100_000L -> true
            else -> false
        }

        if (needSeek) {
            runOnCodecThreadSync(front = true) {
                seekSurfaceOnCodecThread(clamped)
            }
        } else if (synchronized(queueLock) { surfaceOutQueue.size >= SURFACE_LOOKAHEAD_CAP - 1 }) {
            decodeHandler?.postAtFrontOfQueue { trimStaleQueuedFramesOnCodecThread(clamped) }
        }

        // 3. Wait for a matching frame from onOutputBufferAvailable (give first frame after open/seek enough time so it never loops)
        val waitStartNs = System.nanoTime()
        val isInitialOrSeek = needSeek || lastDecodedPtsUs == Long.MIN_VALUE
        val waitTimeoutMs = if (sequentialHint && !isInitialOrSeek) 45L else 500L
        val deadlineNs = waitStartNs + waitTimeoutMs * 1_000_000L
        synchronized(queueLock) {
            while (!released && !outputEos && lastError == null) {
                if (peekMatchingQueuedFrameLocked(clamped) != null) break
                if (surfaceOutQueue.size >= SURFACE_LOOKAHEAD_CAP - 1 &&
                    surfaceOutQueue.firstOrNull()?.let { !isPtsAtOrAfterTarget(it.ptsUs, clamped, tol) && !it.eos } == true
                ) {
                    decodeHandler?.postAtFrontOfQueue { trimStaleQueuedFramesOnCodecThread(clamped) }
                }
                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) break
                val remMs = (remNs / 1_000_000L).coerceAtLeast(1L)
                runCatching { (queueLock as Object).wait(remMs) }
            }
        }
        val waitMs = (System.nanoTime() - waitStartNs) / 1_000_000f
        if (waitMs > 0.05f) PerfMonitor.recordDecodeOutputWait(waitMs)

        // 4. Consume matching frame (or trailing EOS frame) on the single-owner codec thread
        if (!released) {
            runOnCodecThreadSync(front = true) {
                val mc = codec
                if (!released && mc != null) {
                    val picked = synchronized(queueLock) {
                        popBestQueuedFrameLocked(clamped) ?: if (outputEos && surfaceOutQueue.isNotEmpty()) {
                            while (surfaceOutQueue.size > 1) {
                                val old = surfaceOutQueue.removeFirst()
                                safeReleaseOutputBuffer(mc, old.outIdx, false)
                            }
                            surfaceOutQueue.removeFirst()
                        } else null
                    }
                    if (picked != null) {
                        releaseSurfaceBufferLocked(mc, picked.outIdx, renderTimestampNs)
                        lastDecodedPtsUs = picked.ptsUs
                        renderedPts = picked.ptsUs
                        releasedBuf = true
                    }
                    fastQueueDepth = synchronized(queueLock) { surfaceOutQueue.size }
                    drainPendingInputsOnCodecThread(mc)
                }
            }
        }

        PerfMonitor.recordDecode((System.nanoTime() - startNs) / 1_000_000f, fastQueueDepth)
        return SurfaceRenderResult(renderedPts, releasedBuf)
    }

    /**
     * Synchronous zero-copy Surface decoding for OMX.* decoders and Android 8–9 devices.
     * Follows strict MediaCodec rules: SEEK_TO_PREVIOUS_SYNC + flush, keep queueing all P/B input
     * packets, and discard output with render=false until pts reaches target minus frame tolerance.
     */
    private fun renderToSurfaceSyncLocked(
        clamped: Long,
        sequentialHint: Boolean,
        renderTimestampNs: Long,
    ): SurfaceRenderResult {
        val ext = extractor ?: return SurfaceRenderResult(Long.MIN_VALUE, false)
        val mc = codec ?: return SurfaceRenderResult(Long.MIN_VALUE, false)
        val prevTarget = lastSurfaceTargetUs
        lastSurfaceTargetUs = clamped
        val movingBackward = prevTarget != Long.MIN_VALUE && clamped < prevTarget - 15_000L
        val tol = frameMatchToleranceUs()
        val halfFrame = (estimatedFrameUs / 2L).coerceIn(10_000L, 20_000L)

        if (lastDecodedPtsUs != Long.MIN_VALUE && !outputEos) {
            val diff = clamped - lastDecodedPtsUs
            if (diff in -halfFrame..halfFrame) {
                return SurfaceRenderResult(lastDecodedPtsUs, false)
            }
            if (!movingBackward && clamped < lastDecodedPtsUs && lastDecodedPtsUs - clamped <= tol) {
                return SurfaceRenderResult(lastDecodedPtsUs, false)
            }
        }
        if (outputEos && lastDecodedPtsUs != Long.MIN_VALUE && clamped >= lastDecodedPtsUs) {
            return SurfaceRenderResult(lastDecodedPtsUs, false)
        }

        val startNs = System.nanoTime()
        val backwardLimitUs = if (sequentialHint && !movingBackward) 250_000L else 20_000L
        val needSeek = when {
            lastDecodedPtsUs == Long.MIN_VALUE -> true
            clamped < lastDecodedPtsUs - backwardLimitUs -> true
            clamped > lastDecodedPtsUs + 1_100_000L -> true
            else -> false
        }
        if (needSeek) {
            try {
                ext.seekTo(clamped, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                mc.flush()
                inputEos = false
                outputEos = false
                lastDecodedPtsUs = Long.MIN_VALUE
            } catch (t: Throwable) {
                val ex = CapCraftDecode.classifyThrowable(t, metadata?.mime.orEmpty(), trackFormat, "sync-surface-seek")
                lastError = ex
                CapCraftDecode.logError(path, "sync-surface-seek", ex.reason, ex.message.orEmpty(), t)
                return SurfaceRenderResult(Long.MIN_VALUE, false)
            }
        }

        val maxLoops = if (needSeek || !sequentialHint) 180 else 90
        var emptyLoops = 0
        var renderedPts = Long.MIN_VALUE
        var releasedBuf = false
        try {
            while (!released && !outputEos && emptyLoops < maxLoops) {
                var fed = 0
                while (!inputEos && fed < 4) {
                    val inIdx = mc.dequeueInputBuffer(if (fed == 0 && emptyLoops > 0) 2000L else 0L)
                    if (inIdx < 0) break
                    val buf = mc.getInputBuffer(inIdx) ?: break
                    val sz = ext.readSampleData(buf, 0)
                    if (sz < 0) {
                        mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEos = true
                        break
                    } else {
                        val st = ext.sampleTime.coerceAtLeast(0L)
                        val isSync = (ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        mc.queueInputBuffer(inIdx, 0, sz, st, if (isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        ext.advance()
                        fed++
                    }
                }

                val outIdx = mc.dequeueOutputBuffer(info, if (needSeek || !sequentialHint) 3500L else 2000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        emptyLoops = 0
                        updateFormatMetadata(mc.outputFormat)
                    }
                    outIdx >= 0 -> {
                        emptyLoops = 0
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (eos) outputEos = true
                        if (info.size <= 0) {
                            safeReleaseOutputBuffer(mc, outIdx, false)
                        } else {
                            val pts = info.presentationTimeUs
                            if (!isPtsAtOrAfterTarget(pts, clamped, tol) && !eos) {
                                safeReleaseOutputBuffer(mc, outIdx, false)
                                lastDecodedPtsUs = pts
                            } else {
                                releaseSurfaceBufferLocked(mc, outIdx, renderTimestampNs)
                                lastDecodedPtsUs = pts
                                renderedPts = pts
                                releasedBuf = true
                                break
                            }
                        }
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        emptyLoops++
                        if (inputEos && emptyLoops > 24) break
                    }
                    else -> emptyLoops = 0
                }
            }
        } catch (t: Throwable) {
            if (!released) {
                val ex = CapCraftDecode.classifyThrowable(t, metadata?.mime.orEmpty(), trackFormat, "sync-surface-decode")
                lastError = ex
                CapCraftDecode.logError(path, "sync-surface-decode", ex.reason, ex.message.orEmpty(), t)
            }
        }
        PerfMonitor.recordDecode((System.nanoTime() - startNs) / 1_000_000f, if (releasedBuf) 1 else 0)
        return SurfaceRenderResult(renderedPts, releasedBuf)
    }

    private fun peekMatchingQueuedFrameLocked(targetUs: Long): PendingSurfaceFrame? {
        val tol = frameMatchToleranceUs()
        for (f in surfaceOutQueue) {
            if (isPtsAtOrAfterTarget(f.ptsUs, targetUs, tol) || f.eos) return f
        }
        return null
    }

    private fun popBestQueuedFrameLocked(targetUs: Long): PendingSurfaceFrame? {
        val mc = codec ?: return null
        if (surfaceOutQueue.isEmpty()) return null
        val hasTarget = peekMatchingQueuedFrameLocked(targetUs) ?: return null
        // Drop any stale older buffered frames before the matching frame cleanly
        while (surfaceOutQueue.isNotEmpty()) {
            val head = surfaceOutQueue.first()
            if (head === hasTarget) {
                return surfaceOutQueue.removeFirst()
            }
            surfaceOutQueue.removeFirst()
            safeReleaseOutputBuffer(mc, head.outIdx, false)
        }
        return null
    }

    private fun releaseSurfaceBufferLocked(mc: MediaCodec, outIdx: Int, renderTimestampNs: Long) {
        if (released) return
        try {
            if (renderTimestampNs > 0L) {
                mc.releaseOutputBuffer(outIdx, renderTimestampNs)
            } else {
                mc.releaseOutputBuffer(outIdx, true)
            }
        } catch (e: IllegalStateException) {
            if (!released) throw e
        }
    }

    // ─────────────────────────────── YUV COLOR & LUMINANCE CONVERSION ───────────────────────────────

    private fun yuvImageToBitmap(image: Image): Bitmap {
        val crop = image.cropRect
        val cw = crop.width().coerceAtLeast(2)
        val ch = crop.height().coerceAtLeast(2)
        val effRot = rotationDeg
        buildCoordMaps(crop, cw, ch, effRot, outW, outH)

        val planes = image.planes
        val yp = planes[0]
        val up = planes[1]
        val vp = planes[2]
        val yb = yp.buffer
        val ub = up.buffer
        val vb = vp.buffer
        val yLen = yb.remaining()
        val uLen = ub.remaining()
        val vLen = vb.remaining()
        if (yArr.size < yLen) yArr = ByteArray(yLen)
        if (uArr.size < uLen) uArr = ByteArray(uLen)
        if (vArr.size < vLen) vArr = ByteArray(vLen)
        yb.rewind(); yb.get(yArr, 0, yLen)
        ub.rewind(); ub.get(uArr, 0, uLen)
        vb.rewind(); vb.get(vArr, 0, vLen)

        val yRow = yp.rowStride
        val yPix = yp.pixelStride
        val uRow = up.rowStride
        val uPix = up.pixelStride
        val vRow = vp.rowStride
        val vPix = vp.pixelStride

        // Determine accurate YUV->RGB matrix coefficients from MediaFormat color standard + range
        val isFullRange = colorRange == MediaFormat.COLOR_RANGE_FULL
        val isBt709 = when (colorStandard) {
            MediaFormat.COLOR_STANDARD_BT709, MediaFormat.COLOR_STANDARD_BT2020 -> true
            MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> false
            else -> max(codedW, codedH) >= 1000
        }

        // 10-bit fixed-point (<< 10) coefficients:
        // R = (yScale * (Y - yBias) + rV * V) >> 10
        // G = (yScale * (Y - yBias) - gU * U - gV * V) >> 10
        // B = (yScale * (Y - yBias) + bU * U) >> 10
        val yBias = if (isFullRange) 0 else 16
        val yMul = if (isFullRange) 1024 else 1192
        val rV: Int
        val gU: Int
        val gV: Int
        val bU: Int
        if (isBt709) {
            if (isFullRange) {
                rV = 1613; gU = 192; gV = 479; bU = 1900
            } else {
                rV = 1836; gU = 218; gV = 546; bU = 2163
            }
        } else {
            if (isFullRange) {
                rV = 1436; gU = 352; gV = 731; bU = 1815
            } else {
                rV = 1634; gU = 400; gV = 833; bU = 2066
            }
        }

        val px = pxBuf
        val xm = xMap
        val ym = yMap
        val swapXY = effRot == 90 || effRot == 270

        var idx = 0
        if (!swapXY) {
            for (dy in 0 until outH) {
                val ay = ym[dy]
                val yOff = ay * yRow
                val cy = ay shr 1
                val uOff = cy * uRow
                val vOff = cy * vRow
                for (dx in 0 until outW) {
                    val ax = xm[dx]
                    val yRaw = (yArr[(yOff + ax * yPix).coerceIn(0, yLen - 1)].toInt() and 0xFF) - yBias
                    val cx = ax shr 1
                    val u = (uArr[(uOff + cx * uPix).coerceIn(0, uLen - 1)].toInt() and 0xFF) - 128
                    val v = (vArr[(vOff + cx * vPix).coerceIn(0, vLen - 1)].toInt() and 0xFF) - 128
                    val yy = yMul * (if (yRaw < 0) 0 else yRaw)
                    var r = yy + rV * v
                    var g = yy - gU * u - gV * v
                    var b = yy + bU * u
                    r = if (r < 0) 0 else if (r > 261120) 255 else (r shr 10)
                    g = if (g < 0) 0 else if (g > 261120) 255 else (g shr 10)
                    b = if (b < 0) 0 else if (b > 261120) 255 else (b shr 10)
                    px[idx++] = -16777216 or (r shl 16) or (g shl 8) or b
                }
            }
        } else {
            for (dy in 0 until outH) {
                val ax = xm[dy]
                val cx = ax shr 1
                val uCol = cx * uPix
                val vCol = cx * vPix
                val yCol = ax * yPix
                for (dx in 0 until outW) {
                    val ay = ym[dx]
                    val yRaw = (yArr[(ay * yRow + yCol).coerceIn(0, yLen - 1)].toInt() and 0xFF) - yBias
                    val cy = ay shr 1
                    val u = (uArr[(cy * uRow + uCol).coerceIn(0, uLen - 1)].toInt() and 0xFF) - 128
                    val v = (vArr[(cy * vRow + vCol).coerceIn(0, vLen - 1)].toInt() and 0xFF) - 128
                    val yy = yMul * (if (yRaw < 0) 0 else yRaw)
                    var r = yy + rV * v
                    var g = yy - gU * u - gV * v
                    var b = yy + bU * u
                    r = if (r < 0) 0 else if (r > 261120) 255 else (r shr 10)
                    g = if (g < 0) 0 else if (g > 261120) 255 else (g shr 10)
                    b = if (b < 0) 0 else if (b > 261120) 255 else (b shr 10)
                    px[idx++] = -16777216 or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return borrowBitmap().also { it.setPixels(px, 0, outW, 0, 0, outW, outH) }
    }

    private fun buildCoordMaps(crop: Rect, cw: Int, ch: Int, rot: Int, targetW: Int, targetH: Int) {
        if (mappedCropW == cw && mappedCropH == ch && mappedRot == rot && xMap.size == targetW && yMap.size == targetH) {
            return
        }
        mappedCropW = cw
        mappedCropH = ch
        mappedRot = rot
        xMap = IntArray(targetW)
        yMap = IntArray(targetH)
        when (rot) {
            90 -> {
                for (dx in 0 until targetW) yMap[dx] = (crop.top + ch - 1 - (dx * ch) / targetW).coerceIn(crop.top, crop.bottom - 1)
                for (dy in 0 until targetH) xMap[dy] = (crop.left + (dy * cw) / targetH).coerceIn(crop.left, crop.right - 1)
            }
            180 -> {
                for (dx in 0 until targetW) xMap[dx] = (crop.left + cw - 1 - (dx * cw) / targetW).coerceIn(crop.left, crop.right - 1)
                for (dy in 0 until targetH) yMap[dy] = (crop.top + ch - 1 - (dy * ch) / targetH).coerceIn(crop.top, crop.bottom - 1)
            }
            270 -> {
                for (dx in 0 until targetW) yMap[dx] = (crop.top + (dx * ch) / targetW).coerceIn(crop.top, crop.bottom - 1)
                for (dy in 0 until targetH) xMap[dy] = (crop.left + cw - 1 - (dy * cw) / targetH).coerceIn(crop.left, crop.right - 1)
            }
            else -> {
                for (dx in 0 until targetW) xMap[dx] = (crop.left + (dx * cw) / targetW).coerceIn(crop.left, crop.right - 1)
                for (dy in 0 until targetH) yMap[dy] = (crop.top + (dy * ch) / targetH).coerceIn(crop.top, crop.bottom - 1)
            }
        }
    }

    override fun close() {
        release()
    }

    fun release() {
        if (released) return
        released = true
        pipelineEnabled = false
        synchronized(queueLock) {
            (queueLock as Object).notifyAll()
        }
        val h = decodeHandler
        if (usingSurfaceMode && h != null) {
            runOnCodecThreadSync(timeoutMs = 700L, front = true) {
                synchronized(queueLock) {
                    drainSurfaceQueueLocked(codec)
                }
                pendingInputIndices.clear()
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { extractor?.release() }
                runCatching { reader?.close() }
                codec = null
                extractor = null
                reader = null
                if (countedHardwareInstance) {
                    countedHardwareInstance = false
                    activeHardwareDecoders.decrementAndGet()
                }
            }
        } else {
            codecRwLock.write {
                synchronized(stateLock) {
                    synchronized(queueLock) {
                        drainSurfaceQueueLocked(codec)
                    }
                    while (queue.isNotEmpty()) queue.removeFirst().bitmap.recycle()
                    while (bitmapPool.isNotEmpty()) bitmapPool.removeFirst().recycle()
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                    runCatching { extractor?.release() }
                    runCatching { reader?.close() }
                    codec = null
                    extractor = null
                    reader = null
                    if (countedHardwareInstance) {
                        countedHardwareInstance = false
                        activeHardwareDecoders.decrementAndGet()
                    }
                }
            }
        }
        runCatching { decodeThread?.quitSafely() }
        decodeThread = null
        decodeHandler = null
    }

    companion object {
        private const val SURFACE_LOOKAHEAD_CAP = 5
        private val activeHardwareDecoders = AtomicInteger(0)
        @Volatile private var cachedHwMaxInstances = -1

        private val readerThread = HandlerThread("capcraft-vfs-reader").apply { start() }
        private val readerHandler = Handler(readerThread.looper)

        private data class DecoderCandidate(val name: String, val isHardware: Boolean)

        /**
         * Queries hardware `MediaCodecList` `maxSupportedInstances` (defaulting safely when vendor omits it)
         * and reserves 1 slot of headroom for concurrent export/OS tasks.
         */
        fun maxConcurrentVideoDecoders(mime: String = MediaFormat.MIMETYPE_VIDEO_AVC): Int {
            val cached = cachedHwMaxInstances
            if (cached > 0 && mime == MediaFormat.MIMETYPE_VIDEO_AVC) return cached
            var maxInst = 16
            runCatching {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                for (ci in infos) {
                    if (ci.isEncoder || isSoftwareCodec(ci)) continue
                    if (ci.supportedTypes.any { it.equals(mime, ignoreCase = true) }) {
                        val caps = runCatching { ci.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                        val limit = caps.maxSupportedInstances
                        if (limit in 1..64) {
                            maxInst = min(maxInst, limit)
                        }
                    }
                }
            }
            val safe = (maxInst - 1).coerceIn(2, 5)
            if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) cachedHwMaxInstances = safe
            return safe
        }

        /**
         * Opens a [VideoFrameSource] configured for caller-owned [Surface] rendering (e.g. GL [android.graphics.SurfaceTexture]),
         * or CPU YUV/Bitmap extraction ([surface] = null).
         */
        fun open(
            path: String,
            targetWidth: Int = 720,
            surface: Surface? = null,
            allowMmrFallback: Boolean = surface == null,
            preferImageReader: Boolean = false,
        ): VideoFrameSource {
            val src = VideoFrameSource(path, surface, targetWidth, preferImageReader)
            try {
                src.openInternal(allowMmrFallback)
                return src
            } catch (t: Throwable) {
                src.release()
                throw t
            }
        }

        /**
         * Streams downscaled luminance-only (`Y`-plane) frames over `[fromUs..toUs]` without any RGB or Bitmap
         * conversion. Used by motion tracking and video stabilization.
         *
         * Handles hardware -> software decoder selection, `INFO_OUTPUT_FORMAT_CHANGED`, B-frame PTS ordering,
         * variable frame rate, `0/90/180/270` rotation, crop rectangles, row/pixel strides, and MMR last-resort fallback.
         */
        fun streamLuminance(
            path: String,
            fromUs: Long,
            toUs: Long,
            targetWidth: Int,
            stepUs: Long,
            cancelFlag: AtomicBoolean,
            onFrame: (ptsUs: Long, w: Int, h: Int, lum: FloatArray) -> Unit,
        ): Int {
            val file = File(path)
            if (!file.isFile || file.length() <= 0L) {
                val ex = DecodeException(DecodeFailureReason.MISSING_FILE, path.substringAfterLast('/'))
                CapCraftDecode.logError(path, "analysis", ex.reason, ex.message.orEmpty())
                throw ex
            }

            // Try MediaCodec getOutputImage first; if a quirky device returns null images, retry with ImageReader surface.
            var lastEx: DecodeException? = null
            for (useReader in listOf(false, true)) {
                var source: VideoFrameSource? = null
                try {
                    source = open(
                        path = path,
                        targetWidth = targetWidth,
                        surface = null,
                        allowMmrFallback = false,
                        preferImageReader = useReader,
                    )
                    val yielded = source.streamLuminanceInternal(
                        fromUs = fromUs,
                        toUs = toUs,
                        stepUs = stepUs,
                        cancelFlag = cancelFlag,
                        onFrame = onFrame,
                    )
                    if (yielded > 0) return yielded
                    if (useReader) break
                } catch (e: DecodeException) {
                    if (e.reason == DecodeFailureReason.CANCELLED) throw e
                    lastEx = e
                    CapCraftDecode.logError(path, "analysis-try(reader=$useReader)", e.reason, e.message.orEmpty(), e)
                    if (e.reason == DecodeFailureReason.NO_VIDEO_TRACK || e.reason == DecodeFailureReason.MISSING_FILE) {
                        throw e
                    }
                } catch (t: Throwable) {
                    lastEx = CapCraftDecode.classifyThrowable(t, stage = "analysis")
                    CapCraftDecode.logError(path, "analysis-try(reader=$useReader)", lastEx.reason, lastEx.message.orEmpty(), t)
                } finally {
                    source?.release()
                }
            }

            // Slow last resort: MediaMetadataRetriever.getScaledFrameAtTime (extract luminance from scaled bitmap)
            val mmrYielded = streamLuminanceViaMmr(path, fromUs, toUs, targetWidth, stepUs, cancelFlag, onFrame)
            if (mmrYielded > 0) return mmrYielded

            throw lastEx ?: DecodeException(DecodeFailureReason.EMPTY_STREAM, "no frames decoded in [${fromUs}..${toUs}]us")
        }

        private fun streamLuminanceViaMmr(
            path: String,
            fromUs: Long,
            toUs: Long,
            targetWidth: Int,
            stepUs: Long,
            cancelFlag: AtomicBoolean,
            onFrame: (ptsUs: Long, w: Int, h: Int, lum: FloatArray) -> Unit,
        ): Int {
            val mmr = MediaMetadataRetriever()
            return try {
                mmr.setDataSource(path)
                val rawW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val rawH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val (dw, dh) = if (rot == 90 || rot == 270) rawH to rawW else rawW to rawH
                if (dw <= 0 || dh <= 0) return 0
                val scale = min(1.0, targetWidth.toDouble() / min(dw, dh).coerceAtLeast(1))
                val aw = even((dw * scale).roundToInt()).coerceAtLeast(32)
                val ah = even((dh * scale).roundToInt()).coerceAtLeast(32)
                val span = (toUs - fromUs).coerceAtLeast(1L)
                val safeStep = stepUs.coerceAtLeast(40_000L)
                val lum = FloatArray(aw * ah)
                val px = IntArray(aw * ah)
                var yielded = 0
                var t = fromUs
                while (t <= toUs + safeStep / 2) {
                    if (cancelFlag.get()) throw DecodeException(DecodeFailureReason.CANCELLED)
                    val bmp = getMmrFrameCompat(mmr, t.coerceAtMost(toUs), aw, ah)
                    if (bmp != null) {
                        val b = if (bmp.width != aw || bmp.height != ah) {
                            Bitmap.createScaledBitmap(bmp, aw, ah, true).also { if (it !== bmp) bmp.recycle() }
                        } else bmp
                        b.getPixels(px, 0, aw, 0, 0, aw, ah)
                        for (i in px.indices) {
                            val c = px[i]
                            val r = (c shr 16) and 0xFF
                            val g = (c shr 8) and 0xFF
                            val bl = c and 0xFF
                            lum[i] = 0.299f * r + 0.587f * g + 0.114f * bl
                        }
                        if (b !== bmp) b.recycle() else bmp.recycle()
                        yielded++
                        onFrame(t, aw, ah, lum)
                    }
                    if (t >= toUs) break
                    t = min(toUs, t + safeStep)
                    if (span <= 1L) break
                }
                yielded
            } catch (e: DecodeException) {
                throw e
            } catch (t: Throwable) {
                CapCraftDecode.logError(path, "mmr-luminance", DecodeFailureReason.UNSUPPORTED_CODEC, t.message.orEmpty(), t)
                0
            } finally {
                runCatching { mmr.release() }
            }
        }

        fun mmrScaledFrame(path: String, atUs: Long, targetW: Int, targetH: Int): Bitmap? {
            val mmr = MediaMetadataRetriever()
            return try {
                mmr.setDataSource(path)
                val bmp = getMmrFrameCompat(mmr, atUs, targetW, targetH) ?: return null
                if (targetW > 0 && targetH > 0 && (bmp.width != targetW || bmp.height != targetH)) {
                    Bitmap.createScaledBitmap(bmp, targetW, targetH, true).also { if (it !== bmp) bmp.recycle() }
                } else bmp
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { mmr.release() }
            }
        }

        private fun getMmrFrameCompat(mmr: MediaMetadataRetriever, atUs: Long, w: Int, h: Int): Bitmap? {
            return if (Build.VERSION.SDK_INT >= 27 && w > 0 && h > 0) {
                mmr.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST, w, h)
                    ?: mmr.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
            } else {
                mmr.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: mmr.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        }

        private fun readMmrQuickMeta(path: String): Pair<Int, Long> {
            val mmr = MediaMetadataRetriever()
            return try {
                mmr.setDataSource(path)
                val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                (((rot % 360) + 360) % 360) to (durMs * 1000L)
            } catch (_: Throwable) {
                0 to 0L
            } finally {
                runCatching { mmr.release() }
            }
        }

        private fun selectDecoders(mime: String, format: MediaFormat): List<DecoderCandidate> {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val raw = ArrayList<DecoderCandidateInfo>(8)
            for (ci in infos) {
                if (ci.isEncoder) continue
                val supported = ci.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                if (!supported) continue
                val isSw = isSoftwareCodec(ci)
                val caps = runCatching { ci.getCapabilitiesForType(mime) }.getOrNull()
                // Prefer codecs that declare format support, if caps available
                val formatOk = caps == null || runCatching { caps.isFormatSupported(format) }.getOrDefault(true)
                if (formatOk) {
                    raw.add(DecoderCandidateInfo(ci.name, !isSw))
                }
            }
            if (raw.isEmpty()) {
                // Retry without strict isFormatSupported filter in case vendor omitted optional capability keys
                for (ci in infos) {
                    if (ci.isEncoder) continue
                    if (ci.supportedTypes.any { it.equals(mime, ignoreCase = true) }) {
                        val isSw = isSoftwareCodec(ci)
                        raw.add(DecoderCandidateInfo(ci.name, !isSw))
                    }
                }
            }
            return sortDecoderCandidates(raw, AppSettings.decoderPreference)
                .map { DecoderCandidate(it.name, it.isHardware) }
        }

        private fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= 29) {
                return info.isSoftwareOnly
            }
            val n = info.name.lowercase()
            return n.startsWith("omx.google.") || n.startsWith("c2.android.") || ".sw." in n || "ffmpeg" in n
        }

        private fun readFps(fmt: MediaFormat): Float {
            if (!fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) return 0f
            return runCatching { fmt.getFloat(MediaFormat.KEY_FRAME_RATE) }
                .getOrElse { runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrDefault(0f) }
        }

        private fun cloneFormat(src: MediaFormat): MediaFormat {
            val dst = MediaFormat()
            val mime = src.getString(MediaFormat.KEY_MIME)
            if (mime != null) dst.setString(MediaFormat.KEY_MIME, mime)
            dst.setInteger(MediaFormat.KEY_WIDTH, src.getInteger(MediaFormat.KEY_WIDTH))
            dst.setInteger(MediaFormat.KEY_HEIGHT, src.getInteger(MediaFormat.KEY_HEIGHT))
            if (src.containsKey(MediaFormat.KEY_ROTATION)) {
                dst.setInteger(MediaFormat.KEY_ROTATION, src.getInteger(MediaFormat.KEY_ROTATION))
            }
            if (src.containsKey(MediaFormat.KEY_DURATION)) {
                dst.setLong(MediaFormat.KEY_DURATION, src.getLong(MediaFormat.KEY_DURATION))
            }
            if (src.containsKey(MediaFormat.KEY_PROFILE)) {
                dst.setInteger(MediaFormat.KEY_PROFILE, src.getInteger(MediaFormat.KEY_PROFILE))
            }
            if (src.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                dst.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, src.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
            }
            if (Build.VERSION.SDK_INT >= 24) {
                if (src.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                    dst.setInteger(MediaFormat.KEY_COLOR_STANDARD, src.getInteger(MediaFormat.KEY_COLOR_STANDARD))
                }
                if (src.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                    dst.setInteger(MediaFormat.KEY_COLOR_RANGE, src.getInteger(MediaFormat.KEY_COLOR_RANGE))
                }
                if (src.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    dst.setInteger(MediaFormat.KEY_COLOR_TRANSFER, src.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
                }
            }
            for (k in listOf("csd-0", "csd-1", "csd-2")) {
                if (src.containsKey(k)) {
                    src.getByteBuffer(k)?.let { buf ->
                        buf.rewind()
                        dst.setByteBuffer(k, buf)
                    }
                }
            }
            return dst
        }
    }

    private fun streamLuminanceInternal(
        fromUs: Long,
        toUs: Long,
        stepUs: Long,
        cancelFlag: AtomicBoolean,
        onFrame: (ptsUs: Long, w: Int, h: Int, lum: FloatArray) -> Unit,
    ): Int = synchronized(stateLock) {
        val ext = extractor ?: return 0
        val mc = codec ?: return 0
        seekSyncLocked(fromUs.coerceAtLeast(0L))

        var lastSampledPts = Long.MIN_VALUE
        var emptyLoops = 0
        var yielded = 0
        var yBuf = ByteArray(0)
        val outLum = FloatArray(outW * outH)
        var nullImageCount = 0

        while (!released && !outputEos && emptyLoops < 220) {
            if (cancelFlag.get()) throw DecodeException(DecodeFailureReason.CANCELLED)
            var fed = 0
            while (!inputEos && fed < 6) {
                val inIdx = mc.dequeueInputBuffer(if (fed == 0 && emptyLoops > 0) 2000L else 0L)
                if (inIdx < 0) break
                val buf = mc.getInputBuffer(inIdx) ?: break
                val sz = ext.readSampleData(buf, 0)
                val st = ext.sampleTime
                if (sz < 0 || (st > toUs + 600_000L && yielded > 0)) {
                    mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputEos = true
                    break
                } else {
                    mc.queueInputBuffer(inIdx, 0, sz, st, 0)
                    ext.advance()
                    fed++
                }
            }
            val outIdx = mc.dequeueOutputBuffer(info, 2500)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    emptyLoops = 0
                    updateFormatMetadata(mc.outputFormat)
                }
                outIdx >= 0 -> {
                    emptyLoops = 0
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val pts = info.presentationTimeUs
                    val want = info.size > 0 && pts >= fromUs - 35_000L && pts <= toUs + 35_000L &&
                        (lastSampledPts == Long.MIN_VALUE || pts - lastSampledPts >= stepUs - 5_000L || eos)
                    if (!want) {
                        safeReleaseOutputBuffer(mc, outIdx, false)
                    } else {
                        val ir = reader
                        val img = if (ir != null) {
                            safeReleaseOutputBuffer(mc, outIdx, true)
                            awaitReaderImage(ir)
                        } else {
                            runCatching { mc.getOutputImage(outIdx) }.getOrNull()
                        }
                        if (img == null) {
                            if (ir == null) safeReleaseOutputBuffer(mc, outIdx, false)
                            nullImageCount++
                            if (nullImageCount >= 3 && yielded == 0) {
                                // Trigger retry with ImageReader surface in outer caller
                                return 0
                            }
                        } else {
                            try {
                                val crop = img.cropRect
                                val cw = crop.width().coerceAtLeast(2)
                                val ch = crop.height().coerceAtLeast(2)
                                val rot = rotationDeg
                                buildCoordMaps(crop, cw, ch, rot, outW, outH)

                                val yp = img.planes[0]
                                val yb = yp.buffer
                                val yLen = yb.remaining()
                                if (yBuf.size < yLen) yBuf = ByteArray(yLen)
                                yb.rewind(); yb.get(yBuf, 0, yLen)
                                val yRow = yp.rowStride
                                val yPix = yp.pixelStride
                                val swapXY = rot == 90 || rot == 270
                                var dstIdx = 0
                                if (!swapXY) {
                                    for (dy in 0 until outH) {
                                        val rowOff = yMap[dy] * yRow
                                        for (dx in 0 until outW) {
                                            val pIdx = (rowOff + xMap[dx] * yPix).coerceIn(0, yLen - 1)
                                            outLum[dstIdx++] = (yBuf[pIdx].toInt() and 0xFF).toFloat()
                                        }
                                    }
                                } else {
                                    for (dy in 0 until outH) {
                                        val colOff = xMap[dy] * yPix
                                        for (dx in 0 until outW) {
                                            val pIdx = (yMap[dx] * yRow + colOff).coerceIn(0, yLen - 1)
                                            outLum[dstIdx++] = (yBuf[pIdx].toInt() and 0xFF).toFloat()
                                        }
                                    }
                                }
                                lastSampledPts = pts
                                yielded++
                                onFrame(pts, outW, outH, outLum)
                            } finally {
                                img.close()
                                if (ir == null) safeReleaseOutputBuffer(mc, outIdx, false)
                            }
                        }
                    }
                    if (eos || pts > toUs + 45_000L) outputEos = true
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    emptyLoops++
                    if (inputEos && emptyLoops > 24) break
                }
                else -> emptyLoops = 0
            }
        }
        if (emptyLoops >= 220 && yielded == 0) {
            throw DecodeException(DecodeFailureReason.TIMEOUT, metadata?.mime.orEmpty())
        }
        return yielded
    }
}
