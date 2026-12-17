package io.github.artcraftandroid.capcraft.core

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Process
import io.github.artcraftandroid.capcraft.BuildConfig
import io.github.artcraftandroid.capcraft.playback.CodecSelectorUtil
import io.github.artcraftandroid.capcraft.playback.DecoderBudgetUtil
import io.github.artcraftandroid.capcraft.playback.DeviceProfileStore
import io.github.artcraftandroid.capcraft.playback.ExoVideoLayerPool
import io.github.artcraftandroid.capcraft.playback.PipelineMode
import io.github.artcraftandroid.capcraft.playback.PriorityMediaCodecSelector
import io.github.artcraftandroid.capcraft.playback.gl.Egl14Surface
import io.github.artcraftandroid.capcraft.playback.gl.Gl20Fbo
import io.github.artcraftandroid.capcraft.playback.gl.Gl20Util
import io.github.artcraftandroid.capcraft.playback.gl.PlaybackGlRenderer
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class BenchmarkMode(val title: String) {
    FULL_30S("Flarecut 30s Playback Benchmark"),
    DECODE_ONLY_10S("Flarecut 10s Decode-Only Benchmark"),
    RENDER_ONLY_10S("Flarecut 10s Render-Only Benchmark"),
}

internal data class BenchmarkResult(
    val title: String = BenchmarkMode.FULL_30S.title,
    val avgFps: Float,
    val p50FrameMs: Float,
    val p95FrameMs: Float,
    val droppedFrames: Int,
    val presentedFrames: Int,
    val decodeMs: Float,
    val compositeMs: Float,
    val presentMs: Float,
    val gcDelta: Long,
    val gcTotal: Long,
    val peakMemoryMb: Float,
    val activeTier: String,
    val compositor: String,
    val decoder: String,
    val buildType: String,
    val durationSec: Float,
    val soc: String = PerfMonitor.socLabel(),
    val asyncMode: Boolean = PerfMonitor.asyncMode,
    val decodeInputWaitMs: Float = 0f,
    val decodeOutputWaitMs: Float = 0f,
    val pacingWaitMs: Float = 0f,
    val updateTexImageMs: Float = 0f,
    val glDrawMs: Float = 0f,
    val swapMs: Float = 0f,
    val gpuMs: Float = -1f,
    val texUploadsPerFrame: Float = 0f,
    val texUploadKbPerFrame: Float = 0f,
    val readbackFallbacks: Int = 0,
    val integrityChecks: Int = 0,
    val integrityMismatches: Int = 0,
    val integrityMaxMae: Float = 0f,
    val notes: String = "",
) {
    fun formatReport(): String = buildString {
        appendLine(title)
        appendLine("-------------------------------")
        appendLine("Build / SoC    : $buildType | $soc")
        appendLine("Compositor     : $compositor${if (asyncMode) " (async)" else ""}")
        appendLine("Decoder        : $decoder")
        appendLine("Active tier    : $activeTier")
        appendLine("Duration       : ${"%.1f".format(durationSec)} s")
        appendLine("Average FPS    : ${"%.2f".format(avgFps)}")
        appendLine("p50 / p95 ms   : ${"%.2f".format(p50FrameMs)} / ${"%.2f".format(p95FrameMs)} ms")
        appendLine("Presented / Drp: $presentedFrames / $droppedFrames dropped")
        appendLine("Decode avg     : ${"%.2f".format(decodeMs)} ms (in ${"%.2f".format(decodeInputWaitMs)}, out ${"%.2f".format(decodeOutputWaitMs)})")
        appendLine("UpdateTex/Pace : ${"%.2f".format(updateTexImageMs)} / ${"%.2f".format(pacingWaitMs)} ms")
        appendLine("GLDraw / Swap  : ${"%.2f".format(glDrawMs)} / ${"%.2f".format(swapMs)} ms${if (gpuMs >= 0f) " (GPU ${"%.2f".format(gpuMs)})" else ""}")
        appendLine("Composite / Prs: ${"%.2f".format(compositeMs)} / ${"%.2f".format(presentMs)} ms")
        appendLine("TexUploads/frm : ${"%.2f".format(texUploadsPerFrame)} (${"%.1f".format(texUploadKbPerFrame)} KB)")
        appendLine("Readbacks      : $readbackFallbacks")
        if (integrityChecks > 0) {
            val passed = (integrityChecks - integrityMismatches).coerceAtLeast(0)
            appendLine("Integrity chk  : $passed/$integrityChecks ok (mismatch $integrityMismatches, maxMAE ${"%.1f".format(integrityMaxMae)})")
        }
        appendLine("GC count       : +$gcDelta (total $gcTotal)")
        appendLine("Peak memory    : ${"%.1f".format(peakMemoryMb)} MB")
        if (notes.isNotBlank()) appendLine("Notes          : $notes")
    }
}

internal object DeveloperBenchmark {
    private const val BENCH_DUR_SEC = 30.0
    private const val ISOLATED_DUR_SEC = 10.0
    private const val CLIP_DUR_SEC = 6
    private const val CLIP_FPS = 30
    private const val WIDTH = 1080
    private const val HEIGHT = 1920

    fun runMode(
        context: Context,
        mode: BenchmarkMode,
        shouldCancel: () -> Boolean,
        onProgress: (Float, String) -> Unit,
    ): BenchmarkResult = when (mode) {
        BenchmarkMode.FULL_30S -> run(context, shouldCancel, onProgress)
        BenchmarkMode.DECODE_ONLY_10S -> runDecodeOnly(context, shouldCancel, onProgress)
        BenchmarkMode.RENDER_ONLY_10S -> runRenderOnly(context, shouldCancel, onProgress)
    }

    fun run(
        context: Context,
        shouldCancel: () -> Boolean,
        onProgress: (Float, String) -> Unit,
    ): BenchmarkResult {
        onProgress(0.02f, "Preparing 1080p test media...")
        val benchRoot = File(context.cacheDir, "benchmark_1080p").apply { mkdirs() }
        val videoFile = File(benchRoot, "bench_1080p.mp4")
        val overlayFile = File(benchRoot, "bench_overlay.png")
        val projDir = File(benchRoot, "bench_project").apply {
            deleteRecursively()
            mkdirs()
        }

        if (!videoFile.isFile || videoFile.length() < 16_384L) {
            generate1080pClip(videoFile, shouldCancel)
        }
        if (shouldCancel()) throw MobileException.Failed("Benchmark cancelled")
        if (!overlayFile.isFile || overlayFile.length() < 512L) {
            generateOverlayPng(overlayFile)
        }

        val session = prepareBenchmarkProject(projDir, videoFile, overlayFile)
        val override = DeviceProfileStore.getPipelineOverride(context)
        val swOnly = override == PipelineMode.P2_EXO_SW
        val useMmr = override == PipelineMode.P3_MMR_CANVAS
        val targetTier = PreviewTier.AUTO
        PerfMonitor.activeTierLabel = targetTier.label

        val glThread = android.os.HandlerThread("bench-gl", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val glHandler = android.os.Handler(glThread.looper)

        var egl: Egl14Surface? = null
        var fbo: Gl20Fbo? = null
        var glRenderer: PlaybackGlRenderer? = null
        var exoPool: ExoVideoLayerPool? = null
        val decoderName = AtomicReference("-")
        val integrityMmr = if (!useMmr) {
            runCatching {
                android.media.MediaMetadataRetriever().apply { setDataSource(videoFile.absolutePath) }
            }.getOrNull()
        } else null

        try {
            if (!useMmr) {
                val initErr = AtomicReference<Throwable?>(null)
                val initLatch = CountDownLatch(1)
                glHandler.post {
                    runCatching {
                        val e = Egl14Surface().also { it.initContext() }
                        val caps = e.capabilities ?: error("missing GL capabilities")
                        val r = PlaybackGlRenderer(caps)
                        val pool = ExoVideoLayerPool(
                            context = context.applicationContext,
                            softwareOnly = swOnly,
                            maxConcurrentDecoders = DecoderBudgetUtil.queryMaxInstances(context),
                            onFrameUpdated = {},
                            onFirstFrameReady = {},
                            onDecoderChanged = { dec -> decoderName.set(dec) },
                            onNotice = {},
                            onFatalError = { _, _ -> },
                        )
                        pool.onGlContextReady()
                        session.withState { st ->
                            pool.prepareForTimeline(st, 0L, useProxies = false, emptyMap(), playing = true)
                            pool.setPlaying(true, 0L)
                        }
                        egl = e
                        glRenderer = r
                        fbo = Gl20Fbo().apply { ensure(WIDTH, HEIGHT) }
                        exoPool = pool
                    }.onFailure { initErr.set(it) }
                    initLatch.countDown()
                }
                initLatch.await(3000L, TimeUnit.MILLISECONDS)
                initErr.get()?.let { throw it }
                PerfMonitor.backend = if (swOnly) PipelineMode.P2_EXO_SW.shortLabel else PipelineMode.P1_EXO_HW.shortLabel
                PerfMonitor.asyncMode = true
            } else {
                PerfMonitor.backend = PipelineMode.P3_MMR_CANVAS.shortLabel
                PerfMonitor.asyncMode = false
            }

            // Wait briefly for first decoded frame & warm shaders
            Thread.sleep(150L)
            for (i in 0 until 3) {
                if (shouldCancel()) throw MobileException.Failed("Benchmark cancelled")
                val warmUs = i * 33_333L
                if (!useMmr) {
                    val latch = CountDownLatch(1)
                    glHandler.post {
                        val e = egl ?: return@post latch.countDown()
                        val r = glRenderer ?: return@post latch.countDown()
                        val f = fbo ?: return@post latch.countDown()
                        val p = exoPool ?: return@post latch.countDown()
                        e.makeOffscreenCurrent()
                        f.ensure(WIDTH, HEIGHT)
                        session.withState { st ->
                            r.renderFrame(st, warmUs, WIDTH, HEIGHT, Motion.PLAYING, targetTier, false, null, f.fboId) { clip, path, _, _, _, _, _ ->
                                p.resolveOnGlThread(clip, path)
                            }
                        }
                        latch.countDown()
                    }
                    latch.await(1500L, TimeUnit.MILLISECONDS)
                } else {
                    session.withState { st ->
                        Compositor.renderFrame(st, warmUs, WIDTH, HEIGHT, Motion.PLAYING, tier = targetTier, useProxies = false)
                    }
                }
            }

            PerfMonitor.resetPeakMemory()
            PerfMonitor.resetPlaybackStats(resetSmoothMode = true)
            val gcStart = PerfMonitor.readGcCount()
            val benchTotalNs = (BENCH_DUR_SEC * 1_000_000_000L).toLong()
            val frameStepUs = 33_333L
            val startWallNs = System.nanoTime()
            var pausedCheckNs = 0L
            var lastShownFrame = -1L
            var droppedTotal = 0
            var integrityChecks = 0
            var integrityMismatches = 0
            var integrityMaxMae = 0f

            while (true) {
                if (shouldCancel()) throw MobileException.Failed("Benchmark cancelled")
                val nowNs = System.nanoTime()
                val elapsedNs = (nowNs - startWallNs - pausedCheckNs).coerceAtLeast(0L)
                if (elapsedNs >= benchTotalNs) break

                val frac = (elapsedNs.toFloat() / benchTotalNs).coerceIn(0f, 1f)
                onProgress(0.05f + frac * 0.95f, "Playing 1080p test project (${(elapsedNs / 1_000_000_000L)}s / 30s)...")

                val targetUs = (elapsedNs / 1000L).coerceAtMost((BENCH_DUR_SEC * 1_000_000L).toLong() - 1L)
                val targetFrame = targetUs / frameStepUs
                if (targetFrame == lastShownFrame) {
                    val waitMs = (((lastShownFrame + 1) * frameStepUs * 1000L) - elapsedNs) / 1_000_000L
                    if (waitMs > 1L) Thread.sleep(waitMs.coerceAtMost(8L))
                    continue
                }
                if (lastShownFrame >= 0L && targetFrame > lastShownFrame + 1L) {
                    val missed = (targetFrame - lastShownFrame - 1L).toInt()
                    droppedTotal += missed
                    PerfMonitor.recordDroppedFrames(missed)
                }

                val activeTier = PerfMonitor.effectiveTier(targetTier)
                PerfMonitor.activeTierLabel = if (PerfMonitor.smoothModeActive) "${activeTier.label} (Smooth)" else activeTier.label

                if (!useMmr) {
                    val latch = CountDownLatch(1)
                    glHandler.post {
                        val e = egl
                        val r = glRenderer
                        val f = fbo
                        val p = exoPool
                        if (e != null && r != null && f != null && p != null) {
                            e.makeOffscreenCurrent()
                            f.ensure(WIDTH, HEIGHT)
                            session.withState { st ->
                                p.prepareForTimeline(st, targetUs, false, emptyMap(), playing = true)
                                p.syncAudioVideoDrift(targetUs, frameStepUs)
                                val p0 = System.nanoTime()
                                r.renderFrame(st, targetUs, WIDTH, HEIGHT, Motion.PLAYING, activeTier, false, null, f.fboId) { clip, path, _, _, _, _, _ ->
                                    p.resolveOnGlThread(clip, path)
                                }
                                android.opengl.GLES20.glFlush()
                                PerfMonitor.recordPresent((System.nanoTime() - p0) / 1_000_000f)
                            }
                        }
                        latch.countDown()
                    }
                    latch.await(1500L, TimeUnit.MILLISECONDS)
                } else {
                    session.withState { st ->
                        val p0 = System.nanoTime()
                        Compositor.renderFrame(st, targetUs, WIDTH, HEIGHT, Motion.PLAYING, tier = activeTier, useProxies = false)
                        PerfMonitor.recordPresent((System.nanoTime() - p0) / 1_000_000f)
                    }
                }
                PerfMonitor.recordPresentedFrame()
                lastShownFrame = targetFrame

                val presentedNow = PerfMonitor.presentedFramesCount()
                if (!useMmr && integrityMmr != null && presentedNow % 30 == 1 && integrityChecks < 30) {
                    val chkStart = System.nanoTime()
                    val glBmpRef = AtomicReference<android.graphics.Bitmap?>(null)
                    val rbLatch = CountDownLatch(1)
                    glHandler.post {
                        val r = glRenderer
                        val f = fbo
                        if (r != null && f != null) {
                            glBmpRef.set(r.readbackTexToBitmap(f.texId, 96, 170))
                        }
                        rbLatch.countDown()
                    }
                    rbLatch.await(400L, TimeUnit.MILLISECONDS)
                    val sample = verifyFrameIntegrity(glBmpRef.get(), integrityMmr, targetUs)
                    integrityChecks++
                    if (!sample.matched) integrityMismatches++
                    if (sample.mae > integrityMaxMae) integrityMaxMae = sample.mae
                    pausedCheckNs += (System.nanoTime() - chkStart).coerceAtLeast(0L)
                }
            }

            val actualSec = ((System.nanoTime() - startWallNs - pausedCheckNs) / 1_000_000_000f).coerceAtLeast(1f)
            val snap = PerfMonitor.snapshot()
            val gcEnd = PerfMonitor.readGcCount()
            val presented = PerfMonitor.presentedFramesCount().coerceAtLeast(1)
            return BenchmarkResult(
                title = BenchmarkMode.FULL_30S.title,
                avgFps = presented / actualSec,
                p50FrameMs = snap.p50FrameMs,
                p95FrameMs = snap.p95FrameMs,
                droppedFrames = max(droppedTotal, snap.droppedFrames),
                presentedFrames = presented,
                decodeMs = PerfMonitor.meanDecodeMs(),
                compositeMs = PerfMonitor.meanCompositeMs(),
                presentMs = PerfMonitor.meanPresentMs(),
                gcDelta = (gcEnd - gcStart).coerceAtLeast(0L),
                gcTotal = gcEnd,
                peakMemoryMb = snap.peakMemoryMb,
                activeTier = snap.activeTier,
                compositor = snap.backend,
                decoder = decoderName.get().takeIf { it != "-" } ?: snap.lastDecoder,
                buildType = BuildConfig.BUILD_TYPE,
                durationSec = actualSec,
                soc = snap.soc,
                asyncMode = snap.asyncMode,
                decodeInputWaitMs = PerfMonitor.meanDecodeInputWaitMs(),
                decodeOutputWaitMs = PerfMonitor.meanDecodeOutputWaitMs(),
                pacingWaitMs = PerfMonitor.meanPacingWaitMs(),
                updateTexImageMs = PerfMonitor.meanUpdateTexImageMs(),
                glDrawMs = PerfMonitor.meanGlDrawMs(),
                swapMs = PerfMonitor.meanSwapMs(),
                gpuMs = snap.gpuMs,
                texUploadsPerFrame = PerfMonitor.meanTexUploadsPerFrame(),
                texUploadKbPerFrame = PerfMonitor.meanTexUploadKbPerFrame(),
                readbackFallbacks = PerfMonitor.readbackFallbacksCount(),
                integrityChecks = integrityChecks,
                integrityMismatches = integrityMismatches,
                integrityMaxMae = integrityMaxMae,
            )
        } finally {
            runCatching { integrityMmr?.release() }
            val relLatch = CountDownLatch(1)
            glHandler.post {
                runCatching { exoPool?.onGlContextLost() }
                runCatching { fbo?.release() }
                runCatching { glRenderer?.release() }
                runCatching { egl?.release() }
                relLatch.countDown()
            }
            runCatching { relLatch.await(800L, TimeUnit.MILLISECONDS) }
            runCatching { exoPool?.release() }
            runCatching { glThread.quitSafely() }
            runCatching { session.destroy() }
            projDir.deleteRecursively()
        }
    }

    /** Isolates raw Media3 ExoPlayer -> OES SurfaceTexture decode throughput for 10s (zero GL composition/effects). */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun runDecodeOnly(
        context: Context,
        shouldCancel: () -> Boolean,
        onProgress: (Float, String) -> Unit,
    ): BenchmarkResult {
        onProgress(0.02f, "Preparing 1080p decode clip...")
        val benchRoot = File(context.cacheDir, "benchmark_1080p").apply { mkdirs() }
        val videoFile = File(benchRoot, "bench_1080p.mp4")
        if (!videoFile.isFile || videoFile.length() < 16_384L) {
            generate1080pClip(videoFile, shouldCancel)
        }
        if (shouldCancel()) throw MobileException.Failed("Benchmark cancelled")

        val glThread = android.os.HandlerThread("bench-decode-gl", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val exoThread = android.os.HandlerThread("bench-decode-exo", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val glHandler = android.os.Handler(glThread.looper)
        val exoHandler = android.os.Handler(exoThread.looper)

        var egl: Egl14Surface? = null
        var oesTex = 0
        var st: android.graphics.SurfaceTexture? = null
        var surf: android.view.Surface? = null
        var player: androidx.media3.exoplayer.ExoPlayer? = null
        val decoderName = AtomicReference("-")
        val frameReady = AtomicBoolean(false)

        try {
            val setupLatch = CountDownLatch(1)
            glHandler.post {
                val e = Egl14Surface().also { it.initContext() }
                val tex = Gl20Util.createOesTexture()
                val texSurf = android.graphics.SurfaceTexture(tex).apply {
                    setDefaultBufferSize(WIDTH, HEIGHT)
                    setOnFrameAvailableListener({ frameReady.set(true) }, glHandler)
                }
                egl = e
                oesTex = tex
                st = texSurf
                surf = android.view.Surface(texSurf)
                setupLatch.countDown()
            }
            setupLatch.await(1500L, TimeUnit.MILLISECONDS)

            val exoLatch = CountDownLatch(1)
            exoHandler.post {
                val rf = androidx.media3.exoplayer.DefaultRenderersFactory(context)
                    .setEnableDecoderFallback(true)
                    .setMediaCodecSelector(PriorityMediaCodecSelector(preferHardware = true, softwareOnly = false))
                val p = androidx.media3.exoplayer.ExoPlayer.Builder(context, rf)
                    .setLooper(exoThread.looper)
                    .build()
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, true)
                    .build()
                p.volume = 0f
                p.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
                p.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                    override fun onVideoDecoderInitialized(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        name: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        decoderName.set(name)
                        PerfMonitor.lastDecoder = name
                        PerfMonitor.recordDecode(initializationDurationMs.toFloat())
                    }
                })
                surf?.let { p.setVideoSurface(it) }
                p.setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(videoFile)))
                p.prepare()
                p.playWhenReady = true
                player = p
                exoLatch.countDown()
            }
            exoLatch.await(1500L, TimeUnit.MILLISECONDS)

            PerfMonitor.backend = "Media3-DecodeOnly"
            PerfMonitor.activeTierLabel = "1080p"
            PerfMonitor.asyncMode = true
            PerfMonitor.resetPeakMemory()
            PerfMonitor.resetPlaybackStats(resetSmoothMode = true)
            val gcStart = PerfMonitor.readGcCount()
            val benchTotalNs = (ISOLATED_DUR_SEC * 1_000_000_000L).toLong()
            val startWallNs = System.nanoTime()

            while (true) {
                if (shouldCancel()) throw MobileException.Failed("Benchmark cancelled")
                val elapsedNs = System.nanoTime() - startWallNs
                if (elapsedNs >= benchTotalNs) break
                val frac = (elapsedNs.toFloat() / benchTotalNs).coerceIn(0f, 1f)
                onProgress(0.05f + frac * 0.95f, "Decoding 1080p frames (${(elapsedNs / 1_000_000_000L)}s / 10s)...")

                if (frameReady.compareAndSet(true, false)) {
                    val uLatch = CountDownLatch(1)
                    glHandler.post {
                        val u0 = System.nanoTime()
                        runCatching { st?.updateTexImage() }
                        val ms = (System.nanoTime() - u0) / 1_000_000f
                        PerfMonitor.recordUpdateTexImage(ms)
                        PerfMonitor.recordPresent(ms)
                        PerfMonitor.recordPresentedFrame()
                        uLatch.countDown()
                    }
                    uLatch.await(100L, TimeUnit.MILLISECONDS)
                } else {
                    Thread.sleep(4L)
                }
            }

            val actualSec = ((System.nanoTime() - startWallNs) / 1_000_000_000f).coerceAtLeast(1f)
            val snap = PerfMonitor.snapshot()
            val gcEnd = PerfMonitor.readGcCount()
            val presented = PerfMonitor.presentedFramesCount().coerceAtLeast(1)
            return BenchmarkResult(
                title = BenchmarkMode.DECODE_ONLY_10S.title,
                avgFps = presented / actualSec,
                p50FrameMs = snap.p50FrameMs,
                p95FrameMs = snap.p95FrameMs,
                droppedFrames = snap.droppedFrames,
                presentedFrames = presented,
                decodeMs = PerfMonitor.meanDecodeMs(),
                compositeMs = 0f,
                presentMs = PerfMonitor.meanPresentMs(),
                gcDelta = (gcEnd - gcStart).coerceAtLeast(0L),
                gcTotal = gcEnd,
                peakMemoryMb = snap.peakMemoryMb,
                activeTier = snap.activeTier,
                compositor = snap.backend,
                decoder = decoderName.get(),
                buildType = BuildConfig.BUILD_TYPE,
                durationSec = actualSec,
                soc = snap.soc,
                asyncMode = true,
                updateTexImageMs = PerfMonitor.meanUpdateTexImageMs(),
                notes = "Media3 ExoPlayer -> OES SurfaceTexture continuous decode",
            )
        } finally {
            val eRel = CountDownLatch(1)
            exoHandler.post {
                runCatching { player?.release() }
                player = null
                eRel.countDown()
            }
            runCatching { eRel.await(500L, TimeUnit.MILLISECONDS) }
            val gRel = CountDownLatch(1)
            glHandler.post {
                runCatching { st?.setOnFrameAvailableListener(null) }
                runCatching { surf?.release() }
                runCatching { st?.release() }
                if (oesTex != 0) runCatching { Gl20Util.deleteTexture(oesTex) }
                runCatching { egl?.release() }
                gRel.countDown()
            }
            runCatching { gRel.await(500L, TimeUnit.MILLISECONDS) }
            runCatching { exoThread.quitSafely() }
            runCatching { glThread.quitSafely() }
        }
    }

    /** Isolates pure GLES2 composition + shader grading + overlay + text throughput for 10s (zero per-frame decode). */
    fun runRenderOnly(
        context: Context,
        shouldCancel: () -> Boolean,
        onProgress: (Float, String) -> Unit,
    ): BenchmarkResult {
        onProgress(0.02f, "Preparing 1080p render scene...")
        val benchRoot = File(context.cacheDir, "benchmark_1080p").apply { mkdirs() }
        val videoFile = File(benchRoot, "bench_1080p.mp4")
        val overlayFile = File(benchRoot, "bench_overlay.png")
        val projDir = File(benchRoot, "bench_project_render").apply {
            deleteRecursively()
            mkdirs()
        }
        if (!videoFile.isFile || videoFile.length() < 16_384L) {
            generate1080pClip(videoFile, shouldCancel)
        }
        if (shouldCancel()) throw MobileException.Failed("Benchmark cancelled")
        if (!overlayFile.isFile || overlayFile.length() < 512L) {
            generateOverlayPng(overlayFile)
        }

        val session = prepareBenchmarkProject(projDir, videoFile, overlayFile)
        val glThread = android.os.HandlerThread("bench-render-gl", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val glHandler = android.os.Handler(glThread.looper)

        var egl: Egl14Surface? = null
        var fbo: Gl20Fbo? = null
        var glRenderer: PlaybackGlRenderer? = null
        var exoPool: ExoVideoLayerPool? = null
        val decoderName = AtomicReference("-")

        try {
            val initLatch = CountDownLatch(1)
            glHandler.post {
                val e = Egl14Surface().also { it.initContext() }
                val caps = e.capabilities ?: error("missing GL capabilities")
                val r = PlaybackGlRenderer(caps)
                val pool = ExoVideoLayerPool(
                    context = context.applicationContext,
                    softwareOnly = false,
                    maxConcurrentDecoders = DecoderBudgetUtil.queryMaxInstances(context),
                    onFrameUpdated = {},
                    onFirstFrameReady = {},
                    onDecoderChanged = { dec -> decoderName.set(dec) },
                    onNotice = {},
                    onFatalError = { _, _ -> },
                )
                pool.onGlContextReady()
                session.withState { st ->
                    pool.prepareForTimeline(st, 0L, useProxies = false, emptyMap(), playing = false)
                }
                egl = e
                glRenderer = r
                fbo = Gl20Fbo().apply { ensure(WIDTH, HEIGHT) }
                exoPool = pool
                initLatch.countDown()
            }
            initLatch.await(2000L, TimeUnit.MILLISECONDS)
            Thread.sleep(150L)

            PerfMonitor.backend = "GLES2-RenderOnly"
            PerfMonitor.activeTierLabel = PreviewTier.P480.label
            PerfMonitor.asyncMode = false

            // Warm 3 frames at t=0
            val warmLatch = CountDownLatch(1)
            glHandler.post {
                val e = egl ?: return@post warmLatch.countDown()
                val r = glRenderer ?: return@post warmLatch.countDown()
                val f = fbo ?: return@post warmLatch.countDown()
                val p = exoPool ?: return@post warmLatch.countDown()
                e.makeOffscreenCurrent()
                f.ensure(WIDTH, HEIGHT)
                session.withState { st ->
                    for (i in 0 until 3) {
                        r.renderFrame(st, 0L, WIDTH, HEIGHT, Motion.PLAYING, PreviewTier.P480, false, null, f.fboId) { clip, path, _, _, _, _, _ ->
                            p.resolveOnGlThread(clip, path)
                        }
                    }
                }
                warmLatch.countDown()
            }
            warmLatch.await(2000L, TimeUnit.MILLISECONDS)

            PerfMonitor.resetPeakMemory()
            PerfMonitor.resetPlaybackStats(resetSmoothMode = true)
            val gcStart = PerfMonitor.readGcCount()
            val benchTotalNs = (ISOLATED_DUR_SEC * 1_000_000_000L).toLong()
            val startWallNs = System.nanoTime()

            while (true) {
                if (shouldCancel()) throw MobileException.Failed("Benchmark cancelled")
                val elapsedNs = System.nanoTime() - startWallNs
                if (elapsedNs >= benchTotalNs) break
                val frac = (elapsedNs.toFloat() / benchTotalNs).coerceIn(0f, 1f)
                onProgress(0.05f + frac * 0.95f, "Rendering GLES2 scene (${(elapsedNs / 1_000_000_000L)}s / 10s)...")

                val latch = CountDownLatch(1)
                glHandler.post {
                    val e = egl
                    val r = glRenderer
                    val f = fbo
                    val p = exoPool
                    if (e != null && r != null && f != null && p != null) {
                        e.makeOffscreenCurrent()
                        f.ensure(WIDTH, HEIGHT)
                        val p0 = System.nanoTime()
                        session.withState { st ->
                            r.renderFrame(st, 0L, WIDTH, HEIGHT, Motion.PLAYING, PreviewTier.P480, false, null, f.fboId) { clip, path, _, _, _, _, _ ->
                                p.resolveOnGlThread(clip, path)
                            }
                        }
                        android.opengl.GLES20.glFlush()
                        PerfMonitor.recordPresent((System.nanoTime() - p0) / 1_000_000f)
                        PerfMonitor.recordPresentedFrame()
                    }
                    latch.countDown()
                }
                latch.await(500L, TimeUnit.MILLISECONDS)
            }

            val actualSec = ((System.nanoTime() - startWallNs) / 1_000_000_000f).coerceAtLeast(1f)
            val snap = PerfMonitor.snapshot()
            val gcEnd = PerfMonitor.readGcCount()
            val presented = PerfMonitor.presentedFramesCount().coerceAtLeast(1)
            return BenchmarkResult(
                title = BenchmarkMode.RENDER_ONLY_10S.title,
                avgFps = presented / actualSec,
                p50FrameMs = snap.p50FrameMs,
                p95FrameMs = snap.p95FrameMs,
                droppedFrames = 0,
                presentedFrames = presented,
                decodeMs = PerfMonitor.meanDecodeMs(),
                compositeMs = PerfMonitor.meanCompositeMs(),
                presentMs = PerfMonitor.meanPresentMs(),
                gcDelta = (gcEnd - gcStart).coerceAtLeast(0L),
                gcTotal = gcEnd,
                peakMemoryMb = snap.peakMemoryMb,
                activeTier = PreviewTier.P480.label,
                compositor = snap.backend,
                decoder = decoderName.get(),
                buildType = BuildConfig.BUILD_TYPE,
                durationSec = actualSec,
                soc = snap.soc,
                asyncMode = false,
                updateTexImageMs = PerfMonitor.meanUpdateTexImageMs(),
                glDrawMs = PerfMonitor.meanGlDrawMs(),
                swapMs = PerfMonitor.meanSwapMs(),
                gpuMs = snap.gpuMs,
                texUploadsPerFrame = PerfMonitor.meanTexUploadsPerFrame(),
                texUploadKbPerFrame = PerfMonitor.meanTexUploadKbPerFrame(),
                readbackFallbacks = PerfMonitor.readbackFallbacksCount(),
                notes = "Resident OES frame + GLES2 ESSL100 preset filter + overlay + text (unthrottled)",
            )
        } finally {
            val relLatch = CountDownLatch(1)
            glHandler.post {
                runCatching { exoPool?.onGlContextLost() }
                runCatching { fbo?.release() }
                runCatching { glRenderer?.release() }
                runCatching { egl?.release() }
                relLatch.countDown()
            }
            runCatching { relLatch.await(800L, TimeUnit.MILLISECONDS) }
            runCatching { exoPool?.release() }
            runCatching { glThread.quitSafely() }
            runCatching { session.destroy() }
            projDir.deleteRecursively()
        }
    }

    private data class IntegritySample(val matched: Boolean, val mae: Float)

    private fun verifyFrameIntegrity(
        glBmp: android.graphics.Bitmap?,
        mmr: android.media.MediaMetadataRetriever,
        targetUs: Long,
    ): IntegritySample {
        if (glBmp == null) return IntegritySample(false, 255f)
        val clipUs = (targetUs % (CLIP_DUR_SEC * 1_000_000L)).coerceAtLeast(0L)
        val refRaw = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 27) {
                mmr.getScaledFrameAtTime(clipUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST, glBmp.width, glBmp.height)
            } else {
                mmr.getFrameAtTime(clipUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST)
            }
        }.getOrNull()
        if (refRaw == null) {
            glBmp.recycle()
            return IntegritySample(false, 255f)
        }
        val refBmp = if (refRaw.width == glBmp.width && refRaw.height == glBmp.height) refRaw else {
            android.graphics.Bitmap.createScaledBitmap(refRaw, glBmp.width, glBmp.height, true).also {
                if (it !== refRaw) refRaw.recycle()
            }
        }
        return try {
            val w = glBmp.width
            val h = glBmp.height
            val yStart = (h / 5).coerceIn(0, h - 1)
            val yEnd = (h * 4 / 5).coerceIn(yStart + 1, h)
            val rowCount = yEnd - yStart
            val pxCount = w * rowCount
            val glPx = IntArray(pxCount)
            val refPx = IntArray(pxCount)
            glBmp.getPixels(glPx, 0, w, 0, yStart, w, rowCount)
            refBmp.getPixels(refPx, 0, w, 0, yStart, w, rowCount)

            var glSum = 0.0
            var refSum = 0.0
            val glLum = FloatArray(pxCount)
            val refLum = FloatArray(pxCount)
            for (i in 0 until pxCount) {
                val gc = glPx[i]
                val rc = refPx[i]
                val lG = 0.2126f * ((gc ushr 16) and 0xFF) + 0.7152f * ((gc ushr 8) and 0xFF) + 0.0722f * (gc and 0xFF)
                val lR = 0.2126f * ((rc ushr 16) and 0xFF) + 0.7152f * ((rc ushr 8) and 0xFF) + 0.0722f * (rc and 0xFF)
                glLum[i] = lG
                refLum[i] = lR
                glSum += lG
                refSum += lR
            }
            val glMean = (glSum / pxCount).toFloat()
            val refMean = (refSum / pxCount).toFloat()
            var glVar = 0.0
            var refVar = 0.0
            for (i in 0 until pxCount) {
                val dg = glLum[i] - glMean
                val dr = refLum[i] - refMean
                glVar += dg * dg
                refVar += dr * dr
            }
            val glStd = kotlin.math.sqrt(glVar / pxCount).toFloat()
            val refStd = kotlin.math.sqrt(refVar / pxCount).toFloat().coerceAtLeast(1f)
            if (glStd < 4f) return IntegritySample(false, 255f)

            var normDiffSum = 0.0
            for (i in 0 until pxCount) {
                val zg = (glLum[i] - glMean) / glStd
                val zr = (refLum[i] - refMean) / refStd
                normDiffSum += kotlin.math.abs(zg - zr)
            }
            val maeScaled = ((normDiffSum / pxCount) * 48.0).toFloat()
            IntegritySample(matched = maeScaled < 55f, mae = maeScaled)
        } finally {
            glBmp.recycle()
            if (!refBmp.isRecycled) refBmp.recycle()
        }
    }

    private fun prepareBenchmarkProject(projDir: File, videoFile: File, overlayFile: File): MobileSession {
        val session = MobileSession.open(projDir.absolutePath)
        val vidMedia = session.import(videoFile.absolutePath)
        val ovlMedia = session.import(overlayFile.absolutePath)
        val repeats = (BENCH_DUR_SEC / CLIP_DUR_SEC).roundToInt().coerceAtLeast(5)
        val mediaIds = List(repeats) { vidMedia.id }
        session.addToMain(mediaIds, 0L)
        val ovlView = session.addOverlay(ovlMedia.id, 0L)
        val fullDurUs = (BENCH_DUR_SEC * 1_000_000L).toLong()
        session.withState { st ->
            st.findClip(ovlView.createdId)?.put("duration", BENCH_DUR_SEC)?.put("scale", 0.32)?.put("offsetX", 0.25)?.put("offsetY", -0.25)
        }
        session.addText(
            0L,
            fullDurUs,
            JSONObject()
                .put("content", "Flarecut 1080p")
                .put("size", 46)
                .put("color", "#FFFFFFFF")
                .put("bold", true)
                .put("offsetY", 0.34)
                .toString(),
        )
        val packages = EffectCatalogue.ensureLoaded()
        val filterPkg = packages.firstOrNull { pkg ->
            pkg.id.contains("vivid", ignoreCase = true)
        } ?: packages.firstOrNull { pkg ->
            pkg.kind.equals("filter", ignoreCase = true)
        }
        val filterId = filterPkg?.id ?: "concat.vivid"
        val filterName = filterPkg?.name ?: "Vivid"
        session.addLayer(filterId, filterName, 0L, fullDurUs)
        return session
    }

    private fun generateOverlayPng(target: File) {
        val bmp = android.graphics.Bitmap.createBitmap(360, 140, android.graphics.Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.argb(220, 254, 189, 12)
        c.drawRoundRect(8f, 8f, 352f, 132f, 34f, 34f, p)
        p.color = Color.BLACK
        p.textSize = 44f
        p.isFakeBoldText = true
        p.textAlign = Paint.Align.CENTER
        c.drawText("1080p TEST", 180f, 86f, p)
        FileOutputStream(target).use { out ->
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 95, out)
        }
        bmp.recycle()
    }

    private fun generate1080pClip(target: File, shouldCancel: () -> Boolean) {
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.delete()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, CLIP_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        val muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var trackIndex = -1
        encoder.start()

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val totalFrames = CLIP_DUR_SEC * CLIP_FPS
        val info = MediaCodec.BufferInfo()

        fun drain(eos: Boolean) {
            while (true) {
                val idx = encoder.dequeueOutputBuffer(info, if (eos) 10_000L else 0L)
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!eos) break
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                } else if (idx >= 0) {
                    val buf = encoder.getOutputBuffer(idx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIndex, buf, info)
                    }
                    encoder.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }

        try {
            for (f in 0 until totalFrames) {
                if (shouldCancel()) throw MobileException.Failed("Benchmark cancelled")
                val canvas = inputSurface.lockCanvas(null)
                try {
                    val t = f.toFloat() / totalFrames
                    paint.shader = LinearGradient(
                        0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(),
                        Color.HSVToColor(floatArrayOf((t * 360f) % 360f, 0.72f, 0.85f)),
                        Color.HSVToColor(floatArrayOf(((t * 360f) + 120f) % 360f, 0.65f, 0.35f)),
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), paint)
                    paint.shader = null
                    paint.color = Color.argb(190, 255, 255, 255)
                    val cx = WIDTH * 0.5f + cos(t * Math.PI * 4).toFloat() * 260f
                    val cy = HEIGHT * 0.5f + sin(t * Math.PI * 6).toFloat() * 440f
                    canvas.drawCircle(cx, cy, 110f, paint)
                    paint.color = Color.WHITE
                    paint.textSize = 68f
                    paint.textAlign = Paint.Align.CENTER
                    canvas.drawText("1080x1920  F$f", WIDTH * 0.5f, HEIGHT * 0.25f, paint)
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
                drain(false)
            }
            encoder.signalEndOfInputStream()
            drain(true)
            temp.renameTo(target)
        } finally {
            runCatching { encoder.stop(); encoder.release() }
            runCatching { inputSurface.release() }
            runCatching { if (muxerStarted) muxer.stop(); muxer.release() }
            if (temp.exists() && !target.exists()) temp.delete()
        }
    }
}
