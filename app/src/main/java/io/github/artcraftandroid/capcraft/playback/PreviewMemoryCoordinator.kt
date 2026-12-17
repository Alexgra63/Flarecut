package io.github.artcraftandroid.capcraft.playback

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import io.github.artcraftandroid.capcraft.core.CoreEnv
import io.github.artcraftandroid.capcraft.core.MediaProbe
import io.github.artcraftandroid.capcraft.core.VideoDecoderPool
import io.github.artcraftandroid.capcraft.ui.editor.Thumbs
import java.util.Collections
import java.util.WeakHashMap

internal data class MemoryBudget(
    val isLowRam: Boolean,
    val totalMemMb: Long,
    val memoryClassMb: Int,
    val thumbsCacheBytes: Int,
    val coreFrameCacheBytes: Int,
    val maxConcurrentDecoders: Int,
    val exoMinBufferMs: Int,
    val exoMaxBufferMs: Int,
    val exoBufferForPlaybackMs: Int,
    val exoBufferForPlaybackAfterRebufferMs: Int,
    val glTextureScale: Float,
)

/**
 * Computes conservative RAM budgets for Android 8.0+ devices, specifically detecting
 * 2 GB RAM devices (`totalMem <= 2.6 GiB` even when OEM doesn't set `isLowRamDevice = true`).
 */
internal object LowRamBudgetUtil {
    const val LOW_RAM_TOTAL_BYTES_THRESHOLD = 2_600_000_000L

    fun computeBudget(
        isLowRamFlag: Boolean,
        memoryClassMb: Int,
        totalMemBytes: Long,
        reportedHwMaxInstances: Int = 4,
    ): MemoryBudget {
        val safeMemClass = memoryClassMb.coerceAtLeast(64)
        val totalMb = (totalMemBytes / (1024L * 1024L)).coerceAtLeast(0L)
        val totalKnownLow = totalMemBytes in 1L..LOW_RAM_TOTAL_BYTES_THRESHOLD
        val lowRam = isLowRamFlag || safeMemClass <= 192 || totalKnownLow

        val thumbsBytes = if (lowRam) 16 * 1024 * 1024 else 48 * 1024 * 1024
        val coreBytes = if (lowRam) {
            16 * 1024 * 1024
        } else {
            ((safeMemClass.toLong() * 1024L * 1024L) / 6L)
                .coerceIn(24L * 1024L * 1024L, 64L * 1024L * 1024L)
                .toInt()
        }
        val baseInstances = if (reportedHwMaxInstances <= 0) 4 else reportedHwMaxInstances
        val maxDecoders = if (lowRam) baseInstances.coerceIn(1, 2) else baseInstances.coerceIn(2, 6)

        return MemoryBudget(
            isLowRam = lowRam,
            totalMemMb = totalMb,
            memoryClassMb = safeMemClass,
            thumbsCacheBytes = thumbsBytes,
            coreFrameCacheBytes = coreBytes,
            maxConcurrentDecoders = maxDecoders,
            exoMinBufferMs = if (lowRam) 750 else 1_000,
            exoMaxBufferMs = if (lowRam) 2_200 else 4_000,
            exoBufferForPlaybackMs = if (lowRam) 200 else 250,
            exoBufferForPlaybackAfterRebufferMs = if (lowRam) 400 else 500,
            glTextureScale = if (lowRam) 0.5f else 1.0f,
        )
    }

    fun evaluate(context: Context, reportedHwMaxInstances: Int = 4): MemoryBudget {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        val gotMem = runCatching { am?.getMemoryInfo(info); true }.getOrDefault(false)
        val totalMem = if (gotMem) info.totalMem else 0L
        return computeBudget(
            isLowRamFlag = am?.isLowRamDevice == true,
            memoryClassMb = am?.memoryClass ?: 256,
            totalMemBytes = totalMem,
            reportedHwMaxInstances = reportedHwMaxInstances,
        )
    }
}

/**
 * Coordinates memory pressure notifications (`onTrimMemory`) and Developer playback settings
 * across all active [PreviewEngine] instances without leaking stopped activities/ViewModels.
 */
internal object PreviewMemoryCoordinator {
    private val lock = Any()
    private val engines: MutableSet<PreviewEngine> = Collections.newSetFromMap(WeakHashMap())

    fun register(engine: PreviewEngine) {
        synchronized(lock) { engines.add(engine) }
    }

    fun unregister(engine: PreviewEngine) {
        synchronized(lock) { engines.remove(engine) }
    }

    private fun snapshotEngines(): List<PreviewEngine> = synchronized(lock) { engines.toList() }

    fun activeCount(): Int = synchronized(lock) { engines.size }

    fun onTrimMemory(level: Int) {
        val critical = level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        val moderate = critical ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_MODERATE
        if (!moderate) return

        PlaybackLog.i("PreviewMemoryCoordinator trim level=$level critical=$critical engines=${activeCount()}")
        runCatching { Thumbs.trimMemory(critical = critical) }
        for (engine in snapshotEngines()) {
            runCatching { engine.onTrimMemory(level) }
        }
        if (critical) {
            runCatching {
                CoreEnv.frameCache.evictAll()
                MediaProbe.clearCaches()
                VideoDecoderPool.releaseAll()
            }
        }
    }

    fun onSettingsChanged() {
        for (engine in snapshotEngines()) {
            runCatching { engine.onSettingsChanged() }
        }
    }
}
