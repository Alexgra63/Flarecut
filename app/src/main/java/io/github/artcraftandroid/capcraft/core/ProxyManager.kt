package io.github.artcraftandroid.capcraft.core

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.github.artcraftandroid.capcraft.core.gl.EglCore
import io.github.artcraftandroid.capcraft.core.gl.EglWindowSurface
import io.github.artcraftandroid.capcraft.core.gl.GlShaders
import io.github.artcraftandroid.capcraft.core.gl.GlUtil
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class ProxyStatus(
    val active: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val fraction: Float = 0f,
)

/**
 * Creates 540p/720p H.264 preview proxy files in `<project>/cache/proxy-*.mp4` for clips larger than
 * 1080p or encoded in HEVC using a GPU OES -> MediaCodec Surface pipeline (zero CPU readback).
 * Previews use verified proxies when finished unless bypassed; exports always read originals.
 */
internal object ProxyManager {
    private val proxyExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "capcraft-proxy").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private val queuedOrDone = ConcurrentHashMap.newKeySet<String>()
    private val mimeCache = ConcurrentHashMap<String, String>()
    @Volatile var currentStatus: ProxyStatus = ProxyStatus()
        private set
    @Volatile var statusListener: ((ProxyStatus) -> Unit)? = null
    private val cancelGeneration = AtomicBoolean(false)

    private fun updateStatus(next: ProxyStatus) {
        currentStatus = next
        statusListener?.invoke(next)
    }

    fun proxyFileFor(projectFolder: File, mediaPath: String): File {
        val f = File(mediaPath)
        val sig = "$mediaPath|${f.length()}|${f.lastModified()}"
        val hash = MessageDigest.getInstance("SHA-1").digest(sig.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(14)
        return File(File(projectFolder, "cache"), "proxy-$hash.mp4")
    }

    fun compatibleCopyFileFor(projectFolder: File, mediaPath: String): File {
        val f = File(mediaPath)
        val sig = "$mediaPath|${f.length()}|${f.lastModified()}"
        val hash = MessageDigest.getInstance("SHA-1").digest(sig.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(14)
        return File(File(projectFolder, "cache"), "compat-$hash.mp4")
    }

    /** Returns the compatible copy if created, else ready proxy file if one exists, else [mediaPath]. */
    fun resolvePlaybackPath(projectFolder: File, mediaPath: String): String {
        if (mediaPath.isBlank()) return mediaPath
        if (AppSettings.bypassProxies) return mediaPath
        val compat = compatibleCopyFileFor(projectFolder, mediaPath)
        if (compat.isFile && compat.length() > 1024L) return compat.absolutePath
        val proxy = proxyFileFor(projectFolder, mediaPath)
        return if (proxy.isFile && proxy.length() > 1024L) proxy.absolutePath else mediaPath
    }

    /** Returns the compatible 8-bit H.264 copy if one was explicitly created for [mediaPath], else [mediaPath]. */
    fun resolveAnalysisPath(projectFolder: File, mediaPath: String): String {
        if (mediaPath.isBlank()) return mediaPath
        val compat = compatibleCopyFileFor(projectFolder, mediaPath)
        return if (compat.isFile && compat.length() > 1024L) compat.absolutePath else mediaPath
    }

    fun createCompatibleCopy(projectFolder: File, srcPath: String, onProgress: (Float) -> Unit): File {
        val dst = compatibleCopyFileFor(projectFolder, srcPath)
        if (dst.isFile && dst.length() > 1024L) {
            onProgress(1f)
            return dst
        }
        transcodeProxy(srcPath, dst, shortTargetOverride = 720, cancelFlag = null, onProgress = onProgress)
        if (!dst.isFile || dst.length() <= 1024L) {
            throw DecodeException(DecodeFailureReason.UNSUPPORTED_CODEC, "could not create compatible copy")
        }
        onProgress(1f)
        return dst
    }

    fun videoMime(path: String): String {
        mimeCache[path]?.let { return it }
        val ext = MediaExtractor()
        val mime = try {
            ext.setDataSource(path)
            (0 until ext.trackCount).asSequence()
                .map { ext.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty() }
                .firstOrNull { it.startsWith("video/") }
                .orEmpty()
        } catch (_: Throwable) {
            ""
        } finally {
            runCatching { ext.release() }
        }
        if (mime.isNotEmpty()) mimeCache[path] = mime
        return mime
    }

    fun needsProxy(path: String): Boolean {
        val info = runCatching { MediaProbe.probe(path) }.getOrNull() ?: return false
        if (info.kind != "video") return false
        if (max(info.width, info.height) > 1920 || min(info.width, info.height) > 1080) return true
        val mime = videoMime(path).lowercase()
        return "hevc" in mime || "h265" in mime || "hvc1" in mime || "hev1" in mime
    }

    /** Enqueues background proxy builds for any qualifying clips in [state]. */
    fun scheduleForTimeline(state: TimelineState) {
        val media = state.mediaList()
        val folder = state.folder
        val targets = mutableListOf<Pair<String, File>>()
        for (i in 0 until media.length()) {
            val m = media.optJSONObject(i) ?: continue
            if (m.optString("kind") != "video") continue
            val path = m.optString("path")
            if (path.isBlank() || !File(path).isFile) continue
            val proxy = proxyFileFor(folder, path)
            if (proxy.isFile && proxy.length() > 1024L) continue
            val key = proxy.absolutePath
            if (key in queuedOrDone) continue
            if (needsProxy(path)) {
                queuedOrDone.add(key)
                targets.add(path to proxy)
            }
        }
        if (targets.isEmpty()) return
        val total = targets.size
        var done = 0
        cancelGeneration.set(false)
        updateStatus(ProxyStatus(active = true, completed = 0, total = total, fraction = 0f))
        for ((srcPath, dstFile) in targets) {
            proxyExecutor.execute {
                if (cancelGeneration.get()) return@execute
                runCatching {
                    transcodeProxy(srcPath, dstFile) { frac ->
                        val overall = ((done + frac) / total.coerceAtLeast(1)).coerceIn(0f, 1f)
                        updateStatus(ProxyStatus(active = true, completed = done, total = total, fraction = overall))
                    }
                }
                done++
                if (done >= total) {
                    updateStatus(ProxyStatus(active = false, completed = total, total = total, fraction = 1f))
                } else {
                    updateStatus(ProxyStatus(active = true, completed = done, total = total, fraction = done.toFloat() / total))
                }
            }
        }
    }

    fun clearState() {
        queuedOrDone.clear()
        mimeCache.clear()
        cancelGeneration.set(true)
        updateStatus(ProxyStatus())
    }

    private fun verifyProxyFile(file: File): Boolean {
        if (!file.isFile || file.length() <= 1024L) return false
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) return false
            val durUs = durMs * 1000L
            val probes = longArrayOf(0L, durUs / 2L, (durUs - 50_000L).coerceAtLeast(0L))
            for (t in probes) {
                val bmp = mmr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: mmr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: return false
                val valid = bmp.width > 0 && bmp.height > 0
                bmp.recycle()
                if (!valid) return false
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun transcodeProxy(
        srcPath: String,
        dstFile: File,
        shortTargetOverride: Int? = null,
        cancelFlag: AtomicBoolean? = cancelGeneration,
        onProgress: (Float) -> Unit,
    ) {
        if (dstFile.isFile && dstFile.length() > 1024L) return
        val info = MediaProbe.probe(srcPath)
        val shortTarget = shortTargetOverride ?: if (min(info.width, info.height) >= 2000) 720 else 540
        val dims = exportSize(info.width.toUInt(), info.height.toUInt(), shortTarget.toUInt())
        val outW = dims[0].toInt()
        val outH = dims[1].toInt()
        val durUs = info.durationUs.coerceAtLeast(100_000L)
        val fps = 30
        val stepUs = 1_000_000L / fps
        val totalFrames = max(1, (durUs / stepUs).toInt())

        dstFile.parentFile?.mkdirs()
        val tmpFile = File(dstFile.parentFile, "${dstFile.name}.tmp")
        tmpFile.delete()

        var finished = runCatching {
            transcodeProxyGpuOes(srcPath, tmpFile, outW, outH, shortTarget, fps, stepUs, totalFrames, cancelFlag, onProgress)
        }.getOrElse { false }

        if (!finished && cancelFlag?.get() != true) {
            tmpFile.delete()
            finished = transcodeProxyCpuFallback(srcPath, tmpFile, outW, outH, shortTarget, fps, stepUs, totalFrames, cancelFlag, onProgress)
        }

        if (finished && !verifyProxyFile(tmpFile)) {
            CapCraftDecode.logError(srcPath, "proxy-verify", DecodeFailureReason.UNSUPPORTED_CODEC, "proxy failed verification")
            finished = false
        }

        if (finished) {
            VideoDecoderPool.evictPath(srcPath)
            if (!tmpFile.renameTo(dstFile)) {
                tmpFile.copyTo(dstFile, overwrite = true)
                tmpFile.delete()
            }
        } else {
            tmpFile.delete()
        }
    }

    private fun transcodeProxyGpuOes(
        srcPath: String,
        tmpFile: File,
        outW: Int,
        outH: Int,
        shortTarget: Int,
        fps: Int,
        stepUs: Long,
        totalFrames: Int,
        cancelFlag: AtomicBoolean?,
        onProgress: (Float) -> Unit,
    ): Boolean {
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var encInputSurface: Surface? = null
        var eglCore: EglCore? = null
        var eglWindow: EglWindowSurface? = null
        var oesProg: GlShaders.OesBlitProgram? = null
        var oesTexId = 0
        var st: SurfaceTexture? = null
        var decSurface: Surface? = null
        var stThread: HandlerThread? = null
        var source: VideoFrameSource? = null
        var muxerStarted = false
        var written = 0
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, if (shortTarget >= 720) 4_000_000 else 2_500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { encoder = it }
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encSurf = enc.createInputSurface().also { encInputSurface = it }
            enc.start()

            val egl = EglCore(recordable = true).also { eglCore = it }
            val win = EglWindowSurface(egl, encSurf, releaseNativeSurface = false).also { eglWindow = it }
            win.makeCurrent()

            val prog = GlShaders.OesBlitProgram().also { oesProg = it }
            oesTexId = GlUtil.createOesTexture()

            val ht = HandlerThread("flarecut-proxy-st").apply { start() }.also { stThread = it }
            val stHandler = Handler(ht.looper)
            val frameLock = Object()
            var frameAvailable = false
            val tex = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(outW, outH)
                setOnFrameAvailableListener({
                    synchronized(frameLock) {
                        frameAvailable = true
                        frameLock.notifyAll()
                    }
                }, stHandler)
            }.also { st = it }
            val dSurf = Surface(tex).also { decSurface = it }

            val opened = VideoFrameSource.open(srcPath, targetWidth = outW, surface = dSurf, allowMmrFallback = false)
            source = opened
            opened.primeSurfaceAt(0L)

            val mx = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also {
                it.setOrientationHint(0)
                muxer = it
            }
            var track = -1
            val bufInfo = MediaCodec.BufferInfo()
            val pending = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()

            fun drain(eos: Boolean) {
                if (eos) enc.signalEndOfInputStream()
                var retries = 0
                while (true) {
                    val idx = enc.dequeueOutputBuffer(bufInfo, if (eos) 10_000 else 0)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            retries = 0
                            if (track < 0) {
                                track = mx.addTrack(enc.outputFormat)
                                mx.start()
                                muxerStarted = true
                                while (pending.isNotEmpty()) {
                                    val (bytes, bi) = pending.removeFirst()
                                    mx.writeSampleData(track, java.nio.ByteBuffer.wrap(bytes), bi)
                                }
                            }
                        }
                        idx >= 0 -> {
                            retries = 0
                            val b = enc.getOutputBuffer(idx)
                            if (b != null && bufInfo.size > 0 && (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                val pts = (written.toLong() * 1_000_000L) / fps
                                if (muxerStarted && track >= 0) {
                                    b.position(bufInfo.offset)
                                    b.limit(bufInfo.offset + bufInfo.size)
                                    val wi = MediaCodec.BufferInfo().apply { set(bufInfo.offset, bufInfo.size, pts, bufInfo.flags) }
                                    mx.writeSampleData(track, b, wi)
                                } else {
                                    val bytes = ByteArray(bufInfo.size)
                                    b.position(bufInfo.offset); b.limit(bufInfo.offset + bufInfo.size); b.get(bytes)
                                    val wi = MediaCodec.BufferInfo().apply { set(0, bytes.size, pts, bufInfo.flags) }
                                    pending.addLast(bytes to wi)
                                }
                                written++
                            }
                            enc.releaseOutputBuffer(idx, false)
                            if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                        idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!eos || ++retries > 200) break
                    }
                }
            }

            val mvpIdentity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            val perspIdentity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            val stMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            var renderedAny = false

            for (f in 0 until totalFrames) {
                if (cancelFlag?.get() == true) return false
                if (f > 0 && f % 15 == 0) {
                    val req = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                    runCatching { enc.setParameters(req) }
                }
                val atUs = f.toLong() * stepUs
                val res = opened.renderToSurface(atUs, sequentialHint = true)
                if (res.frameReleased) {
                    synchronized(frameLock) {
                        val deadline = System.currentTimeMillis() + 80L
                        while (!frameAvailable) {
                            val rem = deadline - System.currentTimeMillis()
                            if (rem <= 0L) break
                            runCatching { frameLock.wait(rem) }
                        }
                        frameAvailable = false
                    }
                    tex.updateTexImage()
                    tex.getTransformMatrix(stMatrix)
                    renderedAny = true
                }
                if (renderedAny) {
                    GLES30.glViewport(0, 0, outW, outH)
                    GLES30.glClearColor(0f, 0f, 0f, 1f)
                    GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                    prog.use()
                    GLES30.glUniformMatrix4fv(prog.uMvp, 1, false, mvpIdentity, 0)
                    GLES30.glUniformMatrix3fv(prog.uPersp, 1, false, perspIdentity, 0)
                    GLES30.glUniformMatrix4fv(prog.uTexMat, 1, false, stMatrix, 0)
                    GLES30.glUniform1f(prog.uFlipX, 0f)
                    GLES30.glUniform1f(prog.uFlipY, 0f)
                    val rot = opened.rotationDeg
                    val stUnrotated = stMatrix[0] > 0.5f && stMatrix[5] < -0.5f && abs(stMatrix[1]) < 0.1f && abs(stMatrix[4]) < 0.1f
                    val manualRotRad = if (rot != 0 && stUnrotated) Math.toRadians(rot.toDouble()).toFloat() else 0f
                    GLES30.glUniform1f(prog.uManualRotRad, manualRotRad)
                    GLES30.glUniform4f(prog.uCrop, 0f, 0f, 0f, 0f)
                    GLES30.glUniform1f(prog.uAlpha, 1f)
                    GLES30.glUniform1f(prog.uWipeProgress, 1.01f)
                    GLES30.glUniform1i(prog.uMirrorWrap, 0)
                    GLES30.glUniform1i(prog.uHasReframe, 0)
                    GLES30.glUniform1i(prog.uBorderMode, 0)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                    GLES30.glUniform1i(prog.uTex, 0)
                    GlUtil.drawUnitQuad(prog.aPos, prog.aUv)

                    win.setPresentationTime(f.toLong() * 1_000_000_000L / fps)
                    win.swapBuffers()
                }
                drain(false)
                if (f % 5 == 0) onProgress(f.toFloat() / totalFrames)
            }
            drain(true)
            return muxerStarted && written > 0
        } finally {
            runCatching { source?.release() }
            runCatching { oesProg?.release() }
            if (oesTexId != 0) runCatching { GlUtil.deleteTexture(oesTexId) }
            runCatching { eglWindow?.release() }
            runCatching { eglCore?.release() }
            runCatching { decSurface?.release() }
            runCatching { st?.release() }
            runCatching { stThread?.quitSafely() }
            runCatching { encInputSurface?.release() }
            runCatching { encoder?.stop(); encoder?.release() }
            if (muxerStarted && written > 0) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    private fun transcodeProxyCpuFallback(
        srcPath: String,
        tmpFile: File,
        outW: Int,
        outH: Int,
        shortTarget: Int,
        fps: Int,
        stepUs: Long,
        totalFrames: Int,
        cancelFlag: AtomicBoolean?,
        onProgress: (Float) -> Unit,
    ): Boolean {
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var surface: Surface? = null
        var muxerStarted = false
        var written = 0
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, if (shortTarget >= 720) 4_000_000 else 2_500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { encoder = it }
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surf = enc.createInputSurface().also { surface = it }
            enc.start()
            val mx = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also {
                it.setOrientationHint(0)
                muxer = it
            }
            var track = -1
            val bufInfo = MediaCodec.BufferInfo()
            val pending = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)

            fun drain(eos: Boolean) {
                if (eos) enc.signalEndOfInputStream()
                var retries = 0
                while (true) {
                    val idx = enc.dequeueOutputBuffer(bufInfo, if (eos) 10_000 else 0)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            retries = 0
                            if (track < 0) {
                                track = mx.addTrack(enc.outputFormat)
                                mx.start()
                                muxerStarted = true
                                while (pending.isNotEmpty()) {
                                    val (bytes, bi) = pending.removeFirst()
                                    mx.writeSampleData(track, java.nio.ByteBuffer.wrap(bytes), bi)
                                }
                            }
                        }
                        idx >= 0 -> {
                            retries = 0
                            val b = enc.getOutputBuffer(idx)
                            if (b != null && bufInfo.size > 0 && (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                val pts = (written.toLong() * 1_000_000L) / fps
                                if (muxerStarted && track >= 0) {
                                    b.position(bufInfo.offset)
                                    b.limit(bufInfo.offset + bufInfo.size)
                                    val wi = MediaCodec.BufferInfo().apply { set(bufInfo.offset, bufInfo.size, pts, bufInfo.flags) }
                                    mx.writeSampleData(track, b, wi)
                                } else {
                                    val bytes = ByteArray(bufInfo.size)
                                    b.position(bufInfo.offset); b.limit(bufInfo.offset + bufInfo.size); b.get(bytes)
                                    val wi = MediaCodec.BufferInfo().apply { set(0, bytes.size, pts, bufInfo.flags) }
                                    pending.addLast(bytes to wi)
                                }
                                written++
                            }
                            enc.releaseOutputBuffer(idx, false)
                            if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                        idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!eos || ++retries > 200) break
                    }
                }
            }

            val source = runCatching {
                VideoFrameSource.open(srcPath, targetWidth = outW, surface = null, allowMmrFallback = true)
            }.getOrNull()
            try {
                for (f in 0 until totalFrames) {
                    if (cancelFlag?.get() == true) return false
                    if (f > 0 && f % 15 == 0) {
                        val req = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                        runCatching { enc.setParameters(req) }
                    }
                    val atUs = f.toLong() * stepUs
                    val bmp = source?.frameAt(atUs, sequentialHint = true)
                        ?: VideoFrameSource.mmrScaledFrame(srcPath, atUs, outW, outH)
                    if (bmp != null) {
                        val c: Canvas = surf.lockCanvas(null)
                        c.drawBitmap(bmp, null, Rect(0, 0, outW, outH), paint)
                        surf.unlockCanvasAndPost(c)
                    }
                    drain(false)
                    if (f % 5 == 0) onProgress(f.toFloat() / totalFrames)
                }
            } finally {
                source?.release()
            }
            drain(true)
            return muxerStarted && written > 0
        } finally {
            runCatching { surface?.release() }
            runCatching { encoder?.stop(); encoder?.release() }
            if (muxerStarted && written > 0) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }
}

