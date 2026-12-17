package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val exportCancelled = AtomicBoolean(false)
private val exportRunning = AtomicBoolean(false)

fun exportSize(width: UInt, height: UInt, resolution: UInt): List<UInt> {
    val w = width.toInt().coerceAtLeast(2)
    val h = height.toInt().coerceAtLeast(2)
    val short = resolution.toInt().coerceAtLeast(144)
    return if (w <= h) {
        val outH = even((h.toDouble() * short / w).roundToInt())
        listOf(even(short).toUInt(), outH.toUInt())
    } else {
        val outW = even((w.toDouble() * short / h).roundToInt())
        listOf(outW.toUInt(), even(short).toUInt())
    }
}

fun suggestedBitrateKbps(width: UInt, height: UInt, fps: UInt): UInt {
    val pixels = width.toDouble() * height.toDouble()
    val fpsScale = (fps.toDouble() / 30.0).coerceIn(0.8, 2.0)
    return ((pixels / (1080.0 * 1920.0)) * 12000.0 * fpsScale).roundToInt().coerceIn(2500, 60000).toUInt()
}

fun cancelExport() {
    exportCancelled.set(true)
}

fun startExport(session: MobileSession, settings: ExportSettings, listener: ExportListener) {
    if (!exportRunning.compareAndSet(false, true)) {
        throw MobileException.Busy("An export is already running.")
    }
    exportCancelled.set(false)
    thread(name = "capcraft-export", isDaemon = true) {
        var vCodec: MediaCodec? = null
        var aCodec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var inputSurface: android.view.Surface? = null
        var muxerStarted = false
        var codecsReleased = false
        var muxerReleased = false
        var vSamplesWritten = 0
        var aSamplesWritten = 0
        var hasAudio = false
        var finishedCleanly = false
        val outFile = File(settings.output).apply { parentFile?.mkdirs() }
        try {
            val view = session.view()
            val dims = exportSize(view.width, view.height, settings.resolution)
            val outW = dims[0].toInt()
            val outH = dims[1].toInt()
            val fps = settings.fps.toInt().coerceIn(15, 60)
            val bitrateKbps = if (settings.bitrateKbps > 0u) settings.bitrateKbps.toInt() else suggestedBitrateKbps(dims[0], dims[1], settings.fps).toInt()
            val durationUs = view.durationUs.coerceAtLeast(500_000L)
            val totalFrames = max(1, ((durationUs / 1_000_000.0) * fps).roundToInt())

            val mime = if (settings.hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            fun makeVideoFormat(codecMime: String) = MediaFormat.createVideoFormat(codecMime, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            val videoEncoder = runCatching {
                MediaCodec.createEncoderByType(mime).apply { configure(makeVideoFormat(mime), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
            }.getOrElse {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(
                        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                            setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
                            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        },
                        null,
                        null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE,
                    )
                }
            }.also { vCodec = it }
            val surface = videoEncoder.createInputSurface()
            inputSurface = surface
            videoEncoder.start()

            // Mix timeline audio & configure AAC encoder if any audible audio exists
            val state = session.internalState()
            val mixedPcm = AudioMixer.mixTimelineRange(state, 0.0, usToSec(durationUs))
            hasAudio = mixedPcm.any { it.toInt() != 0 }
            if (hasAudio) {
                val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AudioMixer.SAMPLE_RATE, 2).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                }
                aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }

            val mp4Muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            var vTrack = -1
            var aTrack = -1
            val vInfo = MediaCodec.BufferInfo()
            val aInfo = MediaCodec.BufferInfo()
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)

            val pendingVideo = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()
            val pendingAudio = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()
            var lastAudioPtsUs = -1L

            fun copyPacket(buf: java.nio.ByteBuffer, info: MediaCodec.BufferInfo, ptsUs: Long): Pair<ByteArray, MediaCodec.BufferInfo> {
                val bytes = ByteArray(info.size)
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                buf.get(bytes)
                val copyInfo = MediaCodec.BufferInfo().apply { set(0, bytes.size, ptsUs, info.flags) }
                return bytes to copyInfo
            }

            fun writeVideoPacket(buf: java.nio.ByteBuffer, info: MediaCodec.BufferInfo) {
                val ptsUs = (vSamplesWritten.toLong() * 1_000_000L) / fps
                if (muxerStarted && vTrack >= 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val writeInfo = MediaCodec.BufferInfo().apply { set(info.offset, info.size, ptsUs, info.flags) }
                    mp4Muxer.writeSampleData(vTrack, buf, writeInfo)
                } else {
                    pendingVideo.addLast(copyPacket(buf, info, ptsUs))
                }
                vSamplesWritten++
            }

            fun writeAudioPacket(buf: java.nio.ByteBuffer, info: MediaCodec.BufferInfo) {
                val safePts = max(lastAudioPtsUs + 1L, info.presentationTimeUs.coerceAtLeast(0L))
                lastAudioPtsUs = safePts
                if (muxerStarted && aTrack >= 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val writeInfo = MediaCodec.BufferInfo().apply { set(info.offset, info.size, safePts, info.flags) }
                    mp4Muxer.writeSampleData(aTrack, buf, writeInfo)
                } else {
                    pendingAudio.addLast(copyPacket(buf, info, safePts))
                }
                aSamplesWritten++
            }

            fun tryStartMuxer() {
                if (!muxerStarted && vTrack >= 0 && (!hasAudio || aTrack >= 0)) {
                    mp4Muxer.start()
                    muxerStarted = true
                    while (pendingVideo.isNotEmpty()) {
                        val (bytes, info) = pendingVideo.removeFirst()
                        mp4Muxer.writeSampleData(vTrack, java.nio.ByteBuffer.wrap(bytes), info)
                    }
                    while (pendingAudio.isNotEmpty()) {
                        val (bytes, info) = pendingAudio.removeFirst()
                        mp4Muxer.writeSampleData(aTrack, java.nio.ByteBuffer.wrap(bytes), info)
                    }
                }
            }

            fun drainVideo(eos: Boolean) {
                if (eos) videoEncoder.signalEndOfInputStream()
                var idleRetries = 0
                while (true) {
                    val idx = videoEncoder.dequeueOutputBuffer(vInfo, if (eos) 10_000 else 0)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            idleRetries = 0
                            if (vTrack < 0) {
                                vTrack = mp4Muxer.addTrack(videoEncoder.outputFormat)
                                tryStartMuxer()
                            }
                        }
                        idx >= 0 -> {
                            idleRetries = 0
                            val buf = videoEncoder.getOutputBuffer(idx)
                            if (buf != null && vInfo.size > 0 && (vInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                writeVideoPacket(buf, vInfo)
                            }
                            videoEncoder.releaseOutputBuffer(idx, false)
                            if ((vInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                        idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!eos || ++idleRetries > 200) break
                        }
                    }
                }
            }

            // Prime AAC encoder just enough to register its output track format, keeping audioOffset intact (no flush)
            var audioOffset = 0
            var audioInputDone = (aCodec == null)
            var audioOutputDone = (aCodec == null)
            if (aCodec != null) {
                val chunk = 1024 * 2
                var primeIdle = 0
                while (aTrack < 0 && !audioOutputDone && !exportCancelled.get() && primeIdle < 200) {
                    if (!audioInputDone) {
                        val inIdx = aCodec.dequeueInputBuffer(5000)
                        if (inIdx >= 0) {
                            val inBuf = aCodec.getInputBuffer(inIdx)!!
                            inBuf.clear()
                            inBuf.order(ByteOrder.LITTLE_ENDIAN)
                            val avail = min(chunk, mixedPcm.size - audioOffset)
                            val ptsUs = ((audioOffset / 2).toLong() * 1_000_000L) / AudioMixer.SAMPLE_RATE
                            if (avail <= 0) {
                                aCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                audioInputDone = true
                            } else {
                                val cap = min(avail, inBuf.remaining() / 2)
                                for (k in 0 until cap) inBuf.putShort(mixedPcm[audioOffset + k])
                                aCodec.queueInputBuffer(inIdx, 0, cap * 2, ptsUs, 0)
                                audioOffset += cap
                            }
                        }
                    }
                    val outIdx = aCodec.dequeueOutputBuffer(aInfo, 5000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            primeIdle = 0
                            if (aTrack < 0) aTrack = mp4Muxer.addTrack(aCodec.outputFormat)
                            tryStartMuxer()
                        }
                        outIdx >= 0 -> {
                            primeIdle = 0
                            val buf = aCodec.getOutputBuffer(outIdx)
                            if (buf != null && aInfo.size > 0 && (aInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                writeAudioPacket(buf, aInfo)
                            }
                            aCodec.releaseOutputBuffer(outIdx, false)
                            if ((aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) audioOutputDone = true
                        }
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> primeIdle++
                    }
                }
                if (aTrack < 0) {
                    // Fallback: could not negotiate AAC track cleanly; disable audio rather than corrupting muxer
                    hasAudio = false
                    audioOutputDone = true
                }
            }

            var exportBmp: Bitmap? = null
            var glCore: io.github.artcraftandroid.capcraft.core.gl.EglCore? = null
            var glSurface: io.github.artcraftandroid.capcraft.core.gl.EglWindowSurface? = null
            var glComp: io.github.artcraftandroid.capcraft.core.gl.GlCompositor? = null
            var useGlExport = true
            try {
                glCore = io.github.artcraftandroid.capcraft.core.gl.EglCore(recordable = true)
                glSurface = io.github.artcraftandroid.capcraft.core.gl.EglWindowSurface(glCore, surface, releaseNativeSurface = false).apply { makeCurrent() }
                glComp = io.github.artcraftandroid.capcraft.core.gl.GlCompositor()
            } catch (t: Throwable) {
                CapCraftDecode.logError(outFile.name, "gl-export-init", DecodeFailureReason.UNSUPPORTED_CODEC, t.message ?: "GL export init failed")
                runCatching { glComp?.release() }; glComp = null
                runCatching { glSurface?.release() }; glSurface = null
                runCatching { glCore?.release() }; glCore = null
                useGlExport = false
            }
            try {
                for (f in 0 until totalFrames) {
                    if (exportCancelled.get()) {
                        listener.onFailed("Export cancelled", true)
                        return@thread
                    }
                    val tUs = (f.toLong() * 1_000_000L) / fps
                    if (useGlExport && glComp != null && glSurface != null) {
                        try {
                            glSurface.makeCurrent()
                            session.withState { s ->
                                glComp.renderFrame(
                                    state = s,
                                    timeUs = tUs,
                                    outWidth = outW,
                                    outHeight = outH,
                                    motion = Motion.PLAYING,
                                    tier = PreviewTier.FULL,
                                    useProxies = false,
                                    targetFboId = 0,
                                )
                            }
                            glSurface.setPresentationTime(tUs * 1000L)
                            glSurface.swapBuffers()
                        } catch (t: Throwable) {
                            CapCraftDecode.logError(outFile.name, "gl-export-frame", DecodeFailureReason.UNSUPPORTED_CODEC, t.message ?: "GL frame error")
                            useGlExport = false
                            val bmp = session.withState { s ->
                                Compositor.renderFrame(
                                    state = s,
                                    timeUs = tUs,
                                    outWidth = outW,
                                    outHeight = outH,
                                    motion = Motion.PLAYING,
                                    tier = PreviewTier.FULL,
                                    useProxies = false,
                                    intoBitmap = exportBmp,
                                )
                            }
                            exportBmp = bmp
                            val c = surface.lockCanvas(null)
                            c.drawBitmap(bmp, null, Rect(0, 0, outW, outH), paint)
                            surface.unlockCanvasAndPost(c)
                        }
                    } else {
                        val bmp = session.withState { s ->
                            Compositor.renderFrame(
                                state = s,
                                timeUs = tUs,
                                outWidth = outW,
                                outHeight = outH,
                                motion = Motion.PLAYING,
                                tier = PreviewTier.FULL,
                                useProxies = false,
                                intoBitmap = exportBmp,
                            )
                        }
                        exportBmp = bmp
                        val c = surface.lockCanvas(null)
                        c.drawBitmap(bmp, null, Rect(0, 0, outW, outH), paint)
                        surface.unlockCanvasAndPost(c)
                    }
                    drainVideo(false)
                    listener.onProgress((f + 1).toFloat() / totalFrames * if (hasAudio) 0.9f else 1f)
                }
            } finally {
                exportBmp?.recycle()
                runCatching { glComp?.release() }
                runCatching { glSurface?.release() }
                runCatching { glCore?.release() }
            }
            drainVideo(true)
            surface.release()
            inputSurface = null

            // Continue feeding & draining remaining audio samples from audioOffset through EOS
            if (aCodec != null && hasAudio && aTrack >= 0) {
                val chunk = 1024 * 2
                var idleRetries = 0
                while (!audioOutputDone && !exportCancelled.get()) {
                    if (!audioInputDone) {
                        val inIdx = aCodec.dequeueInputBuffer(5000)
                        if (inIdx >= 0) {
                            val inBuf = aCodec.getInputBuffer(inIdx)!!
                            inBuf.clear()
                            inBuf.order(ByteOrder.LITTLE_ENDIAN)
                            val avail = min(chunk, mixedPcm.size - audioOffset)
                            val ptsUs = ((audioOffset / 2).toLong() * 1_000_000L) / AudioMixer.SAMPLE_RATE
                            if (avail <= 0) {
                                aCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                audioInputDone = true
                            } else {
                                val cap = min(avail, inBuf.remaining() / 2)
                                for (k in 0 until cap) inBuf.putShort(mixedPcm[audioOffset + k])
                                aCodec.queueInputBuffer(inIdx, 0, cap * 2, ptsUs, 0)
                                audioOffset += cap
                            }
                        }
                    }
                    val outIdx = aCodec.dequeueOutputBuffer(aInfo, 5000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            idleRetries = 0
                            if (aTrack < 0) aTrack = mp4Muxer.addTrack(aCodec.outputFormat)
                            tryStartMuxer()
                        }
                        outIdx >= 0 -> {
                            idleRetries = 0
                            val buf = aCodec.getOutputBuffer(outIdx)
                            if (buf != null && aInfo.size > 0 && (aInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                writeAudioPacket(buf, aInfo)
                            }
                            aCodec.releaseOutputBuffer(outIdx, false)
                            if ((aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) audioOutputDone = true
                        }
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (audioInputDone && ++idleRetries > 200) break
                        }
                    }
                }
            }

            if (exportCancelled.get()) {
                listener.onFailed("Export cancelled", true)
                return@thread
            }
            if (!muxerStarted || vSamplesWritten == 0) {
                throw IllegalStateException("Video encoder produced no frames.")
            }
            if (hasAudio && aSamplesWritten == 0) {
                throw IllegalStateException("Audio encoder produced no samples.")
            }

            runCatching { videoEncoder.stop() }; runCatching { videoEncoder.release() }
            runCatching { aCodec?.stop() }; runCatching { aCodec?.release() }
            codecsReleased = true
            mp4Muxer.stop()
            muxerStarted = false
            mp4Muxer.release()
            muxerReleased = true
            finishedCleanly = true

            listener.onProgress(1f)
            listener.onDone(outFile.absolutePath)
        } catch (t: Throwable) {
            listener.onFailed(t.message ?: "Export failed", exportCancelled.get())
        } finally {
            runCatching { inputSurface?.release() }
            if (!codecsReleased) {
                runCatching { vCodec?.stop() }; runCatching { vCodec?.release() }
                runCatching { aCodec?.stop() }; runCatching { aCodec?.release() }
            }
            if (!muxerReleased && muxer != null) {
                if (muxerStarted && vSamplesWritten > 0 && (!hasAudio || aSamplesWritten > 0)) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
            if (!finishedCleanly) {
                runCatching { outFile.delete() }
            }
            exportRunning.set(false)
        }
    }
}

fun startGifExport(session: MobileSession, settings: GifSettings, listener: ExportListener) {
    if (!exportRunning.compareAndSet(false, true)) {
        throw MobileException.Busy("An export is already running.")
    }
    exportCancelled.set(false)
    thread(name = "capcraft-gif", isDaemon = true) {
        try {
            val view = session.view()
            val dims = exportSize(view.width, view.height, settings.shortSide.coerceIn(120u, 720u))
            val w = dims[0].toInt()
            val h = dims[1].toInt()
            val fps = settings.fps.toInt().coerceIn(5, 24)
            val durUs = view.durationUs.coerceAtLeast(500_000L)
            val total = max(1, ((durUs / 1_000_000.0) * fps).roundToInt()).coerceAtMost(240)
            val outFile = File(settings.output).apply { parentFile?.mkdirs() }
            BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                val enc = SimpleGifWriter(out, w, h, 100 / fps)
                val state = session.internalState()
                var gifBmp: Bitmap? = null
                try {
                    for (i in 0 until total) {
                        if (exportCancelled.get()) {
                            outFile.delete()
                            listener.onFailed("Export cancelled", true)
                            return@thread
                        }
                        val tUs = (i.toLong() * durUs) / total
                        val bmp = Compositor.renderFrame(
                            state = state,
                            timeUs = tUs,
                            outWidth = w,
                            outHeight = h,
                            motion = Motion.PLAYING,
                            tier = PreviewTier.FULL,
                            useProxies = false,
                            intoBitmap = gifBmp,
                        )
                        gifBmp = bmp
                        enc.addFrame(bmp)
                        listener.onProgress((i + 1).toFloat() / total)
                    }
                } finally {
                    gifBmp?.recycle()
                }
                enc.finish()
            }
            listener.onProgress(1f)
            listener.onDone(outFile.absolutePath)
        } catch (t: Throwable) {
            listener.onFailed(t.message ?: "GIF export failed", exportCancelled.get())
        } finally {
            exportRunning.set(false)
        }
    }
}

/** Compact GIF89a writer using 6-7-6 RGB palette (252 colors) + LZW compression. */
private class SimpleGifWriter(private val out: OutputStream, private val w: Int, private val h: Int, private val delayCs: Int) {
    private val palette = ByteArray(256 * 3)

    init {
        var idx = 0
        for (r in 0 until 6) for (g in 0 until 7) for (b in 0 until 6) {
            palette[idx++] = (r * 51).toByte()
            palette[idx++] = (g * 42).toByte()
            palette[idx++] = (b * 51).toByte()
        }
        out.write("GIF89a".toByteArray())
        writeShort(w); writeShort(h)
        out.write(0xF7) // global color table, 8-bit color, 256 entries
        out.write(0); out.write(0)
        out.write(palette)
        // Netscape loop extension
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 0x0B))
        out.write("NETSCAPE2.0".toByteArray())
        out.write(byteArrayOf(0x03, 0x01, 0x00, 0x00, 0x00))
    }

    fun addFrame(bmp: Bitmap) {
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val indexed = ByteArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (((c shr 16) and 0xFF) * 5 + 127) / 255
            val g = (((c shr 8) and 0xFF) * 6 + 127) / 255
            val b = ((c and 0xFF) * 5 + 127) / 255
            indexed[i] = (r * 42 + g * 6 + b).toByte()
        }
        out.write(byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0x00))
        writeShort(delayCs.coerceAtLeast(2))
        out.write(byteArrayOf(0x00, 0x00))
        out.write(0x2C)
        writeShort(0); writeShort(0); writeShort(w); writeShort(h)
        out.write(0x00)
        writeLzw(indexed)
    }

    fun finish() {
        out.write(0x3B)
        out.flush()
    }

    private fun writeShort(v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    private fun writeLzw(indices: ByteArray) {
        out.write(8) // LZW min code size
        // Emit uncompressed clear-code chunks for clean speed and simplicity
        val block = ByteArray(255)
        var pos = 0
        var bits = 0
        var bitCount = 0
        fun emit(code: Int, width: Int) {
            bits = bits or (code shl bitCount)
            bitCount += width
            while (bitCount >= 8) {
                block[pos++] = (bits and 0xFF).toByte()
                if (pos == 254) {
                    out.write(pos); out.write(block, 0, pos); pos = 0
                }
                bits = bits ushr 8
                bitCount -= 8
            }
        }
        emit(256, 9) // Clear
        var countSinceClear = 0
        for (b in indices) {
            emit(b.toInt() and 0xFF, 9)
            countSinceClear++
            if (countSinceClear >= 240) {
                emit(256, 9)
                countSinceClear = 0
            }
        }
        emit(257, 9) // EOI
        if (bitCount > 0) block[pos++] = (bits and 0xFF).toByte()
        if (pos > 0) {
            out.write(pos); out.write(block, 0, pos)
        }
        out.write(0)
    }
}
