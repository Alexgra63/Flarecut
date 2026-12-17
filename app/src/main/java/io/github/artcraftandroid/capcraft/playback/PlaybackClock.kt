package io.github.artcraftandroid.capcraft.playback

import android.media.AudioTimestamp
import android.media.AudioTrack
import kotlin.math.abs

/**
 * Pure drift evaluation logic for video layer A/V sync against the master [PlaybackClock].
 */
internal object DriftController {
    const val DEADBAND_US = 15_000L // 15 ms deadband

    sealed interface Action {
        data object KeepNominal : Action
        data class SpeedNudge(val multiplier: Float) : Action
        data class SeekCatchUp(val targetSourceUs: Long) : Action
    }

    /**
     * Evaluates signed drift (`videoLayerTimelineUs - masterClockUs`).
     * Positive means video is ahead of audio clock (slow video down 0.97..1.0);
     * Negative means video is behind audio clock (speed video up 1.0..1.03 or seek forward).
     * Never modifies or stalls audio.
     */
    fun evaluate(
        videoTimelineUs: Long,
        masterClockUs: Long,
        frameDurationUs: Long,
        desiredTimelineUsToSourceUs: Long,
    ): Action {
        val driftUs = videoTimelineUs - masterClockUs
        val absDrift = abs(driftUs)
        if (absDrift < DEADBAND_US) return Action.KeepNominal
        val twoFramesUs = (frameDurationUs.coerceIn(16_000L, 100_000L)) * 2L
        if (absDrift <= twoFramesUs) {
            // Smooth linear nudge within [0.97, 1.03] proportional to drift
            val frac = (absDrift - DEADBAND_US).toFloat() / (twoFramesUs - DEADBAND_US).coerceAtLeast(1L).toFloat()
            val delta = 0.03f * frac.coerceIn(0.15f, 1f)
            val mult = if (driftUs > 0L) (1.0f - delta) else (1.0f + delta)
            return Action.SpeedNudge(mult.coerceIn(0.97f, 1.03f))
        }
        return Action.SeekCatchUp(desiredTimelineUsToSourceUs.coerceAtLeast(0L))
    }
}

/**
 * Master timeline clock in microseconds.
 * Uses [AudioTrack.getTimestamp] (with [AudioTrack.getPlaybackHeadPosition] fallback) when an active
 * audio stream owns the clock, and monotonic [System.nanoTime] when muted or silent.
 */
internal class PlaybackClock {
    private val lock = Any()
    private var playing = false
    private var anchorTimelineUs = 0L
    private var anchorMonoNs = System.nanoTime()
    private var rate = 1.0

    // Audio-driven mode fields
    private var useAudioClock = false
    private var audioStartTimelineUs = 0L
    private var audioSampleRate = 44100
    private var audioFramesWritten = 0L
    private val audioTs = AudioTimestamp()

    fun setAnchor(timelineUs: Long, isPlaying: Boolean, hasAudibleAudio: Boolean, sampleRate: Int = 44100) {
        synchronized(lock) {
            anchorTimelineUs = timelineUs.coerceAtLeast(0L)
            anchorMonoNs = System.nanoTime()
            playing = isPlaying
            useAudioClock = isPlaying && hasAudibleAudio
            audioStartTimelineUs = anchorTimelineUs
            audioSampleRate = sampleRate.coerceAtLeast(8000)
            audioFramesWritten = 0L
        }
    }

    fun setAudioClockEnabled(enabled: Boolean, currentTrack: AudioTrack?) {
        val nowUs = currentPositionUs(currentTrack)
        synchronized(lock) {
            anchorTimelineUs = nowUs
            anchorMonoNs = System.nanoTime()
            useAudioClock = playing && enabled
            if (useAudioClock) {
                audioStartTimelineUs = nowUs
            }
        }
    }

    fun pause(currentTrack: AudioTrack?): Long {
        val now = currentPositionUs(currentTrack)
        synchronized(lock) {
            anchorTimelineUs = now
            anchorMonoNs = System.nanoTime()
            playing = false
            useAudioClock = false
            return now
        }
    }

    fun recordAudioFramesWritten(frames: Long) {
        if (frames <= 0L) return
        synchronized(lock) { audioFramesWritten += frames }
    }

    fun currentPositionUs(audioTrack: AudioTrack?, nowNs: Long = System.nanoTime()): Long {
        synchronized(lock) {
            if (!playing) return anchorTimelineUs
            if (useAudioClock && audioTrack != null && audioTrack.playState == AudioTrack.PLAYSTATE_PLAYING) {
                // Primary: AudioTrack.getTimestamp() hardware latency-compensated anchor
                val gotTs = runCatching { audioTrack.getTimestamp(audioTs) }.getOrDefault(false)
                if (gotTs && audioTs.framePosition >= 0L && audioTs.nanoTime > 0L) {
                    val deltaFrames = audioTs.framePosition
                    val deltaSinceTsNs = (nowNs - audioTs.nanoTime).coerceIn(0L, 120_000_000L)
                    val audioUs = (deltaFrames * 1_000_000L) / audioSampleRate + (deltaSinceTsNs / 1000L)
                    val computed = audioStartTimelineUs + audioUs
                    if (computed >= 0L) {
                        anchorTimelineUs = computed
                        anchorMonoNs = nowNs
                        return computed
                    }
                }
                // Secondary fallback: unsigned 32-bit playbackHeadPosition
                val headFrames = audioTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                if (headFrames > 0L) {
                    val headUs = (headFrames * 1_000_000L) / audioSampleRate
                    val computed = audioStartTimelineUs + headUs
                    anchorTimelineUs = computed
                    anchorMonoNs = nowNs
                    return computed
                }
            }
            val elapsedUs = (((nowNs - anchorMonoNs).coerceAtLeast(0L) * rate) / 1000.0).toLong()
            return (anchorTimelineUs + elapsedUs).coerceAtLeast(0L)
        }
    }
}
