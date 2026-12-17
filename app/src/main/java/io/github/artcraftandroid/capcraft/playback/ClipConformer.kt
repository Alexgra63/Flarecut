package io.github.artcraftandroid.capcraft.playback

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import io.github.artcraftandroid.capcraft.core.ClipTiming
import io.github.artcraftandroid.capcraft.core.MediaProbe
import io.github.artcraftandroid.capcraft.core.TimelineState
import io.github.artcraftandroid.capcraft.core.even
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Converts reversed or speed-curved video clips into forward 1x H.264 `.mp4` files cached under
 * `<project>/cache/conformed_<hash>.mp4` so Media3 ExoPlayer plays them forward smoothly without stalls.
 */
internal class ClipConformer(
    private val onProgress: (ConformStatus) -> Unit,
    private val onClipConformed: (clipId: String, conformedPath: String) -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "flarecut-conformer").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val readyPaths = ConcurrentHashMap<String, String>()
    @Volatile private var cancelled = false

    fun needsConform(clip: JSONObject): Boolean {
        if (clip.optBoolean("reversed", false)) return true
        val curve = clip.optJSONArray("speedCurve")
        return curve != null && curve.length() >= 2
    }

    fun conformedFileFor(projectFolder: String, clip: JSONObject, mediaPath: String): File {
        val src = File(mediaPath)
        val rawKey = "$mediaPath|${src.length()}|${src.lastModified()}|${ClipTiming.timingSignature(clip)}"
        val hash = MessageDigest.getInstance("SHA-1").digest(rawKey.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(16)
        val cacheDir = File(projectFolder, "cache").apply { mkdirs() }
        return File(cacheDir, "conformed_$hash.mp4")
    }

    fun snapshotReadyConformedPaths(snapshot: TimelineSnapshot): Map<String, String> {
        val out = HashMap<String, String>()
        val state = runCatching { snapshot.buildState() }.getOrNull() ?: return out
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (state.clipKindOf(c) != "video") continue
            if (!needsConform(c)) continue
            val media = state.findMedia(c.optString("mediaId")) ?: continue
            val mediaPath = media.optString("path").orEmpty()
            if (mediaPath.isBlank()) continue
            val file = conformedFileFor(snapshot.folder, c, mediaPath)
            if (file.isFile && file.length() > 1024L) {
                val cid = c.optString("id")
                readyPaths[cid] = file.absolutePath
                out[cid] = file.absolutePath
            }
        }
        return out
    }

    fun scheduleMissingForSnapshot(snapshot: TimelineSnapshot) {
        if (cancelled) return
        val state = runCatching { snapshot.buildState() }.getOrNull() ?: return
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (state.clipKindOf(c) != "video") continue
            if (!needsConform(c)) continue
            val cid = c.optString("id")
            val media = state.findMedia(c.optString("mediaId")) ?: continue
            val mediaPath = media.optString("path").orEmpty()
            if (mediaPath.isBlank() || !File(mediaPath).isFile) continue
            val outFile = conformedFileFor(snapshot.folder, c, mediaPath)
            if (outFile.isFile && outFile.length() > 1024L) {
                readyPaths[cid] = outFile.absolutePath
                continue
            }
            val key = outFile.absolutePath
            if (!inFlight.add(key)) continue
            val clipCopy = JSONObject(c.toString())
            val mediaDur = media.optDouble("duration", 0.0)
            val label = if (clipCopy.optBoolean("reversed", false)) "Reversing clip" else "Conforming speed curve"
            executor.execute {
                try {
                    if (cancelled) return@execute
                    conformSingleClip(cid, clipCopy, mediaPath, mediaDur, outFile, label)
                } catch (t: Throwable) {
                    PlaybackLog.w("ClipConformer failed for $cid", t)
                } finally {
                    inFlight.remove(key)
                    onProgress(ConformStatus(active = false))
                }
            }
        }
    }

    private fun conformSingleClip(
        clipId: String,
        clip: JSONObject,
        mediaPath: String,
        mediaDurSec: Double,
        target: File,
        label: String,
    ) {
        if (target.isFile && target.length() > 1024L) {
            readyPaths[clipId] = target.absolutePath
            onClipConformed(clipId, target.absolutePath)
            return
        }
        val probe = runCatching { MediaProbe.probe(mediaPath) }.getOrNull() ?: return
        val srcW = probe.width.coerceAtLeast(320)
        val srcH = probe.height.coerceAtLeast(240)
        val short = min(srcW, srcH).coerceAtLeast(1)
        val scale = if (short > 540) 540f / short else 1f
        val outW = even((srcW * scale).roundToInt()).coerceIn(64, 1280)
        val outH = even((srcH * scale).roundToInt()).coerceIn(64, 1280)
        val fps = 24
        val clipDurSec = clip.optDouble("duration", 1.0).coerceAtLeast(0.1)
        val totalFrames = (clipDurSec * fps).roundToInt().coerceIn(2, 24 * 120)

        val temp = File(target.parentFile, "${target.name}.part")
        temp.delete()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 2_200_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        val muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var trackIndex = -1
        encoder.start()
        val info = MediaCodec.BufferInfo()
        val fixedInfo = MediaCodec.BufferInfo()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        var muxedFrames = 0L
        val frameStepUs = 1_000_000L / fps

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
                        fixedInfo.set(info.offset, info.size, muxedFrames * frameStepUs, info.flags)
                        muxer.writeSampleData(trackIndex, buf, fixedInfo)
                        muxedFrames++
                    }
                    encoder.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }

        try {
            onProgress(ConformStatus(active = true, progress = 0.02f, clipId = clipId, label = label))
            for (f in 0 until totalFrames) {
                if (cancelled) return
                val localSec = (f.toDouble() / totalFrames) * clipDurSec
                val srcUs = ClipTiming.sourceTimeUs(clip, localSec, mediaDurSec)
                val bmp = MediaProbe.decodeFrame(mediaPath, srcUs, min(outW, outH), sequentialHint = false)
                val canvas: Canvas = inputSurface.lockCanvas(null)
                try {
                    if (bmp != null) {
                        canvas.drawBitmap(bmp, Rect(0, 0, bmp.width, bmp.height), Rect(0, 0, outW, outH), paint)
                    }
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
                drain(false)
                if (f % 4 == 0 || f == totalFrames - 1) {
                    onProgress(ConformStatus(active = true, progress = (f + 1).toFloat() / totalFrames, clipId = clipId, label = label))
                }
            }
            encoder.signalEndOfInputStream()
            drain(true)
            if (temp.isFile && temp.length() > 1024L && temp.renameTo(target)) {
                readyPaths[clipId] = target.absolutePath
                PlaybackLog.i("ClipConformer ready: $clipId -> ${target.name} (${target.length()} B)")
                onClipConformed(clipId, target.absolutePath)
            }
        } finally {
            runCatching { encoder.stop(); encoder.release() }
            runCatching { inputSurface.release() }
            runCatching { if (muxerStarted) muxer.stop(); muxer.release() }
            if (temp.exists() && !target.exists()) temp.delete()
        }
    }

    fun release() {
        cancelled = true
        runCatching { executor.shutdownNow() }
    }
}
