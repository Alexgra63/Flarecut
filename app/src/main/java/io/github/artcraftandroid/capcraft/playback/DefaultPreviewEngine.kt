package io.github.artcraftandroid.capcraft.playback

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import io.github.artcraftandroid.capcraft.core.AppSettings
import io.github.artcraftandroid.capcraft.core.Compositor
import io.github.artcraftandroid.capcraft.core.Motion
import io.github.artcraftandroid.capcraft.core.PerfMonitor
import io.github.artcraftandroid.capcraft.core.PreviewTier
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.core.TimelineState
import io.github.artcraftandroid.capcraft.core.even
import io.github.artcraftandroid.capcraft.core.usToSec
import io.github.artcraftandroid.capcraft.playback.gl.Egl14Surface
import io.github.artcraftandroid.capcraft.playback.gl.PlaybackGlRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Default [PreviewEngine] implementation built from scratch around:
 * - P1: Media3 ExoPlayer HW -> OES SurfaceTexture -> GLES2 ESSL 1.00 [PlaybackGlRenderer] -> EGL14 TextureView
 * - P2: Media3 ExoPlayer SW -> OES SurfaceTexture -> GLES2 ESSL 1.00 [PlaybackGlRenderer]
 * - P3: Software [MmrCompatibilityRenderer] Canvas compatibility mode (~15fps <=480p)
 * with automatic device self-test selection, runtime stall/error fallback, A/V audio-master clock,
 * and latest-wins seek coalescing.
 */
internal class DefaultPreviewEngine(context: Context) : PreviewEngine {
    private val appContext = context.applicationContext

    private val _positionUs = MutableStateFlow(0L)
    override val positionUs: StateFlow<Long> = _positionUs.asStateFlow()

    private val _state = MutableStateFlow(PreviewState())
    override val state: StateFlow<PreviewState> = _state.asStateFlow()

    private val glThread = HandlerThread("flarecut-gl-preview", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val glHandler = Handler(glThread.looper)

    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "flarecut-playback-bg").apply { isDaemon = true }
    }

    private val clock = PlaybackClock()
    private val audioMixer = PlaybackAudioMixer(appContext, clock) {
        pause()
    }

    private var egl: Egl14Surface? = null
    private var glRenderer: PlaybackGlRenderer? = null
    private val mmrRenderer = MmrCompatibilityRenderer()

    private val maxDecoders = DecoderBudgetUtil.queryMaxInstances(appContext)
    private val exoPool: ExoVideoLayerPool = ExoVideoLayerPool(
        context = appContext,
        softwareOnly = false,
        maxConcurrentDecoders = maxDecoders,
        onFrameUpdated = {
            requestRender(Motion.STILL, coalesce = true)
        },
        onFirstFrameReady = {
            updateState { it.copy(firstFrameReady = true) }
        },
        onDecoderChanged = { dec ->
            updateState { it.copy(activeDecoder = dec) }
        },
        onNotice = { msg ->
            updateState { cur ->
                val compatMsg = if (cur.compatibilityMode) "Compatibility mode" else null
                cur.copy(notice = msg ?: compatMsg)
            }
        },
        onFatalError = { msg, _ ->
            handleRuntimePipelineFailure(msg)
        },
    )

    private val conformer: ClipConformer = ClipConformer(
        onProgress = { cs ->
            updateState { it.copy(conformStatus = cs) }
        },
        onClipConformed = { cid, path ->
            conformedPaths[cid] = path
            val snap = snapshotRef.get()
            if (snap != null) {
                prepare(snap)
            }
        },
    )
    private val conformedPaths = java.util.concurrent.ConcurrentHashMap<String, String>()

    private val snapshotRef = AtomicReference<TimelineSnapshot?>(null)
    private val renderStateLock = Any()
    private var renderState: TimelineState? = null
    private var renderStateRev: ULong = ULong.MAX_VALUE

    @Volatile private var attachedSt: SurfaceTexture? = null
    @Volatile private var surfaceW = 0
    @Volatile private var surfaceH = 0
    @Volatile private var tier: PreviewTier = PreviewTier.AUTO
    @Volatile private var muted: Boolean = false
    @Volatile private var previewEffectId: String? = null
    @Volatile private var playing: Boolean = false
    @Volatile private var activePipeline: PipelineMode = PipelineMode.P1_EXO_HW
    @Volatile private var pipelineOverride: PipelineMode = DeviceProfileStore.getPipelineOverride(appContext)
    @Volatile private var lastCompatNoticeShown: Boolean = false
    @Volatile private var released: Boolean = false
    @Volatile private var mmrLastBmp: Bitmap? = null

    private val renderPending = AtomicBoolean(false)
    private val latestMotion = AtomicReference(Motion.STILL)
    private val playTickScheduled = AtomicBoolean(false)
    private val seekPending = AtomicBoolean(false)
    private val latestSeekUs = AtomicLong(0L)
    private val latestSeekMode = AtomicReference(SeekMode.EXACT)

    private var playStartedMonoNs = 0L
    private var lastAudioDriftCheckNs = 0L
    private val consecutiveGlErrors = AtomicInteger(0)

    init {
        PreviewMemoryCoordinator.register(this)
        val override = pipelineOverride
        val cachedProfile = DeviceProfileStore.load(appContext)
        val initial = when {
            override != PipelineMode.AUTO -> override
            cachedProfile != null -> cachedProfile.chosenPipeline
            else -> PipelineMode.P1_EXO_HW
        }
        applyPipelineSelection(initial, isFallback = false)

        if (override == PipelineMode.AUTO && cachedProfile == null) {
            bgExecutor.execute {
                if (released) return@execute
                val profile = DeviceSelfTest.runIfNeeded(appContext)
                if (released) return@execute
                if (pipelineOverride == PipelineMode.AUTO && profile.chosenPipeline != activePipeline) {
                    PlaybackLog.i("Self-test switched initial pipeline from ${activePipeline.id} -> ${profile.chosenPipeline.id}")
                    applyPipelineSelection(
                        mode = profile.chosenPipeline,
                        isFallback = profile.chosenPipeline == PipelineMode.P3_MMR_CANVAS,
                    )
                }
            }
        }
    }

    private inline fun updateState(transform: (PreviewState) -> PreviewState) {
        while (true) {
            val cur = _state.value
            val next = transform(cur)
            if (_state.compareAndSet(cur, next)) break
        }
    }

    private fun applyPipelineSelection(mode: PipelineMode, isFallback: Boolean) {
        val resolved = if (mode == PipelineMode.AUTO) {
            DeviceProfileStore.load(appContext)?.chosenPipeline ?: PipelineMode.P1_EXO_HW
        } else mode
        val pos = _positionUs.value
        val wasPlaying = playing
        activePipeline = resolved

        if (resolved == PipelineMode.P2_EXO_SW) {
            exoPool.reconfigureMode(newSoftwareOnly = true)
        } else if (resolved == PipelineMode.P1_EXO_HW) {
            exoPool.reconfigureMode(newSoftwareOnly = false)
        }

        val compat = resolved == PipelineMode.P3_MMR_CANVAS
        val showNotice = if ((compat || isFallback) && !lastCompatNoticeShown) {
            lastCompatNoticeShown = true
            "Compatibility mode"
        } else if (compat) {
            "Compatibility mode"
        } else {
            null
        }
        PerfMonitor.backend = resolved.shortLabel
        PerfMonitor.asyncMode = resolved != PipelineMode.P3_MMR_CANVAS

        updateState {
            it.copy(
                activePipeline = resolved,
                pipelineOverride = pipelineOverride,
                compatibilityMode = compat || (isFallback && resolved != PipelineMode.P1_EXO_HW),
                activeDecoder = if (compat) "MediaMetadataRetriever" else it.activeDecoder,
                notice = showNotice ?: it.notice?.takeUnless { n -> n == "Compatibility mode" && !compat },
            )
        }

        glHandler.post {
            if (released) return@post
            val st = attachedSt
            if (resolved == PipelineMode.P3_MMR_CANVAS) {
                exoPool.onGlContextLost()
                if (st != null && surfaceW > 0 && surfaceH > 0) {
                    mmrRenderer.attachSurface(st, surfaceW, surfaceH)
                }
            } else {
                mmrRenderer.detachSurface()
                if (st != null && surfaceW > 0 && surfaceH > 0) {
                    ensureGlAttachedOnGlThread(st)
                }
            }
            snapshotRef.get()?.let { snap ->
                syncExoLayers(snap, pos, wasPlaying)
                requestRender(Motion.STILL, coalesce = false)
            }
        }
    }

    private fun handleRuntimePipelineFailure(reason: String) {
        if (released) return
        val cur = activePipeline
        PlaybackLog.w("Runtime failure in ${cur.shortLabel}: $reason")
        when (cur) {
            PipelineMode.P1_EXO_HW -> applyPipelineSelection(PipelineMode.P2_EXO_SW, isFallback = true)
            PipelineMode.P2_EXO_SW -> applyPipelineSelection(PipelineMode.P3_MMR_CANVAS, isFallback = true)
            PipelineMode.P3_MMR_CANVAS -> updateState { it.copy(error = reason) }
            PipelineMode.AUTO -> applyPipelineSelection(PipelineMode.P2_EXO_SW, isFallback = true)
        }
    }

    override fun prepare(snapshot: TimelineSnapshot) {
        if (released) return
        snapshotRef.set(snapshot)
        conformedPaths.putAll(conformer.snapshotReadyConformedPaths(snapshot))
        conformer.scheduleMissingForSnapshot(snapshot)

        val end = snapshot.durationUs.coerceAtLeast(0L)
        val clampedPos = _positionUs.value.coerceIn(0L, end)
        if (clampedPos != _positionUs.value) {
            _positionUs.value = clampedPos
        }

        glHandler.post {
            if (released) return@post
            ensureRenderState(snapshot)
            if (activePipeline != PipelineMode.P3_MMR_CANVAS) {
                syncExoLayers(snapshot, clampedPos, playing)
            }
            requestRender(Motion.STILL, coalesce = true)
        }
    }

    private fun ensureRenderState(snapshot: TimelineSnapshot): TimelineState? {
        synchronized(renderStateLock) {
            if (renderState != null && renderStateRev == snapshot.revision && renderState?.folder?.absolutePath == snapshot.folder) {
                return renderState
            }
            val next = runCatching { snapshot.buildState() }.getOrNull() ?: return null
            renderState = next
            renderStateRev = snapshot.revision
            return next
        }
    }

    private fun syncExoLayers(snapshot: TimelineSnapshot, timeUs: Long, isPlaying: Boolean) {
        val st = ensureRenderState(snapshot) ?: return
        val useProxies = snapshot.useProxies && !AppSettings.bypassProxies
        exoPool.prepareForTimeline(st, timeUs, useProxies, conformedPaths, isPlaying)
    }

    override fun play() {
        if (released) return
        val snap = snapshotRef.get() ?: return
        if (snap.durationUs <= 0L) return
        val startPos = if (_positionUs.value >= snap.durationUs - 30_000L) 0L else _positionUs.value
        _positionUs.value = startPos
        playing = true
        playStartedMonoNs = System.nanoTime()
        lastAudioDriftCheckNs = 0L
        PerfMonitor.resetPlaybackStats(resetSmoothMode = false)
        updateState { it.copy(playing = true, error = null) }

        audioMixer.setMuted(muted)
        audioMixer.start(snap, startPos)
        glHandler.post {
            if (released) return@post
            if (activePipeline != PipelineMode.P3_MMR_CANVAS) {
                syncExoLayers(snap, startPos, isPlaying = true)
                exoPool.setPlaying(true, startPos)
            }
            schedulePlayTick()
        }
    }

    override fun pause() {
        if (released) return
        val stoppedPos = clock.pause(audioMixer.currentTrack)
        playing = false
        audioMixer.stop()
        val snap = snapshotRef.get()
        val clamped = if (snap != null) stoppedPos.coerceIn(0L, snap.durationUs.coerceAtLeast(0L)) else stoppedPos.coerceAtLeast(0L)
        _positionUs.value = clamped
        updateState { it.copy(playing = false) }
        glHandler.post {
            if (released) return@post
            if (activePipeline != PipelineMode.P3_MMR_CANVAS) {
                exoPool.setPlaying(false, clamped)
            }
            requestRender(Motion.STILL, coalesce = false)
        }
    }

    override fun seekTo(timeUs: Long, mode: SeekMode) {
        if (released) return
        val snap = snapshotRef.get()
        val end = snap?.durationUs ?: Long.MAX_VALUE
        val target = timeUs.coerceIn(0L, end.coerceAtLeast(0L))
        if (playing) {
            playing = false
            audioMixer.stop()
            updateState { it.copy(playing = false) }
        }
        _positionUs.value = target
        clock.setAnchor(target, isPlaying = false, hasAudibleAudio = false)

        latestSeekUs.set(target)
        latestSeekMode.set(mode)
        if (seekPending.compareAndSet(false, true)) {
            glHandler.post {
                drainCoalescedSeek()
            }
        }
    }

    private fun drainCoalescedSeek() {
        seekPending.set(false)
        if (released) return
        val target = latestSeekUs.get()
        val mode = latestSeekMode.get()
        val snap = snapshotRef.get() ?: return
        val st = ensureRenderState(snap) ?: return
        if (activePipeline != PipelineMode.P3_MMR_CANVAS) {
            val useProxies = snap.useProxies && !AppSettings.bypassProxies
            exoPool.prepareForTimeline(st, target, useProxies, conformedPaths, playing = false)
            exoPool.seekAll(target, mode, isPlaying = false)
        }
        requestRender(if (mode == SeekMode.SCRUB) Motion.SCRUBBING else Motion.STILL, coalesce = true)
    }

    override fun setTier(tier: PreviewTier) {
        this.tier = tier
        PerfMonitor.activeTierLabel = tier.label
        requestRender(Motion.STILL, coalesce = true)
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        audioMixer.setMuted(muted)
        if (playing) {
            val snap = snapshotRef.get()
            if (muted) {
                clock.setAudioClockEnabled(false, audioMixer.currentTrack)
            } else if (snap != null && snap.hasAudibleAudio()) {
                audioMixer.start(snap, _positionUs.value)
            }
        }
    }

    override fun setPreviewEffect(effectId: String?) {
        this.previewEffectId = effectId
        requestRender(Motion.STILL, coalesce = true)
    }

    override fun setPipelineOverride(mode: PipelineMode) {
        DeviceProfileStore.setPipelineOverride(appContext, mode)
        pipelineOverride = mode
        updateState { it.copy(pipelineOverride = mode) }
        val resolved = if (mode == PipelineMode.AUTO) {
            DeviceProfileStore.load(appContext)?.chosenPipeline ?: PipelineMode.P1_EXO_HW
        } else mode
        applyPipelineSelection(resolved, isFallback = resolved == PipelineMode.P3_MMR_CANVAS)
    }

    override fun attachSurface(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (released) return
        attachedSt = surfaceTexture
        surfaceW = width.coerceAtLeast(16)
        surfaceH = height.coerceAtLeast(16)
        glHandler.post {
            if (released) return@post
            if (activePipeline == PipelineMode.P3_MMR_CANVAS) {
                mmrRenderer.attachSurface(surfaceTexture, surfaceW, surfaceH)
            } else {
                mmrRenderer.detachSurface()
                ensureGlAttachedOnGlThread(surfaceTexture)
                snapshotRef.get()?.let { snap ->
                    syncExoLayers(snap, _positionUs.value, playing)
                }
            }
            requestRender(Motion.STILL, coalesce = false)
        }
    }

    override fun updateSurfaceSize(width: Int, height: Int) {
        surfaceW = width.coerceAtLeast(16)
        surfaceH = height.coerceAtLeast(16)
        glHandler.post {
            if (released) return@post
            if (activePipeline == PipelineMode.P3_MMR_CANVAS) {
                mmrRenderer.updateSize(surfaceW, surfaceH)
            }
            if (!playing) requestRender(Motion.STILL, coalesce = true)
        }
    }

    override fun detachSurface(surfaceTexture: SurfaceTexture?) {
        if (surfaceTexture != null && attachedSt != null && attachedSt !== surfaceTexture) return
        attachedSt = null
        val latch = CountDownLatch(1)
        val posted = glHandler.post {
            mmrRenderer.detachSurface()
            egl?.destroyWindowSurface()
            latch.countDown()
        }
        if (posted) {
            runCatching { latch.await(300L, TimeUnit.MILLISECONDS) }
        }
    }

    private fun ensureGlAttachedOnGlThread(st: SurfaceTexture) {
        try {
            var surface = egl
            if (surface == null || !surface.isReady) {
                exoPool.onGlContextLost()
                glRenderer?.release()
                surface = Egl14Surface().also { it.initContext() }
                egl = surface
                val caps = surface.capabilities ?: error("missing GlCapabilities")
                if (!caps.oesExternalSupported) error("GL_OES_EGL_image_external unsupported")
                glRenderer = PlaybackGlRenderer(caps)
                exoPool.onGlContextReady()
            }
            surface.attachWindowSurface(st)
            exoPool.onGlContextReady()
        } catch (t: Throwable) {
            PlaybackLog.w("GL window attach failed", t)
            handleRuntimePipelineFailure("GL init/attach: ${t.message}")
        }
    }

    private fun schedulePlayTick() {
        if (!playing || released) return
        if (!playTickScheduled.compareAndSet(false, true)) return
        val intervalMs = if (activePipeline == PipelineMode.P3_MMR_CANVAS) 66L else 16L
        glHandler.postDelayed({
            playTickScheduled.set(false)
            if (!playing || released) return@postDelayed
            val snap = snapshotRef.get() ?: return@postDelayed
            val posUs = clock.currentPositionUs(audioMixer.currentTrack)
            if (posUs >= snap.durationUs && snap.durationUs > 0L) {
                _positionUs.value = snap.durationUs
                playing = false
                audioMixer.pauseOrHoldEnd(snap)
                updateState { it.copy(playing = false) }
                requestRender(Motion.STILL, coalesce = false)
                return@postDelayed
            }
            _positionUs.value = posUs

            if (activePipeline != PipelineMode.P3_MMR_CANVAS) {
                val nowNs = System.nanoTime()
                if (nowNs - lastAudioDriftCheckNs >= 60_000_000L) {
                    lastAudioDriftCheckNs = nowNs
                    val frameDurUs = (1_000_000L * snap.fpsDen / snap.fpsNum.coerceAtLeast(1L)).coerceIn(16_000L, 100_000L)
                    syncExoLayers(snap, posUs, isPlaying = true)
                    exoPool.syncAudioVideoDrift(posUs, frameDurUs)
                    checkPlaybackStallOnGlThread(snap, posUs, nowNs)
                }
            }
            renderFrameOnGlThread(Motion.PLAYING)
            if (playing && !released) schedulePlayTick()
        }, intervalMs)
    }

    private fun PlaybackAudioMixer.pauseOrHoldEnd(snap: TimelineSnapshot) {
        clock.pause(currentTrack)
        stop()
        if (activePipeline != PipelineMode.P3_MMR_CANVAS) {
            exoPool.setPlaying(false, snap.durationUs)
        }
    }

    private fun checkPlaybackStallOnGlThread(snap: TimelineSnapshot, posUs: Long, nowNs: Long) {
        if (nowNs - playStartedMonoNs < 900_000_000L) return
        val st = ensureRenderState(snap) ?: return
        if (!hasActiveForwardVideoClip(st, posUs)) return
        val lastProgress = exoPool.lastFrameProgressMonoNs()
        val stalledMs = (nowNs - lastProgress) / 1_000_000L
        if (lastProgress > 0L && stalledMs > 650L) {
            PlaybackLog.w("Playback stall detected (${stalledMs}ms) at posUs=$posUs")
            handleRuntimePipelineFailure("Decode stall ${stalledMs}ms")
        }
    }

    private fun hasActiveForwardVideoClip(state: TimelineState, timeUs: Long): Boolean {
        val tSec = usToSec(timeUs)
        val tracks = state.tracks()
        val visualIds = HashSet<String>()
        for (i in 0 until tracks.length()) {
            val tr = tracks.optJSONObject(i) ?: continue
            if (!tr.optBoolean("visible", true)) continue
            val rk = state.rowKindOf(tr)
            if (rk == RowKind.MAIN || rk == RowKind.OVERLAY) visualIds.add(tr.optString("id"))
        }
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (c.optString("trackId") !in visualIds) continue
            if (state.clipKindOf(c) != "video") continue
            val s = c.optDouble("start", 0.0)
            val d = c.optDouble("duration", 0.0)
            if (tSec in s..(s + d)) {
                if (conformer.needsConform(c) && !conformedPaths.containsKey(c.optString("id"))) {
                    return false // Actively conforming in background; do not trigger stall fallback.
                }
                return true
            }
        }
        return false
    }

    private fun requestRender(motion: Motion, coalesce: Boolean) {
        if (released) return
        latestMotion.set(motion)
        if (coalesce && !renderPending.compareAndSet(false, true)) return
        glHandler.post {
            renderPending.set(false)
            if (!released) renderFrameOnGlThread(latestMotion.get())
        }
    }

    private fun renderFrameOnGlThread(motion: Motion) {
        val snap = snapshotRef.get() ?: return
        val st = ensureRenderState(snap) ?: return
        val sw = surfaceW
        val sh = surfaceH
        if (sw <= 0 || sh <= 0 || attachedSt == null) return

        val rawPos = _positionUs.value
        val renderUs = if (snap.durationUs > 0L && rawPos >= snap.durationUs) {
            val frameUs = (1_000_000L * snap.fpsDen / snap.fpsNum.coerceAtLeast(1L)).coerceAtLeast(16_000L)
            (snap.durationUs - frameUs).coerceAtLeast(0L)
        } else {
            rawPos.coerceAtLeast(0L)
        }
        val useProxies = snap.useProxies && !AppSettings.bypassProxies
        val activeTier = PerfMonitor.effectiveTier(tier)
        PerfMonitor.activeTierLabel = activeTier.label

        if (activePipeline == PipelineMode.P3_MMR_CANVAS) {
            val bmp = mmrRenderer.renderToSurface(
                state = st,
                timeUs = renderUs,
                motion = motion,
                tier = activeTier,
                useProxies = useProxies,
                previewEffectId = previewEffectId,
            )
            if (bmp != null) {
                mmrLastBmp = bmp
                if (!_state.value.firstFrameReady) {
                    updateState { it.copy(firstFrameReady = true) }
                }
            }
            return
        }

        val eglHost = egl ?: return
        val renderer = glRenderer ?: return
        if (!eglHost.hasWindowSurface()) return
        if (!eglHost.makeWindowCurrent()) {
            attachedSt?.let { ensureGlAttachedOnGlThread(it) }
            if (!eglHost.makeWindowCurrent()) return
        }

        try {
            val maxTex = (eglHost.capabilities?.maxTextureSize ?: 2048).coerceIn(1024, 4096)
            val aspect = snap.width.toFloat() / snap.height.toFloat().coerceAtLeast(1f)
            val surfAspect = sw.toFloat() / sh.toFloat().coerceAtLeast(1f)
            val (fitW, fitH) = if (surfAspect > aspect) {
                even((sh * aspect).roundToInt()).coerceIn(16, min(sw, maxTex)) to sh.coerceAtMost(maxTex)
            } else {
                sw.coerceAtMost(maxTex) to even((sw / aspect).roundToInt()).coerceIn(16, min(sh, maxTex))
            }
            val vpX = ((sw - fitW) / 2).coerceAtLeast(0)
            val vpY = ((sh - fitH) / 2).coerceAtLeast(0)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, sw, sh)
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            renderer.renderFrame(
                state = st,
                timeUs = renderUs,
                outWidth = fitW,
                outHeight = fitH,
                motion = motion,
                tier = activeTier,
                useProxies = useProxies,
                previewEffectId = previewEffectId,
                targetFboId = 0,
                targetX = vpX,
                targetY = vpY,
            ) { clip, mediaPath, _, _, _, _, _ ->
                exoPool.resolveOnGlThread(clip, mediaPath)
            }

            val p0 = System.nanoTime()
            val frameStepNs = (1_000_000_000L * snap.fpsDen / snap.fpsNum.coerceAtLeast(1L)).coerceIn(16_000_000L, 100_000_000L)
            val presentNs = if (motion == Motion.PLAYING) System.nanoTime() + frameStepNs else 0L
            when (val status = eglHost.swapWindowBuffers(presentNs)) {
                Egl14Surface.SwapStatus.OK -> {
                    consecutiveGlErrors.set(0)
                    PerfMonitor.recordPresent((System.nanoTime() - p0) / 1_000_000f)
                    PerfMonitor.recordPresentedFrame()
                    if (!_state.value.firstFrameReady) {
                        updateState { it.copy(firstFrameReady = true) }
                    }
                }
                Egl14Surface.SwapStatus.CONTEXT_LOST -> {
                    PlaybackLog.w("EGL_CONTEXT_LOST -> rebuilding GL context")
                    exoPool.onGlContextLost()
                    glRenderer?.release()
                    glRenderer = null
                    eglHost.release()
                    attachedSt?.let { ensureGlAttachedOnGlThread(it) }
                }
                Egl14Surface.SwapStatus.SURFACE_LOST, Egl14Surface.SwapStatus.ERROR -> {
                    if (consecutiveGlErrors.incrementAndGet() >= 4) {
                        handleRuntimePipelineFailure("Repeated GL swap errors ($status)")
                    } else {
                        eglHost.destroyWindowSurface()
                        attachedSt?.let { ensureGlAttachedOnGlThread(it) }
                    }
                }
                Egl14Surface.SwapStatus.NO_SURFACE -> Unit
            }
        } catch (t: Throwable) {
            PlaybackLog.w("GL render error", t)
            if (consecutiveGlErrors.incrementAndGet() >= 3) {
                handleRuntimePipelineFailure("GL exception: ${t.message}")
            }
        }
    }

    override suspend fun renderStill(timeUs: Long, width: Int, height: Int): Bitmap? = withContext(Dispatchers.Default) {
        val snap = snapshotRef.get() ?: return@withContext null
        val st = runCatching { snap.buildState() }.getOrNull() ?: return@withContext null
        val w = even(width).coerceAtLeast(16)
        val h = even(height).coerceAtLeast(16)
        Compositor.renderFrame(
            state = st,
            timeUs = timeUs.coerceIn(0L, snap.durationUs.coerceAtLeast(0L)),
            outWidth = w,
            outHeight = h,
            motion = Motion.STILL,
            previewEffectId = previewEffectId,
            tier = PreviewTier.FULL,
            useProxies = false,
            intoBitmap = null,
        )
    }

    override fun captureLiveFrame(maxDim: Int): Bitmap? {
        if (released) return null
        if (activePipeline == PipelineMode.P3_MMR_CANVAS) {
            val bmp = mmrLastBmp
            if (bmp != null && !bmp.isRecycled) {
                val scale = min(1f, maxDim.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1))
                return if (scale < 0.99f) {
                    Bitmap.createScaledBitmap(bmp, even((bmp.width * scale).roundToInt()), even((bmp.height * scale).roundToInt()), true)
                } else {
                    bmp.copy(Bitmap.Config.ARGB_8888, false)
                }
            }
        }
        val ref = AtomicReference<Bitmap?>(null)
        val latch = CountDownLatch(1)
        val posted = glHandler.post {
            val eglHost = egl
            val renderer = glRenderer
            if (eglHost != null && eglHost.isReady && renderer != null) {
                if (eglHost.makeOffscreenCurrent() || eglHost.makeWindowCurrent()) {
                    ref.set(renderer.readbackMainFbo(maxDim))
                }
            }
            latch.countDown()
        }
        if (posted) runCatching { latch.await(300L, TimeUnit.MILLISECONDS) }
        ref.get()?.let { return it }

        // Fallback cleanly if FBO was skipped (direct OES path) -> exact CPU Compositor still
        val snap = snapshotRef.get() ?: return null
        val st = runCatching { snap.buildState() }.getOrNull() ?: return null
        val projW = snap.width.toFloat().coerceAtLeast(16f)
        val projH = snap.height.toFloat().coerceAtLeast(16f)
        val s = min(1f, maxDim.toFloat() / maxOf(projW, projH))
        return Compositor.renderFrame(
            state = st,
            timeUs = _positionUs.value.coerceIn(0L, snap.durationUs.coerceAtLeast(0L)),
            outWidth = even((projW * s).roundToInt()).coerceAtLeast(16),
            outHeight = even((projH * s).roundToInt()).coerceAtLeast(16),
            motion = Motion.STILL,
            previewEffectId = previewEffectId,
            tier = PreviewTier.FULL,
            useProxies = false,
        )
    }

    override fun onTrimMemory(level: Int) {
        if (released) return
        val hiddenOrCritical = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && playing) {
            pause()
        }
        exoPool.trimIdleDecoders(releaseAllIfPaused = hiddenOrCritical)
        glHandler.post {
            if (released) return@post
            glRenderer?.clearLowMemoryCaches()
            mmrRenderer.trimMemory()
        }
    }

    override fun onSettingsChanged() {
        if (released) return
        val newOverride = DeviceProfileStore.getPipelineOverride(appContext)
        pipelineOverride = newOverride
        val resolved = if (newOverride == PipelineMode.AUTO) {
            DeviceProfileStore.load(appContext)?.chosenPipeline ?: PipelineMode.P1_EXO_HW
        } else newOverride
        if (resolved != activePipeline) {
            applyPipelineSelection(resolved, isFallback = resolved == PipelineMode.P3_MMR_CANVAS)
            return
        }
        val decChanged = exoPool.refreshDecoderPreferenceIfChanged()
        snapshotRef.get()?.let { snap ->
            glHandler.post {
                if (released) return@post
                if (decChanged || !AppSettings.bypassProxies != snap.useProxies) {
                    syncExoLayers(snap, _positionUs.value, playing)
                }
                requestRender(Motion.STILL, coalesce = false)
            }
        }
    }

    override fun release() {
        if (released) return
        released = true
        PreviewMemoryCoordinator.unregister(this)
        playing = false
        audioMixer.stop()
        conformer.release()
        val latch = CountDownLatch(1)
        val posted = glHandler.post {
            exoPool.onGlContextLost()
            mmrRenderer.release()
            glRenderer?.release()
            glRenderer = null
            egl?.release()
            egl = null
            synchronized(renderStateLock) {
                renderState = null
            }
            latch.countDown()
        }
        if (posted) runCatching { latch.await(600L, TimeUnit.MILLISECONDS) }
        exoPool.release()
        runCatching { glThread.quitSafely() }
        runCatching { bgExecutor.shutdownNow() }
        PlaybackLog.i("DefaultPreviewEngine released")
    }
}
