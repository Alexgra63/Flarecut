package io.github.artcraftandroid.capcraft.playback

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import io.github.artcraftandroid.capcraft.playback.gl.Egl14Surface
import io.github.artcraftandroid.capcraft.playback.gl.Gl20Fbo
import io.github.artcraftandroid.capcraft.playback.gl.Gl20Util
import io.github.artcraftandroid.capcraft.playback.gl.GlCapabilities
import io.github.artcraftandroid.capcraft.playback.gl.PlaybackGlRenderer
import io.github.artcraftandroid.capcraft.playback.gl.VideoLayerFrame
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Pure frame-content decoder & validator for the bundled 320x240 H.264 self-test pattern (`assets/selftest_h264.mp4`).
 *
 * Frame layout:
 * - TL (0..48, 0..48): Red (240, 16, 16)
 * - TR (272..320, 0..48): Green (16, 240, 16)
 * - BL (0..48, 192..240): Blue (16, 16, 240)
 * - BR (272..320, 192..240): Yellow (240, 240, 16)
 * - 8 vertical binary blocks across x=40..280, y=80..160:
 *   bits 0..5 = LSB-first frame index (0..59), bit 6 = odd parity, bit 7 = white reference (235, 235, 235).
 */
internal object SelfTestPatternDecoder {
    data class DecodedSelfTestFrame(
        val frameIndex: Int,
        val cornersOk: Boolean,
        val parityOk: Boolean,
        val whiteRefOk: Boolean,
        val reason: String = "",
    ) {
        val isValid: Boolean get() = cornersOk && parityOk && whiteRefOk && frameIndex in 0..63
    }

    data class SelfTestSequenceResult(
        val passed: Boolean,
        val validFrames: Int,
        val uniqueIndices: Int,
        val reason: String,
    )

    fun decodeFrame(pixels: IntArray, width: Int, height: Int): DecodedSelfTestFrame {
        if (width < 64 || height < 64 || pixels.size < width * height) {
            return DecodedSelfTestFrame(-1, cornersOk = false, parityOk = false, whiteRefOk = false, reason = "invalid dimensions ${width}x$height")
        }

        fun avgRgb(x0: Int, y0: Int, x1: Int, y1: Int): Triple<Int, Int, Int> {
            val sx0 = x0.coerceIn(0, width - 1)
            val sx1 = x1.coerceIn(sx0 + 1, width)
            val sy0 = y0.coerceIn(0, height - 1)
            val sy1 = y1.coerceIn(sy0 + 1, height)
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var count = 0L
            for (y in sy0 until sy1) {
                val rowOff = y * width
                for (x in sx0 until sx1) {
                    val c = pixels[rowOff + x]
                    rSum += (c ushr 16) and 0xFF
                    gSum += (c ushr 8) and 0xFF
                    bSum += c and 0xFF
                    count++
                }
            }
            if (count == 0L) return Triple(0, 0, 0)
            return Triple((rSum / count).toInt(), (gSum / count).toInt(), (bSum / count).toInt())
        }

        val cw = (width * 36 / 320).coerceAtLeast(4)
        val ch = (height * 36 / 240).coerceAtLeast(4)
        val padX = (width * 6 / 320).coerceAtLeast(1)
        val padY = (height * 6 / 240).coerceAtLeast(1)

        val tl = avgRgb(padX, padY, padX + cw, padY + ch)
        val tr = avgRgb(width - padX - cw, padY, width - padX, padY + ch)
        val bl = avgRgb(padX, height - padY - ch, padX + cw, height - padY)
        val br = avgRgb(width - padX - cw, height - padY - ch, width - padX, height - padY)

        val tlOk = tl.first >= 165 && tl.second <= 95 && tl.third <= 95
        val trOk = tr.second >= 165 && tr.first <= 95 && tr.third <= 95
        val blOk = bl.third >= 165 && bl.first <= 95 && bl.second <= 95
        val brOk = br.first >= 165 && br.second >= 165 && br.third <= 95
        val cornersOk = tlOk && trOk && blOk && brOk

        val by0 = (height * 92f / 240f).roundToInt()
        val by1 = (height * 148f / 240f).roundToInt()
        val startX = width * 40f / 320f
        val blockW = width * 30f / 320f

        var bits = 0
        var bit6 = false
        var whiteLuma = 0f
        for (b in 0 until 8) {
            val bx0 = (startX + b * blockW + blockW * 0.25f).roundToInt()
            val bx1 = (startX + b * blockW + blockW * 0.75f).roundToInt()
            val (r, g, bCh) = avgRgb(bx0, by0, bx1, by1)
            val luma = 0.299f * r + 0.587f * g + 0.114f * bCh
            val on = luma >= 128f
            if (b < 6 && on) bits = bits or (1 shl b)
            if (b == 6) bit6 = on
            if (b == 7) whiteLuma = luma
        }

        val parityExpected = (Integer.bitCount(bits) % 2) == 1
        val parityOk = bit6 == parityExpected
        val whiteRefOk = whiteLuma >= 170f
        val reason = buildString {
            if (!cornersOk) append("corners(TL=$tl TR=$tr BL=$bl BR=$br) ")
            if (!parityOk) append("parity(idx=$bits bit6=$bit6) ")
            if (!whiteRefOk) append("whiteRef($whiteLuma) ")
        }.trim()
        return DecodedSelfTestFrame(bits, cornersOk, parityOk, whiteRefOk, reason)
    }

    fun decodeBitmap(bitmap: Bitmap): DecodedSelfTestFrame {
        val w = bitmap.width
        val h = bitmap.height
        val px = IntArray(w * h)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        return decodeFrame(px, w, h)
    }

    fun verifySequence(frames: List<DecodedSelfTestFrame>): SelfTestSequenceResult {
        val valid = frames.filter { it.isValid }
        val unique = valid.map { it.frameIndex }.distinct()
        if (valid.size < 4) {
            val sampleReason = frames.firstOrNull { !it.isValid }?.reason ?: "no frames"
            return SelfTestSequenceResult(
                passed = false,
                validFrames = valid.size,
                uniqueIndices = unique.size,
                reason = "only ${valid.size} valid frames ($sampleReason)",
            )
        }
        if (unique.size < 3) {
            return SelfTestSequenceResult(
                passed = false,
                validFrames = valid.size,
                uniqueIndices = unique.size,
                reason = "stuck/repeated frames (unique=${unique.size})",
            )
        }
        return SelfTestSequenceResult(
            passed = true,
            validFrames = valid.size,
            uniqueIndices = unique.size,
            reason = "ok (${valid.size} valid, ${unique.size} distinct frames)",
        )
    }
}

/**
 * Runs a brief hidden self-test using the bundled 2s 320x240 H.264 clip (`assets/selftest_h264.mp4`)
 * through P1 (Exo HW + GLES2), P2 (Exo SW + GLES2), and P3 (MMR + Canvas) and caches [DeviceProfile].
 */
internal object DeviceSelfTest {
    private const val ASSET_NAME = "selftest_h264.mp4"
    private val runLock = Any()

    fun runIfNeeded(context: Context): DeviceProfile {
        DeviceProfileStore.load(context)?.let { return it }
        return run(context, force = false)
    }

    fun run(context: Context, force: Boolean = true): DeviceProfile = synchronized(runLock) {
        if (!force) {
            DeviceProfileStore.load(context)?.let { return@synchronized it }
        }
        val appCtx = context.applicationContext
        val clipFile = ensureAssetClip(appCtx)
        val maxDecoders = DecoderBudgetUtil.queryMaxInstances(appCtx)

        val capsHolder = AtomicReference<GlCapabilities?>(null)
        val p1Res = if (clipFile != null) {
            testGlPipeline(appCtx, clipFile, softwareOnly = false, capsOut = capsHolder)
        } else {
            PipelineAttempt(false, "missing $ASSET_NAME")
        }

        val p2Res = if (p1Res.passed) {
            PipelineAttempt(true, "skipped (P1 passed)")
        } else if (clipFile != null) {
            testGlPipeline(appCtx, clipFile, softwareOnly = true, capsOut = capsHolder)
        } else {
            PipelineAttempt(false, "missing $ASSET_NAME")
        }

        val p3Res = if (p1Res.passed || p2Res.passed) {
            PipelineAttempt(true, "skipped (GL pipeline passed)")
        } else if (clipFile != null) {
            testMmrPipeline(clipFile)
        } else {
            PipelineAttempt(false, "missing $ASSET_NAME")
        }

        val chosen = when {
            p1Res.passed -> PipelineMode.P1_EXO_HW
            p2Res.passed -> PipelineMode.P2_EXO_SW
            else -> PipelineMode.P3_MMR_CANVAS
        }
        val caps = capsHolder.get()
        val passed = p1Res.passed || p2Res.passed || p3Res.passed
        val profile = DeviceProfile(
            key = DeviceProfileStore.currentDeviceKey(),
            chosenPipeline = chosen,
            testedAtMs = System.currentTimeMillis(),
            passed = passed,
            glRenderer = caps?.renderer ?: "unavailable",
            glVendor = caps?.vendor ?: "unavailable",
            glVersion = caps?.version ?: "unavailable",
            glMaxTextureSize = caps?.maxTextureSize ?: 2048,
            highpFragmentFloat = caps?.highpFragmentFloat ?: false,
            eglPresentationTime = caps?.eglPresentationTimeSupported ?: false,
            oesExternalSupported = caps?.oesExternalSupported ?: false,
            maxConcurrentDecoders = maxDecoders,
            p1Result = p1Res.summary,
            p2Result = p2Res.summary,
            p3Result = p3Res.summary,
            summary = if (passed) {
                "Selected ${chosen.shortLabel} (decoders=$maxDecoders)"
            } else {
                "All pipelines degraded; using P3-MMR compatibility mode"
            },
        )
        DeviceProfileStore.save(appCtx, profile)
        return@synchronized profile
    }

    private fun ensureAssetClip(context: Context): File? = runCatching {
        val out = File(context.cacheDir, ASSET_NAME)
        if (!out.isFile || out.length() < 4096L) {
            context.assets.open(ASSET_NAME).use { input ->
                FileOutputStream(out).use { fos -> input.copyTo(fos) }
            }
        }
        out.takeIf { it.isFile && it.length() >= 4096L }
    }.onFailure { PlaybackLog.w("Failed extracting $ASSET_NAME", it) }.getOrNull()

    private data class PipelineAttempt(val passed: Boolean, val summary: String)

    @OptIn(UnstableApi::class)
    private fun testGlPipeline(
        context: Context,
        clipFile: File,
        softwareOnly: Boolean,
        capsOut: AtomicReference<GlCapabilities?>,
    ): PipelineAttempt {
        val label = if (softwareOnly) "P2(SW)" else "P1(HW)"
        val glThread = HandlerThread("selftest-gl-${if (softwareOnly) "sw" else "hw"}").apply { start() }
        val exoThread = HandlerThread("selftest-exo-${if (softwareOnly) "sw" else "hw"}").apply { start() }
        val glHandler = Handler(glThread.looper)
        val exoHandler = Handler(exoThread.looper)

        var egl: Egl14Surface? = null
        var renderer: PlaybackGlRenderer? = null
        var fbo: Gl20Fbo? = null
        var oesTex = 0
        var st: SurfaceTexture? = null
        var surf: Surface? = null
        var player: ExoPlayer? = null

        val decoderNameRef = AtomicReference("-")
        val fatalErrRef = AtomicReference<String?>(null)
        val frameReady = AtomicBoolean(false)
        val decodedFrames = ArrayList<SelfTestPatternDecoder.DecodedSelfTestFrame>(10)
        val videoW = AtomicInteger(320)
        val videoH = AtomicInteger(240)
        val videoRot = AtomicInteger(0)
        val videoPar = AtomicReference(1f)
        val stMatrix = FloatArray(16)
        val finishedLatch = CountDownLatch(1)

        try {
            val setupLatch = CountDownLatch(1)
            glHandler.post {
                runCatching {
                    val surface = Egl14Surface().also { it.initContext() }
                    val caps = surface.capabilities ?: error("missing GlCapabilities")
                    capsOut.compareAndSet(null, caps)
                    if (!caps.oesExternalSupported) {
                        error("GL_OES_EGL_image_external unsupported")
                    }
                    val glRenderer = PlaybackGlRenderer(caps)
                    val renderFbo = Gl20Fbo().apply { ensure(320, 240) }
                    val tex = Gl20Util.createOesTexture()
                    val texSurf = SurfaceTexture(tex).apply {
                        setDefaultBufferSize(320, 240)
                        setOnFrameAvailableListener({
                            frameReady.set(true)
                        }, glHandler)
                    }
                    val outSurf = Surface(texSurf)
                    egl = surface
                    renderer = glRenderer
                    fbo = renderFbo
                    oesTex = tex
                    st = texSurf
                    surf = outSurf
                }.onFailure { t ->
                    fatalErrRef.compareAndSet(null, t.message ?: t::class.java.simpleName)
                }
                setupLatch.countDown()
            }
            if (!setupLatch.await(1500L, TimeUnit.MILLISECONDS)) {
                return PipelineAttempt(false, "$label GL init timeout")
            }
            fatalErrRef.get()?.let { return PipelineAttempt(false, "$label GL init failed: $it") }

            val exoStartLatch = CountDownLatch(1)
            exoHandler.post {
                runCatching {
                    val rf = DefaultRenderersFactory(context)
                        .setEnableDecoderFallback(true)
                        .setMediaCodecSelector(PriorityMediaCodecSelector(preferHardware = !softwareOnly, softwareOnly = softwareOnly))
                    val p = ExoPlayer.Builder(context, rf)
                        .setLooper(exoThread.looper)
                        .build()
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                        .build()
                    p.volume = 0f
                    p.addListener(object : Player.Listener {
                        override fun onVideoSizeChanged(videoSize: VideoSize) {
                            if (videoSize.width > 0) videoW.set(videoSize.width)
                            if (videoSize.height > 0) videoH.set(videoSize.height)
                            videoRot.set(videoSize.unappliedRotationDegrees)
                            videoPar.set(videoSize.pixelWidthHeightRatio)
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            fatalErrRef.compareAndSet(null, error.errorCodeName)
                            finishedLatch.countDown()
                        }
                    })
                    p.addAnalyticsListener(object : AnalyticsListener {
                        override fun onVideoDecoderInitialized(
                            eventTime: AnalyticsListener.EventTime,
                            decoderName: String,
                            initializedTimestampMs: Long,
                            initializationDurationMs: Long,
                        ) {
                            decoderNameRef.set(decoderName)
                        }
                    })
                    surf?.let { p.setVideoSurface(it) }
                    p.setMediaItem(MediaItem.fromUri(Uri.fromFile(clipFile)))
                    p.prepare()
                    p.playWhenReady = true
                    player = p
                }.onFailure { t ->
                    fatalErrRef.compareAndSet(null, t.message ?: t::class.java.simpleName)
                    finishedLatch.countDown()
                }
                exoStartLatch.countDown()
            }
            exoStartLatch.await(1500L, TimeUnit.MILLISECONDS)

            // Sample up to 8 frames over ~2.4 seconds on GL thread
            val deadlineNs = System.nanoTime() + 2_400_000_000L
            while (System.nanoTime() < deadlineNs && fatalErrRef.get() == null) {
                if (frameReady.compareAndSet(true, false)) {
                    val stepLatch = CountDownLatch(1)
                    glHandler.post {
                        runCatching {
                            val texSurf = st ?: return@runCatching
                            val glRend = renderer ?: return@runCatching
                            val targetFbo = fbo ?: return@runCatching
                            texSurf.updateTexImage()
                            texSurf.getTransformMatrix(stMatrix)
                            val disp = VideoTransformMath.computeDisplayInfo(
                                videoWidth = videoW.get(),
                                videoHeight = videoH.get(),
                                unappliedRotationDegrees = videoRot.get(),
                                pixelWidthHeightRatio = videoPar.get(),
                                stMatrix = stMatrix,
                            )
                            val vFrame = VideoLayerFrame(
                                oesTexId = oesTex,
                                stMatrix = stMatrix,
                                displayWidth = disp.displayWidth,
                                displayHeight = disp.displayHeight,
                                manualRotationDeg = disp.manualRotationDeg,
                            )
                            targetFbo.ensure(320, 240)
                            targetFbo.bind()
                            GLES20.glDisable(GLES20.GL_BLEND)
                            GLES20.glClearColor(0f, 0f, 0f, 1f)
                            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                            glRend.drawOesQuad(
                                vFrame = vFrame,
                                w = 320,
                                h = 240,
                                cx = 160f,
                                cy = 120f,
                                dw = 320f,
                                dh = 240f,
                                rotDeg = 0f,
                                flipH = false,
                                flipV = false,
                                cl = 0f, ct = 0f, cr = 0f, cb = 0f,
                                alpha = 1f,
                                wipe = 1.01f,
                                mirror = false,
                            )
                            val bmp = glRend.readbackTexToBitmap(targetFbo.texId, 320, 240)
                            if (bmp != null) {
                                val decoded = SelfTestPatternDecoder.decodeBitmap(bmp)
                                decodedFrames.add(decoded)
                                bmp.recycle()
                            }
                        }.onFailure { t ->
                            fatalErrRef.compareAndSet(null, t.message ?: t::class.java.simpleName)
                        }
                        stepLatch.countDown()
                    }
                    stepLatch.await(400L, TimeUnit.MILLISECONDS)
                    if (decodedFrames.count { it.isValid } >= 6 && decodedFrames.map { it.frameIndex }.distinct().size >= 4) {
                        break
                    }
                } else {
                    Thread.sleep(25L)
                }
            }

            fatalErrRef.get()?.let { err ->
                return PipelineAttempt(false, "$label fail ($err, dec=${decoderNameRef.get()})")
            }
            val seq = SelfTestPatternDecoder.verifySequence(decodedFrames)
            val summary = "$label dec=${decoderNameRef.get()} -> ${seq.reason}"
            PlaybackLog.i("SelfTest $summary")
            return PipelineAttempt(seq.passed, summary)
        } finally {
            val exoRel = CountDownLatch(1)
            exoHandler.post {
                runCatching { player?.release() }
                player = null
                exoRel.countDown()
            }
            runCatching { exoRel.await(600L, TimeUnit.MILLISECONDS) }

            val glRel = CountDownLatch(1)
            glHandler.post {
                runCatching { st?.setOnFrameAvailableListener(null) }
                runCatching { surf?.release() }
                runCatching { st?.release() }
                if (oesTex != 0) runCatching { Gl20Util.deleteTexture(oesTex) }
                runCatching { fbo?.release() }
                runCatching { renderer?.release() }
                runCatching { egl?.release() }
                glRel.countDown()
            }
            runCatching { glRel.await(600L, TimeUnit.MILLISECONDS) }
            runCatching { exoThread.quitSafely() }
            runCatching { glThread.quitSafely() }
        }
    }

    private fun testMmrPipeline(clipFile: File): PipelineAttempt {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(clipFile.absolutePath)
            val decoded = ArrayList<SelfTestPatternDecoder.DecodedSelfTestFrame>(6)
            val stampsUs = longArrayOf(0L, 100_000L, 200_000L, 350_000L, 500_000L, 700_000L)
            for (us in stampsUs) {
                val bmp = mmr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                if (bmp != null) {
                    decoded.add(SelfTestPatternDecoder.decodeBitmap(bmp))
                    bmp.recycle()
                }
            }
            val seq = SelfTestPatternDecoder.verifySequence(decoded)
            val summary = "P3(MMR) -> ${seq.reason}"
            PlaybackLog.i("SelfTest $summary")
            PipelineAttempt(seq.passed, summary)
        } catch (t: Throwable) {
            val msg = "P3(MMR) fail: ${t.message ?: t::class.java.simpleName}"
            PlaybackLog.w("SelfTest $msg", t)
            PipelineAttempt(false, msg)
        } finally {
            runCatching { mmr.release() }
        }
    }
}
