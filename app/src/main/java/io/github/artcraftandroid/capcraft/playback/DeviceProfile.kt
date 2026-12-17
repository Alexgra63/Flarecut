package io.github.artcraftandroid.capcraft.playback

import android.content.Context
import android.os.Build
import io.github.artcraftandroid.capcraft.BuildConfig
import org.json.JSONObject

data class DeviceProfile(
    val key: String,
    val chosenPipeline: PipelineMode,
    val testedAtMs: Long,
    val passed: Boolean,
    val glRenderer: String,
    val glVendor: String,
    val glVersion: String,
    val glMaxTextureSize: Int,
    val highpFragmentFloat: Boolean,
    val eglPresentationTime: Boolean,
    val oesExternalSupported: Boolean,
    val maxConcurrentDecoders: Int,
    val p1Result: String,
    val p2Result: String,
    val p3Result: String,
    val summary: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("key", key)
        .put("chosenPipeline", chosenPipeline.id)
        .put("testedAtMs", testedAtMs)
        .put("passed", passed)
        .put("glRenderer", glRenderer)
        .put("glVendor", glVendor)
        .put("glVersion", glVersion)
        .put("glMaxTextureSize", glMaxTextureSize)
        .put("highpFragmentFloat", highpFragmentFloat)
        .put("eglPresentationTime", eglPresentationTime)
        .put("oesExternalSupported", oesExternalSupported)
        .put("maxConcurrentDecoders", maxConcurrentDecoders)
        .put("p1Result", p1Result)
        .put("p2Result", p2Result)
        .put("p3Result", p3Result)
        .put("summary", summary)

    fun formatHumanReadable(): String = buildString {
        appendLine("Key            : $key")
        appendLine("Pipeline       : ${chosenPipeline.label} (passed=$passed)")
        appendLine("Tested at      : ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(testedAtMs))}")
        appendLine("GL Renderer    : $glRenderer ($glVendor)")
        appendLine("GL Version     : $glVersion")
        appendLine("GL MaxTex / HP : $glMaxTextureSize px | highp=$highpFragmentFloat | OES=$oesExternalSupported | eglPT=$eglPresentationTime")
        appendLine("Max Decoders   : $maxConcurrentDecoders")
        appendLine("P1 (Exo HW+GL) : $p1Result")
        appendLine("P2 (Exo SW+GL) : $p2Result")
        appendLine("P3 (MMR+Canvas): $p3Result")
        appendLine("Summary        : $summary")
    }

    companion object {
        fun fromJson(json: JSONObject): DeviceProfile = DeviceProfile(
            key = json.optString("key"),
            chosenPipeline = PipelineMode.fromId(json.optString("chosenPipeline")),
            testedAtMs = json.optLong("testedAtMs", 0L),
            passed = json.optBoolean("passed", false),
            glRenderer = json.optString("glRenderer", "unknown"),
            glVendor = json.optString("glVendor", "unknown"),
            glVersion = json.optString("glVersion", "unknown"),
            glMaxTextureSize = json.optInt("glMaxTextureSize", 2048),
            highpFragmentFloat = json.optBoolean("highpFragmentFloat", false),
            eglPresentationTime = json.optBoolean("eglPresentationTime", false),
            oesExternalSupported = json.optBoolean("oesExternalSupported", false),
            maxConcurrentDecoders = json.optInt("maxConcurrentDecoders", 2),
            p1Result = json.optString("p1Result", "not run"),
            p2Result = json.optString("p2Result", "not run"),
            p3Result = json.optString("p3Result", "not run"),
            summary = json.optString("summary", ""),
        )
    }
}

/**
 * Persists device self-test results & chosen pipeline keyed by `Build.FINGERPRINT + "_" + BuildConfig.VERSION_CODE`.
 */
object DeviceProfileStore {
    private const val PREFS = "flarecut_device_profile"
    private const val KEY_JSON = "profile_json"
    private const val KEY_PIPELINE_OVERRIDE = "pipeline_override"

    fun currentDeviceKey(): String = computeDeviceKey(Build.FINGERPRINT, BuildConfig.VERSION_CODE)

    internal fun computeDeviceKey(fingerprint: String, versionCode: Int): String = "${fingerprint}_$versionCode"

    @Volatile
    private var cachedProfile: DeviceProfile? = null

    fun load(context: Context): DeviceProfile? {
        val expectedKey = currentDeviceKey()
        cachedProfile?.let { if (it.key == expectedKey) return it }
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_JSON, null) ?: return null
        val parsed = runCatching { DeviceProfile.fromJson(JSONObject(raw)) }.getOrNull() ?: return null
        if (parsed.key != expectedKey) return null
        cachedProfile = parsed
        return parsed
    }

    fun save(context: Context, profile: DeviceProfile) {
        cachedProfile = profile
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, profile.toJson().toString())
            .apply()
        PlaybackLog.i("DeviceProfile saved: key=${profile.key} pipeline=${profile.chosenPipeline.id} passed=${profile.passed}")
    }

    fun clear(context: Context) {
        cachedProfile = null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_JSON).apply()
    }

    fun getPipelineOverride(context: Context): PipelineMode {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PIPELINE_OVERRIDE, PipelineMode.AUTO.id)
        return PipelineMode.fromId(raw)
    }

    fun setPipelineOverride(context: Context, mode: PipelineMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PIPELINE_OVERRIDE, mode.id)
            .apply()
        PlaybackLog.i("Pipeline override set to ${mode.id}")
    }
}
