package io.github.artcraftandroid.capcraft.core

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

sealed interface AudioExtractSource {
    data object AllAudio : AudioExtractSource
    data class SelectedClip(val clipId: String) : AudioExtractSource
    data class AudioTrack(val trackId: String) : AudioExtractSource
}

data class AudioUploadChunk(
    val file: File,
    val mimeType: String,
    val timelineOffsetSec: Double,
    val durationSec: Double,
)

data class PreparedAudioPlan(
    val sourceId: String,
    val pcm16kMono: ShortArray,
    val timelineStartSec: Double,
    val totalDurationSec: Double,
    val chunks: List<AudioUploadChunk>,
    val tempDir: File,
) {
    fun cleanup() {
        runCatching { tempDir.deleteRecursively() }
    }
}

internal object AudioExtractRenderer {
    const val TARGET_SAMPLE_RATE = 16_000
    private const val AAC_BITRATE = 48_000
    private const val SAFE_CHUNK_MAX_BYTES = 3_500_000L

    fun prepareAudioPlan(
        session: MobileSession,
        source: AudioExtractSource,
        shouldCancel: () -> Boolean = { false },
    ): PreparedAudioPlan {
        val (sourceId, specs, fromSec, durSec) = session.withState { state ->
            resolveSourceSpecs(state, source)
        }
        if (specs.isEmpty() || durSec <= 0.05) {
            throw MobileException.Failed("No audible audio was found in the selected source.")
        }

        val maxSrcSamples = specs.maxOfOrNull { spec ->
            ((spec.srcStartSec + spec.durSec * spec.speed + 4.0) * AudioMixer.SAMPLE_RATE).toInt()
        }?.coerceIn(AudioMixer.SAMPLE_RATE * 180, AudioMixer.SAMPLE_RATE * 3600) ?: (AudioMixer.SAMPLE_RATE * 180)

        val stereo44k = AudioMixer.mixSpecs(
            specs = specs,
            fromSec = fromSec,
            durSec = durSec,
            maxDecodeSamples = maxSrcSamples,
            shouldCancel = shouldCancel,
        )
        if (shouldCancel()) throw MobileException.Failed("Cancelled")
        if (stereo44k.isEmpty()) {
            throw MobileException.Failed("Could not decode audio from the selected source.")
        }

        val pcm16k = downsampleStereo44kToMono16k(stereo44k)
        if (pcm16k.isEmpty()) {
            throw MobileException.Failed("No audible audio was decoded.")
        }

        val tempDir = File(CoreEnv.requireCache(), "relay_audio_${System.currentTimeMillis()}").apply { mkdirs() }
        val chunks = encodeChunked(
            pcm16k = pcm16k,
            timelineStartSec = fromSec,
            tempDir = tempDir,
            preferWav = false,
            shouldCancel = shouldCancel,
        )
        return PreparedAudioPlan(
            sourceId = sourceId,
            pcm16kMono = pcm16k,
            timelineStartSec = fromSec,
            totalDurationSec = durSec,
            chunks = chunks,
            tempDir = tempDir,
        )
    }

    fun rebuildAsWavChunks(
        plan: PreparedAudioPlan,
        shouldCancel: () -> Boolean = { false },
    ): List<AudioUploadChunk> {
        plan.tempDir.mkdirs()
        return encodeChunked(
            pcm16k = plan.pcm16kMono,
            timelineStartSec = plan.timelineStartSec,
            tempDir = plan.tempDir,
            preferWav = true,
            shouldCancel = shouldCancel,
        )
    }

    private data class ResolvedSpecs(
        val sourceId: String,
        val specs: List<AudioMixer.AudioClipSpec>,
        val fromSec: Double,
        val durSec: Double,
    )

    private fun resolveSourceSpecs(state: TimelineState, source: AudioExtractSource): ResolvedSpecs {
        return when (source) {
            AudioExtractSource.AllAudio -> {
                val tl = state.timeline()
                val clips = tl.optJSONArray("clips") ?: return ResolvedSpecs("all", emptyList(), 0.0, 0.0)
                var minStart = Double.MAX_VALUE
                var maxEnd = 0.0
                for (i in 0 until clips.length()) {
                    val c = clips.optJSONObject(i) ?: continue
                    val cs = c.optDouble("start", 0.0)
                    val cd = c.optDouble("duration", 0.0)
                    if (cd > 0.0) {
                        minStart = min(minStart, cs)
                        maxEnd = max(maxEnd, cs + cd)
                    }
                }
                if (maxEnd <= 0.05 || minStart == Double.MAX_VALUE) return ResolvedSpecs("all", emptyList(), 0.0, 0.0)
                val from = minStart.coerceAtLeast(0.0)
                val dur = (maxEnd - from).coerceAtLeast(0.0)
                val specs = AudioMixer.extractSpecs(state, from, dur)
                if (specs.isEmpty()) return ResolvedSpecs("all", emptyList(), from, 0.0)
                val specStart = specs.minOf { it.startSec }.coerceAtLeast(from)
                val specEnd = specs.maxOf { it.startSec + it.durSec }.coerceAtLeast(specStart)
                ResolvedSpecs("all", specs, specStart, (specEnd - specStart).coerceAtLeast(0.0))
            }

            is AudioExtractSource.SelectedClip -> {
                val c = state.findClip(source.clipId) ?: throw MobileException.Failed("Selected clip no longer exists.")
                if (c.optBoolean("muted", false) || c.optDouble("volume", 1.0) <= 0.001) {
                    throw MobileException.Failed("Selected clip is muted.")
                }
                val media = state.findMedia(c.optString("mediaId"))
                    ?: throw MobileException.Failed("Selected clip has no media.")
                if (!media.optBoolean("hasAudio", false) && state.clipKindOf(c) != "audio") {
                    throw MobileException.Failed("Selected clip has no audio track.")
                }
                val path = media.optString("path")
                if (path.isBlank() || !File(path).isFile) {
                    throw MobileException.Failed("Source media file is missing.")
                }
                val startSec = c.optDouble("start", 0.0).coerceAtLeast(0.0)
                val durSec = c.optDouble("duration", 0.0).coerceAtLeast(0.0)
                val spec = AudioMixer.AudioClipSpec(
                    path = path,
                    startSec = startSec,
                    durSec = durSec,
                    volume = c.optDouble("volume", 1.0),
                    speed = c.optDouble("speed", 1.0).coerceIn(0.1, 16.0),
                    srcStartSec = c.optDouble("sourceStart", 0.0),
                    reversed = c.optBoolean("reversed", false),
                    fadeInSec = c.optDouble("fadeIn", 0.0),
                    fadeOutSec = c.optDouble("fadeOut", 0.0),
                )
                ResolvedSpecs("clip_${source.clipId}", listOf(spec), startSec, durSec)
            }

            is AudioExtractSource.AudioTrack -> {
                val clips = state.timeline().optJSONArray("clips")
                    ?: return ResolvedSpecs("track_${source.trackId}", emptyList(), 0.0, 0.0)
                val out = ArrayList<AudioMixer.AudioClipSpec>()
                var minS = Double.MAX_VALUE
                var maxE = 0.0
                for (i in 0 until clips.length()) {
                    val c = clips.optJSONObject(i) ?: continue
                    if (c.optString("trackId") != source.trackId) continue
                    if (c.optBoolean("muted", false) || c.optDouble("volume", 1.0) <= 0.001) continue
                    val media = state.findMedia(c.optString("mediaId")) ?: continue
                    if (!media.optBoolean("hasAudio", false) && state.clipKindOf(c) != "audio") continue
                    val path = media.optString("path")
                    if (path.isBlank() || !File(path).isFile) continue
                    val cs = c.optDouble("start", 0.0).coerceAtLeast(0.0)
                    val cd = c.optDouble("duration", 0.0).coerceAtLeast(0.0)
                    if (cd <= 0.05) continue
                    minS = min(minS, cs)
                    maxE = max(maxE, cs + cd)
                    out.add(
                        AudioMixer.AudioClipSpec(
                            path = path,
                            startSec = cs,
                            durSec = cd,
                            volume = c.optDouble("volume", 1.0),
                            speed = c.optDouble("speed", 1.0).coerceIn(0.1, 16.0),
                            srcStartSec = c.optDouble("sourceStart", 0.0),
                            reversed = c.optBoolean("reversed", false),
                            fadeInSec = c.optDouble("fadeIn", 0.0),
                            fadeOutSec = c.optDouble("fadeOut", 0.0),
                        ),
                    )
                }
                if (out.isEmpty()) ResolvedSpecs("track_${source.trackId}", emptyList(), 0.0, 0.0)
                else ResolvedSpecs("track_${source.trackId}", out, minS, (maxE - minS).coerceAtLeast(0.0))
            }
        }
    }

    private fun encodeChunked(
        pcm16k: ShortArray,
        timelineStartSec: Double,
        tempDir: File,
        preferWav: Boolean,
        shouldCancel: () -> Boolean,
    ): List<AudioUploadChunk> {
        val totalSamples = pcm16k.size
        val totalDurSec = totalSamples.toDouble() / TARGET_SAMPLE_RATE
        val singleExt = if (preferWav) "wav" else "m4a"
        val singleMime = if (preferWav) "audio/wav" else "audio/mp4"
        val wholeFile = File(tempDir, "chunk_0.$singleExt")
        val encodedOk = if (preferWav) {
            writeWav16kMono(pcm16k, 0, totalSamples, wholeFile)
            true
        } else {
            encodeAacM4a(pcm16k, 0, totalSamples, wholeFile, shouldCancel)
        }

        if (encodedOk && wholeFile.isFile && wholeFile.length() in 1L..SAFE_CHUNK_MAX_BYTES) {
            return listOf(AudioUploadChunk(wholeFile, singleMime, timelineStartSec, totalDurSec))
        }

        // Fallback cleanly to WAV if AAC encoder unavailable on device
        val useWav = preferWav || !encodedOk
        wholeFile.delete()
        val ext = if (useWav) "wav" else "m4a"
        val mime = if (useWav) "audio/wav" else "audio/mp4"

        // Estimate safe samples per chunk below 3.4 MB
        val bytesPerSec = if (useWav) {
            (TARGET_SAMPLE_RATE * 2).toDouble()
        } else {
            max((wholeFile.length().takeIf { it > 0L }?.toDouble() ?: (totalDurSec * 6500.0)) / max(totalDurSec, 0.1), 6500.0)
        }
        val maxSecPerChunk = (3_250_000.0 / bytesPerSec).coerceIn(25.0, 520.0)
        val targetChunkSamples = (maxSecPerChunk * TARGET_SAMPLE_RATE).roundToInt().coerceAtLeast(TARGET_SAMPLE_RATE * 15)

        val splitPoints = chooseQuietSplitSamples(pcm16k, targetChunkSamples)
        val chunks = ArrayList<AudioUploadChunk>(splitPoints.size - 1)
        for (i in 0 until splitPoints.lastIndex) {
            if (shouldCancel()) throw MobileException.Failed("Cancelled")
            val sIdx = splitPoints[i]
            val eIdx = splitPoints[i + 1]
            if (eIdx <= sIdx) continue
            val chunkFile = File(tempDir, "part_${i + 1}.$ext")
            val ok = if (useWav) {
                writeWav16kMono(pcm16k, sIdx, eIdx, chunkFile)
                true
            } else {
                encodeAacM4a(pcm16k, sIdx, eIdx, chunkFile, shouldCancel)
            }
            if (!ok || !chunkFile.isFile || chunkFile.length() == 0L) {
                writeWav16kMono(pcm16k, sIdx, eIdx, File(tempDir, "part_${i + 1}.wav").also {
                    chunks.add(
                        AudioUploadChunk(
                            file = it,
                            mimeType = "audio/wav",
                            timelineOffsetSec = timelineStartSec + sIdx.toDouble() / TARGET_SAMPLE_RATE,
                            durationSec = (eIdx - sIdx).toDouble() / TARGET_SAMPLE_RATE,
                        ),
                    )
                })
            } else {
                chunks.add(
                    AudioUploadChunk(
                        file = chunkFile,
                        mimeType = mime,
                        timelineOffsetSec = timelineStartSec + sIdx.toDouble() / TARGET_SAMPLE_RATE,
                        durationSec = (eIdx - sIdx).toDouble() / TARGET_SAMPLE_RATE,
                    ),
                )
            }
        }
        return chunks
    }

    /** Picks split sample indices near multiples of [targetChunkSamples] at the lowest RMS energy 100ms window. */
    internal fun chooseQuietSplitSamples(pcm16k: ShortArray, targetChunkSamples: Int): List<Int> {
        val total = pcm16k.size
        if (total <= targetChunkSamples) return listOf(0, total)
        val out = mutableListOf(0)
        val winSamples = TARGET_SAMPLE_RATE / 10 // 100 ms
        val searchRadius = TARGET_SAMPLE_RATE * 10 // +/- 10s search window
        var cursor = targetChunkSamples
        while (cursor < total - TARGET_SAMPLE_RATE * 5) {
            val prevBound = out.last() + TARGET_SAMPLE_RATE * 5
            val lo = max(prevBound, cursor - searchRadius)
            val hi = min(total - TARGET_SAMPLE_RATE * 3, cursor + searchRadius)
            var bestAt = cursor
            var bestRms = Double.MAX_VALUE
            var pos = lo
            while (pos + winSamples <= hi) {
                var sumSq = 0.0
                for (k in pos until (pos + winSamples) step 4) {
                    val v = pcm16k[k].toDouble()
                    sumSq += v * v
                }
                val rms = sqrt(sumSq / (winSamples / 4))
                if (rms < bestRms) {
                    bestRms = rms
                    bestAt = pos + winSamples / 2
                }
                pos += winSamples
            }
            out.add(bestAt)
            cursor = bestAt + targetChunkSamples
        }
        out.add(total)
        return out
    }

    internal fun downsampleStereo44kToMono16k(stereo44k: ShortArray): ShortArray {
        val srcFrames = stereo44k.size / 2
        if (srcFrames <= 0) return ShortArray(0)
        val dstFrames = ((srcFrames.toLong() * TARGET_SAMPLE_RATE) / AudioMixer.SAMPLE_RATE).toInt().coerceAtLeast(1)
        val out = ShortArray(dstFrames)
        val ratio = AudioMixer.SAMPLE_RATE.toDouble() / TARGET_SAMPLE_RATE
        for (i in 0 until dstFrames) {
            val pos = i * ratio
            val f0 = pos.toInt().coerceIn(0, srcFrames - 1)
            val f1 = min(f0 + 1, srcFrames - 1)
            val frac = pos - f0
            val m0 = (stereo44k[f0 * 2].toInt() + stereo44k[f0 * 2 + 1].toInt()) * 0.5
            val m1 = (stereo44k[f1 * 2].toInt() + stereo44k[f1 * 2 + 1].toInt()) * 0.5
            out[i] = (m0 + (m1 - m0) * frac).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private fun encodeAacM4a(
        pcm16k: ShortArray,
        startIdx: Int,
        endIdx: Int,
        outFile: File,
        shouldCancel: () -> Boolean,
    ): Boolean {
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, TARGET_SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIndex = -1
            val info = MediaCodec.BufferInfo()
            var samplePos = startIdx
            var inputDone = false
            var outputDone = false
            var lastPtsUs = -1L

            while (!outputDone) {
                if (shouldCancel()) return false
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            inBuf.order(ByteOrder.LITTLE_ENDIAN)
                            val remainingSamples = endIdx - samplePos
                            if (remainingSamples <= 0) {
                                val eosPts = ((samplePos - startIdx).toLong() * 1_000_000L) / TARGET_SAMPLE_RATE
                                codec.queueInputBuffer(inIdx, 0, 0, eosPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val maxSamples = min(inBuf.capacity() / 2, remainingSamples)
                                val ptsUs = ((samplePos - startIdx).toLong() * 1_000_000L) / TARGET_SAMPLE_RATE
                                for (k in 0 until maxSamples) {
                                    inBuf.putShort(pcm16k[samplePos + k])
                                }
                                samplePos += maxSamples
                                codec.queueInputBuffer(inIdx, 0, maxSamples * 2, ptsUs, 0)
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 5_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            if (info.presentationTimeUs <= lastPtsUs) {
                                info.presentationTimeUs = lastPtsUs + 1L
                            }
                            lastPtsUs = info.presentationTimeUs
                            muxer.writeSampleData(trackIndex, outBuf, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            return outFile.isFile && outFile.length() > 64L
        } catch (_: Throwable) {
            return false
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching {
                if (muxerStarted) muxer?.stop()
                muxer?.release()
            }
        }
    }

    internal fun writeWav16kMono(pcm16k: ShortArray, startIdx: Int, endIdx: Int, outFile: File) {
        val sampleCount = (endIdx - startIdx).coerceAtLeast(0)
        val dataBytes = sampleCount * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(1) // Mono
            putInt(TARGET_SAMPLE_RATE)
            putInt(TARGET_SAMPLE_RATE * 2) // Byte rate
            putShort(2) // Block align
            putShort(16) // Bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()

        FileOutputStream(outFile).use { fos ->
            fos.write(header)
            val buf = ByteBuffer.allocate(min(32768, max(2, dataBytes))).order(ByteOrder.LITTLE_ENDIAN)
            var idx = startIdx
            while (idx < endIdx) {
                buf.clear()
                while (idx < endIdx && buf.remaining() >= 2) {
                    buf.putShort(pcm16k[idx++])
                }
                fos.write(buf.array(), 0, buf.position())
            }
        }
    }
}
