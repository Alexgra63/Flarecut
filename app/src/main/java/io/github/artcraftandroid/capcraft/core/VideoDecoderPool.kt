package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import java.io.File
import java.util.concurrent.Executors

/**
 * Pooled wrapper over [VideoFrameSource] for sequential/random preview & thumbnail Bitmap decoding.
 * Releases decoders promptly when the playhead leaves clips and pre-warms upcoming clips before a cut.
 */
internal object VideoDecoderPool {
    private const val MAX_OPEN_DECODERS = 3

    private val lock = Any()
    private val decoders = LinkedHashMap<String, PooledSource>(6, 0.75f, true)
    private val prefetchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "capcraft-prefetch").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }

    private val releaseExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "capcraft-decoder-release").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }

    @Volatile var lastFailure: DecodeException? = null
        private set

    private class PooledSource(val path: String, val source: VideoFrameSource) {
        val opLock = Any()
        @Volatile var retired: Boolean = false
        @Volatile var lastUsedMs: Long = System.currentTimeMillis()
    }

    private fun releaseAsync(entry: PooledSource) {
        entry.retired = true
        releaseExecutor.execute {
            synchronized(entry.opLock) {
                entry.source.release()
            }
        }
    }

    private fun acquireEntry(path: String, bucketW: Int): PooledSource? {
        val key = "$path|$bucketW"
        val evicted = mutableListOf<PooledSource>()
        val result = synchronized(lock) {
            val existing = decoders[key]
            if (existing != null && !existing.retired && !existing.source.released) {
                existing
            } else {
                if (existing != null) {
                    decoders.remove(key)
                    evicted.add(existing)
                }
                val cap = VideoFrameSource.maxConcurrentVideoDecoders().coerceIn(2, 4)
                while (decoders.size >= cap) {
                    val eldestKey = decoders.entries.firstOrNull()?.key ?: break
                    decoders.remove(eldestKey)?.let { evicted.add(it) }
                }
                val created = try {
                    VideoFrameSource.open(path, targetWidth = bucketW, surface = null, allowMmrFallback = true)
                } catch (t: Throwable) {
                    val ex = CapCraftDecode.classifyThrowable(t, stage = "init")
                    lastFailure = ex
                    CapCraftDecode.logError(path, "pool-init", ex.reason, ex.message.orEmpty(), t)
                    null
                }
                if (created != null && !created.released) {
                    PooledSource(path, created).also { decoders[key] = it }
                } else {
                    created?.release()
                    null
                }
            }
        }
        evicted.forEach { releaseAsync(it) }
        return result
    }

    fun decodeFrame(path: String, atUs: Long, targetWidth: Int, sequentialHint: Boolean): Bitmap? {
        if (path.isBlank() || !File(path).isFile) {
            lastFailure = DecodeException(DecodeFailureReason.MISSING_FILE, path)
            return null
        }
        val bucketW = normalizeWidth(targetWidth)

        for (attempt in 0 until 2) {
            val entry = acquireEntry(path, bucketW) ?: return null
            val t0 = System.nanoTime()
            var needRetry = false
            val bmp = synchronized(entry.opLock) {
                if (entry.retired || entry.source.released) {
                    needRetry = true
                    null
                } else {
                    entry.lastUsedMs = System.currentTimeMillis()
                    entry.source.frameAt(atUs, sequentialHint)
                }
            }
            if (needRetry) continue
            val dtMs = (System.nanoTime() - t0) / 1_000_000f
            PerfMonitor.recordDecode(dtMs, entry.source.queueSize)
            if (bmp == null && entry.source.lastError != null) {
                lastFailure = entry.source.lastError
            }
            return bmp
        }
        return null
    }

    /**
     * Releases decoders whose clip paths are >2.0s away from the playhead, while pre-warming
     * decoders for upcoming clips starting within 1.5s ahead.
     */
    fun preloadUpcoming(state: TimelineState, timeUs: Long, decodeWidth: Int, useProxies: Boolean) {
        val bucketW = normalizeWidth(decodeWidth)
        val tSec = usToSec(timeUs)
        val clips = state.clips()
        val activeOrSoonPaths = HashSet<String>(4)
        val upcoming = mutableListOf<Pair<String, Long>>()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            val kind = state.clipKindOf(c)
            if (kind != "video") continue
            val start = c.optDouble("start", 0.0)
            val dur = c.optDouble("duration", 0.0)
            val rawPath = state.findMedia(c.optString("mediaId"))?.optString("path").orEmpty()
            if (rawPath.isEmpty()) continue
            val path = if (useProxies) ProxyManager.resolvePlaybackPath(state.folder, rawPath) else rawPath
            if (tSec in (start - 2.0)..(start + dur + 2.0)) {
                activeOrSoonPaths.add(path)
            }
            if (start > tSec && start - tSec <= 1.5) {
                activeOrSoonPaths.add(path)
                val mediaDur = state.findMedia(c.optString("mediaId"))?.optDouble("duration", 0.0) ?: 0.0
                val srcAt = ClipTiming.sourceTimeUs(c, 0.0, mediaDur)
                upcoming.add(path to srcAt)
            } else if (tSec in start..(start + dur)) {
                val mediaDur = state.findMedia(c.optString("mediaId"))?.optDouble("duration", 0.0) ?: 0.0
                val nextSrc = ClipTiming.sourceTimeUs(c, (tSec - start) + 0.08, mediaDur)
                upcoming.add(path to nextSrc)
            }
        }
        // Release distant decoders asynchronously off playback thread
        if (activeOrSoonPaths.isNotEmpty()) {
            val staleEntries = synchronized(lock) {
                val staleKeys = decoders.entries.filter { it.value.path !in activeOrSoonPaths }.map { it.key }
                staleKeys.mapNotNull { decoders.remove(it) }
            }
            staleEntries.forEach { releaseAsync(it) }
        }
        if (upcoming.isEmpty()) return
        prefetchExecutor.execute {
            for ((path, atUs) in upcoming.take(2)) {
                runCatching { decodeFrame(path, atUs, bucketW, sequentialHint = true) }
            }
        }
    }

    fun releaseInactiveExcept(activePaths: Set<String>) {
        val staleEntries = synchronized(lock) {
            val staleKeys = decoders.entries.filter { it.value.path !in activePaths }.map { it.key }
            staleKeys.mapNotNull { decoders.remove(it) }
        }
        staleEntries.forEach { releaseAsync(it) }
    }

    fun evictPath(path: String) {
        val entries = synchronized(lock) {
            val toRemove = decoders.keys.filter { it.startsWith("$path|") }
            toRemove.mapNotNull { decoders.remove(it)?.also { e -> e.retired = true } }
        }
        entries.forEach { entry ->
            synchronized(entry.opLock) { entry.source.release() }
        }
    }

    fun releaseAll() {
        val entries = synchronized(lock) {
            decoders.values.toList().also { list ->
                list.forEach { it.retired = true }
                decoders.clear()
            }
        }
        entries.forEach { entry ->
            synchronized(entry.opLock) { entry.source.release() }
        }
    }

    private fun normalizeWidth(w: Int): Int {
        if (w <= 0) return 720
        return when {
            w <= 360 -> 360
            w <= 480 -> 480
            w <= 540 -> 540
            w <= 720 -> 720
            w <= 1080 -> 1080
            else -> 1440
        }
    }
}
