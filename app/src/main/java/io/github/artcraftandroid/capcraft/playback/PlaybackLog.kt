package io.github.artcraftandroid.capcraft.playback

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Ring-buffered diagnostic logger for playback/GL/Media3 events.
 * Retains the latest 300 entries in memory so Export Diagnostics captures full context
 * even on release/benchmark builds where logcat stripping may apply.
 */
internal object PlaybackLog {
    private const val TAG = "FlarecutPlayback"
    private const val MAX_LINES = 300
    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_LINES)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun i(msg: String) {
        runCatching { Log.i(TAG, msg) }
        record("I", msg)
    }

    fun w(msg: String, t: Throwable? = null) {
        runCatching { if (t != null) Log.w(TAG, msg, t) else Log.w(TAG, msg) }
        val suffix = t?.let { " | ${it::class.java.simpleName}: ${it.message}" }.orEmpty()
        record("W", "$msg$suffix")
    }

    fun e(msg: String, t: Throwable? = null) {
        runCatching { if (t != null) Log.e(TAG, msg, t) else Log.e(TAG, msg) }
        val suffix = t?.let { " | ${it::class.java.simpleName}: ${it.message}" }.orEmpty()
        record("E", "$msg$suffix")
    }

    private fun record(level: String, msg: String) {
        val ts = synchronized(fmt) { fmt.format(Date()) }
        val tid = Thread.currentThread().name.take(18)
        val line = "$ts $level [$tid] $msg"
        synchronized(lock) {
            if (ring.size >= MAX_LINES) ring.removeFirst()
            ring.addLast(line)
        }
    }

    fun recentLines(limit: Int = 200): List<String> = synchronized(lock) {
        if (ring.isEmpty()) return emptyList()
        val all = ring.toList()
        if (all.size <= limit) all else all.subList(all.size - limit, all.size)
    }
}
