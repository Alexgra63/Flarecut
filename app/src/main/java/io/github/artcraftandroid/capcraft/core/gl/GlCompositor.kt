package io.github.artcraftandroid.capcraft.core.gl

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.github.artcraftandroid.capcraft.core.AnalysisEngine
import io.github.artcraftandroid.capcraft.core.CapCraftDecode
import io.github.artcraftandroid.capcraft.core.ClipTiming
import io.github.artcraftandroid.capcraft.core.Compositor
import io.github.artcraftandroid.capcraft.core.CoreEnv
import io.github.artcraftandroid.capcraft.core.CubeLutCache
import io.github.artcraftandroid.capcraft.core.DecodeFailureReason
import io.github.artcraftandroid.capcraft.core.EffectCatalogue
import io.github.artcraftandroid.capcraft.core.EffectRenderer
import io.github.artcraftandroid.capcraft.core.FilterPresets
import io.github.artcraftandroid.capcraft.core.MaskEngine
import io.github.artcraftandroid.capcraft.core.MediaProbe
import io.github.artcraftandroid.capcraft.core.Motion
import io.github.artcraftandroid.capcraft.core.PerfMonitor
import io.github.artcraftandroid.capcraft.core.PixelEffects
import io.github.artcraftandroid.capcraft.core.PreviewTier
import io.github.artcraftandroid.capcraft.core.ProxyManager
import io.github.artcraftandroid.capcraft.core.ReframeEngine
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.core.TimelineState
import io.github.artcraftandroid.capcraft.core.TrackingMath
import io.github.artcraftandroid.capcraft.core.VideoFrameSource
import io.github.artcraftandroid.capcraft.core.even
import io.github.artcraftandroid.capcraft.core.usToSec
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Hardware OpenGL ES 3.0 timeline compositor.
 * Must be used exclusively on the single thread owning the active [EglCore] context.
 */
internal class GlCompositor {
    private val shaders = GlShaders()

    private val mainFbo = FboTarget()
    private val mainBlendFbo = FboTarget()
    private val clipFboA = FboTarget()
    private val clipFboB = FboTarget()
    private val blurFboA = FboTarget()
    private val blurFboB = FboTarget()
    private val readbackFbo = FboTarget()

    private val stThread = HandlerThread("capcraft-gl-st").apply { start() }
    private val stHandler = Handler(stThread.looper)

    private val prewarmExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "capcraft-gl-prewarm").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }
    private val releaseExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "capcraft-gl-release").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }

    // Memory-class adaptive cache limits (zero unrequested clears during playback)
    private val memMb = CoreEnv.memoryClassMb.coerceAtLeast(64)
    private val maxVideoSlots: Int
        get() = VideoFrameSource.maxConcurrentVideoDecoders().coerceIn(2, if (memMb <= 128) 3 else 4)
    private val maxImageTextures = when {
        memMb <= 128 -> 16
        memMb <= 256 -> 28
        else -> 48
    }
    private val maxOverlayTextures = when {
        memMb <= 128 -> 16
        memMb <= 256 -> 24
        else -> 40
    }
    private val maxCurveTextures = if (memMb <= 128) 12 else 20
    private val maxCubeTextures = if (memMb <= 128) 6 else 12
    private val maxMaskTextures = if (memMb <= 128) 6 else 10

    private val videoSlots = LinkedHashMap<String, GlVideoSlot>(6, 0.75f, true)
    private val imageTexCache = LinkedHashMap<String, CachedTex>(32, 0.75f, true)
    private val curveTexCache = LinkedHashMap<String, Int>(16, 0.75f, true)
    private val cubeTexCache = LinkedHashMap<String, CachedCubeTex>(8, 0.75f, true)
    private val maskTexCache = LinkedHashMap<String, Int>(8, 0.75f, true)
    private val overlayTexCache = LinkedHashMap<String, CachedTex>(24, 0.75f, true)

    private var dummy1x1Tex = 0
    private var dummy3DTex = 0
    private var dummyCurveTex = 0
    private var scratchCpuTex = 0
    private var scratchReadbackBmp: Bitmap? = null
    private var readbackBuf: ByteBuffer? = null
    private val failedPreloadPaths = HashSet<String>()
    private val mvpMat = FloatArray(16)
    private val perspMat = FloatArray(9)
    private val reframeMatColMajor = FloatArray(9)

    // Pre-allocated scratch structures to eliminate per-frame heap allocations during playback
    private val scratchMainClips = ArrayList<JSONObject>(8)
    private val scratchTracks = ArrayList<JSONObject>(12)
    private val scratchTrackRanks = IntArray(64)
    private val scratchActivePaths = HashSet<String>(8)
    private val scratchDeferredTextClips = ArrayList<DeferredTextClip>(8)
    private val emptyJson = JSONObject()
    private val wheelNames = arrayOf("lift", "gamma", "gain")
    private val bandNames = arrayOf("red", "orange", "yellow", "green", "cyan", "blue", "purple", "magenta")
    private val wheelR = FloatArray(3)
    private val wheelG = FloatArray(3)
    private val wheelB = FloatArray(3)
    private val wheelM = FloatArray(3)
    private val hslH = FloatArray(8)
    private val hslS = FloatArray(8)
    private val hslL = FloatArray(8)

    private var frameDecodeWaitNs = 0L
    private var gpuTimerSupported: Boolean? = null
    private var gpuTimerActiveInFrame = false
    private val gpuQueryIds = IntArray(4)
    private val gpuQueryIssued = BooleanArray(4)
    private var gpuQueryCursor = 0
    private val gpuQueryValScratch = IntArray(1)

    private fun uploadBitmap2DTracked(bmp: Bitmap, existingTex: Int = 0): Int {
        PerfMonitor.recordTexUpload(bmp.width.toLong() * bmp.height.toLong() * 4L)
        return GlUtil.uploadBitmap2D(bmp, existingTex)
    }

    private class DeferredTextClip(
        var clip: JSONObject = JSONObject(),
        var localSec: Double = 0.0,
        var frac: Double = 0.0,
    )

    private data class CachedTex(
        val texId: Int,
        val width: Int,
        val height: Int,
        val contentSig: String,
        val revision: ULong = 0UL,
        val wordTick: Int = -1,
    )
    private data class CachedCubeTex(val texId: Int, val is3D: Boolean, val size: Int, val domainMin: FloatArray, val domainSpan: FloatArray)

    private inner class GlVideoSlot(
        val path: String,
        val oesTexId: Int,
        val surfaceTexture: SurfaceTexture,
        val surface: Surface,
    ) {
        @Volatile var source: VideoFrameSource? = null
        @Volatile var openFailed: Boolean = false
        private val openLatch = CountDownLatch(1)
        val lock = Any()
        var frameAvailable = false
        var hasEverRendered = false
        val stMatrix = FloatArray(16)

        init {
            android.opengl.Matrix.setIdentityM(stMatrix, 0)
            surfaceTexture.setOnFrameAvailableListener({
                synchronized(lock) {
                    frameAvailable = true
                    (lock as Object).notifyAll()
                }
            }, stHandler)
        }

        fun attachSource(opened: VideoFrameSource?) {
            source = opened
            openFailed = opened == null
            openLatch.countDown()
        }

        fun awaitSource(): VideoFrameSource? {
            if (source == null && !openFailed) {
                runCatching { openLatch.await(1500L, TimeUnit.MILLISECONDS) }
            }
            return source
        }

        private fun consumePendingFrame(): Boolean {
            val got = synchronized(lock) {
                if (frameAvailable) {
                    frameAvailable = false
                    true
                } else false
            }
            if (got) {
                val u0 = System.nanoTime()
                runCatching {
                    surfaceTexture.updateTexImage()
                    surfaceTexture.getTransformMatrix(stMatrix)
                    hasEverRendered = true
                }
                PerfMonitor.recordUpdateTexImage((System.nanoTime() - u0) / 1_000_000f)
            }
            return got
        }

        fun ensureFrame(targetUs: Long, sequentialHint: Boolean): Boolean {
            val dec0 = System.nanoTime()
            val src = awaitSource()
            if (src == null) {
                frameDecodeWaitNs += (System.nanoTime() - dec0)
                return false
            }
            if (src.released) {
                frameDecodeWaitNs += (System.nanoTime() - dec0)
                return false
            }
            var subUpdateNs = 0L
            run {
                val u0 = System.nanoTime()
                val consumed = consumePendingFrame()
                if (consumed) subUpdateNs += (System.nanoTime() - u0)
            }
            val res = src.renderToSurface(targetUs, sequentialHint)
            if (res.frameReleased) {
                val got = awaitFrameAvailable(if (!hasEverRendered) 550L else 55L)
                frameDecodeWaitNs += ((System.nanoTime() - dec0) - subUpdateNs).coerceAtLeast(0L)
                if (got) {
                    val u1 = System.nanoTime()
                    runCatching {
                        surfaceTexture.updateTexImage()
                        surfaceTexture.getTransformMatrix(stMatrix)
                        hasEverRendered = true
                    }
                    PerfMonitor.recordUpdateTexImage((System.nanoTime() - u1) / 1_000_000f)
                } else {
                    CapCraftDecode.logError(path, "gl-surface-wait", DecodeFailureReason.TIMEOUT, "onFrameAvailable timeout")
                }
            } else {
                frameDecodeWaitNs += ((System.nanoTime() - dec0) - subUpdateNs).coerceAtLeast(0L)
                consumePendingFrame()
            }
            return hasEverRendered
        }

        private fun awaitFrameAvailable(timeoutMs: Long): Boolean {
            synchronized(lock) {
                if (frameAvailable) {
                    frameAvailable = false
                    return true
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                while (!frameAvailable) {
                    val rem = deadline - System.currentTimeMillis()
                    if (rem <= 0L) return false
                    runCatching { (lock as Object).wait(rem) }
                }
                frameAvailable = false
                return true
            }
        }

        /** Deletes OES GL texture synchronously on GL thread, then disposes decoder off GL thread. */
        fun releaseAsync() {
            runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
            GlUtil.deleteTexture(oesTexId)
            val src = source
            val surf = surface
            val st = surfaceTexture
            source = null
            openLatch.countDown()
            releaseExecutor.execute {
                runCatching { src?.release() }
                runCatching { surf.release() }
                runCatching { st.release() }
            }
        }

        fun releaseBlocking() {
            runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { source?.release() }
            runCatching { surface.release() }
            runCatching { surfaceTexture.release() }
            GlUtil.deleteTexture(oesTexId)
            source = null
            openLatch.countDown()
        }
    }

    init {
        dummy1x1Tex = GlUtil.uploadCurveLut2D(null, null, null, null)
        dummy3DTex = GlUtil.uploadDummy3D()
        dummyCurveTex = dummy1x1Tex
        for (i in 0 until 8) scratchDeferredTextClips.add(DeferredTextClip())
    }

    private fun beginGpuTimerIfSupported() {
        val supported = gpuTimerSupported ?: run {
            val exts = runCatching { GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty() }.getOrDefault("")
            val has = exts.contains("GL_EXT_disjoint_timer_query")
            if (has) {
                GLES30.glGenQueries(gpuQueryIds.size, gpuQueryIds, 0)
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR || gpuQueryIds.any { it == 0 }) {
                    gpuTimerSupported = false
                    false
                } else {
                    gpuTimerSupported = true
                    true
                }
            } else {
                gpuTimerSupported = false
                false
            }
        }
        if (!supported) {
            gpuTimerActiveInFrame = false
            return
        }
        val qId = gpuQueryIds[gpuQueryCursor]
        if (gpuQueryIssued[gpuQueryCursor]) {
            GLES30.glGetQueryObjectuiv(qId, GLES30.GL_QUERY_RESULT_AVAILABLE, gpuQueryValScratch, 0)
            if (gpuQueryValScratch[0] != 0) {
                GLES30.glGetQueryObjectuiv(qId, GLES30.GL_QUERY_RESULT, gpuQueryValScratch, 0)
                if (GLES30.glGetError() == GLES30.GL_NO_ERROR && gpuQueryValScratch[0] > 0) {
                    val ns = gpuQueryValScratch[0].toLong() and 0xFFFFFFFFL
                    PerfMonitor.recordGpuTime(ns / 1_000_000f)
                }
            }
        }
        GLES30.glBeginQuery(GL_TIME_ELAPSED_EXT, qId)
        if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            gpuTimerSupported = false
            gpuTimerActiveInFrame = false
            runCatching { GLES30.glDeleteQueries(gpuQueryIds.size, gpuQueryIds, 0) }
        } else {
            gpuTimerActiveInFrame = true
        }
    }

    private fun endGpuTimerIfActive() {
        if (!gpuTimerActiveInFrame) return
        gpuTimerActiveInFrame = false
        GLES30.glEndQuery(GL_TIME_ELAPSED_EXT)
        if (GLES30.glGetError() == GLES30.GL_NO_ERROR) {
            gpuQueryIssued[gpuQueryCursor] = true
            gpuQueryCursor = (gpuQueryCursor + 1) % gpuQueryIds.size
        } else {
            gpuTimerSupported = false
        }
    }

    fun renderFrame(
        state: TimelineState,
        timeUs: Long,
        outWidth: Int,
        outHeight: Int,
        motion: Motion,
        tier: PreviewTier = PreviewTier.AUTO,
        useProxies: Boolean = true,
        previewEffectId: String? = null,
        targetFboId: Int = 0,
    ) {
        val compStartNs = System.nanoTime()
        frameDecodeWaitNs = 0L
        PerfMonitor.backend = "GL"
        PerfMonitor.beginFrameUploadCounter()
        beginGpuTimerIfSupported()
        try {

        val reqW = outWidth.coerceAtLeast(16)
        val reqH = outHeight.coerceAtLeast(16)
        val shortReq = min(reqW, reqH)
        val maxShort = when (tier) {
            PreviewTier.AUTO -> when (motion) {
                Motion.SCRUBBING -> 420
                Motion.PLAYING -> 540
                Motion.STILL -> shortReq
            }
            PreviewTier.P480 -> if (motion == Motion.SCRUBBING) 360 else 480
            PreviewTier.P720 -> if (motion == Motion.SCRUBBING) 420 else 720
            PreviewTier.FULL -> if (motion == Motion.SCRUBBING) 720 else shortReq
        }
        val (w, h) = if (shortReq > maxShort && maxShort >= 16) {
            val s = maxShort.toFloat() / shortReq
            even((reqW * s).roundToInt()).coerceAtLeast(16) to even((reqH * s).roundToInt()).coerceAtLeast(16)
        } else {
            reqW to reqH
        }

        val extra = state.extra()
        val allVideosMap = extra.optJSONObject("capcraftAllVideos")
        val tSec = usToSec(timeUs)
        val allClips = state.clips()
        val tracks = state.tracks()

        val mainId = state.mainTrack().optString("id")
        scratchMainClips.clear()
        for (i in 0 until allClips.length()) {
            val c = allClips.optJSONObject(i) ?: continue
            if (c.optString("trackId") == mainId) scratchMainClips.add(c)
        }
        var activeMain: JSONObject? = null
        for (i in 0 until scratchMainClips.size) {
            val mc = scratchMainClips[i]
            val s = mc.optDouble("start", 0.0)
            val d = mc.optDouble("duration", 0.0)
            if (tSec >= s && tSec <= s + d) {
                activeMain = mc
                break
            }
        }
        val seq = motion == Motion.PLAYING
        val decodeWidth = min(w, h).coerceAtLeast(360)

        // Sort tracks in-place by role and scope without temporary collection allocations
        scratchTracks.clear()
        val trackLen = tracks.length()
        for (i in 0 until trackLen) {
            val tr = tracks.optJSONObject(i) ?: continue
            scratchTracks.add(tr)
        }
        val nTracks = scratchTracks.size
        for (i in 0 until min(nTracks, scratchTrackRanks.size)) {
            val tr = scratchTracks[i]
            val rk = state.rowKindOf(tr)
            val allVideos = allVideosMap?.optBoolean(tr.optString("id"), false) == true
            scratchTrackRanks[i] = when (rk) {
                RowKind.MAIN -> 0
                RowKind.FILTER, RowKind.EFFECT -> if (allVideos) 3 else 1
                RowKind.OVERLAY -> 2
                RowKind.TEXT -> 4
                RowKind.AUDIO -> 5
            }
        }
        for (i in 1 until min(nTracks, scratchTrackRanks.size)) {
            val keyTr = scratchTracks[i]
            val keyRank = scratchTrackRanks[i]
            var j = i - 1
            while (j >= 0 && scratchTrackRanks[j] > keyRank) {
                scratchTracks[j + 1] = scratchTracks[j]
                scratchTrackRanks[j + 1] = scratchTrackRanks[j]
                j--
            }
            scratchTracks[j + 1] = keyTr
            scratchTrackRanks[j + 1] = keyRank
        }

        // Fast check whether this frame can skip mainFbo intermediate pass when streaming to targetFboId directly
        val allowDirectToTarget = motion != Motion.STILL && previewEffectId.isNullOrEmpty() &&
            canSkipMainFboPass(state, extra, activeMain, tSec, scratchTracks, allClips)
        val drawFboId = if (allowDirectToTarget) targetFboId else {
            mainFbo.ensure(w, h)
            mainFbo.fboId
        }
        val drawW = if (allowDirectToTarget) reqW else w
        val drawH = if (allowDirectToTarget) reqH else h

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, drawFboId)
        GLES30.glViewport(0, 0, drawW, drawH)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        drawBackground(state, activeMain, tSec, drawW, drawH, decodeWidth, useProxies, seq, drawFboId)

        scratchActivePaths.clear()
        var deferredTextCount = 0
        val useDeferredText = previewEffectId.isNullOrEmpty()

        for (ti in 0 until scratchTracks.size) {
            val tr = scratchTracks[ti]
            if (!tr.optBoolean("visible", true)) continue
            val rk = state.rowKindOf(tr)
            if (rk == RowKind.AUDIO) continue
            val tid = tr.optString("id")
            for (i in 0 until allClips.length()) {
                val c = allClips.optJSONObject(i) ?: continue
                if (c.optString("trackId") != tid) continue
                val start = c.optDouble("start", 0.0)
                val dur = c.optDouble("duration", 0.0).coerceAtLeast(0.001)
                if (tSec < start || tSec > start + dur) continue
                val localSec = tSec - start
                val frac = (localSec / dur).coerceIn(0.0, 1.0)
                when (rk) {
                    RowKind.MAIN, RowKind.OVERLAY -> drawVisualClip(
                        state, c, tSec, localSec, dur, frac, drawW, drawH, decodeWidth, previewEffectId, useProxies, seq, scratchActivePaths, drawFboId,
                    )
                    RowKind.FILTER, RowKind.EFFECT -> drawEffectLayer(
                        state, c, tSec, localSec, dur, frac, drawW, drawH,
                    )
                    RowKind.TEXT -> {
                        if (useDeferredText) {
                            if (deferredTextCount >= scratchDeferredTextClips.size) {
                                scratchDeferredTextClips.add(DeferredTextClip())
                            }
                            val slot = scratchDeferredTextClips[deferredTextCount++]
                            slot.clip = c
                            slot.localSec = localSec
                            slot.frac = frac
                        } else {
                            drawTextOrShapeClip(state, c, localSec, frac, drawW, drawH, drawFboId)
                        }
                    }
                    RowKind.AUDIO -> Unit
                }
            }
        }

        if (!previewEffectId.isNullOrEmpty()) {
            val pkg = EffectCatalogue.find(previewEffectId)
            val params = JSONObject()
            pkg?.params?.forEach { params.put(it.key, it.default) }
            val repSec = if (tSec > 0.0) tSec else 0.45
            val single = JSONArray().put(JSONObject().put("id", previewEffectId).put("params", params))
            clipFboA.ensure(w, h)
            copyTexToFbo(mainFbo.texId, clipFboA, bitmapFlipY = false)
            val resTex = applyEffectChain(clipFboA.texId, w, h, single, repSec, 3.0, state, emptyJson, tSec, 1.0, 1.0, 0.0)
            copyTexToFbo(resTex, mainFbo, bitmapFlipY = false)
        }

        // Prune distant video decoders asynchronously (>2.0s away) and pre-warm upcoming clips (1.0-1.5s ahead)
        collectNearbyVideoPaths(state, tSec, useProxies, scratchActivePaths)
        pruneInactiveVideoSlots(scratchActivePaths)
        if (motion == Motion.PLAYING && videoSlots.size < maxVideoSlots) {
            preloadUpcomingVideoSlot(state, tSec, decodeWidth, useProxies)
        }

        if (!allowDirectToTarget) {
            // Blit final frame from mainFbo -> target viewport (screen FBO 0 or encoder surface)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFboId)
            GLES30.glViewport(0, 0, reqW, reqH)
            GLES30.glDisable(GLES30.GL_BLEND)
            drawSimpleTex2D(mainFbo.texId, bitmapFlipY = false, alpha = 1f)
        }

        // Draw crisp vector-rasterized text/shapes at full target viewport resolution (reqW x reqH)
        for (di in 0 until deferredTextCount) {
            val item = scratchDeferredTextClips[di]
            drawTextOrShapeClip(state, item.clip, item.localSec, item.frac, reqW, reqH, targetFboId)
        }

        val wallNs = (System.nanoTime() - compStartNs).coerceAtLeast(0L)
        val glNs = (wallNs - frameDecodeWaitNs).coerceAtLeast(0L)
        val glMs = glNs / 1_000_000f
        PerfMonitor.recordGlDraw(glMs)
        PerfMonitor.recordComposite(glMs)
        } finally {
            endGpuTimerIfActive()
            PerfMonitor.endFrameUploadCounter()
        }
    }

    private fun canSkipMainFboPass(
        state: TimelineState,
        extra: JSONObject,
        activeMain: JSONObject?,
        tSec: Double,
        tracks: ArrayList<JSONObject>,
        allClips: JSONArray,
    ): Boolean {
        if (activeMain == null) return false
        val clipBg = extra.optJSONObject("capcraftBackgrounds")?.optJSONObject(activeMain.optString("id"))
        val bg = clipBg ?: extra.optJSONObject("capcraftBackground")
        if (bg != null) {
            val k = bg.optString("kind")
            if (k == "image" || k == "blur") return false
        }
        var visualClips = 0
        for (ti in 0 until tracks.size) {
            val tr = tracks[ti]
            if (!tr.optBoolean("visible", true)) continue
            val rk = state.rowKindOf(tr)
            if (rk == RowKind.AUDIO || rk == RowKind.TEXT) continue
            val tid = tr.optString("id")
            for (ci in 0 until allClips.length()) {
                val c = allClips.optJSONObject(ci) ?: continue
                if (c.optString("trackId") != tid) continue
                val start = c.optDouble("start", 0.0)
                val dur = c.optDouble("duration", 0.0).coerceAtLeast(0.001)
                if (tSec < start || tSec > start + dur) continue
                if (rk == RowKind.FILTER || rk == RowKind.EFFECT || rk == RowKind.OVERLAY) return false
                if (++visualClips > 1) return false
                val filters = c.optJSONArray("filters")
                val vfx = c.optJSONArray("videoEffects")
                if ((filters != null && filters.length() > 0) || (vfx != null && vfx.length() > 0)) return false
                if (c.optString("blend", "normal") != "normal") return false
                if (!c.optJSONObject("transitionIn")?.optString("id").isNullOrEmpty()) return false
                if (c.optJSONObject("stabilization") != null || c.optJSONObject("reframe") != null) return false
            }
        }
        return true
    }

    /** Captures the currently rendered [mainFbo] into a top-down ARGB_8888 Bitmap (used when paused for eyedropper/cutout). */
    fun readCurrentFrameBitmap(maxDim: Int = 540): Bitmap? {
        val w = mainFbo.width
        val h = mainFbo.height
        if (w <= 0 || h <= 0 || mainFbo.texId == 0) return null
        val scale = min(1f, maxDim.toFloat() / max(w, h).coerceAtLeast(1))
        val rw = even((w * scale).roundToInt()).coerceAtLeast(16)
        val rh = even((h * scale).roundToInt()).coerceAtLeast(16)
        readbackFbo.ensure(rw, rh)
        readbackFbo.bind()
        GLES30.glDisable(GLES30.GL_BLEND)
        // Flip Y when drawing into readbackFbo so glReadPixels reads top-down rows directly!
        drawSimpleTex2D(mainFbo.texId, bitmapFlipY = true, alpha = 1f)
        val byteCount = rw * rh * 4
        var buf = readbackBuf
        if (buf == null || buf.capacity() < byteCount) {
            buf = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
            readbackBuf = buf
        }
        buf.position(0)
        GLES30.glReadPixels(0, 0, rw, rh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        buf.position(0)
        return Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(buf)
        }
    }

    private fun drawBackground(
        state: TimelineState,
        mainClip: JSONObject?,
        tSec: Double,
        w: Int,
        h: Int,
        decodeWidth: Int,
        useProxies: Boolean,
        sequentialHint: Boolean,
        dstFboId: Int,
    ) {
        val extra = state.extra()
        val clipBg = mainClip?.let { extra.optJSONObject("capcraftBackgrounds")?.optJSONObject(it.optString("id")) }
        val bg = clipBg ?: extra.optJSONObject("capcraftBackground") ?: return
        when (bg.optString("kind")) {
            "color" -> {
                val col = runCatching { Color.parseColor(bg.optString("color", "#000000")) }.getOrNull() ?: return
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFboId)
                GLES30.glViewport(0, 0, w, h)
                GLES30.glClearColor(
                    Color.red(col) / 255f,
                    Color.green(col) / 255f,
                    Color.blue(col) / 255f,
                    1f,
                )
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            }
            "image" -> {
                val path = bg.optString("path")
                val cached = getOrLoadImageTex(path, w) ?: return
                val imgAspect = cached.width.toFloat() / cached.height.coerceAtLeast(1)
                val outAspect = w.toFloat() / h.coerceAtLeast(1)
                val sx = if (imgAspect > outAspect) imgAspect / outAspect else 1f
                val sy = if (imgAspect < outAspect) outAspect / imgAspect else 1f
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFboId)
                GLES30.glViewport(0, 0, w, h)
                val p = shaders.texBlit
                p.use()
                setTransformMvp(w, h, w / 2f, h / 2f, w * sx, h * sy, 0f)
                setIdentityPersp()
                GLES30.glUniformMatrix4fv(p.uMvp, 1, false, mvpMat, 0)
                GLES30.glUniformMatrix3fv(p.uPersp, 1, false, perspMat, 0)
                GLES30.glUniform1f(p.uBitmapFlipY, 1f)
                GLES30.glUniform1f(p.uFlipX, 0f)
                GLES30.glUniform1f(p.uFlipY, 0f)
                GLES30.glUniform4f(p.uCrop, 0f, 0f, 0f, 0f)
                GLES30.glUniform1f(p.uAlpha, 1f)
                GLES30.glUniform1f(p.uWipeProgress, 1.01f)
                GLES30.glUniform1i(p.uMirrorWrap, 0)
                GLES30.glUniform1f(p.uFlashWhite, 0f)
                GLES30.glUniform1f(p.uDarken, 0f)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cached.texId)
                GLES30.glUniform1i(p.uTex, 0)
                GlUtil.drawUnitQuad(p.aPos, p.aUv)
            }
            "blur" -> if (mainClip != null) {
                val level = bg.optInt("level", 2).coerceIn(1, 4)
                val mid = mainClip.optString("mediaId")
                val media = state.findMedia(mid)
                val rawPath = media?.optString("path").orEmpty()
                val path = if (useProxies) ProxyManager.resolvePlaybackPath(state.folder, rawPath) else rawPath
                val mediaDur = media?.optDouble("duration", 0.0) ?: 0.0
                val localSec = tSec - mainClip.optDouble("start", 0.0)
                val srcAt = ClipTiming.sourceTimeUs(mainClip, localSec, mediaDur)
                val bw = even(w / 4).coerceAtLeast(64)
                val bh = even(h / 4).coerceAtLeast(64)
                blurFboA.ensure(bw, bh)
                blurFboB.ensure(bw, bh)
                blurFboA.bind()
                GLES30.glClearColor(0f, 0f, 0f, 1f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                val kind = state.clipKindOf(mainClip)
                if (kind == "image") {
                    getOrLoadImageTex(rawPath, bw * 2)?.let { tex ->
                        drawTexQuad(tex.texId, isBitmap = true, w = bw, h = bh, cx = bw / 2f, cy = bh / 2f, dw = bw.toFloat(), dh = bh.toFloat(), rotDeg = 0f, flipH = false, flipV = false, cl = 0f, ct = 0f, cr = 0f, cb = 0f, alpha = 1f, wipe = 1.01f, mirror = false)
                    }
                } else {
                    val slot = getOrOpenVideoSlot(path, decodeWidth)
                    if (slot != null && slot.ensureFrame(srcAt, sequentialHint)) {
                        drawOesQuad(slot, w = bw, h = bh, cx = bw / 2f, cy = bh / 2f, dw = bw.toFloat(), dh = bh.toFloat(), rotDeg = 0f, flipH = false, flipV = false, cl = 0f, ct = 0f, cr = 0f, cb = 0f, alpha = 1f, wipe = 1.01f, mirror = false)
                    }
                }
                runBlurPasses(blurFboA, blurFboB, level)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFboId)
                GLES30.glViewport(0, 0, w, h)
                drawSimpleTex2D(blurFboA.texId, bitmapFlipY = false, alpha = 1f)
            }
        }
    }

    private fun drawVisualClip(
        state: TimelineState,
        c: JSONObject,
        tSec: Double,
        localSec: Double,
        clipDurSec: Double,
        frac: Double,
        w: Int,
        h: Int,
        decodeWidth: Int,
        previewEffectId: String?,
        useProxies: Boolean,
        sequentialHint: Boolean,
        activePaths: MutableSet<String>,
        dstFboId: Int,
    ) {
        val tf = Compositor_evalTransform(state, c, frac)
        if (tf.hidden) return

        val mid = c.optString("mediaId")
        val media = state.findMedia(mid)
        val rawPath = media?.optString("path").orEmpty()
        if (rawPath.isBlank()) return
        val kind = state.clipKindOf(c)
        val path = if (kind != "image" && useProxies) ProxyManager.resolvePlaybackPath(state.folder, rawPath) else rawPath
        val mediaDur = media?.optDouble("duration", 0.0) ?: 0.0
        val srcUs = ClipTiming.sourceTimeUs(c, localSec, mediaDur)

        var srcW = 0
        var srcH = 0
        var slot: GlVideoSlot? = null
        var imgTex: CachedTex? = null

        if (kind == "image") {
            imgTex = getOrLoadImageTex(rawPath, decodeWidth) ?: return
            srcW = imgTex.width
            srcH = imgTex.height
        } else {
            activePaths.add(path)
            slot = getOrOpenVideoSlot(path, decodeWidth)
            val ready = slot != null && slot.ensureFrame(srcUs, sequentialHint)
            val src = slot?.source
            if (ready && src != null) {
                srcW = src.displayWidth.coerceAtLeast(2)
                srcH = src.displayHeight.coerceAtLeast(2)
            } else if (slot != null && slot.hasEverRendered && sequentialHint && src != null && !src.released && src.lastError == null) {
                // Hold the last good OES frame on transient decode late frames instead of flashing black
                srcW = src.displayWidth.coerceAtLeast(2)
                srcH = src.displayHeight.coerceAtLeast(2)
            } else {
                val m0 = System.nanoTime()
                val fallbackBmp = MediaProbe.decodeFrame(path, srcUs, decodeWidth, sequentialHint)
                frameDecodeWaitNs += (System.nanoTime() - m0)
                if (fallbackBmp == null) return
                imgTex = CachedTex(uploadBitmap2DTracked(fallbackBmp), fallbackBmp.width, fallbackBmp.height, "fb")
                srcW = fallbackBmp.width
                srcH = fallbackBmp.height
                slot = null
            }
        }

        val crop = c.optJSONObject("crop")
        val cl = crop?.optDouble("left", 0.0)?.toFloat()?.coerceIn(0f, 0.9f) ?: 0f
        val ct = crop?.optDouble("top", 0.0)?.toFloat()?.coerceIn(0f, 0.9f) ?: 0f
        val cr = crop?.optDouble("right", 0.0)?.toFloat()?.coerceIn(0f, 0.9f) ?: 0f
        val cb = crop?.optDouble("bottom", 0.0)?.toFloat()?.coerceIn(0f, 0.9f) ?: 0f
        val croppedW = (srcW * (1f - cl - cr)).coerceAtLeast(2f)
        val croppedH = (srcH * (1f - ct - cb)).coerceAtLeast(2f)

        val flipH = c.optBoolean("flipH", false)
        val flipV = c.optBoolean("flipV", false)

        val scale = tf.scale.toFloat()
        val ox = tf.ox.toFloat()
        val oy = tf.oy.toFloat()
        val rot = tf.rotation.toFloat()
        val sx = c.optDouble("stretchX", 1.0).toFloat()
        val sy = c.optDouble("stretchY", 1.0).toFloat()
        val fit = min(w.toFloat() / croppedW, h.toFloat() / croppedH)
        val dw = croppedW * fit * scale * sx
        val dh = croppedH * fit * scale * sy
        val boxWFrac = (dw / w.coerceAtLeast(1)).toDouble()
        val boxHFrac = (dh / h.coerceAtLeast(1)).toDouble()

        val filters = if (previewEffectId.isNullOrEmpty()) c.optJSONArray("filters") else null
        val videoEffects = if (previewEffectId.isNullOrEmpty()) c.optJSONArray("videoEffects") else null
        val hasEffects = (filters != null && filters.length() > 0) || (videoEffects != null && videoEffects.length() > 0)

        val baseOpacity = io.github.artcraftandroid.capcraft.core.TimelineState.evalKey(c, "opacity", frac, c.optDouble("opacity", 1.0)).toFloat().coerceIn(0f, 1f)
        if (baseOpacity <= 0.002f) {
            if (imgTex?.contentSig == "fb") GlUtil.deleteTexture(imgTex.texId)
            return
        }

        val blendName = c.optString("blend", "normal")
        val blendModeIdx = blendModeIndex(blendName)

        val trans = c.optJSONObject("transitionIn")
        val transId = trans?.optString("id").orEmpty()
        val transDur = trans?.optDouble("duration", 0.0) ?: 0.0
        val transProg = if (transId.isNotEmpty() && transDur > 0.01) (localSec / transDur).toFloat().coerceIn(0f, 1f) else 1f
        val transLower = transId.lowercase()
        var drawAlpha = baseOpacity
        var drawScale = 1f
        var drawRot = rot
        var wipe = 1.01f
        if (transProg < 0.999f && transId.isNotEmpty()) {
            when {
                "wipe" in transLower || "slide" in transLower -> wipe = transProg
                "zoom" in transLower -> {
                    drawScale = 0.65f + 0.35f * transProg
                    drawAlpha *= transProg
                }
                "spin" in transLower -> {
                    drawRot += (1f - transProg) * 90f
                    drawAlpha *= transProg
                }
                else -> drawAlpha *= transProg
            }
        }

        val stabData = AnalysisEngine.loadStabilization(state.folder, c)
        val stabSample = stabData?.evaluate(srcUs)
        val reframeSample = ReframeEngine.evaluateClipLock(state.folder, c, srcUs)

        // Check if we can skip offscreen clipFbo entirely (zero-copy direct OES blit onto dstFboId)
        val canDirectBlit = !hasEffects && stabData == null && reframeSample == null && blendModeIdx == 0 && transProg >= 0.999f && tf.quad == null

        if (canDirectBlit) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFboId)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            val cx = w * (0.5f + ox)
            val cy = h * (0.5f + oy)
            if (slot != null) {
                drawOesQuad(slot, w, h, cx, cy, dw * drawScale, dh * drawScale, drawRot, flipH, flipV, cl, ct, cr, cb, drawAlpha, wipe, false)
            } else if (imgTex != null) {
                drawTexQuad(imgTex.texId, true, w, h, cx, cy, dw * drawScale, dh * drawScale, drawRot, flipH, flipV, cl, ct, cr, cb, drawAlpha, wipe, false)
                if (imgTex.contentSig == "fb") GlUtil.deleteTexture(imgTex.texId)
            }
            GLES30.glDisable(GLES30.GL_BLEND)
            return
        }

        // Render clip source into clipFboA at clip resolution (capped to project output bounds for crisp fillrate)
        val cw = even(dw.roundToInt().coerceIn(32, w * 2))
        val ch = even(dh.roundToInt().coerceIn(32, h * 2))
        clipFboA.ensure(cw, ch)
        clipFboA.bind()
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (slot != null) {
            drawOesQuad(
                slot, cw, ch, cw / 2f, ch / 2f, cw.toFloat(), ch.toFloat(), 0f,
                flipH, flipV, cl, ct, cr, cb, 1f, 1.01f, false,
                reframeMat = reframeSample?.hOutToSrc,
                reframeBorder = reframeSample?.borderMode ?: 0,
            )
        } else if (imgTex != null) {
            drawTexQuad(
                imgTex.texId, true, cw, ch, cw / 2f, ch / 2f, cw.toFloat(), ch.toFloat(), 0f,
                flipH, flipV, cl, ct, cr, cb, 1f, 1.01f, false,
                reframeMat = reframeSample?.hOutToSrc,
                reframeBorder = reframeSample?.borderMode ?: 0,
            )
            if (imgTex.contentSig == "fb") GlUtil.deleteTexture(imgTex.texId)
        }

        var currentTex = clipFboA.texId
        var flashWhite = 0f
        var darken = 0f
        var extraDx = 0f
        var extraDy = 0f
        var extraScale = 1f
        var extraRot = 0f

        if (filters != null && filters.length() > 0) {
            currentTex = applyEffectChain(currentTex, cw, ch, filters, localSec, clipDurSec, state, c, tSec, boxWFrac, boxHFrac, rot.toDouble())
        }
        if (videoEffects != null && videoEffects.length() > 0) {
            val nonMotion = JSONArray()
            for (i in 0 until videoEffects.length()) {
                val link = videoEffects.optJSONObject(i) ?: continue
                val eid = link.optString("id")
                val p = link.optJSONObject("params") ?: JSONObject()
                when (eid) {
                    "capcraft.shake" -> {
                        val amtPx = p.optDouble("amount", 20.0).toFloat().coerceIn(0f, 80f)
                        if (amtPx >= 0.5f) {
                            val spd = p.optDouble("speed", 5.0).coerceIn(0.2, 12.0)
                            val sc = amtPx * (min(cw, ch) / 720f).coerceAtLeast(0.25f)
                            val ph = localSec * spd * 2.0 * PI
                            extraDx += (sin(ph * 1.7) * 0.65 + cos(ph * 2.9) * 0.35).toFloat() * sc
                            extraDy += (cos(ph * 1.3) * 0.65 + sin(ph * 2.3) * 0.35).toFloat() * sc
                            extraRot += sin(ph * 1.1).toFloat() * (amtPx / 80f) * 3.5f
                            extraScale *= 1f + (amtPx / 80f) * 0.14f
                        }
                    }
                    "capcraft.pulse" -> {
                        val amt = (p.optDouble("amount", 15.0) / 100.0).toFloat().coerceIn(0f, 0.8f)
                        val spd = p.optDouble("speed", 1.0).coerceIn(0.1, 8.0)
                        val beat = (localSec * spd) % 1.0
                        extraScale *= 1f + amt * exp(-4.2 * beat).toFloat()
                    }
                    "capcraft.swing" -> {
                        val maxDeg = p.optDouble("angle", 8.0).toFloat().coerceIn(0f, 35f)
                        if (maxDeg >= 0.2f) {
                            val spd = p.optDouble("speed", 1.0).coerceIn(0.1, 6.0)
                            extraRot += (sin(localSec * spd * 2.0 * PI) * maxDeg).toFloat()
                            extraScale *= 1f + abs(sin(Math.toRadians(maxDeg.toDouble()))).toFloat() * 0.55f
                        }
                    }
                    "capcraft.zoom-in" -> {
                        val rate = (p.optDouble("rate", 6.0) / 100.0).toFloat().coerceIn(0f, 0.5f)
                        extraScale *= (1f + rate * localSec.toFloat()).coerceIn(1f, 3.0f)
                    }
                    "capcraft.flash" -> {
                        val amt = (p.optDouble("amount", 70.0) / 100.0).toFloat().coerceIn(0f, 1f)
                        val spd = p.optDouble("speed", 1.0).coerceIn(0.1, 8.0)
                        val ph = (localSec * spd) % 1.0
                        flashWhite = max(flashWhite, (exp(-6.5 * ph).toFloat() * amt * (220f / 255f)).coerceIn(0f, 1f))
                    }
                    "capcraft.blink" -> {
                        val amt = (p.optDouble("amount", 85.0) / 100.0).toFloat().coerceIn(0f, 1f)
                        val spd = p.optDouble("speed", 2.0).coerceIn(0.2, 12.0)
                        val wave = (0.5 + 0.5 * cos(localSec * spd * 2.0 * PI)).toFloat()
                        darken = max(darken, (amt * (1f - wave) * (240f / 255f)).coerceIn(0f, 1f))
                    }
                    else -> nonMotion.put(link)
                }
            }
            if (nonMotion.length() > 0) {
                currentTex = applyEffectChain(currentTex, cw, ch, nonMotion, localSec, clipDurSec, state, c, tSec, boxWFrac, boxHFrac, rot.toDouble())
            }
        }

        // Composite final clip onto mainFbo (handling stabilization, blend mode, transition, and optional Plane quad)
        val quad = tf.quad
        if (quad != null && quad.size >= 8) {
            if (stabData != null && stabSample != null) {
                val stabDst = if (currentTex == clipFboA.texId) clipFboB else clipFboA
                stabDst.ensure(cw, ch)
                stabDst.bind()
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                val z = if (stabData.mode == "crop") stabData.cropZoom else 1f
                drawTexQuad(
                    currentTex, false, cw, ch,
                    cw / 2f + stabSample.dxFrac * cw * z,
                    ch / 2f + stabSample.dyFrac * ch * z,
                    cw * z, ch * z, stabSample.rotDeg,
                    false, false, 0f, 0f, 0f, 0f, 1f, 1.01f, stabData.mode == "keepBorders",
                )
                currentTex = stabDst.texId
            }
            if (blendModeIdx != 0 && currentTex == clipFboB.texId) {
                clipFboA.ensure(cw, ch)
                copyTexToFbo(currentTex, clipFboA, bitmapFlipY = false)
                currentTex = clipFboA.texId
            }
            val quadAlpha = if (transProg < 0.999f && transId.isNotEmpty()) drawAlpha else baseOpacity
            if (blendModeIdx == 0) {
                mainFbo.bind()
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                drawTexQuad(currentTex, false, w, h, w / 2f, h / 2f, w.toFloat(), h.toFloat(), 0f, false, false, 0f, 0f, 0f, 0f, quadAlpha, wipe, false, flashWhite, darken, quad = quad)
                GLES30.glDisable(GLES30.GL_BLEND)
            } else {
                clipFboB.ensure(w, h)
                clipFboB.bind()
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                drawTexQuad(currentTex, false, w, h, w / 2f, h / 2f, w.toFloat(), h.toFloat(), 0f, false, false, 0f, 0f, 0f, 0f, 1f, wipe, false, flashWhite, darken, quad = quad)

                mainBlendFbo.ensure(w, h)
                mainBlendFbo.bind()
                val bp = shaders.blend
                bp.use()
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mainFbo.texId)
                GLES30.glUniform1i(bp.uDstTex, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, clipFboB.texId)
                GLES30.glUniform1i(bp.uSrcTex, 1)
                GLES30.glUniform1i(bp.uBlendMode, blendModeIdx)
                GLES30.glUniform1f(bp.uOpacity, quadAlpha)
                GlUtil.drawUnitQuad(bp.aPos, bp.aUv)

                mainFbo.bind()
                drawSimpleTex2D(mainBlendFbo.texId, bitmapFlipY = false, alpha = 1f)
            }
            return
        }

        val cx = w * (0.5f + ox) + extraDx
        val cy = h * (0.5f + oy) + extraDy
        val finalDw = dw * drawScale * extraScale
        val finalDh = dh * drawScale * extraScale
        val finalRot = drawRot + extraRot

        val effCx: Float
        val effCy: Float
        val effDw: Float
        val effDh: Float
        val effRot: Float
        val mirrorBorder: Boolean
        if (stabData != null && stabSample != null) {
            val z = if (stabData.mode == "crop") stabData.cropZoom else 1f
            effCx = cx + stabSample.dxFrac * dw * z
            effCy = cy + stabSample.dyFrac * dh * z
            effDw = finalDw * z
            effDh = finalDh * z
            effRot = finalRot + stabSample.rotDeg
            mirrorBorder = stabData.mode == "keepBorders"
        } else {
            effCx = cx; effCy = cy; effDw = finalDw; effDh = finalDh; effRot = finalRot
            mirrorBorder = false
        }

        val scissored = stabData != null
        if (blendModeIdx == 0) {
            mainFbo.bind()
            if (scissored) {
                val sl = (cx - dw / 2f).roundToInt().coerceIn(0, w)
                val sb = (h - (cy + dh / 2f)).roundToInt().coerceIn(0, h)
                val sw = dw.roundToInt().coerceAtLeast(1)
                val sh = dh.roundToInt().coerceAtLeast(1)
                GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
                GLES30.glScissor(sl, sb, sw, sh)
            }
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            drawTexQuad(currentTex, false, w, h, effCx, effCy, effDw, effDh, effRot, false, false, 0f, 0f, 0f, 0f, drawAlpha, wipe, mirrorBorder, flashWhite, darken)
            GLES30.glDisable(GLES30.GL_BLEND)
            if (scissored) GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        } else {
            // Render positioned clip into clipFboB (canvas size w x h), then run shader blend against mainFbo
            clipFboB.ensure(w, h)
            clipFboB.bind()
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            drawTexQuad(currentTex, false, w, h, effCx, effCy, effDw, effDh, effRot, false, false, 0f, 0f, 0f, 0f, 1f, wipe, mirrorBorder, flashWhite, darken)

            mainBlendFbo.ensure(w, h)
            mainBlendFbo.bind()
            val bp = shaders.blend
            bp.use()
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mainFbo.texId)
            GLES30.glUniform1i(bp.uDstTex, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, clipFboB.texId)
            GLES30.glUniform1i(bp.uSrcTex, 1)
            GLES30.glUniform1i(bp.uBlendMode, blendModeIdx)
            GLES30.glUniform1f(bp.uOpacity, drawAlpha)
            GlUtil.drawUnitQuad(bp.aPos, bp.aUv)

            mainFbo.bind()
            drawSimpleTex2D(mainBlendFbo.texId, bitmapFlipY = false, alpha = 1f)
        }
    }

    private fun drawEffectLayer(
        state: TimelineState,
        c: JSONObject,
        tSec: Double,
        localSec: Double,
        clipDurSec: Double,
        frac: Double,
        w: Int,
        h: Int,
    ) {
        val layerOpacity = io.github.artcraftandroid.capcraft.core.TimelineState.evalKey(c, "opacity", frac, c.optDouble("opacity", 1.0)).toFloat().coerceIn(0f, 1f)
        if (layerOpacity <= 0.005f) return
        val rawChain = c.optJSONArray("videoEffects") ?: c.optJSONArray("filters") ?: return
        if (rawChain.length() == 0) return

        val maskParams = MaskEngine.findMaskParams(c)
        val effChain = if (maskParams != null) {
            JSONArray().apply {
                for (i in 0 until rawChain.length()) {
                    val link = rawChain.optJSONObject(i) ?: continue
                    if (!MaskEngine.isMaskEffectId(link.optString("id"))) put(link)
                }
            }
        } else rawChain
        if (effChain.length() == 0) return

        clipFboA.ensure(w, h)
        copyTexToFbo(mainFbo.texId, clipFboA, bitmapFlipY = false)
        var processedTex = applyEffectChain(clipFboA.texId, w, h, effChain, localSec, clipDurSec, state, c, tSec, 1.0, 1.0, 0.0)
        if (maskParams != null) {
            processedTex = applyMaskPass(processedTex, w, h, maskParams, state, c, tSec, localSec, clipDurSec, 1.0, 1.0, 0.0)
        }
        mainFbo.bind()
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        drawSimpleTex2D(processedTex, bitmapFlipY = false, alpha = layerOpacity)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawTextOrShapeClip(
        state: TimelineState,
        c: JSONObject,
        localSec: Double,
        frac: Double,
        w: Int,
        h: Int,
        targetFbo: Int,
    ) {
        val kind = state.clipKindOf(c)
        val tf = Compositor_evalTransform(state, c, frac)
        if (tf.hidden) return
        val cid = c.optString("id")
        val rawScale = tf.scale.toFloat().coerceIn(0.25f, 8f)
        val quantScale = (kotlin.math.ceil(rawScale.toDouble() * 2.0) / 2.0).toFloat().coerceIn(1f, 3f)
        val maxDim = max(w, h).coerceAtLeast(1)
        val safeScale = min(quantScale, 2048f / maxDim)
        val texW = even((w * safeScale).roundToInt()).coerceIn(16, 2048)
        val texH = even((h * safeScale).roundToInt()).coerceIn(16, 2048)
        var wordTick = 0
        if (kind != "shape") {
            val vfx = c.optJSONArray("videoEffects")
            if (vfx != null) {
                for (vi in 0 until vfx.length()) {
                    if (vfx.optJSONObject(vi)?.optString("id")?.contains("word-reveal") == true) {
                        wordTick = (localSec * 15.0).roundToInt()
                        break
                    }
                }
            }
        }
        val key = cid
        val cached = overlayTexCache[key]?.takeIf {
            it.revision == state.revision && it.width == texW && it.height == texH && it.wordTick == wordTick
        } ?: run {
            val contentSig = if (kind == "shape") {
                "sh|${state.revision}|$texW|$texH|${c.optDouble("stretchX", 1.0)}|${c.optDouble("stretchY", 1.0)}"
            } else {
                "tx|${state.revision}|$wordTick|$texW|$texH"
            }
            val bmp = Bitmap.createBitmap(texW, texH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            // Render text/shape centered in neutral un-transformed pose so GPU applies animated transform keyframes!
            val neutral = JSONObject(c.toString())
                .put("scale", 1.0)
                .put("offsetX", 0.0)
                .put("offsetY", 0.0)
                .put("rotation", 0.0)
                .put("opacity", 1.0)
            neutral.remove("keys")
            neutral.remove("trackId")
            neutral.remove("trackFollow")
            if (kind == "shape") {
                Compositor.drawShapeClip(canvas, state, neutral, frac, texW, texH)
            } else {
                Compositor.drawTextClip(canvas, state, neutral, localSec, frac, texW, texH)
            }
            val old = overlayTexCache.remove(key)
            val texId = uploadBitmap2DTracked(bmp, old?.texId ?: 0)
            bmp.recycle()
            CachedTex(texId, texW, texH, contentSig, revision = state.revision, wordTick = wordTick).also {
                overlayTexCache[key] = it
            }
        }
        while (overlayTexCache.size > maxOverlayTextures) {
            val eldest = overlayTexCache.entries.firstOrNull() ?: break
            GlUtil.deleteTexture(eldest.value.texId)
            overlayTexCache.remove(eldest.key)
        }

        val opacity = io.github.artcraftandroid.capcraft.core.TimelineState.evalKey(c, "opacity", frac, c.optDouble("opacity", 1.0)).toFloat().coerceIn(0f, 1f)
        if (opacity <= 0.002f) return
        val quad = tf.quad
        val (cl, ct) = if (quad != null && quad.size >= 8) {
            val (bw0, bh0) = TimelineState.clipBaseBoxSizeFrac(state, c, w.toDouble(), h.toDouble(), 1.0)
            ((1.0 - bw0) * 0.5).toFloat().coerceIn(0f, 0.48f) to ((1.0 - bh0) * 0.5).toFloat().coerceIn(0f, 0.48f)
        } else {
            0f to 0f
        }
        val cx = w * (0.5f + tf.ox.toFloat())
        val cy = h * (0.5f + tf.oy.toFloat())
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        drawTexQuad(
            cached.texId,
            isBitmap = true,
            w = w,
            h = h,
            cx = cx,
            cy = cy,
            dw = w * tf.scale.toFloat(),
            dh = h * tf.scale.toFloat(),
            rotDeg = tf.rotation.toFloat(),
            flipH = false,
            flipV = false,
            cl = cl,
            ct = ct,
            cr = cl,
            cb = ct,
            alpha = opacity,
            wipe = 1.01f,
            mirror = false,
            quad = quad,
        )
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    /**
     * Applies [chain] starting from [inputTex] (`w × h`), ping-ponging between [clipFboA] & [clipFboB],
     * returning the GL texture ID containing the result.
     */
    private fun applyEffectChain(
        inputTex: Int,
        w: Int,
        h: Int,
        chain: JSONArray,
        localSec: Double,
        clipDurSec: Double,
        state: TimelineState,
        clip: JSONObject,
        tSec: Double,
        boxWFrac: Double,
        boxHFrac: Double,
        clipRotDeg: Double,
    ): Int {
        clipFboA.ensure(w, h)
        clipFboB.ensure(w, h)
        var curTex = inputTex
        fun nextDstFbo(): FboTarget = if (curTex == clipFboA.texId) clipFboB else clipFboA

        var i = 0
        while (i < chain.length()) {
            val link = chain.optJSONObject(i)
            if (link == null) {
                i++; continue
            }
            val id = link.optString("id")
            val params = link.optJSONObject("params") ?: JSONObject()

            when {
                id == "concat.adjust" || id == "capcraft.adjust-plus" || id == "concat.color-wheels" || id == "concat.curves" || id.startsWith("look.") -> {
                    val merged = JSONObject(params.toString())
                    var lookId: String? = if (id.startsWith("look.")) id else null
                    var lookAmt = if (id.startsWith("look.")) (params.optDouble("amount", 100.0) / 100.0).toFloat().coerceIn(0f, 1.2f) else 0f
                    var maskJson: JSONObject? = null
                    var j = i + 1
                    while (j < chain.length()) {
                        val nxt = chain.optJSONObject(j) ?: break
                        val nid = nxt.optString("id")
                        val np = nxt.optJSONObject("params") ?: JSONObject()
                        when {
                            nid == "concat.adjust" || nid == "capcraft.adjust-plus" || nid == "concat.color-wheels" || nid == "concat.curves" -> {
                                np.keys().forEach { k -> merged.put(k, np.get(k)) }
                                j++
                            }
                            nid.startsWith("look.") && lookId == null -> {
                                lookId = nid
                                lookAmt = (np.optDouble("amount", 100.0) / 100.0).toFloat().coerceIn(0f, 1.2f)
                                j++
                            }
                            MaskEngine.isMaskEffectId(nid) && maskJson == null -> {
                                maskJson = np
                                j++
                            }
                            else -> break
                        }
                    }
                    val dst = nextDstFbo()
                    curTex = applyAdjustLutMaskPass(curTex, dst, w, h, merged, lookId, lookAmt, maskJson, state, clip, tSec, localSec, clipDurSec, boxWFrac, boxHFrac, clipRotDeg)
                    i = j
                    continue
                }
                id == "capcraft.chroma" || id == "concat.chroma" || id == "concat.chroma-key" -> {
                    val dst = nextDstFbo()
                    curTex = applyChromaPass(curTex, dst, params)
                    i++; continue
                }
                id == "capcraft.feather" || id == "capcraft.feather-edge" -> {
                    val amt = params.optDouble("amount", 30.0).toFloat()
                    if (amt > 0.5f) {
                        val dst = nextDstFbo()
                        dst.bind()
                        val fp = shaders.feather
                        fp.use()
                        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curTex)
                        GLES30.glUniform1i(fp.uTex, 0)
                        GLES30.glUniform1f(fp.uAmount, amt)
                        GLES30.glUniform1f(fp.uAspect, w.toFloat() / h.coerceAtLeast(1))
                        GlUtil.drawUnitQuad(fp.aPos, fp.aUv)
                        curTex = dst.texId
                    }
                    i++; continue
                }
                id == "capcraft.straighten" -> {
                    val angle = params.optDouble("angle", 0.0).toFloat()
                    if (abs(angle) >= 0.05f) {
                        val aspect = w.toFloat() / h.coerceAtLeast(1)
                        val rad = abs(angle * PI / 180.0)
                        val zoom = (abs(cos(rad)) + max(aspect, 1f / aspect) * abs(sin(rad))).toFloat().coerceAtLeast(1f)
                        val dst = nextDstFbo()
                        dst.bind()
                        GLES30.glClearColor(0f, 0f, 0f, 0f)
                        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                        drawTexQuad(curTex, false, w, h, w / 2f, h / 2f, w * zoom, h * zoom, angle, false, false, 0f, 0f, 0f, 0f, 1f, 1.01f, false)
                        curTex = dst.texId
                    }
                    i++; continue
                }
                MaskEngine.isMaskEffectId(id) -> {
                    curTex = applyMaskPass(curTex, w, h, params, state, clip, tSec, localSec, clipDurSec, boxWFrac, boxHFrac, clipRotDeg)
                    i++; continue
                }
                else -> {
                    val gpuSpec = FilterPresets.toGpuSpec(id, params)
                    if (gpuSpec != null) {
                        if (gpuSpec.isNoOp) {
                            i++; continue
                        }
                        var maskJson: JSONObject? = null
                        var nextIdx = i + 1
                        if (nextIdx < chain.length()) {
                            val nxt = chain.optJSONObject(nextIdx)
                            if (nxt != null && MaskEngine.isMaskEffectId(nxt.optString("id"))) {
                                maskJson = nxt.optJSONObject("params") ?: JSONObject()
                                nextIdx++
                            }
                        }
                        val dst = nextDstFbo()
                        curTex = applyAdjustLutMaskPass(
                            curTex, dst, w, h,
                            gpuSpec.adjustParams ?: emptyJson,
                            null, 0f, maskJson,
                            state, clip, tSec, localSec, clipDurSec, boxWFrac, boxHFrac, clipRotDeg,
                            gpuSpec = gpuSpec,
                        )
                        if (gpuSpec.softBloomAmount > 0.01f) {
                            val bw = even(w / 4).coerceAtLeast(32)
                            val bh = even(h / 4).coerceAtLeast(32)
                            blurFboA.ensure(bw, bh)
                            blurFboB.ensure(bw, bh)
                            copyTexToFbo(curTex, blurFboA, bitmapFlipY = false)
                            runBlurPasses(blurFboA, blurFboB, 3)
                            val blendDst = nextDstFbo()
                            blendDst.bind()
                            val bp = shaders.blend
                            bp.use()
                            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curTex)
                            GLES30.glUniform1i(bp.uDstTex, 0)
                            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurFboA.texId)
                            GLES30.glUniform1i(bp.uSrcTex, 1)
                            GLES30.glUniform1i(bp.uBlendMode, 1)
                            GLES30.glUniform1f(bp.uOpacity, (gpuSpec.softBloomAmount * 0.65f).coerceIn(0f, 1f))
                            GlUtil.drawUnitQuad(bp.aPos, bp.aUv)
                            curTex = blendDst.texId
                        }
                        i = nextIdx
                        continue
                    }
                    // Specialized preset/motion filter -> hybrid CPU readback pass preserving 100% preset look
                    val bmp = readTexViaFbo(curTex, w, h)
                    val processed = EffectRenderer.applySingleEffect(
                        bmp, id, params, localSec, clipDurSec, state, clip, tSec, boxWFrac, boxHFrac, clipRotDeg,
                    )
                    if (processed !== bmp) {
                        scratchCpuTex = uploadBitmap2DTracked(processed, scratchCpuTex)
                        processed.recycle()
                        val dst = nextDstFbo()
                        copyTexToFbo(scratchCpuTex, dst, bitmapFlipY = true)
                        curTex = dst.texId
                    }
                    i++; continue
                }
            }
        }
        return curTex
    }

    private fun applyAdjustLutMaskPass(
        srcTex: Int,
        dstFbo: FboTarget,
        w: Int,
        h: Int,
        p: JSONObject,
        lookId: String?,
        lookAmt: Float,
        maskJson: JSONObject?,
        state: TimelineState,
        clip: JSONObject,
        tSec: Double,
        localSec: Double,
        clipDurSec: Double,
        boxWFrac: Double,
        boxHFrac: Double,
        clipRotDeg: Double,
        gpuSpec: FilterPresets.GpuFilterSpec? = null,
    ): Int {
        val exposure = p.optDouble("exposure", 0.0).toFloat()
        val expEv = if (abs(exposure) > 5f) exposure / 25f else exposure.coerceIn(-4f, 4f)
        val expMul = Math.pow(2.0, expEv.toDouble()).toFloat()
        val brightness = (p.optDouble("brightness", 0.0).toFloat() / 100f).coerceIn(-1f, 1f) * 0.32f
        val contrast = (1f + p.optDouble("contrast", 0.0).toFloat() / 100f * 0.85f).coerceIn(0.15f, 2.2f)
        val saturation = (1f + p.optDouble("saturation", 0.0).toFloat() / 100f).coerceIn(0f, 2.5f)
        val brilliance = (p.optDouble("brilliance", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val highlights = (p.optDouble("highlights", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val shadows = (p.optDouble("shadows", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val whites = (p.optDouble("whites", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val blacks = (p.optDouble("blacks", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val fade = (p.optDouble("fade", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
        val rawTemp = if (p.has("temperature")) p.optDouble("temperature", 6500.0).toFloat() else 6500f
        val tempNorm = if (abs(rawTemp) < 500f) (rawTemp / 100f).coerceIn(-1f, 1f) else ((6500f - rawTemp) / 4500f).coerceIn(-1f, 1f)
        val tintNorm = (p.optDouble("tint", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val clarity = (p.optDouble("clarity", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val sharpen = p.optDouble("sharpen", 0.0).toFloat().coerceIn(0f, 100f) / 100f
        val vig = ((p.optDouble("vignette", 0.0).toFloat() / 100f) + (gpuSpec?.extraVignette ?: 0f)).coerceIn(0f, 1.5f)
        val grain = (p.optDouble("grain", 0.0).toFloat() / 100f).coerceIn(0f, 1f)

        val lumaCurve = PixelEffects.buildCurveLut(p, "luma")
        val redCurve = PixelEffects.buildCurveLut(p, "red")
        val greenCurve = PixelEffects.buildCurveLut(p, "green")
        val blueCurve = PixelEffects.buildCurveLut(p, "blue")
        val hasCurve = lumaCurve != null || redCurve != null || greenCurve != null || blueCurve != null
        val curveTex = if (hasCurve) getOrUploadCurveTex(p, redCurve, greenCurve, blueCurve, lumaCurve) else dummyCurveTex

        var hasWheels = false
        for (wn in wheelNames) {
            if (p.optDouble("$wn.x", 0.0) != 0.0 || p.optDouble("$wn.y", 0.0) != 0.0 || p.optDouble("$wn.m", 0.0) != 0.0) {
                hasWheels = true
                break
            }
        }
        val wR = wheelR; val wG = wheelG; val wB = wheelB; val wM = wheelM
        if (hasWheels) {
            for (wi in 0..2) {
                val wn = wheelNames[wi]
                val wx = p.optDouble("$wn.x", 0.0).toFloat()
                val wy = p.optDouble("$wn.y", 0.0).toFloat()
                val m = p.optDouble("$wn.m", 0.0).toFloat()
                val mag = hypot(wx, wy).coerceIn(0f, 1f)
                if (mag > 1e-4f) {
                    val hueDeg = ((Math.toDegrees(kotlin.math.atan2(-wy.toDouble(), wx.toDouble())).toFloat() + 90f) % 360f + 360f) % 360f
                    val col = Color.HSVToColor(floatArrayOf(hueDeg, 1f, 1f))
                    val cr = ((col ushr 16) and 0xFF) / 255f
                    val cg = ((col ushr 8) and 0xFF) / 255f
                    val cb = (col and 0xFF) / 255f
                    val avg = (cr + cg + cb) / 3f
                    val push = mag * 0.38f
                    wR[wi] = (cr - avg) * push; wG[wi] = (cg - avg) * push; wB[wi] = (cb - avg) * push
                } else {
                    wR[wi] = 0f; wG[wi] = 0f; wB[wi] = 0f
                }
                wM[wi] = m * 0.28f
            }
        }

        val hH = hslH; val hS = hslS; val hL = hslL
        var hasHsl = false
        for (bi in bandNames.indices) {
            val b = bandNames[bi]
            hH[bi] = p.optDouble("${b}_hue", 0.0).toFloat()
            hS[bi] = p.optDouble("${b}_sat", 0.0).toFloat()
            hL[bi] = p.optDouble("${b}_light", 0.0).toFloat()
            if (abs(hH[bi]) > 0.5f || abs(hS[bi]) > 0.5f || abs(hL[bi]) > 0.5f) hasHsl = true
        }

        val cubeTex = if (!lookId.isNullOrEmpty() && lookAmt > 0.001f) getOrUploadCubeLut(lookId) else null

        val frac = (localSec / clipDurSec.coerceAtLeast(0.001)).coerceIn(0.0, 1.0)
        val evMask = maskJson?.let {
            MaskEngine.evaluateMask(it, clip, frac, state, tSec, boxWFrac, boxHFrac, clipRotDeg)
        }?.takeIf {
            it.opacity > 0.5 && !(it.shape == 6 && (!it.closed || (it.points?.length() ?: 0) < 3))
        }

        val hasTone = abs(expEv) > 1e-3f || abs(brightness) > 1e-3f || abs(contrast - 1f) > 1e-3f ||
            abs(highlights) > 1e-3f || abs(shadows) > 1e-3f || abs(whites) > 1e-3f ||
            abs(blacks) > 1e-3f || abs(brilliance) > 1e-3f || fade > 1e-3f || lumaCurve != null
        val hasColor = abs(saturation - 1f) > 1e-3f || abs(tempNorm) > 1e-3f || abs(tintNorm) > 1e-3f ||
            hasCurve || hasWheels || hasHsl

        val hasSplit = gpuSpec?.hasSplitTone == true
        val hasGrade = gpuSpec?.hasColorGrade == true
        if (!hasTone && !hasColor && !hasSplit && !hasGrade && abs(clarity) <= 0.02f && sharpen <= 0.01f && vig <= 0.01f && grain <= 0.01f && cubeTex == null && evMask == null) {
            return srcTex
        }

        // Clarity blurred reference at 1/4 res when needed
        if (abs(clarity) > 0.02f) {
            val bw = even(w / 4).coerceAtLeast(32)
            val bh = even(h / 4).coerceAtLeast(32)
            blurFboA.ensure(bw, bh)
            blurFboB.ensure(bw, bh)
            copyTexToFbo(srcTex, blurFboA, bitmapFlipY = false)
            runBlurPasses(blurFboA, blurFboB, 2)
        }

        val maskCustomTex = if (evMask != null && evMask.shape == 6) getOrRenderCustomMaskTex(clip.optString("id"), evMask, w, h) else dummy1x1Tex

        dstFbo.bind()
        val ap = shaders.adjustGrade
        ap.use()

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glUniform1i(ap.uTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (abs(clarity) > 0.02f) blurFboA.texId else dummy1x1Tex)
        GLES30.glUniform1i(ap.uClarityBlurTex, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTex)
        GLES30.glUniform1i(ap.uCurveTex, 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (cubeTex != null && !cubeTex.is3D) cubeTex.texId else dummy1x1Tex)
        GLES30.glUniform1i(ap.uLut1D, 3)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, if (cubeTex != null && cubeTex.is3D) cubeTex.texId else dummy3DTex)
        GLES30.glUniform1i(ap.uLut3D, 4)

        GLES30.glUniform1i(
            ap.uLutMode,
            when {
                cubeTex == null -> 0
                cubeTex.is3D -> 2
                else -> 1
            },
        )
        if (cubeTex != null) {
            GLES30.glUniform1f(ap.uLutAmount, lookAmt.coerceIn(0f, 1f))
            GLES30.glUniform3f(ap.uLutDomainMin, cubeTex.domainMin[0], cubeTex.domainMin[1], cubeTex.domainMin[2])
            GLES30.glUniform3f(ap.uLutDomainSpan, cubeTex.domainSpan[0], cubeTex.domainSpan[1], cubeTex.domainSpan[2])
            GLES30.glUniform1f(ap.uLutSize, cubeTex.size.toFloat())
        } else {
            GLES30.glUniform1f(ap.uLutAmount, 0f)
        }

        GLES30.glUniform1i(ap.uHasTone, if (hasTone) 1 else 0)
        GLES30.glUniform1f(ap.uExpMul, expMul)
        GLES30.glUniform1f(ap.uBrightness, brightness)
        GLES30.glUniform1f(ap.uContrast, contrast)
        GLES30.glUniform1f(ap.uHighlights, highlights)
        GLES30.glUniform1f(ap.uShadows, shadows)
        GLES30.glUniform1f(ap.uWhites, whites)
        GLES30.glUniform1f(ap.uBlacks, blacks)
        GLES30.glUniform1f(ap.uBrilliance, brilliance)
        GLES30.glUniform1f(ap.uFade, fade)
        GLES30.glUniform1i(ap.uHasCurve, if (hasCurve) 1 else 0)

        val rGain = (1f + tempNorm * 0.26f + tintNorm * 0.10f).coerceIn(0.5f, 1.8f)
        val gGain = (1f - tintNorm * 0.22f).coerceIn(0.5f, 1.8f)
        val bGain = (1f - tempNorm * 0.26f + tintNorm * 0.10f).coerceIn(0.5f, 1.8f)
        GLES30.glUniform1i(ap.uHasColor, if (hasColor) 1 else 0)
        GLES30.glUniform1f(ap.uSaturation, saturation)
        GLES30.glUniform3f(ap.uRgbGain, rGain, gGain, bGain)

        GLES30.glUniform1i(ap.uHasWheels, if (hasWheels) 1 else 0)
        GLES30.glUniform4f(ap.uWheelLift, wR[0], wG[0], wB[0], wM[0])
        GLES30.glUniform4f(ap.uWheelGamma, wR[1], wG[1], wB[1], wM[1])
        GLES30.glUniform4f(ap.uWheelGain, wR[2], wG[2], wB[2], wM[2])

        GLES30.glUniform1i(ap.uHasHsl, if (hasHsl) 1 else 0)
        if (hasHsl) {
            GLES30.glUniform1fv(ap.uHslHue, 8, hH, 0)
            GLES30.glUniform1fv(ap.uHslSat, 8, hS, 0)
            GLES30.glUniform1fv(ap.uHslLit, 8, hL, 0)
        }

        GLES30.glUniform1f(ap.uClarity, clarity)
        GLES30.glUniform1f(ap.uSharpen, sharpen)
        GLES30.glUniform2f(ap.uTexelSize, 1f / w.coerceAtLeast(1), 1f / h.coerceAtLeast(1))
        GLES30.glUniform1f(ap.uVignette, vig)
        GLES30.glUniform1f(ap.uAspect, w.toFloat() / h.coerceAtLeast(1))
        GLES30.glUniform1f(ap.uGrain, grain)
        GLES30.glUniform1f(ap.uTimeSeed, ((localSec * 30.0).roundToInt() % 1000).toFloat())

        if (evMask != null) {
            GLES30.glUniform1i(ap.uMaskShape, if (evMask.shape == 6) 7 else evMask.shape)
            GLES30.glUniform4f(
                ap.uMaskRect,
                (evMask.xPct / 100.0).toFloat(),
                (evMask.yPct / 100.0).toFloat(),
                (evMask.widthPct / 200.0).toFloat(),
                (evMask.heightPct / 200.0).toFloat(),
            )
            val rad = -Math.toRadians(evMask.rotDeg)
            GLES30.glUniform2f(ap.uMaskRot, cos(rad).toFloat(), sin(rad).toFloat())
            GLES30.glUniform4f(
                ap.uMaskParams,
                (evMask.feather / 100.0).toFloat(),
                (evMask.expansion / 100.0).toFloat(),
                (evMask.round / 100.0).toFloat(),
                (evMask.opacity / 100.0).toFloat().coerceIn(0f, 1f),
            )
            GLES30.glUniform1i(ap.uMaskInvert, if (evMask.invert) 1 else 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskCustomTex)
            GLES30.glUniform1i(ap.uMaskTex, 5)
        } else {
            GLES30.glUniform1i(ap.uMaskShape, -1)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dummy1x1Tex)
            GLES30.glUniform1i(ap.uMaskTex, 5)
        }

        if (gpuSpec != null && gpuSpec.hasSplitTone) {
            GLES30.glUniform1i(ap.uHasSplitTone, 1)
            GLES30.glUniform3f(ap.uSplitShadow, gpuSpec.stShadowR, gpuSpec.stShadowG, gpuSpec.stShadowB)
            GLES30.glUniform3f(ap.uSplitHigh, gpuSpec.stHighR, gpuSpec.stHighG, gpuSpec.stHighB)
            GLES30.glUniform1f(ap.uSplitContrast, gpuSpec.stContrast)
            GLES30.glUniform1f(ap.uSplitSat, gpuSpec.stSat)
            GLES30.glUniform1f(ap.uSplitFade, gpuSpec.stFade)
        } else {
            GLES30.glUniform1i(ap.uHasSplitTone, 0)
        }
        if (gpuSpec != null && gpuSpec.hasColorGrade) {
            GLES30.glUniform1i(ap.uHasColorGrade, 1)
            GLES30.glUniform1f(ap.uGradeSat, gpuSpec.gradeSat)
            GLES30.glUniform1f(ap.uGradeContrast, gpuSpec.gradeContrast)
            GLES30.glUniform1f(ap.uGradeLift, gpuSpec.gradeLiftNorm)
            GLES30.glUniform3f(ap.uGradeBias, gpuSpec.gradeRBias, gpuSpec.gradeGBias, gpuSpec.gradeBBias)
        } else {
            GLES30.glUniform1i(ap.uHasColorGrade, 0)
        }

        GlUtil.drawUnitQuad(ap.aPos, ap.aUv)
        return dstFbo.texId
    }

    private fun applyMaskPass(
        srcTex: Int,
        w: Int,
        h: Int,
        maskJson: JSONObject,
        state: TimelineState,
        clip: JSONObject,
        tSec: Double,
        localSec: Double,
        clipDurSec: Double,
        boxWFrac: Double,
        boxHFrac: Double,
        clipRotDeg: Double,
    ): Int {
        val dst = if (srcTex == clipFboA.texId) clipFboB else clipFboA
        return applyAdjustLutMaskPass(srcTex, dst, w, h, JSONObject(), null, 0f, maskJson, state, clip, tSec, localSec, clipDurSec, boxWFrac, boxHFrac, clipRotDeg)
    }

    private fun applyChromaPass(srcTex: Int, dstFbo: FboTarget, p: JSONObject): Int {
        val rawColor = p.optLong("color", 0x00FF00FFL)
        val rgb = if (rawColor > 0xFFFFFFL) ((rawColor ushr 8) and 0xFFFFFFL).toInt() else (rawColor and 0xFFFFFFL).toInt()
        val tr = ((rgb ushr 16) and 0xFF) / 255f
        val tg = ((rgb ushr 8) and 0xFF) / 255f
        val tb = (rgb and 0xFF) / 255f
        val sim = (p.optDouble("similarity", 30.0) * 3.8 / 255.0).toFloat().coerceAtLeast(0.03f)
        val soft = (p.optDouble("softness", 10.0) * 2.8 / 255.0).toFloat().coerceAtLeast(0.008f)
        val spill = (p.optDouble("spill", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)

        dstFbo.bind()
        val cp = shaders.chromaKey
        cp.use()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glUniform1i(cp.uTex, 0)
        GLES30.glUniform3f(cp.uTargetRgb, tr, tg, tb)
        GLES30.glUniform1f(cp.uSimNorm, sim)
        GLES30.glUniform1f(cp.uSoftNorm, soft)
        GLES30.glUniform1f(cp.uSpill, spill)
        GlUtil.drawUnitQuad(cp.aPos, cp.aUv)
        return dstFbo.texId
    }

    private fun runBlurPasses(fboA: FboTarget, fboB: FboTarget, iterations: Int) {
        val bp = shaders.blur
        bp.use()
        val dx = 1.6f / fboA.width.coerceAtLeast(1)
        val dy = 1.6f / fboA.height.coerceAtLeast(1)
        for (pass in 0 until iterations) {
            fboB.bind()
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboA.texId)
            GLES30.glUniform1i(bp.uTex, 0)
            GLES30.glUniform2f(bp.uDir, dx, 0f)
            GlUtil.drawUnitQuad(bp.aPos, bp.aUv)

            fboA.bind()
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboB.texId)
            GLES30.glUniform1i(bp.uTex, 0)
            GLES30.glUniform2f(bp.uDir, 0f, dy)
            GlUtil.drawUnitQuad(bp.aPos, bp.aUv)
        }
    }

    private fun drawSimpleTex2D(texId: Int, bitmapFlipY: Boolean, alpha: Float) {
        val p = shaders.texBlit
        p.use()
        android.opengl.Matrix.setIdentityM(mvpMat, 0)
        setIdentityPersp()
        GLES30.glUniformMatrix4fv(p.uMvp, 1, false, mvpMat, 0)
        GLES30.glUniformMatrix3fv(p.uPersp, 1, false, perspMat, 0)
        GLES30.glUniform1f(p.uBitmapFlipY, if (bitmapFlipY) 1f else 0f)
        GLES30.glUniform1f(p.uFlipX, 0f)
        GLES30.glUniform1f(p.uFlipY, 0f)
        GLES30.glUniform4f(p.uCrop, 0f, 0f, 0f, 0f)
        GLES30.glUniform1f(p.uAlpha, alpha)
        GLES30.glUniform1f(p.uWipeProgress, 1.01f)
        GLES30.glUniform1i(p.uMirrorWrap, 0)
        GLES30.glUniform1f(p.uFlashWhite, 0f)
        GLES30.glUniform1f(p.uDarken, 0f)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glUniform1i(p.uTex, 0)
        GlUtil.drawUnitQuad(p.aPos, p.aUv)
    }

    private fun copyTexToFbo(srcTex: Int, dst: FboTarget, bitmapFlipY: Boolean) {
        dst.bind()
        GLES30.glDisable(GLES30.GL_BLEND)
        drawSimpleTex2D(srcTex, bitmapFlipY, 1f)
    }

    private fun uploadReframeUniforms(locHas: Int, locMat: Int, locBorder: Int, reframeMat: FloatArray?, reframeBorder: Int) {
        if (reframeMat != null && reframeMat.size >= 9) {
            for (c in 0 until 3) {
                for (r in 0 until 3) {
                    reframeMatColMajor[c * 3 + r] = reframeMat[r * 3 + c]
                }
            }
            GLES30.glUniform1i(locHas, 1)
            GLES30.glUniformMatrix3fv(locMat, 1, false, reframeMatColMajor, 0)
            GLES30.glUniform1i(locBorder, reframeBorder)
        } else {
            GLES30.glUniform1i(locHas, 0)
            GLES30.glUniform1i(locBorder, 0)
        }
    }

    private fun drawOesQuad(
        slot: GlVideoSlot,
        w: Int,
        h: Int,
        cx: Float,
        cy: Float,
        dw: Float,
        dh: Float,
        rotDeg: Float,
        flipH: Boolean,
        flipV: Boolean,
        cl: Float,
        ct: Float,
        cr: Float,
        cb: Float,
        alpha: Float,
        wipe: Float,
        mirror: Boolean,
        reframeMat: FloatArray? = null,
        reframeBorder: Int = 0,
    ) {
        val p = shaders.oesBlit
        p.use()
        setTransformMvp(w, h, cx, cy, dw, dh, rotDeg)
        setIdentityPersp()
        GLES30.glUniformMatrix4fv(p.uMvp, 1, false, mvpMat, 0)
        GLES30.glUniformMatrix3fv(p.uPersp, 1, false, perspMat, 0)
        GLES30.glUniformMatrix4fv(p.uTexMat, 1, false, slot.stMatrix, 0)
        GLES30.glUniform1f(p.uFlipX, if (flipH) 1f else 0f)
        GLES30.glUniform1f(p.uFlipY, if (flipV) 1f else 0f)
        val m = slot.stMatrix
        val rot = slot.source?.rotationDeg ?: 0
        val stUnrotated = m[0] > 0.5f && m[5] < -0.5f && abs(m[1]) < 0.1f && abs(m[4]) < 0.1f
        val manualRotRad = if (rot != 0 && stUnrotated) Math.toRadians(rot.toDouble()).toFloat() else 0f
        GLES30.glUniform1f(p.uManualRotRad, manualRotRad)
        GLES30.glUniform4f(p.uCrop, cl, ct, cr, cb)
        GLES30.glUniform1f(p.uAlpha, alpha)
        GLES30.glUniform1f(p.uWipeProgress, wipe)
        GLES30.glUniform1i(p.uMirrorWrap, if (mirror) 1 else 0)
        uploadReframeUniforms(p.uHasReframe, p.uReframeInvMat, p.uBorderMode, reframeMat, reframeBorder)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, slot.oesTexId)
        GLES30.glUniform1i(p.uTex, 0)
        GlUtil.drawUnitQuad(p.aPos, p.aUv)
    }

    private fun drawTexQuad(
        texId: Int,
        isBitmap: Boolean,
        w: Int,
        h: Int,
        cx: Float,
        cy: Float,
        dw: Float,
        dh: Float,
        rotDeg: Float,
        flipH: Boolean,
        flipV: Boolean,
        cl: Float,
        ct: Float,
        cr: Float,
        cb: Float,
        alpha: Float,
        wipe: Float,
        mirror: Boolean,
        flashWhite: Float = 0f,
        darken: Float = 0f,
        quad: FloatArray? = null,
        reframeMat: FloatArray? = null,
        reframeBorder: Int = 0,
    ) {
        val p = shaders.texBlit
        p.use()
        if (quad != null && quad.size >= 8) {
            setQuadPersp(quad)
        } else {
            setTransformMvp(w, h, cx, cy, dw, dh, rotDeg)
            setIdentityPersp()
        }
        GLES30.glUniformMatrix4fv(p.uMvp, 1, false, mvpMat, 0)
        GLES30.glUniformMatrix3fv(p.uPersp, 1, false, perspMat, 0)
        GLES30.glUniform1f(p.uBitmapFlipY, if (isBitmap) 1f else 0f)
        GLES30.glUniform1f(p.uFlipX, if (flipH) 1f else 0f)
        GLES30.glUniform1f(p.uFlipY, if (flipV) 1f else 0f)
        GLES30.glUniform4f(p.uCrop, cl, ct, cr, cb)
        GLES30.glUniform1f(p.uAlpha, alpha)
        GLES30.glUniform1f(p.uWipeProgress, wipe)
        GLES30.glUniform1i(p.uMirrorWrap, if (mirror) 1 else 0)
        GLES30.glUniform1f(p.uFlashWhite, flashWhite)
        GLES30.glUniform1f(p.uDarken, darken)
        uploadReframeUniforms(p.uHasReframe, p.uReframeInvMat, p.uBorderMode, reframeMat, reframeBorder)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glUniform1i(p.uTex, 0)
        GlUtil.drawUnitQuad(p.aPos, p.aUv)
    }

    /** Computes MVP transforming unit quad `[-1..1]` into top-down canvas `(cx, cy, dw, dh, rotDeg)` in GL NDC. */
    private fun setTransformMvp(w: Int, h: Int, cx: Float, cy: Float, dw: Float, dh: Float, rotDeg: Float) {
        val fw = w.toFloat().coerceAtLeast(1f)
        val fh = h.toFloat().coerceAtLeast(1f)
        val ndcCx = (cx / fw) * 2f - 1f
        val ndcCy = 1f - (cy / fh) * 2f
        val halfW = dw / fw
        val halfH = dh / fh
        android.opengl.Matrix.setIdentityM(mvpMat, 0)
        android.opengl.Matrix.translateM(mvpMat, 0, ndcCx, ndcCy, 0f)
        if (abs(rotDeg) > 0.01f) {
            // Convert screen-pixel rotation accurately under non-square NDC aspect ratio
            android.opengl.Matrix.scaleM(mvpMat, 0, 2f / fw, 2f / fh, 1f)
            android.opengl.Matrix.rotateM(mvpMat, 0, -rotDeg, 0f, 0f, 1f)
            android.opengl.Matrix.scaleM(mvpMat, 0, dw / 2f, dh / 2f, 1f)
        } else {
            android.opengl.Matrix.scaleM(mvpMat, 0, halfW, halfH, 1f)
        }
    }

    private fun setIdentityPersp() {
        perspMat[0] = 1f; perspMat[1] = 0f; perspMat[2] = 0f
        perspMat[3] = 0f; perspMat[4] = 1f; perspMat[5] = 0f
        perspMat[6] = 0f; perspMat[7] = 0f; perspMat[8] = 1f
    }

    private fun setQuadPersp(quad: FloatArray) {
        val sx = doubleArrayOf(-1.0, 1.0, 1.0, -1.0)
        val sy = doubleArrayOf(1.0, 1.0, -1.0, -1.0)
        val dx = doubleArrayOf(
            quad[0] * 2.0 - 1.0, quad[2] * 2.0 - 1.0,
            quad[4] * 2.0 - 1.0, quad[6] * 2.0 - 1.0,
        )
        val dy = doubleArrayOf(
            1.0 - quad[1] * 2.0, 1.0 - quad[3] * 2.0,
            1.0 - quad[5] * 2.0, 1.0 - quad[7] * 2.0,
        )
        val hMat = TrackingMath.solveHomographyNPoints(sx, sy, dx, dy, 4)
        if (hMat == null) {
            android.opengl.Matrix.setIdentityM(mvpMat, 0)
            setIdentityPersp()
            return
        }
        val sign = if (hMat[8] < 0.0) -1.0 else 1.0
        for (k in 0 until 4) {
            val z = sign * (hMat[6] * sx[k] + hMat[7] * sy[k] + hMat[8])
            if (!z.isFinite() || z <= 1e-4) {
                android.opengl.Matrix.setIdentityM(mvpMat, 0)
                setIdentityPersp()
                return
            }
        }
        android.opengl.Matrix.setIdentityM(mvpMat, 0)
        for (c in 0 until 3) {
            for (r in 0 until 3) {
                perspMat[c * 3 + r] = (sign * hMat[r * 3 + c]).toFloat()
            }
        }
    }

    private fun readTexViaFbo(texId: Int, w: Int, h: Int): Bitmap {
        PerfMonitor.recordReadbackFallback()
        readbackFbo.ensure(w, h)
        readbackFbo.bind()
        GLES30.glDisable(GLES30.GL_BLEND)
        drawSimpleTex2D(texId, bitmapFlipY = true, alpha = 1f)
        val bytes = w * h * 4
        var buf = readbackBuf
        if (buf == null || buf.capacity() < bytes) {
            buf = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
            readbackBuf = buf
        }
        buf.position(0)
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        buf.position(0)
        var bmp = scratchReadbackBmp
        if (bmp == null || bmp.isRecycled || bmp.width != w || bmp.height != h) {
            bmp?.takeIf { !it.isRecycled }?.recycle()
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            scratchReadbackBmp = bmp
        }
        bmp.copyPixelsFromBuffer(buf)
        return bmp
    }

    private fun getOrOpenVideoSlot(path: String, decodeWidth: Int): GlVideoSlot? {
        videoSlots[path]?.let { existing ->
            val src = existing.source
            if (!existing.openFailed && (src == null || !src.released)) return existing
            videoSlots.remove(path)?.releaseAsync()
        }
        while (videoSlots.size >= maxVideoSlots) {
            val eldest = videoSlots.entries.firstOrNull()?.key ?: break
            videoSlots.remove(eldest)?.releaseAsync()
        }
        val oesTex = GlUtil.createOesTexture()
        val st = SurfaceTexture(oesTex)
        val surf = Surface(st)
        val slot = GlVideoSlot(path, oesTex, st, surf)
        val source = try {
            VideoFrameSource.open(path, targetWidth = decodeWidth, surface = surf, allowMmrFallback = false)
        } catch (t: Throwable) {
            val ex = CapCraftDecode.classifyThrowable(t, stage = "gl-init")
            CapCraftDecode.logError(path, "gl-slot", ex.reason, ex.message.orEmpty(), t)
            slot.attachSource(null)
            slot.releaseBlocking()
            return null
        }
        slot.attachSource(source)
        videoSlots[path] = slot
        return slot
    }

    private fun getOrLoadImageTex(path: String, decodeWidth: Int): CachedTex? {
        if (path.isBlank()) return null
        val key = "$path|$decodeWidth"
        imageTexCache[key]?.let { return it }
        val bmp = MediaProbe.decodeFrame(path, 0L, decodeWidth) ?: return null
        val texId = uploadBitmap2DTracked(bmp)
        val entry = CachedTex(texId, bmp.width, bmp.height, key)
        imageTexCache[key] = entry
        while (imageTexCache.size > maxImageTextures) {
            val eldest = imageTexCache.entries.firstOrNull() ?: break
            GlUtil.deleteTexture(eldest.value.texId)
            imageTexCache.remove(eldest.key)
        }
        return entry
    }

    private fun getOrUploadCurveTex(p: JSONObject, r: FloatArray?, g: FloatArray?, b: FloatArray?, l: FloatArray?): Int {
        val key = listOf("luma", "red", "green", "blue").joinToString("|") { c ->
            (0 until 8).joinToString(",") { n -> if (p.has("$c.$n.x")) "${p.optDouble("$c.$n.x")}:${p.optDouble("$c.$n.y")}" else "" }
        }
        curveTexCache[key]?.let { return it }
        PerfMonitor.recordTexUpload(256L * 4L)
        val tex = GlUtil.uploadCurveLut2D(r, g, b, l)
        curveTexCache[key] = tex
        while (curveTexCache.size > maxCurveTextures) {
            val eldest = curveTexCache.entries.firstOrNull() ?: break
            GlUtil.deleteTexture(eldest.value)
            curveTexCache.remove(eldest.key)
        }
        return tex
    }

    private fun getOrUploadCubeLut(id: String): CachedCubeTex? {
        val (key, lut) = CubeLutCache.resolve(id) ?: return null
        cubeTexCache[key]?.let { return it }
        val s = lut.size.toLong()
        PerfMonitor.recordTexUpload(if (lut.is3D) s * s * s * 4L else s * 4L)
        val tex = GlUtil.uploadCubeLut(lut)
        val span = floatArrayOf(
            (lut.domainMax[0] - lut.domainMin[0]).let { if (it > 1e-5f) it else 1f },
            (lut.domainMax[1] - lut.domainMin[1]).let { if (it > 1e-5f) it else 1f },
            (lut.domainMax[2] - lut.domainMin[2]).let { if (it > 1e-5f) it else 1f },
        )
        val entry = CachedCubeTex(tex, lut.is3D, lut.size, lut.domainMin, span)
        cubeTexCache[key] = entry
        while (cubeTexCache.size > maxCubeTextures) {
            val eldest = cubeTexCache.entries.firstOrNull() ?: break
            GlUtil.deleteTexture(eldest.value.texId)
            cubeTexCache.remove(eldest.key)
        }
        return entry
    }

    private fun getOrRenderCustomMaskTex(clipId: String, ev: io.github.artcraftandroid.capcraft.core.EvaluatedMask, w: Int, h: Int): Int {
        val key = "$clipId|${ev.points?.toString()}|${ev.closed}|${ev.expansion}|${ev.feather}|$w|$h"
        maskTexCache[key]?.let { return it }
        var bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.save()
        c.translate((ev.xPct / 100.0 * w).toFloat(), (ev.yPct / 100.0 * h).toFloat())
        c.rotate(ev.rotDeg.toFloat())
        val path = MaskEngine.buildLocalMaskPath(ev, w.toFloat(), h.toFloat(), applyExpansion = true)
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL })
        if (abs(ev.expansion) > 0.5) {
            val expPx = (ev.expansion / 100.0 * min(w, h) * 0.18).toFloat()
            val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                strokeWidth = abs(expPx) * 2f
                if (expPx > 0f) color = Color.WHITE else {
                    color = Color.TRANSPARENT; xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                }
            }
            c.drawPath(path, sp)
        }
        c.restore()
        if (ev.feather > 0.8) {
            val rad = ((ev.feather / 100.0) * min(w, h) * 0.14).toFloat().coerceAtLeast(1f)
            val blurred = PixelEffects.blurBitmap(bmp, rad)
            if (blurred !== bmp) { bmp.recycle(); bmp = blurred }
        }
        val tex = uploadBitmap2DTracked(bmp)
        bmp.recycle()
        maskTexCache[key] = tex
        while (maskTexCache.size > maxMaskTextures) {
            val eldest = maskTexCache.entries.firstOrNull() ?: break
            GlUtil.deleteTexture(eldest.value)
            maskTexCache.remove(eldest.key)
        }
        return tex
    }

    private fun collectNearbyVideoPaths(state: TimelineState, tSec: Double, useProxies: Boolean, out: MutableSet<String>) {
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (state.clipKindOf(c) != "video") continue
            val start = c.optDouble("start", 0.0)
            val dur = c.optDouble("duration", 0.0)
            if (tSec in (start - 2.0)..(start + dur + 2.0)) {
                val raw = state.findMedia(c.optString("mediaId"))?.optString("path").orEmpty()
                if (raw.isNotEmpty()) {
                    out.add(if (useProxies) ProxyManager.resolvePlaybackPath(state.folder, raw) else raw)
                }
            }
        }
    }

    /** Pre-warms decoders on a background thread 1.0–1.5s ahead of a cut so cut boundaries never stutter. */
    private fun preloadUpcomingVideoSlot(state: TimelineState, tSec: Double, decodeWidth: Int, useProxies: Boolean) {
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (state.clipKindOf(c) != "video") continue
            val start = c.optDouble("start", 0.0)
            if (start <= tSec || start > tSec + 1.5) continue
            val mid = c.optString("mediaId")
            val media = state.findMedia(mid)
            val raw = media?.optString("path").orEmpty()
            if (raw.isEmpty()) continue
            val path = if (useProxies) ProxyManager.resolvePlaybackPath(state.folder, raw) else raw
            if (path in videoSlots || path in failedPreloadPaths) continue
            while (videoSlots.size >= maxVideoSlots) {
                val eldest = videoSlots.entries.firstOrNull()?.key ?: break
                videoSlots.remove(eldest)?.releaseAsync()
            }
            val oesTex = GlUtil.createOesTexture()
            val st = SurfaceTexture(oesTex)
            val surf = Surface(st)
            val slot = GlVideoSlot(path, oesTex, st, surf)
            videoSlots[path] = slot
            val mediaDur = media?.optDouble("duration", 0.0) ?: 0.0
            val srcAt = ClipTiming.sourceTimeUs(c, 0.0, mediaDur)
            prewarmExecutor.execute {
                val opened = try {
                    VideoFrameSource.open(path, targetWidth = decodeWidth, surface = surf, allowMmrFallback = false).also {
                        it.primeSurfaceAt(srcAt)
                    }
                } catch (t: Throwable) {
                    failedPreloadPaths.add(path)
                    null
                }
                slot.attachSource(opened)
            }
            return
        }
    }

    private fun pruneInactiveVideoSlots(activePaths: Set<String>) {
        if (videoSlots.isEmpty()) return
        val it = videoSlots.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.key !in activePaths) {
                val slot = entry.value
                it.remove()
                slot.releaseAsync()
            }
        }
    }

    private fun blendModeIndex(blend: String): Int = when (blend) {
        "screen" -> 1
        "multiply", "linearBurn" -> 2
        "overlay" -> 3
        "darken" -> 4
        "lighten" -> 5
        "add" -> 6
        else -> 0
    }

    private fun Compositor_evalTransform(state: TimelineState, c: JSONObject, frac: Double) =
        io.github.artcraftandroid.capcraft.core.TimelineState.evalClipTransform(state, c, frac)

    fun release() {
        videoSlots.values.forEach { it.releaseBlocking() }
        videoSlots.clear()
        imageTexCache.values.forEach { GlUtil.deleteTexture(it.texId) }
        imageTexCache.clear()
        curveTexCache.values.forEach { GlUtil.deleteTexture(it) }
        curveTexCache.clear()
        cubeTexCache.values.forEach { GlUtil.deleteTexture(it.texId) }
        cubeTexCache.clear()
        maskTexCache.values.forEach { GlUtil.deleteTexture(it) }
        maskTexCache.clear()
        overlayTexCache.values.forEach { GlUtil.deleteTexture(it.texId) }
        overlayTexCache.clear()
        GlUtil.deleteTexture(dummy1x1Tex)
        GlUtil.deleteTexture(dummy3DTex)
        GlUtil.deleteTexture(scratchCpuTex)
        scratchReadbackBmp?.takeIf { !it.isRecycled }?.recycle()
        scratchReadbackBmp = null
        failedPreloadPaths.clear()
        mainFbo.release()
        mainBlendFbo.release()
        clipFboA.release()
        clipFboB.release()
        blurFboA.release()
        blurFboB.release()
        readbackFbo.release()
        if (gpuTimerSupported == true) {
            runCatching { GLES30.glDeleteQueries(gpuQueryIds.size, gpuQueryIds, 0) }
        }
        shaders.release()
        runCatching { stThread.quitSafely() }
        runCatching { prewarmExecutor.shutdownNow() }
        runCatching { releaseExecutor.shutdownNow() }
    }

    private companion object {
        private const val GL_TIME_ELAPSED_EXT = 0x88BF
    }
}
