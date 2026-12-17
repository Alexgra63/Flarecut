package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import io.github.artcraftandroid.capcraft.R
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object MediaProbe {
    data class ProbeResult(
        val kind: String,
        val durationUs: Long,
        val width: Int,
        val height: Int,
        val hasAudio: Boolean,
    )

    private val probeCache = object : LruCache<String, ProbeResult>(128) {}
    private val waveformCache = object : LruCache<String, FloatArray>(32) {}
    private val bitmapCache = object : LruCache<String, Bitmap>(64) {}

    private val BUNDLED_FONTS: List<Pair<String, Int>> by lazy {
        listOf(
            "Inter" to R.font.inter,
            "Montserrat" to R.font.montserrat,
            "Hanken Grotesk" to R.font.hanken_grotesk,
            "Space Grotesk" to R.font.space_grotesk,
            "Anton" to R.font.anton,
            "Bebas Neue" to R.font.bebas_neue,
            "Archivo Black" to R.font.archivo_black,
            "Abril Fatface" to R.font.abril_fatface,
            "DM Serif Display" to R.font.dm_serif_display,
            "Lobster" to R.font.lobster,
            "Pacifico" to R.font.pacifico,
            "Permanent Marker" to R.font.permanent_marker,
            "Caveat Brush" to R.font.caveat_brush,
            "Bangers" to R.font.bangers,
            "Staatliches" to R.font.staatliches,
            "Secular One" to R.font.secular_one,
            "Hammersmith One" to R.font.hammersmith_one,
            "Londrina Solid" to R.font.londrina_solid,
            "Black Ops One" to R.font.black_ops_one,
            "Pixelify Sans" to R.font.pixelify_sans,
            "Rubik Scribble" to R.font.rubik_scribble,
            "Shadows Into Light Two" to R.font.shadows_into_light_two,
            "Emilys Candy" to R.font.emilys_candy,
            "Frijole" to R.font.frijole,
            "Mystery Quest" to R.font.mystery_quest,
            "Atomic Age" to R.font.atomic_age,
            "Germania One" to R.font.germania_one,
            "Bungee Hairline" to R.font.bungee_hairline,
            "Zen Tokyo Zoo" to R.font.zen_tokyo_zoo,
            "Kosugi Maru" to R.font.kosugi_maru,
        )
    }

    @Volatile private var fontsCached = false

    fun ensureBundledFonts() {
        if (fontsCached) return
        val ctx = CoreEnv.appContext ?: return
        val dir = CoreEnv.fontsDir
        for ((family, resId) in BUNDLED_FONTS) {
            val safe = family.lowercase().replace(Regex("[^a-z0-9]+"), "_") + ".ttf"
            val dst = File(dir, safe)
            if (!dst.isFile || dst.length() == 0L) {
                runCatching {
                    ctx.resources.openRawResource(resId).use { input ->
                        dst.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }
        fontsCached = true
    }

    fun clearCaches() {
        bitmapCache.evictAll()
    }

    fun probe(path: String): ProbeResult {
        probeCache.get(path)?.let { return it }
        val file = File(path)
        if (!file.exists()) throw MobileException.Failed("Media file missing: $path")
        val ext = file.extension.lowercase()
        val isImageExt = ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif")
        if (isImageExt) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                return ProbeResult("image", 0L, opts.outWidth, opts.outHeight, false).also {
                    probeCache.put(path, it)
                }
            }
        }
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            val hasVideo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val (rw, rh) = if (rot == 90 || rot == 270) h to w else w to h
            val kind = when {
                hasVideo && rw > 0 -> "video"
                hasAudio -> "audio"
                else -> {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path, opts)
                    if (opts.outWidth > 0) return ProbeResult("image", 0L, opts.outWidth, opts.outHeight, false)
                    throw MobileException.Failed("Could not read media: $path")
                }
            }
            ProbeResult(kind, (durationMs * 1000L).coerceAtLeast(100_000L), rw.coerceAtLeast(0), rh.coerceAtLeast(0), hasAudio).also {
                probeCache.put(path, it)
            }
        } finally {
            runCatching { mmr.release() }
        }
    }

    fun decodeFrame(path: String, atUs: Long, targetWidth: Int, sequentialHint: Boolean = false): Bitmap? {
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.isFile) return null
        val p = runCatching { probe(path) }.getOrNull() ?: return null
        if (p.kind == "image") {
            val key = "img|$path|$targetWidth"
            bitmapCache.get(key)?.let { if (!it.isRecycled) return it }
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            var sample = 1
            if (targetWidth > 0 && opts.outWidth > targetWidth) {
                while (opts.outWidth / (sample * 2) >= targetWidth) sample *= 2
            }
            val decoded = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val scaled = if (targetWidth > 0 && decoded.width != targetWidth) {
                val h = ((decoded.height.toDouble() / decoded.width) * targetWidth).roundToInt().coerceAtLeast(2)
                Bitmap.createScaledBitmap(decoded, targetWidth, h, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else decoded
            bitmapCache.put(key, scaled)
            return scaled
        }
        val clampedUs = atUs.coerceIn(0L, (p.durationUs - 10_000L).coerceAtLeast(0L))
        return VideoDecoderPool.decodeFrame(path, clampedUs, targetWidth, sequentialHint)
    }

    fun bitmapToPicture(bmp: Bitmap): Picture {
        val w = bmp.width
        val h = bmp.height
        val rgba = ByteArray(w * h * 4)
        bmp.copyPixelsToBuffer(ByteBuffer.wrap(rgba))
        return Picture(w.toUInt(), h.toUInt(), rgba)
    }

    fun fullPeaks(path: String, project: String): FloatArray {
        val cacheKey = "$project|$path"
        waveformCache.get(cacheKey)?.let { return it }
        val cacheDir = File(project, "cache").apply { mkdirs() }
        val hash = MessageDigest.getInstance("SHA-1").digest(path.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        val cacheFile = File(cacheDir, "wf-$hash.bin")
        if (cacheFile.isFile && cacheFile.length() >= 4) {
            runCatching {
                val bytes = cacheFile.readBytes()
                val buf = ByteBuffer.wrap(bytes)
                val out = FloatArray(bytes.size / 4) { buf.float }
                if (out.isNotEmpty()) {
                    waveformCache.put(cacheKey, out)
                    return out
                }
            }
        }
        val peaks = extractPcmPeaks(path, 256)
        waveformCache.put(cacheKey, peaks)
        runCatching {
            val buf = ByteBuffer.allocate(peaks.size * 4)
            peaks.forEach { buf.putFloat(it) }
            cacheFile.writeBytes(buf.array())
        }
        return peaks
    }

    private fun extractPcmPeaks(path: String, bins: Int): FloatArray {
        val out = FloatArray(bins)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(path)
            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    format = f
                    break
                }
            }
            if (audioTrack < 0 || format == null) return out
            extractor.selectTrack(audioTrack)
            val durationUs = (format.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }?.getLong(MediaFormat.KEY_DURATION) ?: 1_000_000L).coerceAtLeast(1L)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return out
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var steps = 0
            while (!outputDone && steps < 4000) {
                steps++
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(buf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 5000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val bucket = ((info.presentationTimeUs.toDouble() / durationUs) * (bins - 1)).toInt().coerceIn(0, bins - 1)
                        var peak = 0f
                        while (outBuf.remaining() >= 2) {
                            val s = abs(outBuf.short.toInt()) / 32768f
                            if (s > peak) peak = s
                        }
                        if (peak > out[bucket]) out[bucket] = peak
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                    break
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
        }
        return out
    }
}

fun filmstrip(
    path: String,
    fromUs: Long,
    toUs: Long,
    count: UInt,
    height: UInt,
    shouldCancel: () -> Boolean = { false },
): Picture? {
    if (shouldCancel()) return null
    val n = count.toInt().coerceIn(1, 64)
    val h = height.toInt().coerceIn(16, 256)
    val info = runCatching { MediaProbe.probe(path) }.getOrNull()
    val aspect = if (info != null && info.width > 0 && info.height > 0) info.width.toDouble() / info.height else 16.0 / 9.0
    val tileW = (h * aspect).roundToInt().coerceIn(16, 320)
    val out = Bitmap.createBitmap(tileW * n, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    val span = (toUs - fromUs).coerceAtLeast(1L)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    val isImage = info?.kind == "image"
    val useSparseMmr = !isImage && (span / n) > 700_000L
    var mmr: MediaMetadataRetriever? = if (useSparseMmr) {
        runCatching { MediaMetadataRetriever().apply { setDataSource(path) } }.getOrNull()
    } else null
    var source: VideoFrameSource? = if (!isImage && mmr == null) {
        runCatching { VideoFrameSource.open(path, targetWidth = tileW * 2, surface = null, allowMmrFallback = true) }.getOrNull()
    } else null
    var cancelled = false
    try {
        val imgBmp = if (isImage) MediaProbe.decodeFrame(path, 0L, tileW * 2) else null
        for (i in 0 until n) {
            if (shouldCancel()) {
                cancelled = true
                break
            }
            val t = if (n == 1) fromUs else fromUs + (span * i) / (n - 1).coerceAtLeast(1)
            var fromMmr = false
            val bmp = when {
                isImage -> imgBmp
                mmr != null -> {
                    val m = mmr!!
                    val got = runCatching {
                        if (Build.VERSION.SDK_INT >= 27) {
                            m.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, tileW * 2, h * 2)
                        } else {
                            m.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        }
                    }.getOrNull()
                    if (got != null) {
                        fromMmr = true
                        got
                    } else {
                        if (source == null) {
                            source = runCatching {
                                VideoFrameSource.open(path, targetWidth = tileW * 2, surface = null, allowMmrFallback = true)
                            }.getOrNull()
                        }
                        source?.frameAt(t, sequentialHint = true)
                    }
                }
                else -> source?.frameAt(t, sequentialHint = true)
            }
            if (bmp != null) {
                val k = max(tileW.toFloat() / bmp.width, h.toFloat() / bmp.height)
                val sw = (tileW / k).roundToInt().coerceIn(1, bmp.width)
                val sh = (h / k).roundToInt().coerceIn(1, bmp.height)
                val sx = (bmp.width - sw) / 2
                val sy = (bmp.height - sh) / 2
                canvas.drawBitmap(bmp, Rect(sx, sy, sx + sw, sy + sh), Rect(i * tileW, 0, (i + 1) * tileW, h), paint)
                if (fromMmr) runCatching { bmp.recycle() }
            }
        }
    } finally {
        runCatching { mmr?.release() }
        mmr = null
        source?.release()
    }
    if (cancelled) {
        out.recycle()
        return null
    }
    val pic = MediaProbe.bitmapToPicture(out)
    out.recycle()
    return pic
}

fun still(path: String, atUs: Long, width: UInt): Picture {
    val w = width.toInt().coerceIn(16, 2160)
    val bmp = MediaProbe.decodeFrame(path, atUs, w)
        ?: Bitmap.createBitmap(w, (w * 9 / 16).coerceAtLeast(16), Bitmap.Config.ARGB_8888)
    return MediaProbe.bitmapToPicture(bmp)
}

fun waveform(path: String, project: String, fromUs: Long, toUs: Long, buckets: UInt): List<Float> {
    val n = buckets.toInt().coerceIn(1, 2048)
    val info = runCatching { MediaProbe.probe(path) }.getOrNull() ?: return List(n) { 0f }
    val dur = info.durationUs.coerceAtLeast(1L)
    val all = MediaProbe.fullPeaks(path, project)
    if (all.isEmpty()) return List(n) { 0f }
    val out = ArrayList<Float>(n)
    for (i in 0 until n) {
        val f0 = (fromUs + ((toUs - fromUs) * i) / n.toDouble()) / dur
        val f1 = (fromUs + ((toUs - fromUs) * (i + 1)) / n.toDouble()) / dur
        val i0 = (f0 * all.size).toInt().coerceIn(0, all.lastIndex)
        val i1 = (f1 * all.size).toInt().coerceIn(i0, all.lastIndex)
        var peak = 0f
        for (k in i0..i1) if (all[k] > peak) peak = all[k]
        out.add(peak)
    }
    return out
}

fun detectBeats(path: String, project: String, fromUs: Long, toUs: Long, dense: Boolean): List<Long> {
    val info = runCatching { MediaProbe.probe(path) }.getOrNull() ?: return emptyList()
    val peaks = MediaProbe.fullPeaks(path, project)
    val dur = info.durationUs.coerceAtLeast(1L)
    val minGapUs = if (dense) 250_000L else 550_000L
    val out = mutableListOf<Long>()
    var avg = 0f
    peaks.forEach { avg += it }
    avg = (avg / peaks.size.coerceAtLeast(1)).coerceAtLeast(0.05f)
    val threshold = avg * (if (dense) 1.25f else 1.55f)
    var lastBeat = -minGapUs
    for (i in 1 until peaks.lastIndex) {
        val cur = peaks[i]
        if (cur >= threshold && cur >= peaks[i - 1] && cur >= peaks[i + 1]) {
            val tUs = (i.toDouble() / peaks.size * dur).toLong()
            if (tUs in fromUs..toUs && tUs - lastBeat >= minGapUs) {
                out.add(tUs)
                lastBeat = tUs
            }
        }
    }
    if (out.isEmpty() && toUs > fromUs) {
        val step = if (dense) 500_000L else 1_000_000L
        var t = fromUs + step / 2
        while (t < toUs) {
            out.add(t)
            t += step
        }
    }
    return out
}

fun fontFaces(): List<FontFace> {
    MediaProbe.ensureBundledFonts()
    val names = listOf(
        "Inter", "Montserrat", "Hanken Grotesk", "Space Grotesk", "Anton", "Bebas Neue",
        "Archivo Black", "Abril Fatface", "DM Serif Display", "Lobster", "Pacifico",
        "Permanent Marker", "Caveat Brush", "Bangers", "Staatliches", "Secular One",
        "Hammersmith One", "Londrina Solid", "Black Ops One", "Pixelify Sans", "Rubik Scribble",
        "Shadows Into Light Two", "Emilys Candy", "Frijole", "Mystery Quest", "Atomic Age",
        "Germania One", "Bungee Hairline", "Zen Tokyo Zoo", "Kosugi Maru",
    )
    return names.mapNotNull { family ->
        val safe = family.lowercase().replace(Regex("[^a-z0-9]+"), "_") + ".ttf"
        val file = File(CoreEnv.fontsDir, safe)
        if (file.isFile) FontFace(family, file.absolutePath) else null
    }
}
