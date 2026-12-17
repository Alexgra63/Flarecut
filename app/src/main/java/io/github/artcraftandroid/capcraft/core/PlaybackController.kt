package io.github.artcraftandroid.capcraft.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.LruCache
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.math.roundToInt

internal fun resampleToStereo44k(raw: ShortArray, channels: Int, srcRate: Int, targetRate: Int = AudioMixer.SAMPLE_RATE): ShortArray {
    if (raw.isEmpty() || channels <= 0 || srcRate <= 0) return ShortArray(0)
    val srcFrames = raw.size / channels
    if (srcFrames <= 0) return ShortArray(0)
    if (channels == 2 && srcRate == targetRate) return raw

    val outFrames = ((srcFrames.toLong() * targetRate) / srcRate).toInt().coerceAtLeast(1)
    val resampled = ShortArray(outFrames * 2)
    val ratio = srcRate.toDouble() / targetRate
    val maxS = Short.MAX_VALUE.toInt()
    val minS = Short.MIN_VALUE.toInt()
    for (f in 0 until outFrames) {
        val pos = f * ratio
        val i0 = pos.toInt().coerceIn(0, srcFrames - 1)
        val i1 = (i0 + 1).coerceAtMost(srcFrames - 1)
        val frac = (pos - i0).coerceIn(0.0, 1.0)
        val b0 = i0 * channels
        val b1 = i1 * channels
        val l0 = raw[b0].toInt()
        val l1 = raw[b1].toInt()
        val l = (l0 + (l1 - l0) * frac).roundToInt().coerceIn(minS, maxS).toShort()
        val r = if (channels > 1) {
            val r0 = raw[b0 + 1].toInt()
            val r1 = raw[b1 + 1].toInt()
            (r0 + (r1 - r0) * frac).roundToInt().coerceIn(minS, maxS).toShort()
        } else {
            l
        }
        resampled[f * 2] = l
        resampled[f * 2 + 1] = r
    }
    return resampled
}

internal object AudioMixer {
    const val SAMPLE_RATE = 44100
    private const val CHUNK_SHORTS = 8192
    private const val MAX_PCM_CACHE_BYTES = 40 * 1024 * 1024 // 40 MB of cached 44.1kHz stereo PCM

    private val pcmCache = object : LruCache<String, ShortArray>(MAX_PCM_CACHE_BYTES) {
        override fun sizeOf(key: String, value: ShortArray): Int = (value.size * 2).coerceAtLeast(1)
    }

    fun clearCache() {
        pcmCache.evictAll()
    }

    fun decodePcmMonoOrStereo(
        path: String,
        maxSamples: Int = SAMPLE_RATE * 180,
        shouldCancel: () -> Boolean = { false },
    ): Pair<ShortArray, Int> {
        if (path.isBlank()) return ShortArray(0) to 2
        val file = File(path)
        if (!file.isFile) return ShortArray(0) to 2
        val cacheKey = "$path|${file.length()}|${file.lastModified()}|$maxSamples"
        pcmCache.get(cacheKey)?.let { return it to 2 }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val chunks = ArrayList<ShortArray>(32)
        var current = ShortArray(CHUNK_SHORTS)
        var currentPos = 0
        var totalSamples = 0
        var channels = 2
        var srcRate = SAMPLE_RATE
        var cancelled = false
        try {
            extractor.setDataSource(path)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) return ShortArray(0) to 2
            channels = format.takeIf { it.containsKey(MediaFormat.KEY_CHANNEL_COUNT) }
                ?.getInteger(MediaFormat.KEY_CHANNEL_COUNT)?.coerceIn(1, 2) ?: 2
            srcRate = format.takeIf { it.containsKey(MediaFormat.KEY_SAMPLE_RATE) }
                ?.getInteger(MediaFormat.KEY_SAMPLE_RATE)?.coerceAtLeast(8000) ?: SAMPLE_RATE
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return ShortArray(0) to 2
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val limit = maxSamples * channels
            var eosStalls = 0
            while (!outputDone && totalSamples < limit) {
                if (shouldCancel()) {
                    cancelled = true
                    break
                }
                if (!inputDone) {
                    var fed = 0
                    while (fed < 4) {
                        val inIdx = codec.dequeueInputBuffer(if (fed == 0) 2000L else 0L)
                        if (inIdx < 0) break
                        val buf = codec.getInputBuffer(inIdx) ?: break
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                            break
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                            fed++
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 2500)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    eosStalls = 0
                    runCatching {
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        }
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        }
                    }
                } else if (outIdx >= 0) {
                    eosStalls = 0
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.order(ByteOrder.LITTLE_ENDIAN)
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        while (outBuf.remaining() >= 2 && totalSamples < limit) {
                            if (currentPos >= current.size) {
                                chunks.add(current)
                                current = ShortArray(CHUNK_SHORTS)
                                currentPos = 0
                            }
                            current[currentPos++] = outBuf.short
                            totalSamples++
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                    if (++eosStalls > 60) break
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
        }
        if (cancelled) return ShortArray(0) to 2
        if (totalSamples == 0) {
            return ShortArray(0) to 2
        }

        // Flatten primitive chunks into raw ShortArray (zero boxed Short objects)
        val raw = ShortArray(totalSamples)
        var dst = 0
        for (c in chunks) {
            System.arraycopy(c, 0, raw, dst, c.size)
            dst += c.size
        }
        if (currentPos > 0) {
            System.arraycopy(current, 0, raw, dst, currentPos)
        }

        val out = resampleToStereo44k(raw, channels, srcRate, SAMPLE_RATE)
        if (out.isEmpty()) return ShortArray(0) to 2
        pcmCache.put(cacheKey, out)
        return out to 2
    }

    internal data class PcmWindow(val pcm: ShortArray, val startSec: Double)

    fun decodePcmWindow(
        path: String,
        windowFromSec: Double,
        windowDurSec: Double,
        shouldCancel: () -> Boolean = { false },
    ): PcmWindow {
        if (path.isBlank()) return PcmWindow(ShortArray(0), 0.0)
        val file = File(path)
        if (!file.isFile) return PcmWindow(ShortArray(0), 0.0)

        val fullCacheKey = "$path|${file.length()}|${file.lastModified()}|${SAMPLE_RATE * 180}"
        pcmCache.get(fullCacheKey)?.let { return PcmWindow(it, 0.0) }

        val winStartSec = windowFromSec.coerceAtLeast(0.0)
        val winDur = windowDurSec.coerceAtLeast(0.05)
        val keepAfterUs = ((winStartSec - 0.18).coerceAtLeast(0.0) * 1_000_000.0).toLong()
        val endStopUs = ((winStartSec + winDur + 0.18) * 1_000_000.0).toLong()

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val chunks = ArrayList<ShortArray>(16)
        var current = ShortArray(CHUNK_SHORTS)
        var currentPos = 0
        var totalSamples = 0
        var channels = 2
        var srcRate = SAMPLE_RATE
        var firstKeptPtsUs = -1L
        var cancelled = false
        val maxWindowSamples = (SAMPLE_RATE * (winDur + 1.0)).roundToInt().coerceIn(SAMPLE_RATE, SAMPLE_RATE * 30)
        try {
            extractor.setDataSource(path)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) return PcmWindow(ShortArray(0), 0.0)
            channels = format.takeIf { it.containsKey(MediaFormat.KEY_CHANNEL_COUNT) }
                ?.getInteger(MediaFormat.KEY_CHANNEL_COUNT)?.coerceIn(1, 2) ?: 2
            srcRate = format.takeIf { it.containsKey(MediaFormat.KEY_SAMPLE_RATE) }
                ?.getInteger(MediaFormat.KEY_SAMPLE_RATE)?.coerceAtLeast(8000) ?: SAMPLE_RATE
            extractor.selectTrack(track)
            if (keepAfterUs > 0L) {
                runCatching { extractor.seekTo(keepAfterUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
            }
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return PcmWindow(ShortArray(0), 0.0)
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val limit = maxWindowSamples * channels
            var eosStalls = 0
            while (!outputDone && totalSamples < limit) {
                if (shouldCancel()) {
                    cancelled = true
                    break
                }
                if (!inputDone) {
                    var fed = 0
                    while (fed < 4) {
                        val inIdx = codec.dequeueInputBuffer(if (fed == 0) 2000L else 0L)
                        if (inIdx < 0) break
                        val buf = codec.getInputBuffer(inIdx) ?: break
                        val sz = extractor.readSampleData(buf, 0)
                        val st = extractor.sampleTime
                        if (sz < 0 || (firstKeptPtsUs >= 0L && st > endStopUs + 300_000L)) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                            break
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, st, 0)
                            extractor.advance()
                            fed++
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 2500)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    eosStalls = 0
                    runCatching {
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        }
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        }
                    }
                } else if (outIdx >= 0) {
                    eosStalls = 0
                    val pts = info.presentationTimeUs
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && pts >= keepAfterUs) {
                        if (firstKeptPtsUs < 0L) firstKeptPtsUs = pts.coerceAtLeast(0L)
                        outBuf.order(ByteOrder.LITTLE_ENDIAN)
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        while (outBuf.remaining() >= 2 && totalSamples < limit) {
                            if (currentPos >= current.size) {
                                chunks.add(current)
                                current = ShortArray(CHUNK_SHORTS)
                                currentPos = 0
                            }
                            current[currentPos++] = outBuf.short
                            totalSamples++
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || (firstKeptPtsUs >= 0L && pts > endStopUs)) {
                        outputDone = true
                    }
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                    if (++eosStalls > 60) break
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
        }
        if (cancelled || totalSamples == 0 || firstKeptPtsUs < 0L) return PcmWindow(ShortArray(0), 0.0)

        val raw = ShortArray(totalSamples)
        var dst = 0
        for (c in chunks) {
            System.arraycopy(c, 0, raw, dst, c.size)
            dst += c.size
        }
        if (currentPos > 0) {
            System.arraycopy(current, 0, raw, dst, currentPos)
        }

        val out = resampleToStereo44k(raw, channels, srcRate, SAMPLE_RATE)
        if (out.isEmpty()) return PcmWindow(ShortArray(0), 0.0)
        return PcmWindow(out, firstKeptPtsUs / 1_000_000.0)
    }

    internal data class AudioClipSpec(
        val path: String,
        val startSec: Double,
        val durSec: Double,
        val volume: Double,
        val speed: Double,
        val srcStartSec: Double,
        val reversed: Boolean,
        val fadeInSec: Double,
        val fadeOutSec: Double,
    )

    fun extractSpecs(state: TimelineState, fromSec: Double, durSec: Double): List<AudioClipSpec> {
        val tl = state.timeline()
        val tracks = tl.optJSONArray("tracks") ?: return emptyList()
        val mutedTracks = HashSet<String>()
        for (i in 0 until tracks.length()) {
            val tr = tracks.optJSONObject(i) ?: continue
            if (tr.optBoolean("muted", false)) mutedTracks.add(tr.optString("id"))
        }
        val clips = tl.optJSONArray("clips") ?: return emptyList()
        val out = ArrayList<AudioClipSpec>()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (c.optString("trackId") in mutedTracks || c.optBoolean("muted", false)) continue
            val vol = c.optDouble("volume", 1.0)
            if (vol <= 0.001) continue
            val cStart = c.optDouble("start", 0.0)
            val cDur = c.optDouble("duration", 0.0)
            if (cStart + cDur <= fromSec || cStart >= fromSec + durSec) continue
            val media = state.findMedia(c.optString("mediaId")) ?: continue
            if (!media.optBoolean("hasAudio", false) && state.clipKindOf(c) != "audio") continue
            val path = media.optString("path")
            if (path.isBlank()) continue
            out.add(
                AudioClipSpec(
                    path = path,
                    startSec = cStart,
                    durSec = cDur,
                    volume = vol,
                    speed = c.optDouble("speed", 1.0).coerceIn(0.1, 16.0),
                    srcStartSec = c.optDouble("sourceStart", 0.0),
                    reversed = c.optBoolean("reversed", false),
                    fadeInSec = c.optDouble("fadeIn", 0.0),
                    fadeOutSec = c.optDouble("fadeOut", 0.0),
                ),
            )
        }
        return out
    }

    fun mixSpecs(
        specs: List<AudioClipSpec>,
        fromSec: Double,
        durSec: Double,
        maxDecodeSamples: Int = SAMPLE_RATE * 180,
        useWindowedDecode: Boolean = false,
        shouldCancel: () -> Boolean = { false },
    ): ShortArray {
        val frames = (durSec * SAMPLE_RATE).roundToInt().coerceAtLeast(1)
        if (specs.isEmpty()) return ShortArray(frames * 2)
        val acc = IntArray(frames * 2)
        var anyClip = false
        for (spec in specs) {
            if (shouldCancel()) return ShortArray(0)
            if (spec.startSec + spec.durSec <= fromSec || spec.startSec >= fromSec + durSec) continue
            val totalSrcSpan = spec.durSec * spec.speed
            val maxCachedSec = maxDecodeSamples.toDouble() / SAMPLE_RATE
            val needsWindowed = useWindowedDecode && !spec.reversed && (spec.srcStartSec + totalSrcSpan > maxCachedSec)
            val (pcm, winStartSec) = if (needsWindowed) {
                val overlapStart = maxOf(fromSec, spec.startSec)
                val overlapEnd = minOf(fromSec + durSec, spec.startSec + spec.durSec)
                val srcFrom = spec.srcStartSec + (overlapStart - spec.startSec).coerceAtLeast(0.0) * spec.speed
                val srcSpan = ((overlapEnd - overlapStart).coerceAtLeast(0.05)) * spec.speed
                val w = decodePcmWindow(spec.path, srcFrom, srcSpan, shouldCancel)
                w.pcm to w.startSec
            } else {
                val (full, _) = decodePcmMonoOrStereo(spec.path, maxSamples = maxDecodeSamples, shouldCancel = shouldCancel)
                full to 0.0
            }
            if (pcm.isEmpty()) continue
            anyClip = true
            val srcFrames = pcm.size / 2
            val invRate = 1.0 / SAMPLE_RATE
            val fStart = ((spec.startSec - fromSec) * SAMPLE_RATE).roundToInt().coerceIn(0, frames)
            val fEnd = ((spec.startSec + spec.durSec - fromSec) * SAMPLE_RATE).roundToInt().coerceIn(0, frames)
            val linearInterp = kotlin.math.abs(spec.speed - 1.0) > 0.001 || spec.reversed
            for (f in fStart until fEnd) {
                val t = fromSec + f * invRate
                val local = t - spec.startSec
                var gain = spec.volume
                if (spec.fadeInSec > 0.01 && local < spec.fadeInSec) gain *= (local / spec.fadeInSec)
                if (spec.fadeOutSec > 0.01 && spec.durSec - local < spec.fadeOutSec) {
                    gain *= ((spec.durSec - local) / spec.fadeOutSec).coerceIn(0.0, 1.0)
                }
                val offsetSec = if (spec.reversed) totalSrcSpan - local * spec.speed else local * spec.speed
                val sPos = (spec.srcStartSec + offsetSec - winStartSec) * SAMPLE_RATE
                if (linearInterp) {
                    val i0 = sPos.toInt()
                    if (i0 in 0 until srcFrames) {
                        val i1 = (i0 + 1).coerceAtMost(srcFrames - 1)
                        val frac = (sPos - i0).coerceIn(0.0, 1.0)
                        val p0 = i0 * 2
                        val p1 = i1 * 2
                        val l = pcm[p0] + (pcm[p1] - pcm[p0]) * frac
                        val r = pcm[p0 + 1] + (pcm[p1 + 1] - pcm[p0 + 1]) * frac
                        acc[f * 2] += (l * gain).roundToInt()
                        acc[f * 2 + 1] += (r * gain).roundToInt()
                    }
                } else {
                    val sIdx = sPos.roundToInt()
                    if (sIdx in 0 until srcFrames) {
                        val pBase = sIdx * 2
                        acc[f * 2] += (pcm[pBase] * gain).roundToInt()
                        acc[f * 2 + 1] += (pcm[pBase + 1] * gain).roundToInt()
                    }
                }
            }
        }
        if (!anyClip) return ShortArray(frames * 2)
        return ShortArray(acc.size) { idx ->
            acc[idx].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    fun mixTimelineRange(state: TimelineState, fromSec: Double, durSec: Double): ShortArray {
        val specs = extractSpecs(state, fromSec, durSec)
        return mixSpecs(specs, fromSec, durSec)
    }
}

internal object PlaybackEngine {
    val listener = AtomicReference<PlaybackListener?>(null)
    val playing = AtomicBoolean(false)
    val muted = AtomicBoolean(false)
    val posUs = AtomicLong(0L)
    @Volatile var activeSession: MobileSession? = null

    private val generation = AtomicLong(0L)
    private val clockStarted = AtomicBoolean(false)
    private val clockStartUs = AtomicLong(0L)
    private val clockAnchorElapsedUs = AtomicLong(0L)
    private val clockAnchorNs = AtomicLong(0L)
    private val playExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "capcraft-play").apply { isDaemon = true; priority = Thread.NORM_PRIORITY + 1 }
    }
    private val audioPrefetchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "capcraft-audio-mix").apply { isDaemon = true; priority = Thread.NORM_PRIORITY }
    }

    fun play(atUs: Long) {
        val startUs = atUs.coerceAtLeast(0L)
        val gen = generation.incrementAndGet()
        clockStarted.set(false)
        clockStartUs.set(startUs)
        clockAnchorElapsedUs.set(0L)
        clockAnchorNs.set(0L)
        posUs.set(startUs)
        playing.set(true)
        playExecutor.execute {
            runPlaybackLoop(startUs, gen)
        }
    }

    /** Returns smooth audio-locked master timeline position in microseconds for [nowNs]. */
    fun masterPositionUs(nowNs: Long = System.nanoTime()): Long {
        if (!playing.get() || !clockStarted.get()) return posUs.get()
        val anchorNs = clockAnchorNs.get()
        if (anchorNs <= 0L) return posUs.get()
        val deltaUs = ((nowNs - anchorNs).coerceIn(-40_000_000L, 120_000_000L)) / 1000L
        return (clockStartUs.get() + clockAnchorElapsedUs.get() + deltaUs).coerceAtLeast(0L)
    }

    private fun runPlaybackLoop(startUs: Long, gen: Long) {
        var audioTrack: AudioTrack? = null
        var prefetchFuture: Future<ShortArray>? = null
        try {
            val sess = activeSession
            val durUs = sess?.view()?.durationUs ?: 0L
            val startSec = usToSec(startUs)
            val totalRemSec = if (durUs > startUs) usToSec(durUs - startUs) else 0.0
            val specs = if (sess != null && !muted.get() && totalRemSec > 0.01) {
                sess.withState { st -> AudioMixer.extractSpecs(st, startSec, totalRemSec) }
            } else {
                emptyList()
            }
            val isActive = { playing.get() && generation.get() == gen }
            if (!isActive()) return

            val chunkDurSec = 2.0
            var nextChunkOffsetSec = 0.0
            var currentChunk = ShortArray(0)
            var currentChunkOffsetFrames = 0

            fun mixWindow(offsetSec: Double): ShortArray {
                val win = min(chunkDurSec, (totalRemSec - offsetSec).coerceAtLeast(0.0))
                if (win <= 0.005 || specs.isEmpty()) return ShortArray(0)
                return AudioMixer.mixSpecs(specs, startSec + offsetSec, win, useWindowedDecode = true) { !isActive() }
            }

            fun submitPrefetchIfNeeded() {
                if (prefetchFuture == null && nextChunkOffsetSec < totalRemSec && specs.isNotEmpty() && isActive()) {
                    val off = nextChunkOffsetSec
                    prefetchFuture = audioPrefetchExecutor.submit(Callable { mixWindow(off) })
                }
            }

            fun awaitPrefetch(): ShortArray? {
                val f = prefetchFuture ?: return null
                prefetchFuture = null
                while (isActive()) {
                    val done = runCatching { f.get(40L, TimeUnit.MILLISECONDS) }
                    if (done.isSuccess) return done.getOrNull()
                    if (f.isDone || f.isCancelled) break
                }
                f.cancel(true)
                return null
            }

            if (specs.isNotEmpty()) {
                currentChunk = mixWindow(0.0)
                nextChunkOffsetSec = chunkDurSec
                if (!isActive()) return
                if (currentChunk.isNotEmpty()) {
                    val minBuf = AudioTrack.getMinBufferSize(
                        AudioMixer.SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT,
                    ).coerceAtLeast(8192)
                    // Reserve generous ~500ms ring buffer to completely eliminate HAL underruns on busy frames
                    val safeBufBytes = maxOf(minBuf * 4, AudioMixer.SAMPLE_RATE * 2 * 2 / 2)
                    audioTrack = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                .build(),
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(AudioMixer.SAMPLE_RATE)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build(),
                        )
                        .setBufferSizeInBytes(safeBufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    // Pre-fill ring buffer cleanly before starting playback so first ms never underruns
                    val writeChunkFrames = 2048
                    val chunkTotalFrames = currentChunk.size / 2
                    while (currentChunkOffsetFrames < chunkTotalFrames && isActive()) {
                        val count = min(writeChunkFrames, chunkTotalFrames - currentChunkOffsetFrames)
                        if (count <= 0) break
                        val written = audioTrack.write(
                            currentChunk,
                            currentChunkOffsetFrames * 2,
                            count * 2,
                            AudioTrack.WRITE_NON_BLOCKING,
                        )
                        if (written <= 0) break
                        currentChunkOffsetFrames += written / 2
                    }
                    audioTrack.play()
                    submitPrefetchIfNeeded()
                }
            }

            if (!isActive()) return
            val startWallNs = System.nanoTime()
            clockStartUs.set(startUs)
            clockAnchorElapsedUs.set(0L)
            clockAnchorNs.set(startWallNs)
            clockStarted.set(true)

            val writeChunkFrames = 2048
            var lastRawHead = 0L
            var headWraps = 0L
            var audioAnchored = false
            var audioClockOffsetUs = 0L
            var lastReportedElapsedUs = 0L
            val audioTs = android.media.AudioTimestamp()

            while (isActive()) {
                val nowNs = System.nanoTime()
                val wallElapsedUs = (nowNs - startWallNs) / 1000L
                val track = audioTrack
                val masterElapsedUs = if (track != null && !muted.get() && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    val hasTs = runCatching { track.getTimestamp(audioTs) }.getOrDefault(false)
                    if (hasTs && audioTs.framePosition > 0L && audioTs.nanoTime > 0L) {
                        val tsUs = (audioTs.framePosition * 1_000_000L) / AudioMixer.SAMPLE_RATE +
                            ((nowNs - audioTs.nanoTime).coerceIn(-50_000_000L, 200_000_000L) / 1000L)
                        if (!audioAnchored) {
                            audioAnchored = true
                            audioClockOffsetUs = (wallElapsedUs - tsUs).coerceIn(-10_000L, 80_000L)
                        }
                        tsUs + audioClockOffsetUs
                    } else {
                        val rawHead = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        if (rawHead < lastRawHead && lastRawHead > 0x80000000L) headWraps++
                        lastRawHead = rawHead
                        val headFrames = rawHead + (headWraps shl 32)
                        val headUs = (headFrames * 1_000_000L) / AudioMixer.SAMPLE_RATE
                        if (headFrames > 0L) {
                            if (!audioAnchored) {
                                audioAnchored = true
                                audioClockOffsetUs = (wallElapsedUs - headUs).coerceIn(0L, 60_000L)
                            }
                            headUs + audioClockOffsetUs
                        } else {
                            wallElapsedUs
                        }
                    }
                } else {
                    wallElapsedUs
                }
                val safeElapsedUs = masterElapsedUs.coerceAtLeast(lastReportedElapsedUs)
                lastReportedElapsedUs = safeElapsedUs
                clockAnchorElapsedUs.set(safeElapsedUs)
                clockAnchorNs.set(nowNs)
                posUs.set(startUs + safeElapsedUs)

                if (track != null && !muted.get()) {
                    if (currentChunkOffsetFrames * 2 >= currentChunk.size && nextChunkOffsetSec < totalRemSec) {
                        currentChunk = awaitPrefetch() ?: mixWindow(nextChunkOffsetSec)
                        nextChunkOffsetSec += chunkDurSec
                        currentChunkOffsetFrames = 0
                        submitPrefetchIfNeeded()
                    } else if (prefetchFuture == null &&
                        nextChunkOffsetSec < totalRemSec &&
                        currentChunk.isNotEmpty()
                    ) {
                        submitPrefetchIfNeeded()
                    }

                    // Keep AudioTrack ring buffer fed to full hardware capacity without arbitrary cap
                    val chunkTotalFrames = currentChunk.size / 2
                    while (currentChunkOffsetFrames < chunkTotalFrames && isActive()) {
                        val count = min(writeChunkFrames, chunkTotalFrames - currentChunkOffsetFrames)
                        if (count <= 0) break
                        val written = track.write(
                            currentChunk,
                            currentChunkOffsetFrames * 2,
                            count * 2,
                            AudioTrack.WRITE_NON_BLOCKING,
                        )
                        if (written <= 0) break
                        currentChunkOffsetFrames += written / 2
                    }
                    Thread.sleep(10L)
                } else {
                    Thread.sleep(16L)
                }
            }
        } catch (t: Throwable) {
            if (playing.get() && generation.get() == gen) {
                listener.get()?.onError(t.message ?: "Playback error")
            }
        } finally {
            prefetchFuture?.cancel(true)
            runCatching { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.release() }
        }
    }

    fun pause() {
        generation.incrementAndGet()
        clockStarted.set(false)
        playing.set(false)
    }
}

fun setPlaybackListener(listener: PlaybackListener) {
    PlaybackEngine.listener.set(listener)
}

fun play(atUs: Long) {
    PlaybackEngine.play(atUs)
}

fun pause() {
    PlaybackEngine.pause()
}

fun seek(atUs: Long) {
    val was = PlaybackEngine.playing.get()
    PlaybackEngine.posUs.set(atUs.coerceAtLeast(0L))
    if (was) PlaybackEngine.play(atUs)
}

fun positionUs(): Long = PlaybackEngine.masterPositionUs()

fun isPlaying(): Boolean = PlaybackEngine.playing.get()

fun setMuted(muted: Boolean) {
    PlaybackEngine.muted.set(muted)
}

fun clearPlayback() {
    PlaybackEngine.pause()
    PlaybackEngine.activeSession = null
}
