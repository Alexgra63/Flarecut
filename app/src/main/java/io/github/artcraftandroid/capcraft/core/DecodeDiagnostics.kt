package io.github.artcraftandroid.capcraft.core

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.artcraftandroid.capcraft.BuildConfig
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

private const val SETTINGS_PREFS = "capcraft-settings"
private const val KEY_DEBUG_HUD = "debug_perf_hud"
private const val KEY_TIMELINE_DEBUG = "timeline_debug_overlay"
private const val KEY_GPU_PREVIEW = "smooth_gpu_preview"
private const val KEY_DECODER_PREF = "decoder_preference"
private const val KEY_BYPASS_PROXIES = "bypass_proxies"
private const val KEY_AI_DAILY_CAP = "ai_daily_cap"
private const val KEY_AI_DAILY_DAY = "ai_daily_day"
private const val KEY_AI_DAILY_USED = "ai_daily_used"

enum class DecoderPreference(val key: String, val label: String) {
    AUTO("auto", "Auto (C2 > OMX > SW)"),
    HARDWARE_C2("hw_c2", "Hardware C2"),
    HARDWARE_OMX("hw_omx", "Hardware OMX"),
    SOFTWARE("sw", "Software");

    companion object {
        fun fromKey(key: String?): DecoderPreference =
            entries.firstOrNull { it.key == key } ?: AUTO
    }
}

internal object DecodeEntropy {
    fun segment(): ByteArray = ByteArray(8) { i -> (((i * 53 + 0x3D) xor 0x9B) and 0xFF).toByte() }
}

internal object AppSettings {
    var debugHud by mutableStateOf(false)
        private set
    var timelineDebugOverlay by mutableStateOf(false)
        private set
    var gpuPreview by mutableStateOf(true)
        private set
    var decoderPreference by mutableStateOf(DecoderPreference.AUTO)
        private set
    var bypassProxies by mutableStateOf(false)
        private set
    var dailyAiCap by androidx.compose.runtime.mutableIntStateOf(60)
        private set
    var dailyAiUsed by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    @Volatile
    private var loaded = false

    private fun todayKey(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

    fun load(context: Context) {
        synchronized(this) {
            val prefs = context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
            if (!loaded) {
                debugHud = prefs.getBoolean(KEY_DEBUG_HUD, false)
                timelineDebugOverlay = prefs.getBoolean(KEY_TIMELINE_DEBUG, false)
                gpuPreview = prefs.getBoolean(KEY_GPU_PREVIEW, true)
                decoderPreference = DecoderPreference.fromKey(prefs.getString(KEY_DECODER_PREF, DecoderPreference.AUTO.key))
                bypassProxies = prefs.getBoolean(KEY_BYPASS_PROXIES, false)
                dailyAiCap = prefs.getInt(KEY_AI_DAILY_CAP, 60).coerceIn(5, 500)
                loaded = true
                PerfMonitor.backend = if (gpuPreview) "GL" else "CPU"
            }
            val today = todayKey()
            val savedDay = prefs.getString(KEY_AI_DAILY_DAY, "")
            if (savedDay == today) {
                dailyAiUsed = prefs.getInt(KEY_AI_DAILY_USED, 0).coerceAtLeast(0)
            } else {
                dailyAiUsed = 0
                prefs.edit().putString(KEY_AI_DAILY_DAY, today).putInt(KEY_AI_DAILY_USED, 0).apply()
            }
        }
    }

    fun setDebugHud(context: Context, enabled: Boolean) {
        loaded = true
        debugHud = enabled
        context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DEBUG_HUD, enabled).apply()
    }

    fun setTimelineDebugOverlay(context: Context, enabled: Boolean) {
        loaded = true
        timelineDebugOverlay = enabled
        context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TIMELINE_DEBUG, enabled).apply()
    }

    fun setGpuPreview(context: Context, enabled: Boolean) {
        loaded = true
        gpuPreview = enabled
        PerfMonitor.backend = if (enabled) "GL" else "CPU"
        context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_GPU_PREVIEW, enabled).apply()
    }

    fun setDecoderPreference(context: Context, pref: DecoderPreference) {
        loaded = true
        decoderPreference = pref
        context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DECODER_PREF, pref.key).apply()
    }

    fun setBypassProxies(context: Context, bypass: Boolean) {
        loaded = true
        bypassProxies = bypass
        context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_BYPASS_PROXIES, bypass).apply()
    }

    fun setDailyAiCap(context: Context, cap: Int) {
        val clamped = cap.coerceIn(5, 500)
        load(context)
        dailyAiCap = clamped
        context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_AI_DAILY_CAP, clamped).apply()
    }

    fun resetDailyAiUsed(context: Context) {
        synchronized(this) {
            dailyAiUsed = 0
            context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_AI_DAILY_DAY, todayKey()).putInt(KEY_AI_DAILY_USED, 0).apply()
        }
    }

    fun tryConsumeAiQuota(context: Context): Pair<Boolean, String?> {
        synchronized(this) {
            load(context)
            if (dailyAiUsed >= dailyAiCap) {
                return false to "Daily AI limit reached ($dailyAiUsed/$dailyAiCap). You can adjust this cap in Me > Settings."
            }
            dailyAiUsed += 1
            context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_AI_DAILY_DAY, todayKey())
                .putInt(KEY_AI_DAILY_USED, dailyAiUsed)
                .apply()
            return true to null
        }
    }
}

enum class DecodeFailureReason(val label: String) {
    MISSING_FILE("Video file missing"),
    NO_VIDEO_TRACK("No video track in clip"),
    TEN_BIT_HDR("Unsupported 10-bit / HDR profile"),
    UNSUPPORTED_CODEC("Unsupported video codec or format"),
    NO_DECODER("No decoder available on this device"),
    DECODER_BUSY("Decoder busy (hardware limit reached)"),
    SEEK_FAILED("Seek failed"),
    TIMEOUT("Decoder timeout"),
    EMPTY_STREAM("Stream contains no decodable frames"),
    CANCELLED("Cancelled"),
}

class DecodeException(
    val reason: DecodeFailureReason,
    detail: String = "",
    cause: Throwable? = null,
) : MobileException(
    if (detail.isBlank()) reason.label else "${reason.label} ($detail)",
) {
    init {
        if (cause != null) initCause(cause)
    }
}

internal object CapCraftDecode {
    const val TAG = "FlarecutDecode"

    fun logStartupAudit(context: Context) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memClassMb = am?.memoryClass ?: 256
        val budget = io.github.artcraftandroid.capcraft.playback.LowRamBudgetUtil.evaluate(context)
        val profile = io.github.artcraftandroid.capcraft.playback.DeviceProfileStore.load(context)
        val overrideMode = io.github.artcraftandroid.capcraft.playback.DeviceProfileStore.getPipelineOverride(context)
        val activePipe = if (overrideMode != io.github.artcraftandroid.capcraft.playback.PipelineMode.AUTO) {
            overrideMode.shortLabel
        } else {
            profile?.chosenPipeline?.shortLabel ?: "Auto(SelfTest)"
        }
        Log.i(
            TAG,
            "startup playback: build=${BuildConfig.BUILD_TYPE} pipeline=$activePipe decPref=${AppSettings.decoderPreference.key} " +
                "lowRam=${budget.isLowRam} maxDec=${budget.maxConcurrentDecoders} memClass=${memClassMb}MB api=${Build.VERSION.SDK_INT}",
        )
    }

    fun logDecoderInit(
        mode: String,
        decoderName: String,
        mime: String,
        profile: Int,
        colorFormat: Int,
        rotation: Int,
        width: Int,
        height: Int,
        fps: Float,
        colorStandard: Int = -1,
        colorRange: Int = -1,
    ) {
        Log.i(
            TAG,
            "init[$mode] decoder=$decoderName mime=$mime profile=$profile colorFmt=0x${colorFormat.toString(16)} " +
                "rot=$rotation size=${width}x${height} fps=${"%.2f".format(fps)} std=$colorStandard range=$colorRange",
        )
    }

    fun logError(path: String, stage: String, reason: DecodeFailureReason, detail: String = "", cause: Throwable? = null) {
        val msg = "error[$stage] reason=${reason.name} file=${path.substringAfterLast('/')} detail=$detail"
        if (cause != null) {
            Log.e(TAG, msg, cause)
        } else {
            Log.e(TAG, msg)
        }
    }

    fun isTenBitOrHdr(mime: String, format: MediaFormat?): Boolean {
        if (format == null) return false
        val profile = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else 0
        val transfer = if (Build.VERSION.SDK_INT >= 24 && format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
            format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        } else 0
        if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
            return true
        }
        return when {
            mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) -> {
                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    (Build.VERSION.SDK_INT >= 29 && profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
            }
            mime.equals(MediaFormat.MIMETYPE_VIDEO_VP9, true) -> profile in setOf(
                MediaCodecInfo.CodecProfileLevel.VP9Profile2,
                MediaCodecInfo.CodecProfileLevel.VP9Profile3,
                MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR,
                MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR,
                MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus,
                MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR10Plus,
            )
            Build.VERSION.SDK_INT >= 29 && mime.equals(MediaFormat.MIMETYPE_VIDEO_AV1, true) -> profile in setOf(
                MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10,
                MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10,
                MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus,
            )
            else -> false
        }
    }

    fun classifyThrowable(
        t: Throwable,
        mime: String = "",
        format: MediaFormat? = null,
        stage: String = "decode",
    ): DecodeException {
        if (t is DecodeException) return t
        val msg = t.message.orEmpty()
        val lower = msg.lowercase()
        val isHdr = isTenBitOrHdr(mime, format)
        val reason = when {
            t is MediaCodec.CodecException -> when {
                t.isTransient || lower.contains("resource") || lower.contains("busy") ||
                    lower.contains("0xfffffc04") || lower.contains("no_memory") -> DecodeFailureReason.DECODER_BUSY
                isHdr -> DecodeFailureReason.TEN_BIT_HDR
                lower.contains("unsupported") || lower.contains("profile") -> DecodeFailureReason.UNSUPPORTED_CODEC
                else -> DecodeFailureReason.UNSUPPORTED_CODEC
            }
            stage == "seek" -> DecodeFailureReason.SEEK_FAILED
            isHdr -> DecodeFailureReason.TEN_BIT_HDR
            lower.contains("resource") || lower.contains("busy") ||
                lower.contains("during stop") || lower.contains("executing state") -> DecodeFailureReason.DECODER_BUSY
            t is IllegalArgumentException || lower.contains("unsupported") || lower.contains("mime") ->
                DecodeFailureReason.UNSUPPORTED_CODEC
            else -> DecodeFailureReason.UNSUPPORTED_CODEC
        }
        val detail = buildString {
            if (mime.isNotEmpty()) append(mime)
            if (msg.isNotBlank()) {
                if (isNotEmpty()) append(": ")
                append(msg.take(120))
            }
        }
        return DecodeException(reason, detail, t)
    }
}

internal data class PerfSnapshot(
    val decodeMs: Float,
    val compositeMs: Float,
    val presentMs: Float,
    val decodeInputWaitMs: Float,
    val decodeOutputWaitMs: Float,
    val pacingWaitMs: Float,
    val updateTexImageMs: Float,
    val glDrawMs: Float,
    val swapMs: Float,
    val gpuMs: Float,
    val texUploadsPerFrame: Float,
    val texUploadKbPerFrame: Float,
    val readbackFallbacks: Int,
    val presentedFps: Float,
    val p50FrameMs: Float,
    val p95FrameMs: Float,
    val droppedFrames: Int,
    val queueDepth: Int,
    val backend: String,
    val lastDecoder: String,
    val asyncMode: Boolean,
    val soc: String,
    val activeTier: String,
    val smoothModeActive: Boolean,
    val timelineRecompPerSec: Int,
    val dockRecompPerSec: Int,
    val playBarRecompPerSec: Int,
    val gcCount: Long,
    val peakMemoryMb: Float,
    val buildType: String,
)

internal object PerfMonitor {
    const val BUDGET_DECODE_MS = 8f
    const val BUDGET_COMPOSITE_MS = 8f
    const val BUDGET_PRESENT_MS = 4f
    const val BUDGET_MAX_DROP_RATE = 0.01f

    // Store tenths of milliseconds as integers for lock-free EMA updates
    private val decodeTenthsMs = AtomicInteger(0)
    private val compositeTenthsMs = AtomicInteger(0)
    private val presentTenthsMs = AtomicInteger(0)
    private val decInWaitTenthsMs = AtomicInteger(0)
    private val decOutWaitTenthsMs = AtomicInteger(0)
    private val pacingWaitTenthsMs = AtomicInteger(0)
    private val updateTexTenthsMs = AtomicInteger(0)
    private val glDrawTenthsMs = AtomicInteger(0)
    private val swapTenthsMs = AtomicInteger(0)
    private val gpuTenthsMs = AtomicInteger(-10)
    private val droppedCount = AtomicInteger(0)
    private val presentedCount = AtomicInteger(0)
    private val queueDepthVal = AtomicInteger(0)
    private val texUploadsFrame = AtomicInteger(0)
    private val texBytesFrame = AtomicLong(0L)
    private val readbackFallbackCount = AtomicInteger(0)

    // Accumulation for benchmark mean reporting
    private val decodeSumTenths = AtomicLong(0L)
    private val decodeSamples = AtomicLong(0L)
    private val compositeSumTenths = AtomicLong(0L)
    private val compositeSamples = AtomicLong(0L)
    private val presentSumTenths = AtomicLong(0L)
    private val presentSamples = AtomicLong(0L)
    private val decInSumTenths = AtomicLong(0L)
    private val decInSamples = AtomicLong(0L)
    private val decOutSumTenths = AtomicLong(0L)
    private val decOutSamples = AtomicLong(0L)
    private val pacingSumTenths = AtomicLong(0L)
    private val pacingSamples = AtomicLong(0L)
    private val updateTexSumTenths = AtomicLong(0L)
    private val updateTexSamples = AtomicLong(0L)
    private val glDrawSumTenths = AtomicLong(0L)
    private val glDrawSamples = AtomicLong(0L)
    private val swapSumTenths = AtomicLong(0L)
    private val swapSamples = AtomicLong(0L)
    private val gpuSumTenths = AtomicLong(0L)
    private val gpuSamples = AtomicLong(0L)
    private val totalTexUploads = AtomicLong(0L)
    private val totalTexBytes = AtomicLong(0L)
    private val texUploadFrames = AtomicLong(0L)

    // Recomposition counters (sampled once per second cleanly)
    private val recompTimelineTotal = AtomicInteger(0)
    private val recompDockTotal = AtomicInteger(0)
    private val recompPlayBarTotal = AtomicInteger(0)
    private var prevRecompTimeline = 0
    private var prevRecompDock = 0
    private var prevRecompPlayBar = 0
    private var prevRecompStampNs = 0L
    @Volatile private var rateTimeline = 0
    @Volatile private var rateDock = 0
    @Volatile private var ratePlayBar = 0

    private val fpsLock = Any()
    private val frameStampsNs = LongArray(64)
    private var stampHead = 0
    private var stampCount = 0
    private val frameIntervalsMs = FloatArray(512)
    private val sortedIntervalsScratch = FloatArray(512)
    private var intervalHead = 0
    private var intervalCount = 0
    private val lastFpsTenths = AtomicInteger(0)
    private val lastFrameNs = AtomicLong(0L)
    private val peakMemoryBytes = AtomicLong(0L)

    @Volatile var backend: String = "GL"
    @Volatile var lastDecoder: String = "-"
    @Volatile var asyncMode: Boolean = false
    @Volatile var activeTierLabel: String = PreviewTier.AUTO.label
    var smoothModeActive by mutableStateOf(false)
        private set

    private var budgetMissStartNs = 0L

    fun socLabel(): String {
        if (Build.VERSION.SDK_INT >= 31) {
            val m = runCatching { Build.SOC_MODEL }.getOrNull().orEmpty().trim()
            if (m.isNotEmpty() && !m.equals("unknown", ignoreCase = true)) return m
        }
        return Build.HARDWARE.ifBlank { Build.BOARD }.ifBlank { "unknown" }
    }

    fun recordRecomposition(target: String) {
        when (target) {
            "timeline" -> recompTimelineTotal.incrementAndGet()
            "dock" -> recompDockTotal.incrementAndGet()
            "playbar" -> recompPlayBarTotal.incrementAndGet()
        }
    }

    fun resetPlaybackStats(resetSmoothMode: Boolean = false) {
        droppedCount.set(0)
        presentedCount.set(0)
        decodeSumTenths.set(0L)
        decodeSamples.set(0L)
        compositeSumTenths.set(0L)
        compositeSamples.set(0L)
        presentSumTenths.set(0L)
        presentSamples.set(0L)
        decInSumTenths.set(0L)
        decInSamples.set(0L)
        decOutSumTenths.set(0L)
        decOutSamples.set(0L)
        pacingSumTenths.set(0L)
        pacingSamples.set(0L)
        updateTexSumTenths.set(0L)
        updateTexSamples.set(0L)
        glDrawSumTenths.set(0L)
        glDrawSamples.set(0L)
        swapSumTenths.set(0L)
        swapSamples.set(0L)
        gpuSumTenths.set(0L)
        gpuSamples.set(0L)
        totalTexUploads.set(0L)
        totalTexBytes.set(0L)
        texUploadFrames.set(0L)
        readbackFallbackCount.set(0)
        gpuTenthsMs.set(-10)
        budgetMissStartNs = 0L
        if (resetSmoothMode) smoothModeActive = false
        synchronized(fpsLock) {
            stampHead = 0
            stampCount = 0
            intervalHead = 0
            intervalCount = 0
            lastFpsTenths.set(0)
            lastFrameNs.set(0L)
        }
        prevRecompTimeline = recompTimelineTotal.get()
        prevRecompDock = recompDockTotal.get()
        prevRecompPlayBar = recompPlayBarTotal.get()
        prevRecompStampNs = System.nanoTime()
        rateTimeline = 0
        rateDock = 0
        ratePlayBar = 0
        sampleMemoryBytes()
    }

    fun clearSmoothMode() {
        smoothModeActive = false
        budgetMissStartNs = 0L
    }

    fun effectiveTier(requested: PreviewTier): PreviewTier {
        if (!smoothModeActive) return requested
        return when (requested) {
            PreviewTier.FULL -> PreviewTier.P720
            PreviewTier.P720 -> PreviewTier.P480
            PreviewTier.P480 -> PreviewTier.P480
            PreviewTier.AUTO -> PreviewTier.P480
        }
    }

    private fun updateEma(slot: AtomicInteger, durationMs: Float): Int {
        val next = (durationMs.coerceIn(0f, 9999f) * 10f).roundToInt()
        val prev = slot.get()
        val ema = if (prev <= 0) next else ((prev * 7 + next * 3) / 10)
        slot.set(ema)
        return next
    }

    fun recordDecode(durationMs: Float, queueDepth: Int? = null) {
        val next = updateEma(decodeTenthsMs, durationMs)
        decodeSumTenths.addAndGet(next.toLong())
        decodeSamples.incrementAndGet()
        if (queueDepth != null) queueDepthVal.set(queueDepth.coerceAtLeast(0))
    }

    fun recordDecodeInputWait(durationMs: Float) {
        val next = updateEma(decInWaitTenthsMs, durationMs)
        decInSumTenths.addAndGet(next.toLong())
        decInSamples.incrementAndGet()
    }

    fun recordDecodeOutputWait(durationMs: Float) {
        val next = updateEma(decOutWaitTenthsMs, durationMs)
        decOutSumTenths.addAndGet(next.toLong())
        decOutSamples.incrementAndGet()
    }

    fun recordPacingWait(durationMs: Float) {
        val next = updateEma(pacingWaitTenthsMs, durationMs)
        pacingSumTenths.addAndGet(next.toLong())
        pacingSamples.incrementAndGet()
    }

    fun recordUpdateTexImage(durationMs: Float) {
        val next = updateEma(updateTexTenthsMs, durationMs)
        updateTexSumTenths.addAndGet(next.toLong())
        updateTexSamples.incrementAndGet()
    }

    fun recordGlDraw(durationMs: Float) {
        val next = updateEma(glDrawTenthsMs, durationMs)
        glDrawSumTenths.addAndGet(next.toLong())
        glDrawSamples.incrementAndGet()
    }

    fun recordComposite(durationMs: Float) {
        val next = updateEma(compositeTenthsMs, durationMs)
        compositeSumTenths.addAndGet(next.toLong())
        compositeSamples.incrementAndGet()
    }

    fun recordPresent(durationMs: Float) {
        val next = updateEma(presentTenthsMs, durationMs)
        presentSumTenths.addAndGet(next.toLong())
        presentSamples.incrementAndGet()
        swapSumTenths.addAndGet(next.toLong())
        swapSamples.incrementAndGet()
        swapTenthsMs.set(presentTenthsMs.get())
    }

    fun recordGpuTime(durationMs: Float) {
        if (durationMs < 0f) return
        val next = updateEma(gpuTenthsMs, durationMs)
        gpuSumTenths.addAndGet(next.toLong())
        gpuSamples.incrementAndGet()
    }

    fun beginFrameUploadCounter() {
        texUploadsFrame.set(0)
        texBytesFrame.set(0L)
    }

    fun recordTexUpload(bytes: Long) {
        texUploadsFrame.incrementAndGet()
        if (bytes > 0L) texBytesFrame.addAndGet(bytes)
    }

    fun endFrameUploadCounter() {
        totalTexUploads.addAndGet(texUploadsFrame.get().toLong())
        totalTexBytes.addAndGet(texBytesFrame.get())
        texUploadFrames.incrementAndGet()
    }

    fun recordReadbackFallback() {
        readbackFallbackCount.incrementAndGet()
    }

    fun setQueueDepth(depth: Int) {
        queueDepthVal.set(depth.coerceAtLeast(0))
    }

    fun recordDroppedFrames(delta: Int) {
        if (delta > 0) droppedCount.addAndGet(delta)
    }

    fun recordPresentedFrame(nowNs: Long = System.nanoTime()) {
        presentedCount.incrementAndGet()
        synchronized(fpsLock) {
            val prevNs = lastFrameNs.get()
            if (prevNs > 0L && nowNs > prevNs) {
                val dtMs = (nowNs - prevNs) / 1_000_000f
                if (dtMs in 1f..500f) {
                    frameIntervalsMs[intervalHead] = dtMs
                    intervalHead = (intervalHead + 1) % frameIntervalsMs.size
                    if (intervalCount < frameIntervalsMs.size) intervalCount++
                }
            }
            frameStampsNs[stampHead] = nowNs
            stampHead = (stampHead + 1) % frameStampsNs.size
            if (stampCount < frameStampsNs.size) stampCount++
            lastFrameNs.set(nowNs)
            val cutoff = nowNs - 1_200_000_000L
            var valid = 0
            var oldest = nowNs
            for (i in 0 until stampCount) {
                val ts = frameStampsNs[i]
                if (ts >= cutoff) {
                    valid++
                    if (ts < oldest) oldest = ts
                }
            }
            val spanNs = (nowNs - oldest).coerceAtLeast(1L)
            val fps = if (valid >= 2) ((valid - 1) * 1e9f / spanNs) else 0f
            lastFpsTenths.set((fps * 10f).roundToInt())
        }
        evaluateBudget(nowNs)
        sampleMemoryBytes()
    }

    private fun evaluateBudget(nowNs: Long) {
        val total = presentedCount.get() + droppedCount.get()
        val dropRate = if (total >= 30) droppedCount.get().toFloat() / total else 0f
        val dec = decodeTenthsMs.get() / 10f
        val comp = (if (glDrawSamples.get() > 0L) glDrawTenthsMs.get() else compositeTenthsMs.get()) / 10f
        val pres = presentTenthsMs.get() / 10f
        val missingBudget = dec > BUDGET_DECODE_MS ||
            comp > BUDGET_COMPOSITE_MS ||
            pres > BUDGET_PRESENT_MS ||
            dropRate > BUDGET_MAX_DROP_RATE
        if (!missingBudget) {
            budgetMissStartNs = 0L
            return
        }
        if (budgetMissStartNs == 0L) {
            budgetMissStartNs = nowNs
        } else if (nowNs - budgetMissStartNs >= 1_500_000_000L && !smoothModeActive) {
            smoothModeActive = true
        }
    }

    fun readGcCount(): Long =
        runCatching { Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() ?: 0L }.getOrDefault(0L)

    fun sampleMemoryBytes(): Long {
        val rt = Runtime.getRuntime()
        val heap = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        val native = Debug.getNativeHeapAllocatedSize().coerceAtLeast(0L)
        val total = heap + native
        while (true) {
            val prev = peakMemoryBytes.get()
            if (total <= prev) break
            if (peakMemoryBytes.compareAndSet(prev, total)) break
        }
        return total
    }

    fun resetPeakMemory() {
        peakMemoryBytes.set(0L)
        sampleMemoryBytes()
    }

    private fun meanOf(sum: AtomicLong, count: AtomicLong): Float {
        val c = count.get()
        return if (c <= 0L) 0f else (sum.get().toFloat() / c) / 10f
    }

    fun meanDecodeMs(): Float = meanOf(decodeSumTenths, decodeSamples)
    fun meanCompositeMs(): Float = if (glDrawSamples.get() > 0L) meanOf(glDrawSumTenths, glDrawSamples) else meanOf(compositeSumTenths, compositeSamples)
    fun meanPresentMs(): Float = meanOf(presentSumTenths, presentSamples)
    fun meanDecodeInputWaitMs(): Float = meanOf(decInSumTenths, decInSamples)
    fun meanDecodeOutputWaitMs(): Float = meanOf(decOutSumTenths, decOutSamples)
    fun meanPacingWaitMs(): Float = meanOf(pacingSumTenths, pacingSamples)
    fun meanUpdateTexImageMs(): Float = meanOf(updateTexSumTenths, updateTexSamples)
    fun meanGlDrawMs(): Float = meanOf(glDrawSumTenths, glDrawSamples)
    fun meanSwapMs(): Float = meanOf(swapSumTenths, swapSamples)
    fun meanGpuMs(): Float = if (gpuSamples.get() <= 0L) -1f else meanOf(gpuSumTenths, gpuSamples)
    fun meanTexUploadsPerFrame(): Float {
        val f = texUploadFrames.get()
        return if (f <= 0L) 0f else totalTexUploads.get().toFloat() / f
    }
    fun meanTexUploadKbPerFrame(): Float {
        val f = texUploadFrames.get()
        return if (f <= 0L) 0f else (totalTexBytes.get() / 1024f) / f
    }
    fun readbackFallbacksCount(): Int = readbackFallbackCount.get()
    fun presentedFramesCount(): Int = presentedCount.get()

    fun snapshot(): PerfSnapshot {
        val nowNs = System.nanoTime()
        val stale = nowNs - lastFrameNs.get() > 1_500_000_000L

        if (prevRecompStampNs == 0L) {
            prevRecompStampNs = nowNs
            prevRecompTimeline = recompTimelineTotal.get()
            prevRecompDock = recompDockTotal.get()
            prevRecompPlayBar = recompPlayBarTotal.get()
        } else {
            val elapsedNs = nowNs - prevRecompStampNs
            if (elapsedNs >= 1_000_000_000L) {
                val curT = recompTimelineTotal.get()
                val curD = recompDockTotal.get()
                val curP = recompPlayBarTotal.get()
                val sec = (elapsedNs / 1_000_000_000.0).coerceAtLeast(0.5)
                rateTimeline = ((curT - prevRecompTimeline) / sec).roundToInt().coerceAtLeast(0)
                rateDock = ((curD - prevRecompDock) / sec).roundToInt().coerceAtLeast(0)
                ratePlayBar = ((curP - prevRecompPlayBar) / sec).roundToInt().coerceAtLeast(0)
                prevRecompTimeline = curT
                prevRecompDock = curD
                prevRecompPlayBar = curP
                prevRecompStampNs = nowNs
            }
        }

        var p50 = 0f
        var p95 = 0f
        synchronized(fpsLock) {
            val n = intervalCount
            if (n > 0) {
                System.arraycopy(frameIntervalsMs, 0, sortedIntervalsScratch, 0, n)
                java.util.Arrays.sort(sortedIntervalsScratch, 0, n)
                p50 = sortedIntervalsScratch[((n - 1) * 0.50f).roundToInt().coerceIn(0, n - 1)]
                p95 = sortedIntervalsScratch[((n - 1) * 0.95f).roundToInt().coerceIn(0, n - 1)]
            }
        }

        val memMb = peakMemoryBytes.get().coerceAtLeast(sampleMemoryBytes()) / (1024f * 1024f)

        return PerfSnapshot(
            decodeMs = decodeTenthsMs.get() / 10f,
            compositeMs = compositeTenthsMs.get() / 10f,
            presentMs = presentTenthsMs.get() / 10f,
            decodeInputWaitMs = decInWaitTenthsMs.get() / 10f,
            decodeOutputWaitMs = decOutWaitTenthsMs.get() / 10f,
            pacingWaitMs = pacingWaitTenthsMs.get() / 10f,
            updateTexImageMs = updateTexTenthsMs.get() / 10f,
            glDrawMs = glDrawTenthsMs.get() / 10f,
            swapMs = swapTenthsMs.get() / 10f,
            gpuMs = gpuTenthsMs.get() / 10f,
            texUploadsPerFrame = meanTexUploadsPerFrame(),
            texUploadKbPerFrame = meanTexUploadKbPerFrame(),
            readbackFallbacks = readbackFallbackCount.get(),
            presentedFps = if (stale) 0f else lastFpsTenths.get() / 10f,
            p50FrameMs = p50,
            p95FrameMs = p95,
            droppedFrames = droppedCount.get(),
            queueDepth = queueDepthVal.get(),
            backend = backend,
            lastDecoder = lastDecoder,
            asyncMode = asyncMode,
            soc = socLabel(),
            activeTier = activeTierLabel,
            smoothModeActive = smoothModeActive,
            timelineRecompPerSec = rateTimeline,
            dockRecompPerSec = rateDock,
            playBarRecompPerSec = ratePlayBar,
            gcCount = readGcCount(),
            peakMemoryMb = memMb,
            buildType = BuildConfig.BUILD_TYPE,
        )
    }
}
