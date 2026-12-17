package io.github.artcraftandroid.capcraft.core

import android.content.Context
import android.util.LruCache
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

open class MobileException(message: String) : Exception(message) {
    class Failed(message: String) : MobileException(message)
    class NotStarted(message: String = "The engine has not been started") : MobileException(message)
    class Busy(message: String) : MobileException(message)
}

enum class Motion { STILL, PLAYING, SCRUBBING }

enum class PreviewTier(val label: String) {
    AUTO("Auto"),
    P480("480p"),
    P720("720p"),
    FULL("FHD"),
}

enum class RowKind { MAIN, OVERLAY, EFFECT, FILTER, TEXT, AUDIO }

class Picture(val width: UInt, val height: UInt, val rgba: ByteArray)

data class ProjectSummary(
    val path: String,
    val name: String,
    val width: UInt,
    val height: UInt,
    val durationUs: Long,
    val modifiedMs: Long,
    val sizeBytes: Long,
    val cover: String?,
)

data class ClipView(
    val id: String,
    val trackId: String,
    val kind: String,
    val mediaId: String,
    val name: String,
    val path: String,
    val startUs: Long,
    val durationUs: Long,
    val sourceStartUs: Long,
    val mediaDurationUs: Long,
    val mediaWidth: UInt,
    val mediaHeight: UInt,
    val speed: Double,
    val curved: Boolean,
    val volume: Double,
    val fadeInUs: Long,
    val fadeOutUs: Long,
    val audible: Boolean,
    val muted: Boolean,
    val text: String,
    val effectId: String,
    val transitionId: String,
    val transitionUs: Long,
    val keysUs: List<Long>,
    val json: String,
)

data class RowView(
    val trackId: String,
    val kind: RowKind,
    val muted: Boolean,
    val visible: Boolean,
    val allVideos: Boolean,
    val clips: List<ClipView>,
)

data class TimelineView(
    val revision: ULong,
    val name: String,
    val width: UInt,
    val height: UInt,
    val fpsNum: Long,
    val fpsDen: Long,
    val durationUs: Long,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val rows: List<RowView>,
    val createdId: String,
)

data class ClipBox(
    val clipId: String,
    val cx: Double,
    val cy: Double,
    val width: Double,
    val height: Double,
    val rotation: Double,
    val scale: Double,
    val offsetX: Double,
    val offsetY: Double,
    val quad: FloatArray? = null,
)

data class MediaInfo(
    val id: String,
    val kind: String,
    val durationUs: Long,
    val width: UInt,
    val height: UInt,
    val hasAudio: Boolean,
)

data class ParamInfo(
    val key: String,
    val label: String,
    val min: Double,
    val max: Double,
    val default: Double,
    val step: Double,
    val unit: String,
)

data class PackageInfo(
    val id: String,
    val name: String,
    val kind: String,
    val category: String,
    val shelves: List<String>,
    val intensity: String,
    val params: List<ParamInfo>,
)

data class FontFace(val family: String, val path: String)

data class ExportSettings(
    val resolution: UInt,
    val fps: UInt,
    val bitrateKbps: UInt,
    val hevc: Boolean,
    val output: String,
)

data class GifSettings(
    val output: String,
    val shortSide: UInt,
    val fps: UInt,
)

interface ExportListener {
    fun onProgress(fraction: Float)
    fun onDone(path: String)
    fun onFailed(message: String, cancelled: Boolean)
}

interface PlaybackListener {
    fun onError(message: String)
}

interface SpeechListener {
    fun onProgress(fraction: Float, stage: String)
    fun onDone(result: TimelineView?)
    fun onFailed(message: String)
}

data class TranscriptLine(val startUs: Long, val endUs: Long, val text: String)

data class PausesRemoved(val view: TimelineView, val lines: List<TranscriptLine>)

interface TrackListener {
    fun onProgress(fraction: Float)
    fun onDone(result: TimelineView)
    fun onFailed(message: String)
}

internal object CoreEnv {
    @Volatile var appContext: Context? = null
    @Volatile var filesDir: File? = null
    @Volatile var cacheDir: File? = null
    @Volatile var memoryClassMb: Int = 256
    val linkage = AtomicBoolean(true)

    val projectsDir: File
        get() = File(requireFiles(), "projects").apply { mkdirs() }
    val trashDir: File
        get() = File(requireFiles(), "trash").apply { mkdirs() }
    val fontsDir: File
        get() = File(requireFiles(), "fonts").apply { mkdirs() }
    val looksDir: File
        get() = File(requireFiles(), "looks").apply { mkdirs() }
    val modelsDir: File
        get() = File(requireFiles(), "models").apply { mkdirs() }
    val exportsDir: File
        get() = File(requireCache(), "exports").apply { mkdirs() }

    val frameCache = object : LruCache<String, android.graphics.Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap): Int = value.byteCount
    }

    fun configureMemoryBudgets(context: Context) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val mc = (am?.memoryClass ?: 256).coerceAtLeast(64)
        memoryClassMb = mc
        val info = android.app.ActivityManager.MemoryInfo()
        val gotMem = runCatching { am?.getMemoryInfo(info); true }.getOrDefault(false)
        val lowRam = am?.isLowRamDevice == true || mc <= 192 || (gotMem && info.totalMem in 1L..2_600_000_000L)
        val cacheBytes = if (lowRam) {
            16 * 1024 * 1024
        } else {
            ((mc.toLong() * 1024L * 1024L) / 6L)
                .coerceIn(24L * 1024L * 1024L, 64L * 1024L * 1024L)
                .toInt()
        }
        frameCache.resize(cacheBytes)
    }

    fun requireFiles(): File = filesDir ?: throw MobileException.NotStarted()
    fun requireCache(): File = cacheDir ?: throw MobileException.NotStarted()
}

fun init(filesDir: String, cacheDir: String) {
    CoreEnv.filesDir = File(filesDir).apply { mkdirs() }
    CoreEnv.cacheDir = File(cacheDir).apply { mkdirs() }
    CoreEnv.appContext?.let { CoreEnv.configureMemoryBudgets(it) }
    CoreEnv.projectsDir
    CoreEnv.trashDir
    CoreEnv.fontsDir
    CoreEnv.looksDir
    CoreEnv.modelsDir
    CoreEnv.exportsDir
    MediaProbe.ensureBundledFonts()
    EffectCatalogue.ensureLoaded()
}

fun trimMemory(force: Boolean = false) {
    // Keep active playback caches intact unless OS signals critical trim or UI is hidden.
    if (PlaybackEngine.playing.get() && !force) return
    CoreEnv.frameCache.evictAll()
    MediaProbe.clearCaches()
    VideoDecoderPool.releaseAll()
}

fun clearRuntimeCaches() {
    CoreEnv.frameCache.evictAll()
    MediaProbe.clearCaches()
    VideoDecoderPool.releaseAll()
    ProxyManager.clearState()
}

fun engineVersion(): String = "capcraft-android-1.0.0"

fun exportPath(name: String): String {
    val clean = name.trim().replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').ifEmpty { "export" }
    val ext = if (clean.endsWith(".mp4", true) || clean.endsWith(".gif", true)) "" else ".mp4"
    var f = File(CoreEnv.exportsDir, "$clean$ext")
    var idx = 2
    val stem = f.nameWithoutExtension
    val suffix = f.extension.let { if (it.isEmpty()) "" else ".$it" }
    while (f.exists()) {
        f = File(CoreEnv.exportsDir, "$stem-$idx$suffix")
        idx++
    }
    return f.absolutePath
}

fun modelsFolder(): String = CoreEnv.modelsDir.absolutePath

fun setLinkage(on: Boolean) {
    CoreEnv.linkage.set(on)
}

fun linkageOn(): Boolean = CoreEnv.linkage.get()
