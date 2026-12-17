package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal data class ReframeTarget(
    val cx: Float = 0.5f,
    val cy: Float = 0.5f,
    val r: Float = 0.085f, // radius as fraction of min(frameWidth, frameHeight)
)

internal data class ReframeSegmentConfig(
    val id: String = "rseg_1",
    val startFrac: Float = 0f,
    val endFrac: Float = 1f,
    val refUs: Long = 0L,
    val maskMode: String = "none",          // "none" | "subject" | "background"
    val trackMode: String = "advanced",     // "fast" | "advanced"
    val motionModel: String = "similarity", // "translation" | "similarity" | "affine" | "perspective"
    val targetCount: Int = 1,               // 1..4
    val trackerType: String = "frame",      // "flow" | "object" | "frame"
    val resolution: String = "720p",        // "480p" | "720p" | "1080p" | "2k4k"
    val targets: List<ReframeTarget> = listOf(ReframeTarget()),
    val lockTo: String = "pin",             // "pin" | "centre"
    val lockPos: Boolean = true,
    val lockScale: Boolean = true,
    val lockRot: Boolean = true,
    val lockPersp: Boolean = true,
    val smoothness: Int = 20,               // 0..100
    val maxShiftPct: Int = 50,              // 10..100
    val edgesMode: String = "autoZoom",     // "autoZoom" | "mirror" | "blur" | "fit"
    val adaptiveZoom: Boolean = false,
    val lostBehavior: String = "hold",      // "hold" | "fade"
    val horizonLevel: Boolean = false,      // stabilizes camera roll tremor even when lockRot is off
    val frameOffsetX: Float = 0f,           // -0.35..0.35 screen framing offset (Rule of Thirds, etc.)
    val frameOffsetY: Float = 0f,           // -0.35..0.35 screen framing offset
    val deadzonePct: Int = 0,               // 0..40 soft follow deadzone radius %
    val sidecar: String = "",
    val sig: String = "",
    val autoZoomPct: Float = 100f,
    val minQuality: Float = 1f,
    val lostCount: Int = 0,
    val lastError: String = "",
) {
    fun lockSignature(): String =
        "$lockTo|$lockPos|$lockScale|$lockRot|$lockPersp|$smoothness|$maxShiftPct|$edgesMode|$adaptiveZoom|$lostBehavior|" +
            "$horizonLevel|%.3f:%.3f|%d|$motionModel|$targetCount|".format(frameOffsetX, frameOffsetY, deadzonePct) +
            targets.joinToString(",") { "%.3f:%.3f".format(it.cx, it.cy) }

    fun analysisSignature(clipSig: String): String =
        "$clipSig|$startFrac|$endFrac|$refUs|$maskMode|$trackMode|$motionModel|$targetCount|$trackerType|$resolution|" +
            targets.take(targetCount).joinToString(",") { "%.3f:%.3f:%.3f".format(it.cx, it.cy, it.r) }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("startFrac", startFrac.toDouble())
        put("endFrac", endFrac.toDouble())
        put("refUs", refUs)
        put("maskMode", maskMode)
        put("trackMode", trackMode)
        put("motionModel", motionModel)
        put("targetCount", targetCount)
        put("trackerType", trackerType)
        put("resolution", resolution)
        val arr = JSONArray()
        targets.forEach { t ->
            arr.put(JSONObject().put("cx", t.cx.toDouble()).put("cy", t.cy.toDouble()).put("r", t.r.toDouble()))
        }
        put("targets", arr)
        put("lockTo", lockTo)
        put("lockPos", lockPos)
        put("lockScale", lockScale)
        put("lockRot", lockRot)
        put("lockPersp", lockPersp)
        put("smoothness", smoothness)
        put("maxShiftPct", maxShiftPct)
        put("edgesMode", edgesMode)
        put("adaptiveZoom", adaptiveZoom)
        put("lostBehavior", lostBehavior)
        put("horizonLevel", horizonLevel)
        put("frameOffsetX", frameOffsetX.toDouble())
        put("frameOffsetY", frameOffsetY.toDouble())
        put("deadzonePct", deadzonePct)
        put("sidecar", sidecar)
        put("sig", sig)
        put("autoZoomPct", autoZoomPct.toDouble())
        put("minQuality", minQuality.toDouble())
        put("lostCount", lostCount)
        put("lastError", lastError)
    }

    companion object {
        fun fromJson(o: JSONObject): ReframeSegmentConfig {
            val tArr = o.optJSONArray("targets")
            val tList = ArrayList<ReframeTarget>(4)
            if (tArr != null) {
                for (i in 0 until tArr.length()) {
                    val to = tArr.optJSONObject(i) ?: continue
                    tList.add(
                        ReframeTarget(
                            cx = to.optDouble("cx", 0.5).toFloat().coerceIn(0.05f, 0.95f),
                            cy = to.optDouble("cy", 0.5).toFloat().coerceIn(0.05f, 0.95f),
                            r = to.optDouble("r", 0.085).toFloat().coerceIn(0.025f, 0.35f),
                        ),
                    )
                }
            }
            if (tList.isEmpty()) tList.add(ReframeTarget())
            return ReframeSegmentConfig(
                id = o.optString("id", "rseg_1"),
                startFrac = o.optDouble("startFrac", 0.0).toFloat().coerceIn(0f, 1f),
                endFrac = o.optDouble("endFrac", 1.0).toFloat().coerceIn(0f, 1f),
                refUs = o.optLong("refUs", 0L),
                maskMode = o.optString("maskMode", "none").ifEmpty { "none" },
                trackMode = o.optString("trackMode", "advanced").ifEmpty { "advanced" },
                motionModel = o.optString("motionModel", "similarity").ifEmpty { "similarity" },
                targetCount = o.optInt("targetCount", 1).coerceIn(1, 4),
                trackerType = o.optString("trackerType", "frame").ifEmpty { "frame" },
                resolution = o.optString("resolution", "720p").ifEmpty { "720p" },
                targets = tList,
                lockTo = o.optString("lockTo", "pin").ifEmpty { "pin" },
                lockPos = o.optBoolean("lockPos", true),
                lockScale = o.optBoolean("lockScale", true),
                lockRot = o.optBoolean("lockRot", true),
                lockPersp = o.optBoolean("lockPersp", true),
                smoothness = o.optInt("smoothness", 20).coerceIn(0, 100),
                maxShiftPct = o.optInt("maxShiftPct", 50).coerceIn(10, 100),
                edgesMode = o.optString("edgesMode", "autoZoom").ifEmpty { "autoZoom" },
                adaptiveZoom = o.optBoolean("adaptiveZoom", false),
                lostBehavior = o.optString("lostBehavior", "hold").ifEmpty { "hold" },
                horizonLevel = o.optBoolean("horizonLevel", false),
                frameOffsetX = o.optDouble("frameOffsetX", 0.0).toFloat().coerceIn(-0.35f, 0.35f),
                frameOffsetY = o.optDouble("frameOffsetY", 0.0).toFloat().coerceIn(-0.35f, 0.35f),
                deadzonePct = o.optInt("deadzonePct", 0).coerceIn(0, 40),
                sidecar = o.optString("sidecar", ""),
                sig = o.optString("sig", ""),
                autoZoomPct = o.optDouble("autoZoomPct", 100.0).toFloat(),
                minQuality = o.optDouble("minQuality", 1.0).toFloat(),
                lostCount = o.optInt("lostCount", 0),
                lastError = o.optString("lastError", ""),
            )
        }
    }
}

internal data class ReframeClipConfig(
    val enabled: Boolean = true,
    val activeSegmentId: String = "rseg_1",
    val segments: List<ReframeSegmentConfig> = listOf(ReframeSegmentConfig()),
) {
    fun segmentForFrac(frac: Float): ReframeSegmentConfig {
        val f = frac.coerceIn(0f, 1f)
        return segments.firstOrNull { f >= it.startFrac - 1e-4f && f <= it.endFrac + 1e-4f }
            ?: segments.firstOrNull { it.id == activeSegmentId }
            ?: segments.first()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("version", 1)
        put("activeSegmentId", activeSegmentId)
        val arr = JSONArray()
        segments.forEach { arr.put(it.toJson()) }
        put("segments", arr)
    }

    companion object {
        fun fromClip(clip: JSONObject?): ReframeClipConfig {
            val o = clip?.optJSONObject("reframe") ?: return ReframeClipConfig()
            val arr = o.optJSONArray("segments")
            val list = ArrayList<ReframeSegmentConfig>(4)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val so = arr.optJSONObject(i) ?: continue
                    list.add(ReframeSegmentConfig.fromJson(so))
                }
            }
            if (list.isEmpty()) list.add(ReframeSegmentConfig())
            list.sortBy { it.startFrac }
            return ReframeClipConfig(
                enabled = o.optBoolean("enabled", true),
                activeSegmentId = o.optString("activeSegmentId", list.first().id),
                segments = list,
            )
        }
    }
}

internal class ReframeSidecarData(
    val sig: String,
    val refUs: Long,
    val aspect: Float,
    val targetCount: Int,
    val srcUs: LongArray,
    /** Normalized top-down UV `[0..1]^2` matrices mapping reference frame -> frame `i`, `n * 9`. */
    val hRefToCur: FloatArray,
    val targetX: FloatArray, // n * targetCount
    val targetY: FloatArray, // n * targetCount
    val quality: FloatArray, // 0f..1f
    val state: ByteArray,    // 0=good, 1=weak, 2=lost
    val cloudCount: IntArray,
    val cloudXY: FloatArray, // n * MAX_CLOUD * 2 (normalized UV)
) {
    companion object {
        const val MAX_CLOUD = 24
        const val STATE_GOOD: Byte = 0
        const val STATE_WEAK: Byte = 1
        const val STATE_LOST: Byte = 2
    }
}

internal class SolvedReframeTrack(
    val aspect: Float,
    val targetCount: Int,
    val borderMode: Int, // 0=fit, 1=mirror, 2=blur
    val globalAutoZoomPct: Float,
    val srcUs: LongArray,
    /** Maps output top-down UV `[0..1]^2` -> source frame `i` top-down UV `[0..1]^2`, `n * 9`. */
    val hOutToSrc: FloatArray,
    /** Inverse of hOutToSrc: maps source frame `i` UV -> locked output UV, `n * 9`. */
    val hSrcToOut: FloatArray,
    val targetOutX: FloatArray,
    val targetOutY: FloatArray,
    val zoomPctPerFrame: FloatArray,
    val rollDegPerFrame: FloatArray,
    val quality: FloatArray,
    val state: ByteArray,
    val cloudCount: IntArray,
    val cloudOutXY: FloatArray,
)

internal data class ReframeEvalSample(
    val hOutToSrc: FloatArray, // 9 floats (GL/shader sampling matrix in top-down UV)
    val hSrcToOut: FloatArray, // 9 floats (CPU Canvas forward matrix in top-down UV)
    val borderMode: Int,       // 0=fit, 1=mirror, 2=blur
    val quality: Float,
    val state: Byte,
    val zoomPct: Float,
    val rollDeg: Float,
    val targetsOut: List<ReframeTarget>,
    val cloudOut: List<Pair<Float, Float>>,
)

internal object ReframeLiveState {
    @Volatile var trackingClipId: String? = null
    @Volatile var compareOriginalClipId: String? = null
    @Volatile var progress: Float = 0f
    @Volatile var liveTargets: List<ReframeTarget> = emptyList()
    @Volatile var liveCloud: List<Pair<Float, Float>> = emptyList()
    @Volatile var liveTrail: List<Pair<Float, Float>> = emptyList()
    @Volatile var liveQuality: Float = 1f
}

internal object ReframeEngine {
    private const val MAGIC = 0x4352464D
    private const val VERSION = 1

    private class SimpleLru<K, V>(private val maxEntries: Int) {
        private val map = object : LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
        }
        @Synchronized fun get(key: K): V? = map[key]
        @Synchronized fun put(key: K, value: V) { map[key] = value }
    }

    private val sidecarCache = SimpleLru<String, ReframeSidecarData>(16)
    private val solvedCache = SimpleLru<String, SolvedReframeTrack>(16)

    fun hasActiveLock(clip: JSONObject): Boolean {
        val rf = clip.optJSONObject("reframe") ?: return false
        if (!rf.optBoolean("enabled", true)) return false
        val segs = rf.optJSONArray("segments") ?: return false
        for (i in 0 until segs.length()) {
            val s = segs.optJSONObject(i) ?: continue
            if (s.optString("sidecar").isNotEmpty()) return true
        }
        return false
    }

    fun resolutionTargetPx(res: String): Int = when (res.lowercase()) {
        "480p" -> 480
        "1080p" -> 1080
        "2k4k", "2k", "4k" -> 2160
        else -> 720
    }

    fun minTargetsForModel(model: String): Int = when (model) {
        "translation" -> 1
        "similarity" -> 2
        "affine" -> 3
        "perspective" -> 4
        else -> 1
    }

    fun estimateTrackingSeconds(clipDurSec: Double, seg: ReframeSegmentConfig): Int {
        val span = (clipDurSec * (seg.endFrac - seg.startFrac)).coerceAtLeast(0.5)
        val resFactor = when (seg.resolution) {
            "480p" -> 0.55
            "720p" -> 1.0
            "1080p" -> 1.85
            "2k4k" -> 3.6
            else -> 1.0
        }
        val modeFactor = if (seg.trackMode == "fast") 0.55 else 1.25
        val typeFactor = if (seg.trackerType == "object") 0.9 else 1.1
        return max(1, (span * 0.45 * resFactor * modeFactor * typeFactor).roundToInt())
    }

    fun sidecarFile(projectFolder: File, clipId: String, segId: String): File =
        File(AnalysisEngine.analysisDir(projectFolder), "reframe-$clipId-$segId.bin")

    fun loadSidecar(projectFolder: File, sidecarName: String): ReframeSidecarData? {
        if (sidecarName.isEmpty()) return null
        val file = File(AnalysisEngine.analysisDir(projectFolder), sidecarName)
        if (!file.isFile) return null
        val key = "${file.absolutePath}|${file.lastModified()}"
        sidecarCache.get(key)?.let { return it }
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { dis ->
                if (dis.readInt() != MAGIC) return null
                dis.readInt() // version
                val sig = dis.readUTF()
                val refUs = dis.readLong()
                val aspect = dis.readFloat()
                val targetCount = dis.readInt().coerceIn(1, 4)
                val n = dis.readInt().coerceIn(0, 250_000)
                val srcUs = LongArray(n)
                val hArr = FloatArray(n * 9)
                val tx = FloatArray(n * targetCount)
                val ty = FloatArray(n * targetCount)
                val qual = FloatArray(n)
                val state = ByteArray(n)
                val cCount = IntArray(n)
                val cXY = FloatArray(n * ReframeSidecarData.MAX_CLOUD * 2)
                for (i in 0 until n) {
                    srcUs[i] = dis.readLong()
                    val hb = i * 9
                    for (k in 0 until 9) hArr[hb + k] = dis.readFloat()
                    val tb = i * targetCount
                    for (t in 0 until targetCount) {
                        tx[tb + t] = dis.readFloat()
                        ty[tb + t] = dis.readFloat()
                    }
                    qual[i] = dis.readFloat()
                    state[i] = dis.readByte()
                    val cc = dis.readByte().toInt().and(0xFF).coerceAtMost(ReframeSidecarData.MAX_CLOUD)
                    cCount[i] = cc
                    val cb = i * ReframeSidecarData.MAX_CLOUD * 2
                    for (p in 0 until cc * 2) cXY[cb + p] = dis.readFloat()
                }
                ReframeSidecarData(sig, refUs, aspect, targetCount, srcUs, hArr, tx, ty, qual, state, cCount, cXY)
                    .also { sidecarCache.put(key, it) }
            }
        }.getOrNull()
    }

    fun saveSidecar(projectFolder: File, sidecarName: String, data: ReframeSidecarData) {
        val file = File(AnalysisEngine.analysisDir(projectFolder), sidecarName)
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { dos ->
            dos.writeInt(MAGIC)
            dos.writeInt(VERSION)
            dos.writeUTF(data.sig)
            dos.writeLong(data.refUs)
            dos.writeFloat(data.aspect)
            dos.writeInt(data.targetCount)
            val n = data.srcUs.size
            dos.writeInt(n)
            for (i in 0 until n) {
                dos.writeLong(data.srcUs[i])
                val hb = i * 9
                for (k in 0 until 9) dos.writeFloat(data.hRefToCur[hb + k])
                val tb = i * data.targetCount
                for (t in 0 until data.targetCount) {
                    dos.writeFloat(data.targetX[tb + t])
                    dos.writeFloat(data.targetY[tb + t])
                }
                dos.writeFloat(data.quality[i])
                dos.writeByte(data.state[i].toInt())
                val cc = data.cloudCount[i].coerceIn(0, ReframeSidecarData.MAX_CLOUD)
                dos.writeByte(cc)
                val cb = i * ReframeSidecarData.MAX_CLOUD * 2
                for (p in 0 until cc * 2) dos.writeFloat(data.cloudXY[cb + p])
            }
        }
        val key = "${file.absolutePath}|${file.lastModified()}"
        sidecarCache.put(key, data)
    }

    /** Evaluates the active Reframe lock matrix + overlays for [clip] at source media time [srcUs]. */
    fun evaluateClipLock(projectFolder: File, clip: JSONObject, srcUs: Long): ReframeEvalSample? {
        val clipId = clip.optString("id")
        if (ReframeLiveState.compareOriginalClipId == clipId) return null
        val rf = clip.optJSONObject("reframe") ?: return null
        if (!rf.optBoolean("enabled", true)) return null
        val cfg = ReframeClipConfig.fromClip(clip)
        if (cfg.segments.isEmpty()) return null

        // Find matching segment containing srcUs with an existing sidecar
        var chosenSeg: ReframeSegmentConfig? = null
        var chosenSidecar: ReframeSidecarData? = null
        for (seg in cfg.segments) {
            if (seg.sidecar.isEmpty()) continue
            val sc = loadSidecar(projectFolder, seg.sidecar) ?: continue
            if (sc.srcUs.isEmpty()) continue
            val minUs = sc.srcUs.first()
            val maxUs = sc.srcUs.last()
            if (srcUs in (minUs - 45_000L)..(maxUs + 45_000L)) {
                chosenSeg = seg
                chosenSidecar = sc
                break
            }
        }
        val seg = chosenSeg ?: return null
        val sidecar = chosenSidecar ?: return null
        val cacheKey = "${seg.sidecar}|${sidecar.sig}|${seg.lockSignature()}"
        val solved = solvedCache.get(cacheKey) ?: solveLocks(sidecar, seg).also { solvedCache.put(cacheKey, it) }
        return sampleSolved(solved, seg, srcUs)
    }

    /** Loads quality samples across the whole clip for timeline green/yellow/red bar display. */
    fun evaluateQualityStrip(projectFolder: File, clip: JSONObject, srcStartUs: Long, srcEndUs: Long, buckets: Int): FloatArray? {
        val cfg = ReframeClipConfig.fromClip(clip)
        if (cfg.segments.none { it.sidecar.isNotEmpty() }) return null
        val span = (srcEndUs - srcStartUs).coerceAtLeast(1L)
        val out = FloatArray(buckets) { -1f } // -1 = untracked
        val solvedPairs = cfg.segments.mapNotNull { seg ->
            val sc = if (seg.sidecar.isNotEmpty()) loadSidecar(projectFolder, seg.sidecar) else null
            if (sc != null && sc.srcUs.isNotEmpty()) seg to sc else null
        }
        if (solvedPairs.isEmpty()) return null
        for (b in 0 until buckets) {
            val tUs = srcStartUs + (b.toDouble() / max(1, buckets - 1) * span).toLong()
            for ((_, sc) in solvedPairs) {
                if (tUs in (sc.srcUs.first() - 35_000L)..(sc.srcUs.last() + 35_000L)) {
                    val idx = findNearestIdx(sc.srcUs, tUs)
                    val q = sc.quality[idx]
                    val st = sc.state[idx]
                    out[b] = if (st == ReframeSidecarData.STATE_LOST) 0.15f else q.coerceIn(0f, 1f)
                    break
                }
            }
        }
        return out
    }

    // ─────────────────────────────── TRACKING ANALYSIS ───────────────────────────────

    fun analyzeSegment(
        projectFolder: File,
        clip: JSONObject,
        mediaPath: String,
        mediaDurSec: Double,
        seg: ReframeSegmentConfig,
        direction: String, // "forward" | "backward" | "both" | "whole"
        cancelFlag: AtomicBoolean,
        onProgress: (Float) -> Unit,
    ): Pair<ReframeSegmentConfig, ReframeSidecarData> {
        val clipDurSec = clip.optDouble("duration", 1.0).coerceAtLeast(0.05)
        val seg0 = if (direction == "whole") seg.copy(startFrac = 0f, endFrac = 1f) else seg
        val startLocalSec = clipDurSec * seg0.startFrac
        val endLocalSec = (clipDurSec * seg0.endFrac).coerceAtLeast(startLocalSec + 0.05)
        val tA = ClipTiming.sourceTimeUs(clip, startLocalSec, mediaDurSec)
        val tB = ClipTiming.sourceTimeUs(clip, endLocalSec, mediaDurSec)
        val segMinUs = min(tA, tB)
        val segMaxUs = max(tA, tB)
        val spanUs = (segMaxUs - segMinUs).coerceAtLeast(33_000L)
        val refUs = seg0.refUs.coerceIn(segMinUs, segMaxUs)

        val clipId = clip.optString("id")
        val sidecarName = "reframe-$clipId-${seg0.id}.bin"
        val existingSidecar = if (seg0.sidecar == sidecarName) loadSidecar(projectFolder, sidecarName) else null

        val targetResPx = resolutionTargetPx(seg0.resolution)
        val stepUs = if (seg0.trackMode == "fast") 50_000L else 33_333L

        val doBack = (direction == "backward" || direction == "both" || direction == "whole") && refUs > segMinUs + stepUs
        val doFwd = (direction == "forward" || direction == "both" || direction == "whole") && refUs < segMaxUs - stepUs

        val fwdFrames = ArrayList<TrackedFrame>(128)
        val bwdFrames = ArrayList<TrackedFrame>(128)

        var frameAspect = 16f / 9f

        ReframeLiveState.trackingClipId = clipId
        ReframeLiveState.progress = 0f
        ReframeLiveState.liveTrail = emptyList()
        val trailList = ArrayList<Pair<Float, Float>>(64)

        try {
            // Decode reference frame first if needed for backward-only or exact anchor
            if (doBack) {
                val bwdWeight = if (doFwd) 0.5f else 1f
                // Decode [segMinUs..refUs] in bounded-memory chunks and track backward from refUs -> segMinUs
                trackBackwardChunked(
                    mediaPath = mediaPath,
                    segMinUs = segMinUs,
                    refUs = refUs,
                    stepUs = stepUs,
                    targetResPx = targetResPx,
                    seg = seg0,
                    cancelFlag = cancelFlag,
                    progressRange = 0f to bwdWeight,
                    onProgress = { p ->
                        ReframeLiveState.progress = p
                        onProgress(p)
                    },
                    onAspect = { frameAspect = it },
                    onLive = { tf ->
                        ReframeLiveState.liveTargets = tf.targets
                        ReframeLiveState.liveCloud = tf.cloud
                        ReframeLiveState.liveQuality = tf.quality
                        tf.targets.firstOrNull()?.let { t ->
                            trailList.add(t.cx to t.cy)
                            if (trailList.size > 60) trailList.removeAt(0)
                            ReframeLiveState.liveTrail = trailList.toList()
                        }
                    },
                    outDescFrames = bwdFrames,
                )
            }

            if (doFwd || (!doBack && !doFwd)) {
                val pStart = if (doBack) 0.5f else 0f
                trackForwardStream(
                    mediaPath = mediaPath,
                    refUs = refUs,
                    segMaxUs = segMaxUs,
                    stepUs = stepUs,
                    targetResPx = targetResPx,
                    seg = seg0,
                    cancelFlag = cancelFlag,
                    progressRange = pStart to 1f,
                    onProgress = { p ->
                        ReframeLiveState.progress = p
                        onProgress(p)
                    },
                    onAspect = { frameAspect = it },
                    onLive = { tf ->
                        ReframeLiveState.liveTargets = tf.targets
                        ReframeLiveState.liveCloud = tf.cloud
                        ReframeLiveState.liveQuality = tf.quality
                        tf.targets.firstOrNull()?.let { t ->
                            trailList.add(t.cx to t.cy)
                            if (trailList.size > 60) trailList.removeAt(0)
                            ReframeLiveState.liveTrail = trailList.toList()
                        }
                    },
                    outAscFrames = fwdFrames,
                )
            }
        } catch (ex: DecodeException) {
            throw MobileException.Failed(ex.message ?: "Could not decode clip frames")
        } finally {
            ReframeLiveState.trackingClipId = null
        }

        // Merge backward + anchor + forward (preserving existing valid opposite half when direction is single-sided)
        val merged = ArrayList<TrackedFrame>(bwdFrames.size + fwdFrames.size + 16)
        if (!doBack && direction == "forward" && existingSidecar != null && existingSidecar.refUs == refUs) {
            for (i in existingSidecar.srcUs.indices) {
                val u = existingSidecar.srcUs[i]
                if (u in segMinUs until (refUs - 5_000L)) {
                    merged.add(sidecarFrameAt(existingSidecar, i))
                }
            }
        } else if (bwdFrames.isNotEmpty()) {
            // bwdFrames are in descending timestamp order (starting near refUs going down to segMinUs)
            for (i in bwdFrames.size - 1 downTo 0) {
                merged.add(bwdFrames[i])
            }
        }

        if (fwdFrames.isNotEmpty()) {
            for (tf in fwdFrames) {
                if (merged.isEmpty() || tf.srcUs > merged.last().srcUs + 4_000L) {
                    merged.add(tf)
                }
            }
        } else if (!doFwd && direction == "backward" && existingSidecar != null && existingSidecar.refUs == refUs) {
            for (i in existingSidecar.srcUs.indices) {
                val u = existingSidecar.srcUs[i]
                if (u in (refUs + 5_000L)..segMaxUs) {
                    merged.add(sidecarFrameAt(existingSidecar, i))
                }
            }
        }

        if (merged.isEmpty()) {
            throw MobileException.Failed("No frames decoded between ${formatUsShort(segMinUs)} and ${formatUsShort(segMaxUs)}")
        }

        val n = merged.size
        val tc = seg0.targetCount.coerceIn(1, 4)
        val srcUsArr = LongArray(n)
        val hArr = FloatArray(n * 9)
        val txArr = FloatArray(n * tc)
        val tyArr = FloatArray(n * tc)
        val qArr = FloatArray(n)
        val sArr = ByteArray(n)
        val cCnt = IntArray(n)
        val cXY = FloatArray(n * ReframeSidecarData.MAX_CLOUD * 2)

        var minQual = 1f
        var lostCnt = 0
        for (i in 0 until n) {
            val f = merged[i]
            srcUsArr[i] = f.srcUs
            for (k in 0 until 9) hArr[i * 9 + k] = f.hUv[k].toFloat()
            for (t in 0 until tc) {
                val tgt = f.targets.getOrNull(t) ?: seg0.targets.getOrElse(t) { ReframeTarget() }
                txArr[i * tc + t] = tgt.cx
                tyArr[i * tc + t] = tgt.cy
            }
            qArr[i] = f.quality
            sArr[i] = f.state
            if (f.quality < minQual) minQual = f.quality
            if (f.state == ReframeSidecarData.STATE_LOST) lostCnt++
            val cc = f.cloud.size.coerceAtMost(ReframeSidecarData.MAX_CLOUD)
            cCnt[i] = cc
            val cb = i * ReframeSidecarData.MAX_CLOUD * 2
            for (p in 0 until cc) {
                cXY[cb + p * 2] = f.cloud[p].first
                cXY[cb + p * 2 + 1] = f.cloud[p].second
            }
        }

        val sig = seg0.analysisSignature(ClipTiming.timingSignature(clip))
        val sidecarData = ReframeSidecarData(
            sig = sig,
            refUs = refUs,
            aspect = frameAspect,
            targetCount = tc,
            srcUs = srcUsArr,
            hRefToCur = hArr,
            targetX = txArr,
            targetY = tyArr,
            quality = qArr,
            state = sArr,
            cloudCount = cCnt,
            cloudXY = cXY,
        )
        saveSidecar(projectFolder, sidecarName, sidecarData)
        val solved = solveLocks(sidecarData, seg0)
        solvedCache.put("$sidecarName|$sig|${seg0.lockSignature()}", solved)

        val updatedSeg = seg0.copy(
            sidecar = sidecarName,
            sig = sig,
            autoZoomPct = solved.globalAutoZoomPct,
            minQuality = minQual,
            lostCount = lostCnt,
            lastError = if (lostCnt > 0) "$lostCnt lost frame(s)" else "",
        )
        return updatedSeg to sidecarData
    }

    /** Pure-Kotlin entry point used by Robolectric / unit tests on synthetic frames. */
    fun trackSyntheticSequence(
        frames: List<Pair<Long, FloatArray>>,
        w: Int,
        h: Int,
        refIdx: Int,
        seg: ReframeSegmentConfig,
    ): ReframeSidecarData {
        require(frames.isNotEmpty())
        val safeRef = refIdx.coerceIn(0, frames.size - 1)
        val tc = seg.targetCount.coerceIn(1, 4)
        val aspect = w.toFloat() / h.coerceAtLeast(1)
        val results = arrayOfNulls<TrackedFrame>(frames.size)

        // Forward from safeRef -> end
        val fwdTracker = FrameTrackerSession(w, h, seg)
        fwdTracker.initRef(frames[safeRef].first, frames[safeRef].second)
        results[safeRef] = fwdTracker.currentTrackedFrame()
        for (i in (safeRef + 1) until frames.size) {
            results[i] = fwdTracker.step(frames[i].first, frames[i].second)
        }

        // Backward from safeRef -> 0
        if (safeRef > 0) {
            val bwdTracker = FrameTrackerSession(w, h, seg)
            bwdTracker.initRef(frames[safeRef].first, frames[safeRef].second)
            for (i in (safeRef - 1) downTo 0) {
                results[i] = bwdTracker.step(frames[i].first, frames[i].second)
            }
        }

        val n = frames.size
        val srcUsArr = LongArray(n)
        val hArr = FloatArray(n * 9)
        val txArr = FloatArray(n * tc)
        val tyArr = FloatArray(n * tc)
        val qArr = FloatArray(n)
        val sArr = ByteArray(n)
        val cCnt = IntArray(n)
        val cXY = FloatArray(n * ReframeSidecarData.MAX_CLOUD * 2)
        for (i in 0 until n) {
            val f = results[i]!!
            srcUsArr[i] = f.srcUs
            for (k in 0 until 9) hArr[i * 9 + k] = f.hUv[k].toFloat()
            for (t in 0 until tc) {
                val tgt = f.targets.getOrNull(t) ?: seg.targets.getOrElse(t) { ReframeTarget() }
                txArr[i * tc + t] = tgt.cx
                tyArr[i * tc + t] = tgt.cy
            }
            qArr[i] = f.quality
            sArr[i] = f.state
            val cc = f.cloud.size.coerceAtMost(ReframeSidecarData.MAX_CLOUD)
            cCnt[i] = cc
            val cb = i * ReframeSidecarData.MAX_CLOUD * 2
            for (p in 0 until cc) {
                cXY[cb + p * 2] = f.cloud[p].first
                cXY[cb + p * 2 + 1] = f.cloud[p].second
            }
        }
        return ReframeSidecarData(
            sig = "synthetic",
            refUs = frames[safeRef].first,
            aspect = aspect,
            targetCount = tc,
            srcUs = srcUsArr,
            hRefToCur = hArr,
            targetX = txArr,
            targetY = tyArr,
            quality = qArr,
            state = sArr,
            cloudCount = cCnt,
            cloudXY = cXY,
        )
    }

    private fun trackForwardStream(
        mediaPath: String,
        refUs: Long,
        segMaxUs: Long,
        stepUs: Long,
        targetResPx: Int,
        seg: ReframeSegmentConfig,
        cancelFlag: AtomicBoolean,
        progressRange: Pair<Float, Float>,
        onProgress: (Float) -> Unit,
        onAspect: (Float) -> Unit,
        onLive: (TrackedFrame) -> Unit,
        outAscFrames: MutableList<TrackedFrame>,
    ) {
        val span = (segMaxUs - refUs).coerceAtLeast(1L)
        var session: FrameTrackerSession? = null
        VideoFrameSource.streamLuminance(
            path = mediaPath,
            fromUs = refUs,
            toUs = segMaxUs,
            stepUs = stepUs,
            targetWidth = targetResPx,
            cancelFlag = cancelFlag,
        ) { pts, fw, fh, lum ->
            onAspect(fw.toFloat() / fh.coerceAtLeast(1))
            val s = session ?: FrameTrackerSession(fw, fh, seg).also {
                it.initRef(pts, lum)
                session = it
            }
            val tf = if (outAscFrames.isEmpty()) s.currentTrackedFrame() else s.step(pts, lum)
            outAscFrames.add(tf)
            onLive(tf)
            val frac = ((pts - refUs).toFloat() / span).coerceIn(0f, 1f)
            onProgress(progressRange.first + frac * (progressRange.second - progressRange.first))
        }
    }

    private fun trackBackwardChunked(
        mediaPath: String,
        segMinUs: Long,
        refUs: Long,
        stepUs: Long,
        targetResPx: Int,
        seg: ReframeSegmentConfig,
        cancelFlag: AtomicBoolean,
        progressRange: Pair<Float, Float>,
        onProgress: (Float) -> Unit,
        onAspect: (Float) -> Unit,
        onLive: (TrackedFrame) -> Unit,
        outDescFrames: MutableList<TrackedFrame>,
    ) {
        val totalSpan = (refUs - segMinUs).coerceAtLeast(1L)
        val estFrameBytes = max(1, targetResPx * targetResPx * 16 / 9)
        val maxBufferedFrames = (40L * 1024L * 1024L / estFrameBytes).toInt().coerceIn(10, 120)
        val chunkSpanUs = max(stepUs * maxBufferedFrames, 1_500_000L)

        var session: FrameTrackerSession? = null
        var chunkEnd = refUs
        var lastSeedPts = Long.MAX_VALUE

        while (chunkEnd > segMinUs && !cancelFlag.get()) {
            val chunkStart = max(segMinUs, chunkEnd - chunkSpanUs)
            val buf = ArrayList<Pair<Long, ByteArray>>(maxBufferedFrames + 4)
            var cw = 0
            var ch = 0
            VideoFrameSource.streamLuminance(
                path = mediaPath,
                fromUs = chunkStart,
                toUs = chunkEnd,
                stepUs = stepUs,
                targetWidth = targetResPx,
                cancelFlag = cancelFlag,
            ) { pts, fw, fh, lum ->
                cw = fw; ch = fh
                val bytes = ByteArray(lum.size) { idx -> lum[idx].roundToInt().coerceIn(0, 255).toByte() }
                buf.add(pts to bytes)
            }
            if (buf.isEmpty()) break
            onAspect(cw.toFloat() / ch.coerceAtLeast(1))

            val floatScratch = FloatArray(cw * ch)
            for (i in buf.size - 1 downTo 0) {
                if (cancelFlag.get()) break
                val (pts, bytes) = buf[i]
                if (pts >= lastSeedPts - 4_000L) continue
                for (k in bytes.indices) floatScratch[k] = (bytes[k].toInt() and 0xFF).toFloat()

                val s = session
                if (s == null) {
                    val ns = FrameTrackerSession(cw, ch, seg)
                    ns.initRef(pts, floatScratch)
                    session = ns
                    lastSeedPts = pts
                    // Note: anchor frame itself will be yielded if forward doesn't run or deduped cleanly
                    if (abs(pts - refUs) > 4_000L || outDescFrames.isEmpty()) {
                        val tf = ns.currentTrackedFrame()
                        outDescFrames.add(tf)
                        onLive(tf)
                    }
                } else {
                    val tf = s.step(pts, floatScratch)
                    outDescFrames.add(tf)
                    onLive(tf)
                    lastSeedPts = pts
                }
                val frac = ((refUs - pts).toFloat() / totalSpan).coerceIn(0f, 1f)
                onProgress(progressRange.first + frac * (progressRange.second - progressRange.first))
            }
            if (chunkStart <= segMinUs) break
            chunkEnd = chunkStart
        }
    }

    private data class TrackedFrame(
        val srcUs: Long,
        val hUv: DoubleArray, // 9 elements: ref UV -> cur UV
        val targets: List<ReframeTarget>,
        val quality: Float,
        val state: Byte,
        val cloud: List<Pair<Float, Float>>,
    )

    private fun sidecarFrameAt(sc: ReframeSidecarData, i: Int): TrackedFrame {
        val h = DoubleArray(9) { k -> sc.hRefToCur[i * 9 + k].toDouble() }
        val tgts = (0 until sc.targetCount).map { t ->
            ReframeTarget(sc.targetX[i * sc.targetCount + t], sc.targetY[i * sc.targetCount + t], 0.085f)
        }
        val cc = sc.cloudCount[i]
        val cb = i * ReframeSidecarData.MAX_CLOUD * 2
        val cl = (0 until cc).map { p -> sc.cloudXY[cb + p * 2] to sc.cloudXY[cb + p * 2 + 1] }
        return TrackedFrame(sc.srcUs[i], h, tgts, sc.quality[i], sc.state[i], cl)
    }

    /**
     * Stateful per-direction tracker supporting Flow, Object (1..4 targets + Kalman + multi-scale ZNCC), and Frame.
     */
    private class FrameTrackerSession(
        val w: Int,
        val h: Int,
        val seg: ReframeSegmentConfig,
    ) {
        private val fast = seg.trackMode == "fast"
        private val pyrLevels = if (fast) 3 else 5
        private val lkIters = if (fast) 3 else 5
        private val fbCheck = !fast
        private val maxCorners = if (fast) 40 else 180
        private val fitMode = when (seg.motionModel) {
            "translation" -> TrackModes.POS
            "similarity" -> TrackModes.POS_SCALE_ROT
            "affine" -> TrackModes.AFFINE
            "perspective" -> TrackModes.PLANE
            else -> TrackModes.POS_SCALE_ROT
        }
        private val tc = seg.targetCount.coerceIn(1, 4)
        private val minDim = min(w, h).toFloat()

        private var prevPyr = GrayPyramid(w, h, pyrLevels)
        private var currPyr = GrayPyramid(w, h, pyrLevels)
        private var refGray = FloatArray(w * h)
        private var currGray = FloatArray(w * h)
        private var prevSrcUs = 0L

        // Cumulative transform H_{ref -> cur} in pixel coordinates (w x h)
        private var hRefToCurPx = TrackingMath.identity3x3()
        private var velDx = 0f
        private var velDy = 0f

        // Per-feature track buffers for Flow / Frame
        private var ptsX = FloatArray(maxCorners)
        private var ptsY = FloatArray(maxCorners)
        private var outX = FloatArray(maxCorners)
        private var outY = FloatArray(maxCorners)
        private var status = BooleanArray(maxCorners)
        private var numPts = 0

        // Multi-target state for Object tracker (1..4)
        private val refTx = FloatArray(tc) { t -> seg.targets.getOrElse(t) { ReframeTarget() }.cx * w }
        private val refTy = FloatArray(tc) { t -> seg.targets.getOrElse(t) { ReframeTarget() }.cy * h }
        private val tgtR = FloatArray(tc) { t -> (seg.targets.getOrElse(t) { ReframeTarget() }.r * minDim).coerceIn(12f, minDim * 0.4f) }
        private val curTx = FloatArray(tc) { refTx[it] }
        private val curTy = FloatArray(tc) { refTy[it] }
        private val kalmans = Array(tc) { t -> Kalman2D(refTx[t], refTy[t]) }
        private val patchRadii = IntArray(tc)
        private val refPatches = arrayOfNulls<FloatArray>(tc)
        private val refPatchesLo = arrayOfNulls<FloatArray>(tc)
        private val refPatchesHi = arrayOfNulls<FloatArray>(tc)

        private var refScaledScratch = FloatArray(w * h)

        private var lastQual = 1f
        private var lastState: Byte = ReframeSidecarData.STATE_GOOD
        private var lastCloud = emptyList<Pair<Float, Float>>()

        fun initRef(srcUs: Long, lum: FloatArray) {
            prevSrcUs = srcUs
            lum.copyInto(refGray, 0, 0, min(lum.size, refGray.size))
            lum.copyInto(currGray, 0, 0, min(lum.size, currGray.size))
            prevPyr.build(refGray)
            hRefToCurPx = TrackingMath.identity3x3()
            velDx = 0f; velDy = 0f

            if (seg.trackerType == "object") {
                for (t in 0 until tc) {
                    val rad = (tgtR[t] * 0.52f).roundToInt().coerceIn(8, 22)
                    patchRadii[t] = rad
                    refPatches[t] = TrackingMath.extractTemplate(refGray, w, h, refTx[t], refTy[t], rad)
                    // Pre-build 0.92x and 1.08x scaled templates for scale-aware object verification
                    refPatchesLo[t] = extractScaledTemplate(refGray, w, h, refTx[t], refTy[t], rad, 0.92f)
                    refPatchesHi[t] = extractScaledTemplate(refGray, w, h, refTx[t], refTy[t], rad, 1.08f)
                    curTx[t] = refTx[t]
                    curTy[t] = refTy[t]
                    kalmans[t].reset(refTx[t], refTy[t])
                }
            }
            seedFeatures(currGray, maskRef = true)
            lastQual = 1f
            lastState = ReframeSidecarData.STATE_GOOD
            lastCloud = buildCloudPreview(ptsX, ptsY, numPts)
        }

        fun currentTrackedFrame(): TrackedFrame = TrackedFrame(
            srcUs = prevSrcUs,
            hUv = pixelHToUvH(hRefToCurPx),
            targets = buildTargetList(),
            quality = lastQual,
            state = lastState,
            cloud = lastCloud,
        )

        fun step(srcUs: Long, lum: FloatArray): TrackedFrame {
            lum.copyInto(currGray, 0, 0, min(lum.size, currGray.size))
            currPyr.build(currGray)

            val tf = when (seg.trackerType) {
                "object" -> stepObject(srcUs)
                else -> stepFlowOrFrame(srcUs)
            }

            // Swap pyramids
            val tmp = prevPyr
            prevPyr = currPyr
            currPyr = tmp
            prevSrcUs = srcUs
            return tf
        }

        private fun stepFlowOrFrame(srcUs: Long): TrackedFrame {
            if (numPts < 16) {
                seedFeaturesFromCurrent()
            }
            TrackingMath.trackPointsLK(
                pyrPrev = prevPyr,
                pyrCurr = currPyr,
                count = numPts,
                ptsX = ptsX,
                ptsY = ptsY,
                outX = outX,
                outY = outY,
                status = status,
                initDx = velDx,
                initDy = velDy,
                maxFbErr = if (fast) 2.8f else 1.8f,
                maxIters = lkIters,
                fbCheck = fbCheck,
                winR = 4,
            )

            val cx = w * 0.5f
            val cy = h * 0.5f
            val fit = TrackingMath.fitMotion(fitMode, ptsX, ptsY, outX, outY, status, numPts, cx, cy)
            var validCount = 0
            for (i in 0 until numPts) if (status[i]) validCount++

            val stepH = fitToPixelH(fit, cx, cy)
            val validStep = stepH != null && fit != null && fit.inliers >= 3 &&
                TrackingMath.isValidStepHomography(stepH, w, h)
            if (validStep && fit != null && stepH != null) {
                hRefToCurPx = TrackingMath.multiply3x3(stepH, hRefToCurPx)
                val invNorm = if (abs(hRefToCurPx[8]) > 1e-6) 1.0 / hRefToCurPx[8] else 1.0
                for (k in 0 until 9) hRefToCurPx[k] *= invNorm
                velDx = (velDx * 0.4f + fit.dx * 0.6f).coerceIn(-45f, 45f)
                velDy = (velDy * 0.4f + fit.dy * 0.6f).coerceIn(-45f, 45f)

                val inlierRatio = fit.inliers.toFloat() / max(1, numPts)
                val q = (0.35f + 0.65f * min(1f, inlierRatio * 1.4f)).coerceIn(0f, 1f)
                lastQual = q
                lastState = when {
                    q >= 0.72f && fit.inliers >= 6 -> ReframeSidecarData.STATE_GOOD
                    fit.inliers >= 4 -> ReframeSidecarData.STATE_WEAK
                    else -> ReframeSidecarData.STATE_LOST
                }
            } else {
                velDx *= 0.5f
                velDy *= 0.5f
                lastQual = 0.22f
                lastState = ReframeSidecarData.STATE_LOST
            }

            // Update targets by mapping reference target centers through accumulated H_{ref -> cur}
            for (t in 0 until tc) {
                val (nx, ny) = TrackingMath.transformPoint(hRefToCurPx, refTx[t].toDouble(), refTy[t].toDouble())
                curTx[t] = nx.toFloat()
                curTy[t] = ny.toFloat()
            }

            // Keep good tracked points & top-up if low
            var kept = 0
            val cloudPts = ArrayList<Pair<Float, Float>>(ReframeSidecarData.MAX_CLOUD)
            for (i in 0 until numPts) {
                if (status[i]) {
                    val nx = outX[i]
                    val ny = outY[i]
                    if (nx > 6f && nx < w - 7f && ny > 6f && ny < h - 7f) {
                        ptsX[kept] = nx
                        ptsY[kept] = ny
                        kept++
                        if (cloudPts.size < ReframeSidecarData.MAX_CLOUD && kept % max(1, validCount / ReframeSidecarData.MAX_CLOUD) == 0) {
                            cloudPts.add((nx / w).coerceIn(0f, 1f) to (ny / h).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            numPts = kept
            if (numPts < (if (fast) 24 else 65)) {
                seedFeatures(currGray, maskRef = false)
            }
            lastCloud = if (cloudPts.isNotEmpty()) cloudPts else buildCloudPreview(ptsX, ptsY, numPts)

            return TrackedFrame(
                srcUs = srcUs,
                hUv = pixelHToUvH(hRefToCurPx),
                targets = buildTargetList(),
                quality = lastQual,
                state = lastState,
                cloud = lastCloud,
            )
        }

        private fun stepObject(srcUs: Long): TrackedFrame {
            val sx = DoubleArray(tc)
            val sy = DoubleArray(tc)
            val dx = DoubleArray(tc)
            val dy = DoubleArray(tc)
            val tGood = BooleanArray(tc)
            var goodCount = 0
            var scoreSum = 0f

            val cloudPts = ArrayList<Pair<Float, Float>>(ReframeSidecarData.MAX_CLOUD)
            val bxPts = FloatArray(40)
            val byPts = FloatArray(40)
            val bxOutX = FloatArray(40)
            val bxOutY = FloatArray(40)
            val bxStatus = BooleanArray(40)
            var singleCircleFit: MotionFit? = null

            for (t in 0 until tc) {
                kalmans[t].predict(1f)
                val r = tgtR[t]
                val prevX = curTx[t]
                val prevY = curTy[t]

                // Local LK tracking on corners inside this target circle
                val cnt = TrackingMath.detectBoxShiTomasiCorners(
                    currGray, w, h,
                    prevX - r, prevY - r, prevX + r, prevY + r,
                    bxPts, byPts, maxCorners = 32, minDist = 4,
                )
                var lkX = kalmans[t].x
                var lkY = kalmans[t].y
                var lkValid = false
                if (cnt >= 4) {
                    TrackingMath.trackPointsLK(
                        prevPyr, currPyr, cnt, bxPts, byPts, bxOutX, bxOutY, bxStatus,
                        initDx = kalmans[t].vx, initDy = kalmans[t].vy,
                        maxFbErr = 2.2f, maxIters = lkIters, fbCheck = fbCheck, winR = 4,
                    )
                    val localFit = TrackingMath.fitMotion(
                        if (tc == 1) fitMode else TrackModes.POS,
                        bxPts, byPts, bxOutX, bxOutY, bxStatus, cnt, prevX, prevY,
                    )
                    if (localFit != null && localFit.inliers >= 3) {
                        lkX = prevX + localFit.dx
                        lkY = prevY + localFit.dy
                        lkValid = true
                        if (t == 0 && tc == 1) singleCircleFit = localFit
                        for (k in 0 until cnt) {
                            if (bxStatus[k] && cloudPts.size < ReframeSidecarData.MAX_CLOUD) {
                                cloudPts.add((bxOutX[k] / w) to (bxOutY[k] / h))
                            }
                        }
                    }
                }

                // Multi-scale ZNCC template check against reference patch to prevent drift and detect occlusion
                val rad = patchRadii[t]
                val sr = kalmans[t].suggestedSearchRadius(10f, 34f).roundToInt()
                val baseX = if (lkValid) lkX else kalmans[t].x
                val baseY = if (lkValid) lkY else kalmans[t].y
                var bestMatch = TrackingMath.znccSearchWindow(currGray, w, h, baseX, baseY, sr, refPatches[t]!!, rad)
                if (bestMatch.score < 0.72f) {
                    val mLo = TrackingMath.znccSearchWindow(currGray, w, h, baseX, baseY, sr, refPatchesLo[t]!!, rad)
                    if (mLo.score > bestMatch.score) bestMatch = mLo
                    val mHi = TrackingMath.znccSearchWindow(currGray, w, h, baseX, baseY, sr, refPatchesHi[t]!!, rad)
                    if (mHi.score > bestMatch.score) bestMatch = mHi
                }

                val measX: Float
                val measY: Float
                val conf = bestMatch.score
                if (conf >= 0.48f) {
                    if (lkValid && hypot(bestMatch.cx - lkX, bestMatch.cy - lkY) < 4.5f) {
                        // Fuse precise subpixel LK with drift-free ZNCC anchor
                        measX = 0.6f * lkX + 0.4f * bestMatch.cx
                        measY = 0.6f * lkY + 0.4f * bestMatch.cy
                    } else {
                        measX = bestMatch.cx
                        measY = bestMatch.cy
                    }
                    kalmans[t].update(measX, measY, conf)
                    curTx[t] = measX
                    curTy[t] = measY
                    sx[goodCount] = refTx[t].toDouble()
                    sy[goodCount] = refTy[t].toDouble()
                    dx[goodCount] = measX.toDouble()
                    dy[goodCount] = measY.toDouble()
                    tGood[t] = true
                    goodCount++
                    scoreSum += conf
                } else {
                    // Occluded / lost -> coast using Kalman velocity
                    curTx[t] = kalmans[t].x.coerceIn(4f, w - 5f)
                    curTy[t] = kalmans[t].y.coerceIn(4f, h - 5f)
                }
            }

            // Compute H_{ref -> cur}
            val needed = minTargetsForModel(seg.motionModel)
            val newH: DoubleArray? = when {
                tc == 1 && singleCircleFit != null && seg.motionModel != "translation" -> {
                    val stepH = fitToPixelH(singleCircleFit, curTx[0], curTy[0])
                    stepH?.let { TrackingMath.multiply3x3(it, hRefToCurPx) }
                }
                goodCount >= needed -> when (seg.motionModel) {
                    "translation" -> TrackingMath.solveTranslationNPoints(sx, sy, dx, dy, goodCount)
                    "similarity" -> TrackingMath.solveSimilarityNPoints(sx, sy, dx, dy, goodCount)
                    "affine" -> TrackingMath.solveAffineNPoints(sx, sy, dx, dy, goodCount)
                    "perspective" -> TrackingMath.solveHomographyNPoints(sx, sy, dx, dy, goodCount)
                        ?: TrackingMath.solveAffineNPoints(sx, sy, dx, dy, goodCount)
                    else -> TrackingMath.solveSimilarityNPoints(sx, sy, dx, dy, goodCount)
                }
                goodCount >= 2 -> TrackingMath.solveSimilarityNPoints(sx, sy, dx, dy, goodCount)
                goodCount == 1 -> TrackingMath.solveTranslationNPoints(sx, sy, dx, dy, 1)
                else -> null
            }

            val validNewH = newH != null && TrackingMath.isValidStepHomography(
                hPx = TrackingMath.multiply3x3(newH, TrackingMath.invert3x3(hRefToCurPx) ?: TrackingMath.identity3x3()),
                frameW = w,
                frameH = h,
                maxStepTransPx = max(w, h) * 0.35,
            )
            if (newH != null && validNewH) {
                val invNorm = if (abs(newH[8]) > 1e-6) 1.0 / newH[8] else 1.0
                for (k in 0 until 9) hRefToCurPx[k] = newH[k] * invNorm
                val avgConf = (scoreSum / max(1, goodCount)).coerceIn(0f, 1f)
                val covFrac = goodCount.toFloat() / tc
                lastQual = (avgConf * (0.5f + 0.5f * covFrac)).coerceIn(0f, 1f)
                lastState = when {
                    goodCount >= needed && avgConf >= 0.65f -> ReframeSidecarData.STATE_GOOD
                    goodCount >= 1 && avgConf >= 0.48f -> ReframeSidecarData.STATE_WEAK
                    else -> ReframeSidecarData.STATE_LOST
                }
            } else {
                lastQual = 0.15f
                lastState = ReframeSidecarData.STATE_LOST
            }
            lastCloud = if (cloudPts.isNotEmpty()) cloudPts else (0 until tc).map { (curTx[it] / w) to (curTy[it] / h) }
            return TrackedFrame(srcUs, pixelHToUvH(hRefToCurPx), buildTargetList(), lastQual, lastState, lastCloud)
        }

        private fun seedFeaturesFromCurrent() = seedFeatures(currGray, maskRef = false)

        private fun seedFeatures(gray: FloatArray, maskRef: Boolean) {
            val useMask = seg.trackerType != "frame" && (seg.maskMode == "subject" || seg.maskMode == "background")
            val maskCx = FloatArray(tc) { if (maskRef) refTx[it] else curTx[it] }
            val maskCy = FloatArray(tc) { if (maskRef) refTy[it] else curTy[it] }
            val maskR = FloatArray(tc) { tgtR[it] }
            var rx0 = 6f; var ry0 = 6f; var rx1 = w - 7f; var ry1 = h - 7f
            if (useMask && seg.maskMode == "subject") {
                rx0 = w.toFloat(); ry0 = h.toFloat(); rx1 = 0f; ry1 = 0f
                for (t in 0 until tc) {
                    rx0 = min(rx0, maskCx[t] - maskR[t])
                    ry0 = min(ry0, maskCy[t] - maskR[t])
                    rx1 = max(rx1, maskCx[t] + maskR[t])
                    ry1 = max(ry1, maskCy[t] + maskR[t])
                }
                rx0 = rx0.coerceIn(6f, w - 12f)
                ry0 = ry0.coerceIn(6f, h - 12f)
                rx1 = rx1.coerceIn(rx0 + 6f, w - 7f)
                ry1 = ry1.coerceIn(ry0 + 6f, h - 7f)
            }
            val maskMode = when {
                seg.trackerType == "frame" && seg.maskMode == "background" -> "background"
                seg.trackerType == "frame" -> "none"
                else -> seg.maskMode
            }
            numPts = TrackingMath.detectMaskedShiTomasiCorners(
                gray = gray,
                w = w,
                h = h,
                rx0 = rx0,
                ry0 = ry0,
                rx1 = rx1,
                ry1 = ry1,
                outX = ptsX,
                outY = ptsY,
                maxCorners = maxCorners,
                minDist = if (fast) 10 else 6,
                maskMode = maskMode,
                maskCx = maskCx,
                maskCy = maskCy,
                maskR = maskR,
                maskCount = tc,
                minLambda = 18f,
            )
        }

        private fun fitToPixelH(fit: MotionFit?, cx: Float, cy: Float): DoubleArray? {
            if (fit == null) return null
            fit.homography?.let { return it }
            val a = fit.scale * cos(Math.toRadians(fit.rotDeg.toDouble()))
            val b = fit.scale * sin(Math.toRadians(fit.rotDeg.toDouble()))
            val tx = (cx + fit.dx) - (a * cx - b * cy)
            val ty = (cy + fit.dy) - (b * cx + a * cy)
            return doubleArrayOf(a, -b, tx, b, a, ty, 0.0, 0.0, 1.0)
        }

        private fun pixelHToUvH(hPx: DoubleArray): DoubleArray {
            // H_uv = diag(1/w, 1/h, 1) * hPx * diag(w, h, 1)
            val invW = 1.0 / w
            val invH = 1.0 / h
            return doubleArrayOf(
                hPx[0], hPx[1] * h * invW, hPx[2] * invW,
                hPx[3] * w * invH, hPx[4], hPx[5] * invH,
                hPx[6] * w, hPx[7] * h, hPx[8],
            )
        }

        private fun buildTargetList(): List<ReframeTarget> = (0 until tc).map { t ->
            ReframeTarget(
                cx = (curTx[t] / w),
                cy = (curTy[t] / h),
                r = (tgtR[t] / minDim),
            )
        }

        private fun buildCloudPreview(xs: FloatArray, ys: FloatArray, count: Int): List<Pair<Float, Float>> {
            if (count <= 0) return emptyList()
            val step = max(1, count / ReframeSidecarData.MAX_CLOUD)
            val out = ArrayList<Pair<Float, Float>>(ReframeSidecarData.MAX_CLOUD)
            var i = 0
            while (i < count && out.size < ReframeSidecarData.MAX_CLOUD) {
                out.add((xs[i] / w).coerceIn(0f, 1f) to (ys[i] / h).coerceIn(0f, 1f))
                i += step
            }
            return out
        }

        private fun extractScaledTemplate(
            gray: FloatArray,
            w: Int,
            h: Int,
            cx: Float,
            cy: Float,
            rad: Int,
            scale: Float,
        ): FloatArray {
            val side = rad * 2 + 1
            val out = FloatArray(side * side)
            var sum = 0f
            var p = 0
            for (dy in -rad..rad) {
                val yy = (cy + dy / scale).coerceIn(0f, h - 1.01f)
                for (dx in -rad..rad) {
                    val xx = (cx + dx / scale).coerceIn(0f, w - 1.01f)
                    val x0 = xx.toInt().coerceIn(0, w - 2)
                    val y0 = yy.toInt().coerceIn(0, h - 2)
                    val fx = xx - x0; val fy = yy - y0
                    val r0 = y0 * w + x0; val r1 = r0 + w
                    val a = gray[r0] + (gray[r0 + 1] - gray[r0]) * fx
                    val b = gray[r1] + (gray[r1 + 1] - gray[r1]) * fx
                    val v = a + (b - a) * fy
                    out[p++] = v; sum += v
                }
            }
            val mean = sum / out.size
            var norm = 0f
            for (i in out.indices) { out[i] -= mean; norm += out[i] * out[i] }
            val inv = if (norm > 1f) 1f / sqrt(norm) else 0f
            if (inv > 0f) for (i in out.indices) out[i] *= inv
            return out
        }
    }

    // ─────────────────────────────── LOCK SOLVER ───────────────────────────────

    private data class DecomposedMotion(
        var dx: Double,
        var dy: Double,
        var scaleX: Double,
        var scaleY: Double,
        var shear: Double,
        var rotRad: Double,
        var p20: Double,
        var p21: Double,
    )

    private fun softDeadzone(v: Double, dz: Double): Double {
        if (dz <= 1e-6) return v
        val a = abs(v)
        if (a <= dz) {
            // Smooth cubic blend inside deadzone: nearly zero displacement near 0, C1 continuous at dz
            val u = a / dz
            return v * (0.15 * u * u)
        }
        return if (v >= 0.0) a - 0.85 * dz else -(a - 0.85 * dz)
    }

    fun solveLocks(sc: ReframeSidecarData, seg: ReframeSegmentConfig): SolvedReframeTrack {
        val n = sc.srcUs.size
        val aspect = sc.aspect.toDouble().coerceAtLeast(0.1)
        val borderMode = when (seg.edgesMode) {
            "mirror" -> 1
            "blur" -> 2
            else -> 0
        }
        if (n == 0) {
            return SolvedReframeTrack(
                sc.aspect, sc.targetCount, borderMode, 100f,
                LongArray(0), FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0),
                FloatArray(0), FloatArray(0), FloatArray(0), ByteArray(0), IntArray(0), FloatArray(0),
            )
        }

        val refIdx = findNearestIdx(sc.srcUs, sc.refUs)
        val tc = sc.targetCount.coerceIn(1, 4)

        // Compute Centre target offset in UV space
        var refCentreDx = 0.0
        var refCentreDy = 0.0
        if (seg.lockTo == "centre") {
            var sx = 0.0; var sy = 0.0
            for (t in 0 until tc) {
                sx += sc.targetX[refIdx * tc + t]
                sy += sc.targetY[refIdx * tc + t]
            }
            refCentreDx = (sx / tc) - 0.5
            refCentreDy = (sy / tc) - 0.5
        }

        // Step 1: Resolve LOST frames:
        // - Bounded gaps (<= 45 frames) between valid poses use smooth cubic-Hermite pose bridging.
        // - Unbounded leading/trailing lost spans hold last good pose or fade toward identity.
        val rawH = Array(n) { i ->
            DoubleArray(9) { k -> sc.hRefToCur[i * 9 + k].toDouble() }
        }
        val decomposed = Array(n) { i -> decomposeUvToIso(rawH[i], aspect) }
        val effectiveLostFade = DoubleArray(n) { 1.0 }
        var lastGoodIdx = -1
        var lostSinceSec = -1.0
        var idx = 0
        while (idx < n) {
            if (sc.state[idx] != ReframeSidecarData.STATE_LOST) {
                lastGoodIdx = idx
                lostSinceSec = -1.0
                effectiveLostFade[idx] = 1.0
                idx++
                continue
            }
            var end = idx
            while (end + 1 < n && sc.state[end + 1] == ReframeSidecarData.STATE_LOST) end++
            val gapLen = end - idx + 1
            val nextGoodIdx = if (end + 1 < n) end + 1 else -1
            if (lastGoodIdx >= 0 && nextGoodIdx >= 0 && gapLen <= 45) {
                val a = decomposed[lastGoodIdx]
                val b = decomposed[nextGoodIdx]
                val span = (nextGoodIdx - lastGoodIdx).toDouble()
                for (k in idx..end) {
                    val t = ((k - lastGoodIdx) / span).coerceIn(0.0, 1.0)
                    val s = t * t * (3.0 - 2.0 * t) // smoothstep Hermite bridge
                    decomposed[k] = DecomposedMotion(
                        dx = a.dx + (b.dx - a.dx) * s,
                        dy = a.dy + (b.dy - a.dy) * s,
                        scaleX = a.scaleX + (b.scaleX - a.scaleX) * s,
                        scaleY = a.scaleY + (b.scaleY - a.scaleY) * s,
                        shear = a.shear + (b.shear - a.shear) * s,
                        rotRad = a.rotRad + (b.rotRad - a.rotRad) * s,
                        p20 = a.p20 + (b.p20 - a.p20) * s,
                        p21 = a.p21 + (b.p21 - a.p21) * s,
                    )
                    effectiveLostFade[k] = 1.0
                }
            } else {
                val fallback = if (lastGoodIdx >= 0) decomposed[lastGoodIdx] else DecomposedMotion(0.0, 0.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0)
                for (k in idx..end) {
                    decomposed[k] = fallback.copy()
                    if (seg.lostBehavior == "fade") {
                        val tSec = sc.srcUs[k] / 1_000_000.0
                        if (lostSinceSec < 0.0) lostSinceSec = tSec
                        effectiveLostFade[k] = exp(-(tSec - lostSinceSec).coerceAtLeast(0.0) / 0.40)
                    } else {
                        effectiveLostFade[k] = 1.0
                    }
                }
            }
            idx = end + 1
        }

        // Step 2: Smoothness low-pass path subtraction (Smoothness 0 = 100% hard lock; Smoothness 100 = high drift smoothing)
        val driftFollow = (seg.smoothness / 100.0) * 0.72
        val sigmaFrames = max(1.0, (seg.smoothness / 100.0) * 16.0)
        val smDx = if (seg.smoothness > 0) gaussianSmoothZeroAnchor(DoubleArray(n) { decomposed[it].dx }, refIdx, sigmaFrames) else DoubleArray(n)
        val smDy = if (seg.smoothness > 0) gaussianSmoothZeroAnchor(DoubleArray(n) { decomposed[it].dy }, refIdx, sigmaFrames) else DoubleArray(n)
        val smScaleX = if (seg.smoothness > 0) gaussianSmoothOneAnchor(DoubleArray(n) { decomposed[it].scaleX }, refIdx, sigmaFrames) else DoubleArray(n) { 1.0 }
        val smScaleY = if (seg.smoothness > 0) gaussianSmoothOneAnchor(DoubleArray(n) { decomposed[it].scaleY }, refIdx, sigmaFrames) else DoubleArray(n) { 1.0 }
        val smShear = if (seg.smoothness > 0) gaussianSmoothZeroAnchor(DoubleArray(n) { decomposed[it].shear }, refIdx, sigmaFrames) else DoubleArray(n)
        val smRot = if (seg.smoothness > 0 || seg.horizonLevel) gaussianSmoothZeroAnchor(DoubleArray(n) { decomposed[it].rotRad }, refIdx, if (seg.horizonLevel) max(sigmaFrames, 24.0) else sigmaFrames) else DoubleArray(n)
        val smP20 = if (seg.smoothness > 0) gaussianSmoothZeroAnchor(DoubleArray(n) { decomposed[it].p20 }, refIdx, sigmaFrames) else DoubleArray(n)
        val smP21 = if (seg.smoothness > 0) gaussianSmoothZeroAnchor(DoubleArray(n) { decomposed[it].p21 }, refIdx, sigmaFrames) else DoubleArray(n)

        val maxShiftIsoX = (seg.maxShiftPct / 100.0) * aspect
        val maxShiftIsoY = (seg.maxShiftPct / 100.0)
        val deadzoneIso = (seg.deadzonePct.coerceIn(0, 40) / 100.0) * 0.22
        val frameOffUvX = seg.frameOffsetX.coerceIn(-0.35f, 0.35f).toDouble()
        val frameOffUvY = seg.frameOffsetY.coerceIn(-0.35f, 0.35f).toDouble()
        val allowPersp = seg.lockPersp && seg.motionModel == "perspective"
        val allowAffine = seg.motionModel == "affine" || seg.motionModel == "perspective"

        val rollDegPerFrame = FloatArray(n)
        val baseLockH = Array(n) { i ->
            val d = decomposed[i]
            val fade = effectiveLostFade[i]
            val rawLx = if (seg.lockPos) (d.dx - driftFollow * smDx[i]) * fade else 0.0
            val rawLy = if (seg.lockPos) (d.dy - driftFollow * smDy[i]) * fade else 0.0
            val lx = softDeadzone(rawLx, deadzoneIso).coerceIn(-maxShiftIsoX, maxShiftIsoX)
            val ly = softDeadzone(rawLy, deadzoneIso).coerceIn(-maxShiftIsoY, maxShiftIsoY)
            val lRot = when {
                seg.horizonLevel && seg.lockRot -> d.rotRad * fade
                seg.horizonLevel -> (d.rotRad - 0.15 * smRot[i]) * fade
                seg.lockRot -> (d.rotRad - driftFollow * smRot[i]) * fade
                else -> 0.0
            }
            rollDegPerFrame[i] = Math.toDegrees(lRot).toFloat()
            val scXRaw = 1.0 + ((d.scaleX - 1.0) - driftFollow * (smScaleX[i] - 1.0)) * fade
            val scYRaw = 1.0 + ((d.scaleY - 1.0) - driftFollow * (smScaleY[i] - 1.0)) * fade
            val lSx = if (seg.lockScale) scXRaw.coerceIn(0.45, 2.2) else 1.0
            val lSy = if (seg.lockScale) (if (allowAffine) scYRaw.coerceIn(0.45, 2.2) else lSx) else 1.0
            val lSh = if (allowAffine && seg.lockScale) ((d.shear - driftFollow * smShear[i]) * fade).coerceIn(-0.45, 0.45) else 0.0
            val lp20 = if (allowPersp) ((d.p20 - driftFollow * smP20[i]) * fade).coerceIn(-0.45, 0.45) else 0.0
            val lp21 = if (allowPersp) ((d.p21 - driftFollow * smP21[i]) * fade).coerceIn(-0.45, 0.45) else 0.0

            val hNoCentre = composeIsoToUv(
                DecomposedMotion(lx, ly, lSx, lSy, lSh, lRot, lp20, lp21),
                aspect,
            )
            val centreDx = if (seg.lockTo == "centre") refCentreDx * fade else 0.0
            val centreDy = if (seg.lockTo == "centre") refCentreDy * fade else 0.0
            val totalOffX = centreDx - frameOffUvX * fade
            val totalOffY = centreDy - frameOffUvY * fade
            if (abs(totalOffX) > 1e-6 || abs(totalOffY) > 1e-6) {
                val tOff = doubleArrayOf(1.0, 0.0, totalOffX, 0.0, 1.0, totalOffY, 0.0, 0.0, 1.0)
                TrackingMath.multiply3x3(hNoCentre, tOff)
            } else {
                hNoCentre
            }
        }

        // Step 3: Compute per-frame minimum zoom so all 4 output corners stay inside [0..1]^2
        val minZoomPerFrame = DoubleArray(n) { i ->
            if (seg.edgesMode != "autoZoom") 1.0 else solveMinZoomInsideBounds(baseLockH[i])
        }
        val maxZoom = minZoomPerFrame.maxOrNull()?.coerceIn(1.0, 2.5) ?: 1.0
        val zoomUsed = DoubleArray(n) { i ->
            when {
                seg.edgesMode != "autoZoom" -> 1.0
                seg.adaptiveZoom -> minZoomPerFrame[i]
                else -> maxZoom
            }
        }
        if (seg.edgesMode == "autoZoom" && seg.adaptiveZoom && n > 1) {
            val smoothed = gaussianSmoothOneAnchor(zoomUsed, refIdx, 8.0)
            for (i in 0 until n) zoomUsed[i] = max(zoomUsed[i], smoothed[i]).coerceIn(1.0, 2.5)
        }

        // Step 4: Apply zoom around screen center (0.5, 0.5) & compute inverse matrix for CPU/overlay
        val hOutToSrc = FloatArray(n * 9)
        val hSrcToOut = FloatArray(n * 9)
        val tgtOutX = FloatArray(n * tc)
        val tgtOutY = FloatArray(n * tc)
        val zoomPct = FloatArray(n)
        val cCnt = sc.cloudCount.copyOf()
        val cOutXY = FloatArray(sc.cloudXY.size)

        for (i in 0 until n) {
            val z = zoomUsed[i].coerceIn(1.0, 2.5)
            zoomPct[i] = (z * 100.0).toFloat()
            val invZ = 1.0 / z
            val zoomMat = doubleArrayOf(
                invZ, 0.0, 0.5 * (1.0 - invZ),
                0.0, invZ, 0.5 * (1.0 - invZ),
                0.0, 0.0, 1.0,
            )
            val mOutToSrc = TrackingMath.multiply3x3(baseLockH[i], zoomMat)
            val norm = if (abs(mOutToSrc[8]) > 1e-6) mOutToSrc[8] else 1.0
            for (k in 0 until 9) {
                mOutToSrc[k] /= norm
                hOutToSrc[i * 9 + k] = mOutToSrc[k].toFloat()
            }
            val mSrcToOut = TrackingMath.invert3x3(mOutToSrc) ?: TrackingMath.identity3x3()
            for (k in 0 until 9) hSrcToOut[i * 9 + k] = mSrcToOut[k].toFloat()

            for (t in 0 until tc) {
                val sx = sc.targetX[i * tc + t].toDouble()
                val sy = sc.targetY[i * tc + t].toDouble()
                val (ox, oy) = TrackingMath.transformPoint(mSrcToOut, sx, sy)
                tgtOutX[i * tc + t] = ox.toFloat()
                tgtOutY[i * tc + t] = oy.toFloat()
            }
            val cc = cCnt[i]
            val cb = i * ReframeSidecarData.MAX_CLOUD * 2
            for (p in 0 until cc) {
                val sx = sc.cloudXY[cb + p * 2].toDouble()
                val sy = sc.cloudXY[cb + p * 2 + 1].toDouble()
                val (ox, oy) = TrackingMath.transformPoint(mSrcToOut, sx, sy)
                cOutXY[cb + p * 2] = ox.toFloat()
                cOutXY[cb + p * 2 + 1] = oy.toFloat()
            }
        }

        return SolvedReframeTrack(
            aspect = sc.aspect,
            targetCount = tc,
            borderMode = borderMode,
            globalAutoZoomPct = (maxZoom * 100.0).toFloat(),
            srcUs = sc.srcUs,
            hOutToSrc = hOutToSrc,
            hSrcToOut = hSrcToOut,
            targetOutX = tgtOutX,
            targetOutY = tgtOutY,
            zoomPctPerFrame = zoomPct,
            rollDegPerFrame = rollDegPerFrame,
            quality = sc.quality,
            state = sc.state,
            cloudCount = cCnt,
            cloudOutXY = cOutXY,
        )
    }

    /**
     * Converts the active Reframe camera track into editable clip transform keyframes
     * (`scale`, `offsetX`, `offsetY`, `rotation`) and disables the Reframe lock to avoid double-apply.
     */
    fun buildBakeKeyframeCommands(
        projectFolder: File,
        clip: JSONObject,
        mediaDurSec: Double,
        samples: Int = 24,
    ): JSONArray? {
        val clipId = clip.optString("id")
        if (clipId.isEmpty()) return null
        val rf = clip.optJSONObject("reframe") ?: return null
        val cfg = ReframeClipConfig.fromClip(clip)
        if (cfg.segments.none { it.sidecar.isNotEmpty() }) return null
        val enabledBackup = ReframeLiveState.compareOriginalClipId
        ReframeLiveState.compareOriginalClipId = null

        val nSteps = samples.coerceIn(8, 48)
        val durSec = clip.optDouble("duration", 1.0).coerceAtLeast(0.1)
        val batch = JSONArray()
        for (prop in listOf("scale", "offsetX", "offsetY", "rotation")) {
            batch.put(JSONObject().put("op", "clearClipKeys").put("clipId", clipId).put("property", prop))
        }
        val baseScale = clip.optDouble("scale", 1.0)
        val baseOx = clip.optDouble("offsetX", 0.0)
        val baseOy = clip.optDouble("offsetY", 0.0)
        val baseRot = clip.optDouble("rotation", 0.0)

        var wroteAny = false
        for (i in 0 until nSteps) {
            val frac = i.toDouble() / (nSteps - 1)
            val srcUs = ClipTiming.sourceTimeUs(clip, frac * durSec, mediaDurSec)
            val ev = evaluateClipLock(projectFolder, clip, srcUs) ?: continue
            wroteAny = true
            val m = DoubleArray(9) { k -> ev.hSrcToOut[k].toDouble() }
            val d = decomposeUvToIso(m, cfg.segments.firstOrNull()?.let { loadSidecar(projectFolder, it.sidecar)?.aspect?.toDouble() } ?: (16.0 / 9.0))
            val (cu, cv) = TrackingMath.transformPoint(m, 0.5, 0.5)
            val kScale = (baseScale * ((d.scaleX + d.scaleY) * 0.5)).coerceIn(0.4, 3.0)
            val kOx = (baseOx + (cu - 0.5)).coerceIn(-0.85, 0.85)
            val kOy = (baseOy + (cv - 0.5)).coerceIn(-0.85, 0.85)
            val kRot = baseRot + Math.toDegrees(d.rotRad)
            batch.put(JSONObject().put("op", "setClipKey").put("clipId", clipId).put("property", "scale").put("at", frac).put("value", kScale))
            batch.put(JSONObject().put("op", "setClipKey").put("clipId", clipId).put("property", "offsetX").put("at", frac).put("value", kOx))
            batch.put(JSONObject().put("op", "setClipKey").put("clipId", clipId).put("property", "offsetY").put("at", frac).put("value", kOy))
            batch.put(JSONObject().put("op", "setClipKey").put("clipId", clipId).put("property", "rotation").put("at", frac).put("value", kRot))
        }
        ReframeLiveState.compareOriginalClipId = enabledBackup
        if (!wroteAny) return null
        val disabledRf = JSONObject(rf.toString()).put("enabled", false)
        batch.put(JSONObject().put("op", "updateClip").put("clipId", clipId).put("patch", JSONObject().put("reframe", disabledRf)))
        return batch
    }

    /** Finds the timestamp (in clip local fraction 0..1) of the worst tracked / lost frame. */
    fun worstQualityLocalFrac(projectFolder: File, clip: JSONObject, mediaDurSec: Double): Float? {
        val cfg = ReframeClipConfig.fromClip(clip)
        val durSec = clip.optDouble("duration", 1.0).coerceAtLeast(0.1)
        val seg = cfg.segments.firstOrNull { it.sidecar.isNotEmpty() } ?: return null
        val sc = loadSidecar(projectFolder, seg.sidecar) ?: return null
        if (sc.srcUs.isEmpty()) return null
        var worstIdx = -1
        var worstScore = Float.MAX_VALUE
        for (i in sc.srcUs.indices) {
            val score = if (sc.state[i] == ReframeSidecarData.STATE_LOST) -1f else sc.quality[i]
            if (score < worstScore) {
                worstScore = score
                worstIdx = i
            }
        }
        if (worstIdx < 0) return null
        val targetUs = sc.srcUs[worstIdx]
        var bestFrac = 0f
        var bestDiff = Long.MAX_VALUE
        for (step in 0..80) {
            val f = step / 80.0
            val su = ClipTiming.sourceTimeUs(clip, f * durSec, mediaDurSec)
            val diff = abs(su - targetUs)
            if (diff < bestDiff) {
                bestDiff = diff
                bestFrac = f.toFloat()
            }
        }
        return bestFrac
    }

    private fun sampleSolved(solved: SolvedReframeTrack, seg: ReframeSegmentConfig, srcUs: Long): ReframeEvalSample {
        val n = solved.srcUs.size
        if (n == 0) {
            val id = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            return ReframeEvalSample(id, id, solved.borderMode, 1f, ReframeSidecarData.STATE_GOOD, 100f, 0f, emptyList(), emptyList())
        }
        val idx0: Int
        val idx1: Int
        val u: Float
        when {
            n == 1 || srcUs <= solved.srcUs[0] -> { idx0 = 0; idx1 = 0; u = 0f }
            srcUs >= solved.srcUs[n - 1] -> { idx0 = n - 1; idx1 = n - 1; u = 0f }
            else -> {
                var lo = 0; var hi = n - 1
                while (lo + 1 < hi) {
                    val mid = (lo + hi) ushr 1
                    if (solved.srcUs[mid] <= srcUs) lo = mid else hi = mid
                }
                val span = (solved.srcUs[hi] - solved.srcUs[lo]).coerceAtLeast(1L)
                idx0 = lo; idx1 = hi
                u = ((srcUs - solved.srcUs[lo]).toDouble() / span).toFloat().coerceIn(0f, 1f)
            }
        }
        val hOut = FloatArray(9) { k ->
            solved.hOutToSrc[idx0 * 9 + k] + (solved.hOutToSrc[idx1 * 9 + k] - solved.hOutToSrc[idx0 * 9 + k]) * u
        }
        val hInv = FloatArray(9) { k ->
            solved.hSrcToOut[idx0 * 9 + k] + (solved.hSrcToOut[idx1 * 9 + k] - solved.hSrcToOut[idx0 * 9 + k]) * u
        }
        val tc = solved.targetCount
        val targetsOut = (0 until tc).map { t ->
            val r = seg.targets.getOrElse(t) { ReframeTarget() }.r
            val tx = solved.targetOutX[idx0 * tc + t] + (solved.targetOutX[idx1 * tc + t] - solved.targetOutX[idx0 * tc + t]) * u
            val ty = solved.targetOutY[idx0 * tc + t] + (solved.targetOutY[idx1 * tc + t] - solved.targetOutY[idx0 * tc + t]) * u
            ReframeTarget(tx, ty, r)
        }
        val near = if (u < 0.5f) idx0 else idx1
        val cc = solved.cloudCount[near]
        val cb = near * ReframeSidecarData.MAX_CLOUD * 2
        val cloudOut = (0 until cc).map { p -> solved.cloudOutXY[cb + p * 2] to solved.cloudOutXY[cb + p * 2 + 1] }
        return ReframeEvalSample(
            hOutToSrc = hOut,
            hSrcToOut = hInv,
            borderMode = solved.borderMode,
            quality = solved.quality[near],
            state = solved.state[near],
            zoomPct = solved.zoomPctPerFrame[idx0] + (solved.zoomPctPerFrame[idx1] - solved.zoomPctPerFrame[idx0]) * u,
            rollDeg = solved.rollDegPerFrame[idx0] + (solved.rollDegPerFrame[idx1] - solved.rollDegPerFrame[idx0]) * u,
            targetsOut = targetsOut,
            cloudOut = cloudOut,
        )
    }

    /** Converts UV `[0..1]^2` homography into center-relative isotropic coordinates `(x_a = (u-0.5)*aspect, y_a = v-0.5)` and decomposes it. */
    private fun decomposeUvToIso(hUv: DoubleArray, aspect: Double): DecomposedMotion {
        // P_iso = T_iso * P_uv, where T_iso = [A, 0, -0.5A; 0, 1, -0.5; 0, 0, 1]
        val tIso = doubleArrayOf(aspect, 0.0, -0.5 * aspect, 0.0, 1.0, -0.5, 0.0, 0.0, 1.0)
        val tIsoInv = doubleArrayOf(1.0 / aspect, 0.0, 0.5, 0.0, 1.0, 0.5, 0.0, 0.0, 1.0)
        val hIso = TrackingMath.multiply3x3(tIso, TrackingMath.multiply3x3(hUv, tIsoInv))
        val norm = if (abs(hIso[8]) > 1e-6) hIso[8] else 1.0
        for (k in 0 until 9) hIso[k] /= norm

        val dx = hIso[2]
        val dy = hIso[5]
        val rotRad = atan2(hIso[3], hIso[0])
        val cs = cos(-rotRad)
        val sn = sin(-rotRad)
        // Remove rotation R(-rot) * L
        val r00 = cs * hIso[0] - sn * hIso[3]
        val r01 = cs * hIso[1] - sn * hIso[4]
        val r11 = sn * hIso[1] + cs * hIso[4]
        val scaleX = r00.coerceIn(0.35, 3.0)
        val scaleY = r11.coerceIn(0.35, 3.0)
        val shear = (r01 / max(0.1, scaleX)).coerceIn(-0.6, 0.6)
        return DecomposedMotion(dx, dy, scaleX, scaleY, shear, rotRad, hIso[6], hIso[7])
    }

    private fun composeIsoToUv(d: DecomposedMotion, aspect: Double): DoubleArray {
        val cs = cos(d.rotRad)
        val sn = sin(d.rotRad)
        // L = R(rot) * [sx, sx*shear; 0, sy]
        val a00 = d.scaleX
        val a01 = d.scaleX * d.shear
        val a11 = d.scaleY
        val m00 = cs * a00
        val m01 = cs * a01 - sn * a11
        val m10 = sn * a00
        val m11 = sn * a01 + cs * a11
        val hIso = doubleArrayOf(m00, m01, d.dx, m10, m11, d.dy, d.p20, d.p21, 1.0)
        val tIso = doubleArrayOf(aspect, 0.0, -0.5 * aspect, 0.0, 1.0, -0.5, 0.0, 0.0, 1.0)
        val tIsoInv = doubleArrayOf(1.0 / aspect, 0.0, 0.5, 0.0, 1.0, 0.5, 0.0, 0.0, 1.0)
        return TrackingMath.multiply3x3(tIsoInv, TrackingMath.multiply3x3(hIso, tIso))
    }

    private fun solveMinZoomInsideBounds(hOutToSrc: DoubleArray): Double {
        fun fits(z: Double): Boolean {
            val invZ = 1.0 / z
            val c0 = 0.5 * (1.0 - invZ)
            val c1 = 0.5 * (1.0 + invZ)
            val pts = doubleArrayOf(c0, c0, c1, c0, c1, c1, c0, c1)
            for (k in 0 until 4) {
                val (sx, sy) = TrackingMath.transformPoint(hOutToSrc, pts[k * 2], pts[k * 2 + 1])
                if (!sx.isFinite() || !sy.isFinite() || sx < 0.001 || sx > 0.999 || sy < 0.001 || sy > 0.999) {
                    return false
                }
            }
            return true
        }
        if (fits(1.0)) return 1.0
        var lo = 1.0
        var hi = 2.5
        if (!fits(hi)) return hi
        for (iter in 0 until 16) {
            val mid = (lo + hi) * 0.5
            if (fits(mid)) hi = mid else lo = mid
        }
        return hi
    }

    private fun gaussianSmoothZeroAnchor(vals: DoubleArray, refIdx: Int, sigma: Double): DoubleArray {
        val out = gaussianSmoothArr(vals, sigma)
        val off = out[refIdx]
        for (i in out.indices) out[i] -= off
        return out
    }

    private fun gaussianSmoothOneAnchor(vals: DoubleArray, refIdx: Int, sigma: Double): DoubleArray {
        val out = gaussianSmoothArr(vals, sigma)
        val ratio = if (abs(out[refIdx]) > 1e-4) 1.0 / out[refIdx] else 1.0
        for (i in out.indices) out[i] = (out[i] * ratio).coerceIn(0.4, 2.5)
        return out
    }

    private fun gaussianSmoothArr(vals: DoubleArray, sigma: Double): DoubleArray {
        val n = vals.size
        if (n <= 1) return vals.copyOf()
        val r = (sigma * 2.5).roundToInt().coerceIn(1, 50)
        val w = DoubleArray(r * 2 + 1) { k ->
            val d = (k - r).toDouble()
            exp(-(d * d) / (2.0 * sigma * sigma))
        }
        val out = DoubleArray(n)
        for (i in 0 until n) {
            var num = 0.0; var den = 0.0
            for (k in -r..r) {
                val j = (i + k).coerceIn(0, n - 1)
                num += vals[j] * w[k + r]
                den += w[k + r]
            }
            out[i] = num / den
        }
        return out
    }

    private fun findNearestIdx(arr: LongArray, target: Long): Int {
        val n = arr.size
        if (n <= 1 || target <= arr[0]) return 0
        if (target >= arr[n - 1]) return n - 1
        var lo = 0; var hi = n - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] <= target) lo = mid else hi = mid
        }
        return if (target - arr[lo] <= arr[hi] - target) lo else hi
    }

    private fun formatUsShort(us: Long): String {
        val ms = (us / 1000L).coerceAtLeast(0L)
        val s = ms / 1000L
        val m = s / 60L
        val remS = s % 60L
        val d = (ms % 1000L) / 100L
        return "%02d:%02d.%d".format(m, remS, d)
    }
}
