package io.github.artcraftandroid.capcraft.playback

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import io.github.artcraftandroid.capcraft.BuildConfig
import io.github.artcraftandroid.capcraft.playback.gl.Egl14Surface
import io.github.artcraftandroid.capcraft.playback.gl.GlCapabilities
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds an exportable monospace diagnostics bundle covering OS, SoC, RAM, GLES2 caps,
 * MediaCodec decoders for AVC/HEVC/VP9/AV1, DeviceProfile/self-test output, and recent playback logs.
 */
internal object PlaybackDiagnostics {
    private val INSPECTED_MIMES = listOf(
        MediaFormat.MIMETYPE_VIDEO_AVC,
        MediaFormat.MIMETYPE_VIDEO_HEVC,
        MediaFormat.MIMETYPE_VIDEO_VP9,
        "video/av01",
    )

    fun buildReport(context: Context, engine: PreviewEngine? = null): String {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo().also { info ->
            runCatching { am?.getMemoryInfo(info) }
        }
        val profile = DeviceProfileStore.load(appCtx)
        val overrideMode = DeviceProfileStore.getPipelineOverride(appCtx)
        val liveState = engine?.state?.value
        val glCaps = queryGlCapabilities(profile)

        return buildString {
            val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())
            appendLine("Flarecut Playback Diagnostics")
            appendLine("====================================")
            appendLine("Generated     : $nowStr")
            appendLine("App Version   : ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) [${BuildConfig.BUILD_TYPE}]")
            appendLine("Device Key    : ${DeviceProfileStore.currentDeviceKey()}")
            appendLine("Device        : ${Build.MANUFACTURER} ${Build.MODEL} (device=${Build.DEVICE}, product=${Build.PRODUCT})")
            appendLine("OS / ABI      : Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | ${Build.SUPPORTED_ABIS.joinToString()}")
            val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
            appendLine("SoC / Board   : $soc | board=${Build.BOARD} | hw=${Build.HARDWARE}")
            val totalMb = memInfo.totalMem / (1024L * 1024L)
            val availMb = memInfo.availMem / (1024L * 1024L)
            val memClass = am?.memoryClass ?: 0
            val lowRam = am?.isLowRamDevice ?: false
            appendLine("RAM           : $availMb MB free / $totalMb MB total (memClass=${memClass}MB, lowRam=$lowRam)")
            appendLine()

            appendLine("[Active Playback State]")
            appendLine("Pipeline Mode : ${liveState?.activePipeline?.label ?: profile?.chosenPipeline?.label ?: "uninitialized"}")
            appendLine("Override      : ${overrideMode.label}")
            appendLine("Compat Mode   : ${liveState?.compatibilityMode ?: (profile?.chosenPipeline == PipelineMode.P3_MMR_CANVAS)}")
            appendLine("Active Decoder: ${liveState?.activeDecoder ?: "-"}")
            appendLine("Max Decoders  : ${DecoderBudgetUtil.queryMaxInstances(appCtx)}")
            appendLine()

            appendLine("[GLES 2.0 Capabilities]")
            if (glCaps != null) {
                appendLine("Vendor        : ${glCaps.vendor}")
                appendLine("Renderer      : ${glCaps.renderer}")
                appendLine("Version       : ${glCaps.version}")
                appendLine("MaxTex / HP   : ${glCaps.maxTextureSize}px | highpFrag=${glCaps.highpFragmentFloat}")
                appendLine("OES / EGL_PT  : OES=${glCaps.oesExternalSupported} | EGL_ANDROID_presentation_time=${glCaps.eglPresentationTimeSupported}")
            } else {
                appendLine("Unavailable (run Device Self-Test to probe GL context)")
            }
            appendLine()

            appendLine("[Device Profile & Self-Test]")
            if (profile != null) {
                append(profile.formatHumanReadable())
            } else {
                appendLine("Not yet run / no cached profile for this fingerprint.")
            }
            appendLine()

            appendLine("[MediaCodec Video Decoders]")
            append(formatCodecList())
            appendLine()

            appendLine("[PlaybackLog (latest 200)]")
            val ringLines = PlaybackLog.recentLines(200)
            if (ringLines.isEmpty()) {
                appendLine("(empty)")
            } else {
                ringLines.forEach { appendLine(it) }
            }

            val logcatLines = readLogcatTail(200)
            if (logcatLines.isNotEmpty()) {
                appendLine()
                appendLine("[Logcat Tail (${logcatLines.size} lines)]")
                logcatLines.forEach { appendLine(it) }
            }
        }
    }

    private fun queryGlCapabilities(profile: DeviceProfile?): GlCapabilities? {
        if (profile != null && profile.glRenderer != "unavailable") {
            return GlCapabilities(
                renderer = profile.glRenderer,
                vendor = profile.glVendor,
                version = profile.glVersion,
                extensions = "",
                eglExtensions = "",
                maxTextureSize = profile.glMaxTextureSize,
                highpFragmentFloat = profile.highpFragmentFloat,
                oesExternalSupported = profile.oesExternalSupported,
                eglPresentationTimeSupported = profile.eglPresentationTime,
            )
        }
        val egl = Egl14Surface()
        return try {
            egl.initContext()
            egl.capabilities
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { egl.release() }
        }
    }

    private fun formatCodecList(): String = buildString {
        val infos = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }.getOrNull()
        if (infos == null) {
            appendLine("Unable to enumerate MediaCodecList")
            return@buildString
        }
        for (mime in INSPECTED_MIMES) {
            val matching = infos.filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
            val sorted = CodecSelectorUtil.rankAndroidCodecInfos(matching, preferHardware = true, softwareOnly = false)
            appendLine("* $mime (${sorted.size} decoders)")
            for (info in sorted) {
                val swFlag = if (Build.VERSION.SDK_INT >= 29) info.isSoftwareOnly else null
                val sw = CodecSelectorUtil.isSoftwareCodec(info.name, swFlag)
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull()
                val maxInst = caps?.maxSupportedInstances ?: -1
                val maxW = caps?.videoCapabilities?.supportedWidths?.upper ?: -1
                val maxH = caps?.videoCapabilities?.supportedHeights?.upper ?: -1
                appendLine("  - ${info.name} [${if (sw) "SW" else "HW"}] maxInst=$maxInst max=${maxW}x$maxH")
            }
        }
    }

    private fun readLogcatTail(maxLines: Int): List<String> = runCatching {
        val pid = android.os.Process.myPid()
        val proc = ProcessBuilder("logcat", "-d", "-v", "time", "--pid=$pid", "-t", maxLines.toString())
            .redirectErrorStream(true)
            .start()
        val lines = ArrayList<String>(maxLines)
        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
            var line: String? = reader.readLine()
            while (line != null && lines.size < maxLines) {
                lines.add(line)
                line = reader.readLine()
            }
        }
        proc.destroy()
        lines
    }.getOrDefault(emptyList())
}
