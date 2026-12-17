package io.github.artcraftandroid.capcraft.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import androidx.core.content.ContextCompat
import io.github.artcraftandroid.capcraft.core.AudioMixer
import io.github.artcraftandroid.capcraft.core.TimelineState
import io.github.artcraftandroid.capcraft.core.usToSec
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Manages timeline audio playback via an [AudioTrack] fed asynchronously from [AudioMixer.mixTimelineRange],
 * plus [AudioFocusRequest] (API 26+) and [AudioManager.ACTION_AUDIO_BECOMING_NOISY] handling.
 */
internal class PlaybackAudioMixer(
    private val context: Context,
    private val clock: PlaybackClock,
    private val onExternalPauseRequested: () -> Unit,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val active = AtomicBoolean(false)
    @Volatile private var muted = false
    @Volatile private var duckFactor = 1.0f
    @Volatile private var focusRequest: AudioFocusRequest? = null
    @Volatile private var track: AudioTrack? = null
    private var workerThread: Thread? = null
    private var noisyReceiverRegistered = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                PlaybackLog.i("AudioFocus lost ($change) -> pausing playback")
                onExternalPauseRequested()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                duckFactor = 0.25f
                applyTrackVolume()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                duckFactor = 1.0f
                applyTrackVolume()
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                PlaybackLog.i("ACTION_AUDIO_BECOMING_NOISY received -> pausing playback")
                onExternalPauseRequested()
            }
        }
    }

    val currentTrack: AudioTrack?
        get() = track

    fun setMuted(value: Boolean) {
        muted = value
        applyTrackVolume()
    }

    private fun applyTrackVolume() {
        val vol = if (muted) 0f else duckFactor
        runCatching { track?.setVolume(vol) }
    }

    fun start(snapshot: TimelineSnapshot, startUs: Long) {
        stop()
        if (!snapshot.hasAudibleAudio() || muted) {
            clock.setAnchor(startUs, isPlaying = true, hasAudibleAudio = false)
            return
        }

        requestFocus()
        registerNoisy()

        val sr = AudioMixer.SAMPLE_RATE
        val minBuf = AudioTrack.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(8192)
        val bufBytes = (minBuf * 2).coerceAtLeast(16_384)

        val audioTrack = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            PlaybackLog.w("AudioTrack creation failed; using monotonic clock", t)
            clock.setAnchor(startUs, isPlaying = true, hasAudibleAudio = false)
            return
        }

        track = audioTrack
        applyTrackVolume()
        active.set(true)
        clock.setAnchor(startUs, isPlaying = true, hasAudibleAudio = true, sampleRate = sr)

        workerThread = thread(name = "flarecut-audio", isDaemon = true) {
            var state: TimelineState? = null
            var curUs = startUs.coerceAtLeast(0L)
            val chunkUs = 100_000L // 100 ms chunks (~4410 stereo frames)
            var startedPlay = false
            try {
                state = snapshot.buildState()
                while (active.get() && curUs < snapshot.durationUs) {
                    val endUs = (curUs + chunkUs).coerceAtMost(snapshot.durationUs)
                    val spanUs = (endUs - curUs).coerceAtLeast(1_000L)
                    val pcm = AudioMixer.mixTimelineRange(
                        state = state,
                        fromSec = usToSec(curUs),
                        durSec = usToSec(spanUs),
                    )
                    if (!active.get()) break
                    val expectedFrames = ((spanUs / 1_000_000.0) * sr).roundToInt().coerceAtLeast(1)
                    val outPcm = if (pcm.size >= expectedFrames * 2) {
                        pcm
                    } else {
                        ShortArray(expectedFrames * 2)
                    }
                    val shortsToWrite = (expectedFrames * 2).coerceAtMost(outPcm.size)
                    var written = 0
                    while (written < shortsToWrite && active.get()) {
                        val n = audioTrack.write(outPcm, written, shortsToWrite - written, AudioTrack.WRITE_BLOCKING)
                        if (n <= 0) break
                        written += n
                        if (!startedPlay && audioTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            audioTrack.play()
                            startedPlay = true
                        }
                    }
                    if (!startedPlay && active.get()) {
                        audioTrack.play()
                        startedPlay = true
                    }
                    clock.recordAudioFramesWritten((written / 2).toLong())
                    curUs = endUs
                }
            } catch (t: Throwable) {
                if (active.get()) PlaybackLog.w("Audio worker error", t)
            }
        }
    }

    fun stop() {
        active.set(false)
        val t = track
        track = null
        val wt = workerThread
        workerThread = null
        runCatching { t?.pause() }
        runCatching { t?.flush() }
        if (wt != null && wt !== Thread.currentThread()) {
            runCatching { wt.join(120L) }
        }
        runCatching { t?.release() }
        unregisterNoisy()
        abandonFocus()
    }

    private fun requestFocus() {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusListener)
            .setWillPauseWhenDucked(false)
            .build()
        focusRequest = req
        runCatching { audioManager.requestAudioFocus(req) }
    }

    private fun abandonFocus() {
        val req = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager.abandonAudioFocusRequest(req) }
    }

    private fun registerNoisy() {
        if (noisyReceiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                context,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            noisyReceiverRegistered = true
        }
    }

    private fun unregisterNoisy() {
        if (!noisyReceiverRegistered) return
        noisyReceiverRegistered = false
        runCatching { context.unregisterReceiver(noisyReceiver) }
    }
}
