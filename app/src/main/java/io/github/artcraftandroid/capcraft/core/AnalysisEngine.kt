package io.github.artcraftandroid.capcraft.core

import android.util.LruCache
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
import kotlin.math.PI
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

internal data class StabSample(
    val srcUs: Long,
    val dxFrac: Float,
    val dyFrac: Float,
    val rotDeg: Float,
)

internal class StabData(
    val sig: String,
    val level: Int,
    val mode: String,
    val cropZoom: Float,
    val srcUs: LongArray,
    val dxFrac: FloatArray,
    val dyFrac: FloatArray,
    val rotDeg: FloatArray,
) {
    fun evaluate(atSrcUs: Long): StabSample {
        val n = srcUs.size
        if (n == 0) return StabSample(atSrcUs, 0f, 0f, 0f)
        if (n == 1 || atSrcUs <= srcUs[0]) return StabSample(atSrcUs, dxFrac[0], dyFrac[0], rotDeg[0])
        if (atSrcUs >= srcUs[n - 1]) return StabSample(atSrcUs, dxFrac[n - 1], dyFrac[n - 1], rotDeg[n - 1])
        var lo = 0
        var hi = n - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (srcUs[mid] <= atSrcUs) lo = mid else hi = mid
        }
        val span = (srcUs[hi] - srcUs[lo]).coerceAtLeast(1L)
        val u = ((atSrcUs - srcUs[lo]).toDouble() / span).toFloat().coerceIn(0f, 1f)
        return StabSample(
            srcUs = atSrcUs,
            dxFrac = dxFrac[lo] + (dxFrac[hi] - dxFrac[lo]) * u,
            dyFrac = dyFrac[lo] + (dyFrac[hi] - dyFrac[lo]) * u,
            rotDeg = rotDeg[lo] + (rotDeg[hi] - rotDeg[lo]) * u,
        )
    }
}

internal data class TrackEval(
    val cx: Float,
    val cy: Float,
    val scale: Float,
    val rotDeg: Float,
    val confidence: Float,
    val lost: Boolean,
    val homography: FloatArray? = null,
)

internal class TrackData(
    val tFrac: FloatArray,
    val cx: FloatArray,
    val cy: FloatArray,
    val scale: FloatArray,
    val rotDeg: FloatArray,
    val confidence: FloatArray,
    val lost: BooleanArray,
    val mode: String = TrackModes.POS_SCALE_ROT,
    val sourceSig: String = "",
    val homographies: FloatArray? = null, // 9 * tFrac.size floats mapping anchor frame [0..1] -> frame [0..1]
) {
    fun evaluate(frac: Float, smoothness: Float): TrackEval {
        val n = tFrac.size
        if (n == 0) return TrackEval(0.5f, 0.5f, 1f, 0f, 0f, false)
        val f = frac.coerceIn(0f, 1f)
        val idx = findIndex(f)
        val isLost = lost[idx]
        val radius = (smoothness.coerceIn(0f, 1f) * 8f).roundToInt()
        if (radius <= 0) {
            return lerpAt(f, idx)
        }
        var wSum = 0f
        var scx = 0f
        var scy = 0f
        var ss = 0f
        var sr = 0f
        var sc = 0f
        val hasH = homographies != null && homographies.size >= n * 9
        val sh = if (hasH) FloatArray(9) else null
        val sigma = max(0.8f, radius * 0.55f)
        val inv2Sig2 = 1f / (2f * sigma * sigma)
        val i0 = (idx - radius).coerceAtLeast(0)
        val i1 = (idx + radius).coerceAtMost(n - 1)
        for (i in i0..i1) {
            if (lost[i] && !isLost) continue
            val d = (i - idx).toFloat()
            val w = exp(-d * d * inv2Sig2) * (0.25f + 0.75f * confidence[i])
            wSum += w
            scx += cx[i] * w
            scy += cy[i] * w
            ss += scale[i] * w
            sr += rotDeg[i] * w
            sc += confidence[i] * w
            if (sh != null && homographies != null) {
                val base = i * 9
                for (k in 0 until 9) sh[k] += homographies[base + k] * w
            }
        }
        if (wSum <= 1e-6f) return lerpAt(f, idx)
        if (sh != null) {
            val hNorm = sh[8]
            val inv = if (abs(hNorm) > 1e-5f) 1f / hNorm else 1f / wSum
            for (k in 0 until 9) sh[k] *= inv
        }
        return TrackEval(
            cx = scx / wSum,
            cy = scy / wSum,
            scale = ss / wSum,
            rotDeg = sr / wSum,
            confidence = sc / wSum,
            lost = isLost,
            homography = sh,
        )
    }

    private fun findIndex(f: Float): Int {
        val n = tFrac.size
        if (f <= tFrac[0]) return 0
        if (f >= tFrac[n - 1]) return n - 1
        var lo = 0
        var hi = n - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (tFrac[mid] <= f) lo = mid else hi = mid
        }
        return if (f - tFrac[lo] <= tFrac[hi] - f) lo else hi
    }

    private fun lerpAt(f: Float, hintIdx: Int): TrackEval {
        val n = tFrac.size
        val hasH = homographies != null && homographies.size >= n * 9
        if (n == 1 || f <= tFrac[0]) {
            val h0 = if (hasH && homographies != null) homographies.copyOfRange(0, 9) else null
            return TrackEval(cx[0], cy[0], scale[0], rotDeg[0], confidence[0], lost[0], h0)
        }
        if (f >= tFrac[n - 1]) {
            val hEnd = if (hasH && homographies != null) homographies.copyOfRange((n - 1) * 9, n * 9) else null
            return TrackEval(cx[n - 1], cy[n - 1], scale[n - 1], rotDeg[n - 1], confidence[n - 1], lost[n - 1], hEnd)
        }
        var lo = hintIdx.coerceIn(0, n - 2)
        while (lo > 0 && tFrac[lo] > f) lo--
        while (lo < n - 2 && tFrac[lo + 1] < f) lo++
        val hi = lo + 1
        val span = (tFrac[hi] - tFrac[lo]).coerceAtLeast(1e-5f)
        val u = ((f - tFrac[lo]) / span).coerceIn(0f, 1f)
        val hOut = if (hasH && homographies != null) {
            val b0 = lo * 9
            val b1 = hi * 9
            FloatArray(9) { k -> homographies[b0 + k] + (homographies[b1 + k] - homographies[b0 + k]) * u }
        } else null
        return TrackEval(
            cx = cx[lo] + (cx[hi] - cx[lo]) * u,
            cy = cy[lo] + (cy[hi] - cy[lo]) * u,
            scale = scale[lo] + (scale[hi] - scale[lo]) * u,
            rotDeg = rotDeg[lo] + (rotDeg[hi] - rotDeg[lo]) * u,
            confidence = confidence[lo] + (confidence[hi] - confidence[lo]) * u,
            lost = lost[lo] && lost[hi],
            homography = hOut,
        )
    }
}

internal data class EvaluatedTrackFollow(
    val ox: Double,
    val oy: Double,
    val scale: Double,
    val rotation: Double,
    val hidden: Boolean,
    val quad: FloatArray? = null, // [x0,y0, x1,y1, x2,y2, x3,y3] in normalized canvas 0..1 when mode=="plane"
)

internal data class TrackResultInfo(
    val trackId: String,
    val lostAtFrac: Float,
    val minConfidence: Float,
)

internal data class LiveTrackBox(
    val cx: Float,
    val cy: Float,
    val bw: Float,
    val bh: Float,
    val rotDeg: Float,
    val quad: FloatArray?, // 8 normalized canvas coordinates
    val frac: Float,
    val confidence: Float,
    val lost: Boolean,
)

internal class TrackStripData(
    val confidence: FloatArray,
    val lost: BooleanArray,
)

internal object AnalysisEngine {
    private const val STAB_MAGIC = 0x43415053
    private const val TRACK_MAGIC = 0x43415054
    private const val ANALYSIS_WIDTH = 480

    private val stabCache = object : LruCache<String, StabData>(24) {}
    private val stripCache = object : LruCache<String, TrackStripData>(128) {}
    private val trackCache = object : LruCache<String, TrackData>(32) {}

    fun analysisDir(projectFolder: File): File = File(projectFolder, "analysis").apply { mkdirs() }

    fun loadStabilization(projectFolder: File, clip: JSONObject): StabData? {
        if (ReframeEngine.hasActiveLock(clip)) return null
        val stabObj = clip.optJSONObject("stabilize") ?: return null
        if (stabObj.optBoolean("bypass", false)) return null
        val level = stabObj.optInt("level", 0)
        if (level <= 0) return null
        val fileName = stabObj.optString("sidecar")
        if (fileName.isEmpty()) return null
        val file = File(analysisDir(projectFolder), fileName)
        if (!file.isFile) return null
        val key = "${file.absolutePath}|${file.lastModified()}"
        stabCache.get(key)?.let { return it }
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { dis ->
                if (dis.readInt() != STAB_MAGIC) return null
                dis.readInt() // version
                val sig = dis.readUTF()
                val lvl = dis.readInt()
                val mode = dis.readUTF()
                val cropZoom = dis.readFloat()
                val n = dis.readInt().coerceIn(0, 200_000)
                val srcUs = LongArray(n)
                val dx = FloatArray(n)
                val dy = FloatArray(n)
                val rot = FloatArray(n)
                for (i in 0 until n) {
                    srcUs[i] = dis.readLong()
                    dx[i] = dis.readFloat()
                    dy[i] = dis.readFloat()
                    rot[i] = dis.readFloat()
                }
                StabData(sig, lvl, mode, cropZoom, srcUs, dx, dy, rot).also { stabCache.put(key, it) }
            }
        }.getOrNull()
    }

    fun loadTrack(projectFolder: File, sidecarName: String): TrackData? {
        if (sidecarName.isEmpty()) return null
        val file = File(analysisDir(projectFolder), sidecarName)
        if (!file.isFile) return null
        val key = "${file.absolutePath}|${file.lastModified()}"
        trackCache.get(key)?.let { return it }
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { dis ->
                if (dis.readInt() != TRACK_MAGIC) return null
                val version = dis.readInt()
                val sourceSig = if (version >= 2) dis.readUTF() else ""
                val mode = if (version >= 2) dis.readUTF() else TrackModes.POS_SCALE_ROT
                val n = dis.readInt().coerceIn(0, 200_000)
                val hasH = if (version >= 2) dis.readBoolean() else false
                val tf = FloatArray(n)
                val cx = FloatArray(n)
                val cy = FloatArray(n)
                val sc = FloatArray(n)
                val rot = FloatArray(n)
                val conf = FloatArray(n)
                val lost = BooleanArray(n)
                val hom = if (hasH) FloatArray(n * 9) else null
                for (i in 0 until n) {
                    tf[i] = dis.readFloat()
                    cx[i] = dis.readFloat()
                    cy[i] = dis.readFloat()
                    sc[i] = dis.readFloat()
                    rot[i] = dis.readFloat()
                    conf[i] = dis.readFloat()
                    lost[i] = dis.readBoolean()
                    if (hom != null) {
                        val b = i * 9
                        for (k in 0 until 9) hom[b + k] = dis.readFloat()
                    }
                }
                TrackData(tf, cx, cy, sc, rot, conf, lost, mode, sourceSig, hom).also { trackCache.put(key, it) }
            }
        }.getOrNull()
    }

    fun saveTrack(projectFolder: File, sidecarName: String, data: TrackData) {
        val file = File(analysisDir(projectFolder), sidecarName)
        val hasH = data.homographies != null && data.homographies.size >= data.tFrac.size * 9
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { dos ->
            dos.writeInt(TRACK_MAGIC)
            dos.writeInt(2)
            dos.writeUTF(data.sourceSig)
            dos.writeUTF(data.mode)
            dos.writeInt(data.tFrac.size)
            dos.writeBoolean(hasH)
            for (i in data.tFrac.indices) {
                dos.writeFloat(data.tFrac[i])
                dos.writeFloat(data.cx[i])
                dos.writeFloat(data.cy[i])
                dos.writeFloat(data.scale[i])
                dos.writeFloat(data.rotDeg[i])
                dos.writeFloat(data.confidence[i])
                dos.writeBoolean(data.lost[i])
                if (hasH && data.homographies != null) {
                    val b = i * 9
                    for (k in 0 until 9) dos.writeFloat(data.homographies[b + k])
                }
            }
        }
        trackCache.put("${file.absolutePath}|${file.lastModified()}", data)
    }

    fun trackStripForClipJson(projectFolder: File, clipJson: String, buckets: Int = 48): TrackStripData? {
        if (!clipJson.contains("\"trackFollow\"")) return null
        val cacheKey = "${projectFolder.absolutePath}|${clipJson.hashCode()}|$buckets"
        stripCache.get(cacheKey)?.let { return it }
        val sidecar = runCatching {
            JSONObject(clipJson).optJSONObject("trackFollow")?.optString("sidecar")
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val td = loadTrack(projectFolder, sidecar) ?: return null
        if (td.tFrac.isEmpty()) return null
        val nBuckets = buckets.coerceIn(8, 128)
        val confArr = FloatArray(nBuckets)
        val lostArr = BooleanArray(nBuckets)
        for (i in 0 until nBuckets) {
            val frac = i.toFloat() / (nBuckets - 1).coerceAtLeast(1)
            val ev = td.evaluate(frac, 0f)
            confArr[i] = ev.confidence
            lostArr[i] = ev.lost
        }
        return TrackStripData(confArr, lostArr).also { stripCache.put(cacheKey, it) }
    }

    fun evaluateTrackFollow(
        projectFolder: File,
        clip: JSONObject,
        frac: Double,
        baseOx: Double,
        baseOy: Double,
        baseScale: Double,
        baseRot: Double,
        clipBoxWFrac: Double = 0.0,
        clipBoxHFrac: Double = 0.0,
    ): EvaluatedTrackFollow? {
        val tf = clip.optJSONObject("trackFollow") ?: return null
        val sidecar = tf.optString("sidecar")
        val data = loadTrack(projectFolder, sidecar) ?: return null
        val smooth = tf.optDouble("smoothness", 0.35).toFloat().coerceIn(0f, 1f)
        val ev = data.evaluate(frac.toFloat(), smooth)
        val lostHide = tf.optString("lostBehavior", "hold") == "hide"
        if (ev.lost && lostHide) {
            return EvaluatedTrackFollow(baseOx, baseOy, baseScale, baseRot, hidden = true)
        }
        val legacyTransform = tf.optBoolean("followTransform", true)
        val followScale = tf.optBoolean("followScale", legacyTransform)
        val followRot = tf.optBoolean("followRot", legacyTransform)
        val lockObject = tf.optBoolean("lockObject", false)
        val axisLock = tf.optString("axisLock", "none")

        val anchorCx = tf.optDouble("anchorCx", 0.5)
        val anchorCy = tf.optDouble("anchorCy", 0.5)
        val aOx = tf.optDouble("anchorOx", baseOx)
        val aOy = tf.optDouble("anchorOy", baseOy)
        val aScale = tf.optDouble("anchorScale", baseScale)
        val aRot = tf.optDouble("anchorRot", baseRot)
        val (corrX, corrY) = evalCorrection(tf.optJSONArray("corrections"), frac)

        if (lockObject) {
            val sInv = if (followScale) (1.0 / ev.scale.coerceIn(0.25f, 4.0f)) else 1.0
            val rInv = if (followRot) -ev.rotDeg.toDouble().coerceIn(-180.0, 180.0) else 0.0
            val dxRaw = (anchorCx - ev.cx) * sInv
            val dyRaw = (anchorCy - ev.cy) * sInv
            val dx = if (axisLock == "y") 0.0 else dxRaw
            val dy = if (axisLock == "x") 0.0 else dyRaw
            return EvaluatedTrackFollow(
                ox = aOx + dx + corrX,
                oy = aOy + dy + corrY,
                scale = (aScale * sInv).coerceIn(0.15, 6.0),
                rotation = aRot + rInv,
                hidden = false,
            )
        }

        // Preserve relative offset between follower and tracked box at anchor frame
        val relX = (0.5 + aOx) - anchorCx
        val relY = (0.5 + aOy) - anchorCy
        val sMul = if (followScale) ev.scale.toDouble().coerceIn(0.2, 5.0) else 1.0
        val dRot = if (followRot) ev.rotDeg.toDouble().coerceIn(-180.0, 180.0) else 0.0
        val rad = Math.toRadians(dRot)
        val cosR = cos(rad)
        val sinR = sin(rad)
        val rotRelX = (relX * cosR - relY * sinR) * sMul
        val rotRelY = (relX * sinR + relY * cosR) * sMul

        val rawOx = ev.cx + rotRelX - 0.5
        val rawOy = ev.cy + rotRelY - 0.5
        val lockedOx = if (axisLock == "y") aOx else rawOx
        val lockedOy = if (axisLock == "x") aOy else rawOy
        val finalOx = lockedOx + corrX
        val finalOy = lockedOy + corrY

        var quadOut: FloatArray? = null
        val h = ev.homography
        if (data.mode == TrackModes.PLANE && h != null && clipBoxWFrac > 0.005 && clipBoxHFrac > 0.005) {
            val hD = DoubleArray(9) { h[it].toDouble() }
            val hw = clipBoxWFrac * 0.5
            val hh = clipBoxHFrac * 0.5
            val ar = Math.toRadians(aRot)
            val ca = cos(ar)
            val sa = sin(ar)
            val acx = 0.5 + aOx
            val acy = 0.5 + aOy
            val lx = doubleArrayOf(-hw, hw, hw, -hw)
            val ly = doubleArrayOf(-hh, -hh, hh, hh)
            val q = FloatArray(8)
            var validQuad = true
            for (k in 0 until 4) {
                val ax = acx + lx[k] * ca - ly[k] * sa
                val ay = acy + lx[k] * sa + ly[k] * ca
                val (tx, ty) = TrackingMath.transformPoint(hD, ax, ay)
                if (!tx.isFinite() || !ty.isFinite() || abs(tx - acx) > 2.5 || abs(ty - acy) > 2.5) {
                    validQuad = false
                    break
                }
                val qx = (if (axisLock == "y") ax else tx) + corrX
                val qy = (if (axisLock == "x") ay else ty) + corrY
                q[k * 2] = qx.toFloat()
                q[k * 2 + 1] = qy.toFloat()
            }
            if (validQuad) quadOut = q
        }

        return EvaluatedTrackFollow(
            ox = finalOx,
            oy = finalOy,
            scale = aScale * sMul,
            rotation = aRot + dRot,
            hidden = false,
            quad = quadOut,
        )
    }

    private fun evalCorrection(arr: JSONArray?, frac: Double): Pair<Double, Double> {
        if (arr == null || arr.length() == 0) return 0.0 to 0.0
        val pts = ArrayList<Triple<Double, Double, Double>>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            pts.add(Triple(o.optDouble("at", 0.0), o.optDouble("dx", 0.0), o.optDouble("dy", 0.0)))
        }
        if (pts.isEmpty()) return 0.0 to 0.0
        pts.sortBy { it.first }
        if (frac <= pts.first().first) return pts.first().second to pts.first().third
        if (frac >= pts.last().first) return pts.last().second to pts.last().third
        for (i in 1 until pts.size) {
            val (t0, dx0, dy0) = pts[i - 1]
            val (t1, dx1, dy1) = pts[i]
            if (frac <= t1) {
                val u = ((frac - t0) / (t1 - t0).coerceAtLeast(1e-5)).coerceIn(0.0, 1.0)
                return (dx0 + (dx1 - dx0) * u) to (dy0 + (dy1 - dy0) * u)
            }
        }
        return pts.last().second to pts.last().third
    }

    // ─────────────────────────────── STABILIZATION ───────────────────────────────

    fun analyzeStabilization(
        projectFolder: File,
        clip: JSONObject,
        mediaPath: String,
        mediaDurSec: Double,
        level: Int,
        mode: String,
        cancelFlag: AtomicBoolean,
        onProgress: (Float) -> Unit,
    ): JSONObject {
        val dur = clip.optDouble("duration", 1.0).coerceAtLeast(0.1)
        val speed = clip.optDouble("speed", 1.0).coerceIn(0.05, 32.0)
        val startUs = ClipTiming.sourceTimeUs(clip, 0.0, mediaDurSec)
        val endUs = ClipTiming.sourceTimeUs(clip, dur, mediaDurSec)
        val minSrcUs = min(startUs, endUs)
        val maxSrcUs = max(startUs, endUs).coerceAtLeast(minSrcUs + 40_000L)
        val sig = ClipTiming.timingSignature(clip)

        val times = LongArrayList(256)
        val dxs = DoubleArrayList(256)
        val dys = DoubleArrayList(256)
        val dRots = DoubleArrayList(256)
        val dScales = DoubleArrayList(256)

        var aw = 0
        var ah = 0
        var prevPyr: GrayPyramid? = null
        var lowDetailFrames = 0
        var totalPairs = 0

        val ptsX = FloatArray(64)
        val ptsY = FloatArray(64)
        val outX = FloatArray(64)
        val outY = FloatArray(64)
        val status = BooleanArray(64)

        val analysisPath = ProxyManager.resolveAnalysisPath(projectFolder, mediaPath)
        val decodedCount = VideoFrameSource.streamLuminance(
            path = analysisPath,
            fromUs = minSrcUs,
            toUs = maxSrcUs,
            targetWidth = ANALYSIS_WIDTH,
            stepUs = 40_000L,
            cancelFlag = cancelFlag,
        ) { ptsUs, w, h, gray ->
            if (aw == 0) {
                aw = w; ah = h
            }
            val currPyr = GrayPyramid(w, h, 3).also { it.build(gray) }
            if (prevPyr == null) {
                times.add(ptsUs)
                dxs.add(0.0)
                dys.add(0.0)
                dRots.add(0.0)
                dScales.add(1.0)
            } else {
                val pPyr = prevPyr!!
                val count = detectCorners(pPyr.levels[0], w, h, ptsX, ptsY, maxCorners = 56, minDist = 14)
                totalPairs++
                if (count < 6) {
                    lowDetailFrames++
                    times.add(ptsUs)
                    dxs.add(0.0); dys.add(0.0); dRots.add(0.0); dScales.add(1.0)
                } else {
                    trackPointsLK(pPyr, currPyr, count, ptsX, ptsY, outX, outY, status)
                    val sim = fitSimilarityRansac(ptsX, ptsY, outX, outY, status, count, w, h)
                    if (sim == null || sim.inliers < 4) {
                        lowDetailFrames++
                        times.add(ptsUs)
                        dxs.add(0.0); dys.add(0.0); dRots.add(0.0); dScales.add(1.0)
                    } else {
                        times.add(ptsUs)
                        dxs.add(sim.tx)
                        dys.add(sim.ty)
                        dRots.add(sim.rotRad)
                        dScales.add(sim.scale)
                    }
                }
            }
            prevPyr = currPyr
            val p = ((ptsUs - minSrcUs).toFloat() / (maxSrcUs - minSrcUs).coerceAtLeast(1L)).coerceIn(0f, 0.92f)
            onProgress(p)
        }

        if (cancelFlag.get()) {
            throw MobileException.Failed("Cancelled")
        }
        val n = times.size
        if (n < 2 || aw == 0 || ah == 0) {
            throw DecodeException(DecodeFailureReason.EMPTY_STREAM, "decoded=$decodedCount frames")
        }
        if (totalPairs > 3 && lowDetailFrames > totalPairs * 0.65) {
            throw MobileException.Failed("Too little visual detail to stabilize cleanly.")
        }

        // Accumulate camera trajectory
        val cumX = DoubleArray(n)
        val cumY = DoubleArray(n)
        val cumA = DoubleArray(n)
        for (i in 1 until n) {
            // Note: dxs/dys are pixel motion of background pixels; camera moved opposite
            cumX[i] = cumX[i - 1] + dxs[i]
            cumY[i] = cumY[i - 1] + dys[i]
            cumA[i] = cumA[i - 1] + dRots[i]
        }

        val sigma = when (level) {
            1 -> 4.5
            2 -> 11.0
            else -> 24.0
        }
        val smX = gaussianSmooth(cumX, sigma)
        val smY = gaussianSmooth(cumY, sigma)
        val smA = gaussianSmooth(cumA, sigma)

        val corrDxFrac = FloatArray(n)
        val corrDyFrac = FloatArray(n)
        val corrRotDeg = FloatArray(n)

        val maxShiftFrac = when (level) {
            1 -> 0.04f
            2 -> 0.08f
            else -> 0.13f
        }
        val maxRotDeg = when (level) {
            1 -> 3.0f
            2 -> 6.0f
            else -> 10.0f
        }

        val halfW = aw * 0.5
        val halfH = ah * 0.5
        var neededZoom = 1.0f

        for (i in 0 until n) {
            val dx = ((smX[i] - cumX[i]) / aw).toFloat().coerceIn(-maxShiftFrac, maxShiftFrac)
            val dy = ((smY[i] - cumY[i]) / ah).toFloat().coerceIn(-maxShiftFrac, maxShiftFrac)
            val rDeg = Math.toDegrees(smA[i] - cumA[i]).toFloat().coerceIn(-maxRotDeg, maxRotDeg)
            corrDxFrac[i] = dx
            corrDyFrac[i] = dy
            corrRotDeg[i] = rDeg

            val rad = Math.toRadians(rDeg.toDouble())
            val cR = cos(rad)
            val sR = sin(rad)
            val txPx = dx * aw
            val tyPx = dy * ah
            var frameZoom = 1.0
            for (sx in -1..1 step 2) {
                for (sy in -1..1 step 2) {
                    val vx = sx * halfW - txPx
                    val vy = sy * halfH - tyPx
                    val ux = abs(vx * cR + vy * sR) / halfW
                    val uy = abs(-vx * sR + vy * cR) / halfH
                    frameZoom = max(frameZoom, max(ux, uy))
                }
            }
            if (frameZoom > neededZoom) neededZoom = frameZoom.toFloat()
        }

        val cropZoom = neededZoom.coerceIn(1.02f, 1.38f)
        // If frameZoom would exceed 1.38, scale offsets/rotations slightly so edges never leak
        if (neededZoom > 1.38f) {
            val damp = (0.38f / (neededZoom - 1f)).coerceIn(0.25f, 1f)
            for (i in 0 until n) {
                corrDxFrac[i] *= damp
                corrDyFrac[i] *= damp
                corrRotDeg[i] *= damp
            }
        }

        val clipId = clip.optString("id")
        val sidecarName = "stab-$clipId.bin"
        val file = File(analysisDir(projectFolder), sidecarName)
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { dos ->
            dos.writeInt(STAB_MAGIC)
            dos.writeInt(1)
            dos.writeUTF(sig)
            dos.writeInt(level)
            dos.writeUTF(mode)
            dos.writeFloat(cropZoom)
            dos.writeInt(n)
            for (i in 0 until n) {
                dos.writeLong(times[i])
                dos.writeFloat(corrDxFrac[i])
                dos.writeFloat(corrDyFrac[i])
                dos.writeFloat(corrRotDeg[i])
            }
        }
        val stabData = StabData(sig, level, mode, cropZoom, times.toArray(), corrDxFrac, corrDyFrac, corrRotDeg)
        stabCache.put("${file.absolutePath}|${file.lastModified()}", stabData)

        return JSONObject()
            .put("level", level)
            .put("mode", mode)
            .put("cropZoom", cropZoom.toDouble())
            .put("bypass", false)
            .put("sidecar", sidecarName)
            .put("sig", sig)
    }

    // ─────────────────────────────── OBJECT TRACKING ───────────────────────────────

    fun trackObject(
        state: TimelineState,
        targetClip: JSONObject,
        anchorTimelineUs: Long,
        spanStartSec: Double,
        spanDurSec: Double,
        boxCx: Double,
        boxCy: Double,
        boxW: Double,
        boxH: Double,
        trackId: String,
        cancelFlag: AtomicBoolean,
        mode: String = TrackModes.POS_SCALE_ROT,
        anchorQuad: FloatArray? = null,
        pauseFlag: AtomicBoolean? = null,
        retrackFromFrac: Float? = null,
        onLiveBox: ((LiveTrackBox) -> Unit)? = null,
        onProgress: (Float) -> Unit,
    ): TrackResultInfo {
        val media = state.findMedia(targetClip.optString("mediaId"))
            ?: throw MobileException.Failed("No video under playhead to track.")
        val rawPath = media.optString("path")
        if (rawPath.isBlank() || !File(rawPath).isFile) throw MobileException.Failed("Source media is missing.")
        val mediaDurSec = media.optDouble("duration", 0.0)
        val kind = state.clipKindOf(targetClip)
        val fw = state.timeline().optJSONObject("video")?.optDouble("width", 1080.0)?.coerceAtLeast(2.0) ?: 1080.0
        val fh = state.timeline().optJSONObject("video")?.optDouble("height", 1920.0)?.coerceAtLeast(2.0) ?: 1920.0

        val tcStart = targetClip.optDouble("start", 0.0)
        val tcDur = targetClip.optDouble("duration", 1.0).coerceAtLeast(0.01)
        val anchorSec = usToSec(anchorTimelineUs).coerceIn(spanStartSec, spanStartSec + spanDurSec)
        val anchorFrac = ((anchorSec - spanStartSec) / spanDurSec.coerceAtLeast(0.01)).toFloat().coerceIn(0f, 1f)
        val trackSig = "${ClipTiming.timingSignature(targetClip)}|${mode}|${spanStartSec.roundToInt()}|${spanDurSec.roundToInt()}"

        // If target clip is a still image, trivial constant track
        if (kind == "image") {
            val hId = FloatArray(9).apply { this[0] = 1f; this[4] = 1f; this[8] = 1f }
            val hom = if (mode == TrackModes.PLANE) FloatArray(18) { hId[it % 9] } else null
            val data = TrackData(
                tFrac = floatArrayOf(0f, 1f),
                cx = floatArrayOf(boxCx.toFloat(), boxCx.toFloat()),
                cy = floatArrayOf(boxCy.toFloat(), boxCy.toFloat()),
                scale = floatArrayOf(1f, 1f),
                rotDeg = floatArrayOf(0f, 0f),
                confidence = floatArrayOf(1f, 1f),
                lost = booleanArrayOf(false, false),
                mode = mode,
                sourceSig = trackSig,
                homographies = hom,
            )
            saveTrack(state.folder, "track-$trackId.bin", data)
            onProgress(1f)
            return TrackResultInfo(trackId, -1f, 1f)
        }

        val mw = media.optDouble("width", fw).coerceAtLeast(1.0)
        val mh = media.optDouble("height", fh).coerceAtLeast(1.0)
        val fit = min(fw / mw, fh / mh)
        val stabData = loadStabilization(state.folder, targetClip)

        // Coordinate conversion following pipeline order:
        // source frame -> stabilization correction -> clip transform -> canvas
        fun clipGeomAt(tSec: Double, srcUs: Long): DoubleArray {
            val fClip = ((tSec - tcStart) / tcDur).coerceIn(0.0, 1.0)
            val s = TimelineState.evalKey(targetClip, "scale", fClip, targetClip.optDouble("scale", 1.0))
            val ox = TimelineState.evalKey(targetClip, "offsetX", fClip, targetClip.optDouble("offsetX", 0.0))
            val oy = TimelineState.evalKey(targetClip, "offsetY", fClip, targetClip.optDouble("offsetY", 0.0))
            val rot = TimelineState.evalKey(targetClip, "rotation", fClip, targetClip.optDouble("rotation", 0.0))
            val dw = (mw * fit * s) / fw
            val dh = (mh * fit * s) / fh
            val stab = stabData?.evaluate(srcUs)
            val sz = if (stabData?.mode == "crop") stabData.cropZoom.toDouble() else 1.0
            return doubleArrayOf(
                0.5 + ox, 0.5 + oy, dw, dh, rot,
                stab?.dxFrac?.toDouble() ?: 0.0, stab?.dyFrac?.toDouble() ?: 0.0, stab?.rotDeg?.toDouble() ?: 0.0, sz,
            )
        }

        fun videoToFrameAt(vx: Float, vy: Float, g: DoubleArray): Pair<Float, Float> {
            var lx = vx - 0.5
            var ly = vy - 0.5
            val sr = Math.toRadians(g[7])
            if (abs(sr) > 1e-5 || abs(g[5]) > 1e-5 || abs(g[6]) > 1e-5 || abs(g[8] - 1.0) > 1e-4) {
                val cs = cos(sr); val sn = sin(sr)
                val rx = lx * cs - ly * sn + g[5]
                val ry = lx * sn + ly * cs + g[6]
                lx = rx * g[8]
                ly = ry * g[8]
            }
            val px = lx * g[2]
            val py = ly * g[3]
            val cr = Math.toRadians(g[4])
            val cc = cos(cr); val ss = sin(cr)
            val fx = g[0] + px * cc - py * ss
            val fy = g[1] + px * ss + py * cc
            return fx.toFloat() to fy.toFloat()
        }

        fun frameToVideoAt(fx: Double, fy: Double, g: DoubleArray): Pair<Float, Float> {
            val dx = fx - g[0]
            val dy = fy - g[1]
            val cr = -Math.toRadians(g[4])
            val cc = cos(cr); val ss = sin(cr)
            val px = dx * cc - dy * ss
            val py = dx * ss + dy * cc
            var lx = px / g[2].coerceAtLeast(0.01)
            var ly = py / g[3].coerceAtLeast(0.01)
            val sz = g[8].coerceAtLeast(0.1)
            val sr = -Math.toRadians(g[7])
            if (abs(sr) > 1e-5 || abs(g[5]) > 1e-5 || abs(g[6]) > 1e-5 || abs(sz - 1.0) > 1e-4) {
                val rx = lx / sz - g[5]
                val ry = ly / sz - g[6]
                val cs = cos(sr); val sn = sin(sr)
                lx = rx * cs - ry * sn
                ly = rx * sn + ry * cs
            }
            return (lx + 0.5).toFloat().coerceIn(0.02f, 0.98f) to (ly + 0.5).toFloat().coerceIn(0.02f, 0.98f)
        }

        val clipSrc0 = ClipTiming.sourceTimeUs(targetClip, (spanStartSec - tcStart).coerceAtLeast(0.0), mediaDurSec)
        val clipSrc1 = ClipTiming.sourceTimeUs(targetClip, (spanStartSec + spanDurSec - tcStart).coerceAtLeast(0.0), mediaDurSec)
        val anchorSrcUs = ClipTiming.sourceTimeUs(targetClip, (anchorSec - tcStart).coerceAtLeast(0.0), mediaDurSec)
        val gAnchor = clipGeomAt(anchorSec, anchorSrcUs)
        val (vCx0, vCy0) = frameToVideoAt(boxCx, boxCy, gAnchor)
        val vBw0 = (boxW / gAnchor[2].coerceAtLeast(0.05)).toFloat().coerceIn(0.04f, 0.72f)
        val vBh0 = (boxH / gAnchor[3].coerceAtLeast(0.05)).toFloat().coerceIn(0.04f, 0.72f)

        val minSrcUs = min(min(clipSrc0, clipSrc1), anchorSrcUs)
        val maxSrcUs = max(max(clipSrc0, clipSrc1), anchorSrcUs).coerceAtLeast(minSrcUs + 40_000L)

        // Decode source span into compact Y8 frames at ANALYSIS_WIDTH (~20 fps)
        val stepUs = 50_000L
        var aw = 0
        var ah = 0
        val srcTimes = LongArrayList(256)
        val grayFrames = ArrayList<ByteArray>(256)

        val analysisPath = ProxyManager.resolveAnalysisPath(state.folder, rawPath)
        VideoFrameSource.streamLuminance(
            path = analysisPath,
            fromUs = minSrcUs,
            toUs = maxSrcUs,
            targetWidth = ANALYSIS_WIDTH,
            stepUs = stepUs,
            cancelFlag = cancelFlag,
        ) { ptsUs, w, h, grayF ->
            while (pauseFlag?.get() == true && !cancelFlag.get()) {
                Thread.sleep(60)
            }
            if (aw == 0) { aw = w; ah = h }
            val b = ByteArray(w * h)
            for (i in b.indices) b[i] = grayF[i].toInt().coerceIn(0, 255).toByte()
            srcTimes.add(ptsUs)
            grayFrames.add(b)
            val p = ((ptsUs - minSrcUs).toFloat() / (maxSrcUs - minSrcUs).coerceAtLeast(1L)).coerceIn(0f, 0.55f)
            onProgress(p)
        }

        if (cancelFlag.get()) throw MobileException.Failed("Cancelled")
        if (grayFrames.isEmpty() || aw == 0 || ah == 0) {
            throw DecodeException(DecodeFailureReason.EMPTY_STREAM, "no frames in track span")
        }

        fun frameIndexAtSrc(targetSrcUs: Long): Int {
            var best = 0
            var bestD = Long.MAX_VALUE
            for (i in 0 until srcTimes.size) {
                val d = abs(srcTimes[i] - targetSrcUs)
                if (d < bestD) { bestD = d; best = i }
            }
            return best
        }

        // Sample timeline timestamps evenly over [spanStartSec .. spanStartSec + spanDurSec]
        val sampleCount = max(2, ((spanDurSec / 0.045) + 1).toInt().coerceIn(2, 600))
        val anchorSampleIdx = (anchorFrac * (sampleCount - 1)).roundToInt().coerceIn(0, sampleCount - 1)
        val tFracs = FloatArray(sampleCount) { it.toFloat() / (sampleCount - 1) }
        val srcUsList = LongArray(sampleCount) { i ->
            val tSec = spanStartSec + tFracs[i] * spanDurSec
            ClipTiming.sourceTimeUs(targetClip, (tSec - tcStart).coerceAtLeast(0.0), mediaDurSec)
        }
        val srcIndices = IntArray(sampleCount) { i -> frameIndexAtSrc(srcUsList[i]) }

        val outCx = FloatArray(sampleCount)
        val outCy = FloatArray(sampleCount)
        val outScale = FloatArray(sampleCount) { 1f }
        val outRot = FloatArray(sampleCount)
        val outConf = FloatArray(sampleCount) { 1f }
        val outLost = BooleanArray(sampleCount)
        val outH = if (mode == TrackModes.PLANE) FloatArray(sampleCount * 9) else null

        val anchorFrameQuadX = DoubleArray(4)
        val anchorFrameQuadY = DoubleArray(4)
        val anchorVidQuadX = FloatArray(4)
        val anchorVidQuadY = FloatArray(4)
        if (anchorQuad != null && anchorQuad.size >= 8) {
            for (k in 0 until 4) {
                anchorFrameQuadX[k] = anchorQuad[k * 2].toDouble()
                anchorFrameQuadY[k] = anchorQuad[k * 2 + 1].toDouble()
                val (vx, vy) = frameToVideoAt(anchorFrameQuadX[k], anchorFrameQuadY[k], gAnchor)
                anchorVidQuadX[k] = vx * aw
                anchorVidQuadY[k] = vy * ah
            }
        } else {
            val fx0 = (boxCx - boxW * 0.5); val fx1 = (boxCx + boxW * 0.5)
            val fy0 = (boxCy - boxH * 0.5); val fy1 = (boxCy + boxH * 0.5)
            anchorFrameQuadX[0] = fx0; anchorFrameQuadY[0] = fy0
            anchorFrameQuadX[1] = fx1; anchorFrameQuadY[1] = fy0
            anchorFrameQuadX[2] = fx1; anchorFrameQuadY[2] = fy1
            anchorFrameQuadX[3] = fx0; anchorFrameQuadY[3] = fy1
            for (k in 0 until 4) {
                val (vx, vy) = frameToVideoAt(anchorFrameQuadX[k], anchorFrameQuadY[k], gAnchor)
                anchorVidQuadX[k] = vx * aw
                anchorVidQuadY[k] = vy * ah
            }
        }

        val (afx, afy) = videoToFrameAt(vCx0, vCy0, gAnchor)
        outCx[anchorSampleIdx] = afx
        outCy[anchorSampleIdx] = afy
        if (outH != null) {
            val b = anchorSampleIdx * 9
            outH[b] = 1f; outH[b + 4] = 1f; outH[b + 8] = 1f
        }

        val tmpF = FloatArray(aw * ah)
        fun loadInto(idx: Int, pyr: GrayPyramid) {
            pyr.buildFromBytes(grayFrames[idx], tmpF)
        }

        // Convert anchor luminance once for clean ZNCC template extraction
        val anchorGrayF = FloatArray(aw * ah)
        run {
            val b = grayFrames[srcIndices[anchorSampleIdx]]
            for (i in b.indices) anchorGrayF[i] = (b[i].toInt() and 0xFF).toFloat()
        }
        val currGrayF = FloatArray(aw * ah)
        val tplR = 11
        val anchorTemplate = TrackingMath.extractTemplate(anchorGrayF, aw, ah, vCx0 * aw, vCy0 * ah, tplR)

        fun writeSampleHomography(sampleIdx: Int, vqx: FloatArray, vqy: FloatArray, g: DoubleArray): FloatArray? {
            if (outH == null) return null
            val fx = DoubleArray(4)
            val fy = DoubleArray(4)
            val quadOut = FloatArray(8)
            for (k in 0 until 4) {
                val (px, py) = videoToFrameAt(vqx[k] / aw, vqy[k] / ah, g)
                fx[k] = px.toDouble()
                fy[k] = py.toDouble()
                quadOut[k * 2] = px
                quadOut[k * 2 + 1] = py
            }
            val hMat = TrackingMath.solveHomographyNPoints(anchorFrameQuadX, anchorFrameQuadY, fx, fy, 4)
                ?: TrackingMath.identity3x3()
            val base = sampleIdx * 9
            for (k in 0 until 9) outH[base + k] = hMat[k].toFloat()
            return quadOut
        }

        fun runDirection(dir: Int, progBase: Float, progSpan: Float) {
            var prevPyr = GrayPyramid(aw, ah, 4)
            var currPyr = GrayPyramid(aw, ah, 4)
            loadInto(srcIndices[anchorSampleIdx], prevPyr)

            var curCx = vCx0 * aw
            var curCy = vCy0 * ah
            var curScale = 1.0f
            var curRot = 0.0f
            var curBw = vBw0 * aw
            var curBh = vBh0 * ah
            val curQuadX = anchorVidQuadX.copyOf()
            val curQuadY = anchorVidQuadY.copyOf()
            val kalman = Kalman2D(curCx, curCy)
            var occlusionSteps = 0
            var lost = false

            val ptsX = FloatArray(80)
            val ptsY = FloatArray(80)
            val nxtX = FloatArray(80)
            val nxtY = FloatArray(80)
            val okPts = BooleanArray(80)

            fun seedAtBox(): Int = TrackingMath.detectBoxShiTomasiCorners(
                prevPyr.levels[0],
                aw,
                ah,
                curCx - curBw * 0.48f,
                curCy - curBh * 0.48f,
                curCx + curBw * 0.48f,
                curCy + curBh * 0.48f,
                ptsX,
                ptsY,
                maxCorners = 80,
                minDist = 5,
            )

            var nPts = seedAtBox()
            var stepsSinceReseed = 0

            var s = anchorSampleIdx + dir
            var stepsDone = 0
            val totalSteps = if (dir > 0) (sampleCount - 1 - anchorSampleIdx) else anchorSampleIdx
            while (s in 0 until sampleCount) {
                while (pauseFlag?.get() == true && !cancelFlag.get()) {
                    Thread.sleep(60)
                }
                if (cancelFlag.get()) throw MobileException.Failed("Cancelled")
                stepsDone++

                val srcI = srcIndices[s]
                val prevSrcI = srcIndices[s - dir]
                val tSec = spanStartSec + tFracs[s] * spanDurSec
                val gSample = clipGeomAt(tSec, srcUsList[s])

                if (srcI == prevSrcI) {
                    val (fx, fy) = videoToFrameAt(curCx / aw, curCy / ah, gSample)
                    outCx[s] = fx; outCy[s] = fy
                    outScale[s] = curScale; outRot[s] = curRot
                    outConf[s] = if (lost) 0f else outConf[s - dir]
                    outLost[s] = lost
                    writeSampleHomography(s, curQuadX, curQuadY, gSample)
                    s += dir
                    continue
                }

                val bBytes = grayFrames[srcI]
                for (i in bBytes.indices) currGrayF[i] = (bBytes[i].toInt() and 0xFF).toFloat()
                currPyr.build(currGrayF)

                kalman.predict(1f)
                val predDx = kalman.x - curCx
                val predDy = kalman.y - curCy

                var trackedThisStep = false
                if (!lost) {
                    if (nPts < 16 || stepsSinceReseed >= 6) {
                        val reseeded = seedAtBox()
                        if (reseeded >= 8) {
                            nPts = reseeded
                            stepsSinceReseed = 0
                        }
                    }
                    TrackingMath.trackPointsLK(
                        prevPyr, currPyr, nPts, ptsX, ptsY, nxtX, nxtY, okPts,
                        initDx = predDx, initDy = predDy, maxFbErr = 2.0f,
                    )
                    val fitRes = TrackingMath.fitMotion(mode, ptsX, ptsY, nxtX, nxtY, okPts, nPts, curCx, curCy)
                    if (fitRes != null && fitRes.inliers >= 4) {
                        val candCx = (curCx + fitRes.dx).coerceIn(6f, aw - 6f)
                        val candCy = (curCy + fitRes.dy).coerceIn(6f, ah - 6f)
                        val tplSim = TrackingMath.templateScore(currGrayF, aw, ah, candCx, candCy, anchorTemplate, tplR)
                        if (tplSim >= 0.25f || fitRes.inliers >= 9) {
                            trackedThisStep = true
                            occlusionSteps = 0
                            kalman.update(candCx, candCy, (0.4f + 0.6f * max(0f, tplSim)).coerceIn(0.2f, 1f))
                            curCx = kalman.x.coerceIn(6f, aw - 6f)
                            curCy = kalman.y.coerceIn(6f, ah - 6f)
                            curScale = (curScale * fitRes.scale).coerceIn(0.35f, 2.8f)
                            curRot = (curRot + fitRes.rotDeg).coerceIn(-160f, 160f)
                            curBw = (vBw0 * aw * curScale).coerceIn(10f, aw * 0.85f)
                            curBh = (vBh0 * ah * curScale).coerceIn(10f, ah * 0.85f)

                            val stepH = fitRes.homography
                            if (stepH != null) {
                                val nextQx = FloatArray(4)
                                val nextQy = FloatArray(4)
                                var quadOk = true
                                for (k in 0 until 4) {
                                    val (qx, qy) = TrackingMath.transformPoint(stepH, curQuadX[k].toDouble(), curQuadY[k].toDouble())
                                    if (!qx.isFinite() || !qy.isFinite() || qx < -aw * 0.5 || qx > aw * 1.5 || qy < -ah * 0.5 || qy > ah * 1.5) {
                                        quadOk = false; break
                                    }
                                    nextQx[k] = qx.toFloat(); nextQy[k] = qy.toFloat()
                                }
                                if (quadOk) {
                                    nextQx.copyInto(curQuadX); nextQy.copyInto(curQuadY)
                                } else {
                                    shiftScaleRotateQuad(curQuadX, curQuadY, fitRes.dx, fitRes.dy, fitRes.scale, fitRes.rotDeg, candCx, candCy)
                                }
                            } else {
                                shiftScaleRotateQuad(curQuadX, curQuadY, fitRes.dx, fitRes.dy, fitRes.scale, fitRes.rotDeg, candCx, candCy)
                            }

                            var kept = 0
                            for (k in 0 until nPts) {
                                if (okPts[k]) {
                                    ptsX[kept] = nxtX[k]
                                    ptsY[kept] = nxtY[k]
                                    kept++
                                }
                            }
                            nPts = kept
                            stepsSinceReseed++
                            val inlierScore = (fitRes.inliers / 22f).coerceIn(0f, 1f)
                            val tplNorm = ((tplSim + 0.1f) / 1.1f).coerceIn(0f, 1f)
                            outConf[s] = (0.55f * inlierScore + 0.45f * tplNorm).coerceIn(0.15f, 1f)
                        }
                    }
                }

                if (!trackedThisStep) {
                    occlusionSteps++
                    val searchR = kalman.suggestedSearchRadius(
                        minR = max(14f, min(curBw, curBh) * 0.35f),
                        maxR = max(36f, max(curBw, curBh) * 0.9f),
                    ).roundToInt()
                    val rec = TrackingMath.znccSearchWindow(
                        currGrayF, aw, ah,
                        kalman.x.coerceIn(12f, aw - 12f),
                        kalman.y.coerceIn(12f, ah - 12f),
                        searchR, anchorTemplate, tplR,
                    )
                    if (rec.score >= 0.58f) {
                        val dx = rec.cx - curCx
                        val dy = rec.cy - curCy
                        curCx = rec.cx
                        curCy = rec.cy
                        kalman.reset(curCx, curCy)
                        shiftScaleRotateQuad(curQuadX, curQuadY, dx, dy, 1f, 0f, curCx, curCy)
                        lost = false
                        occlusionSteps = 0
                        outConf[s] = (rec.score * 0.85f).coerceIn(0.3f, 0.9f)
                        nPts = TrackingMath.detectBoxShiTomasiCorners(
                            currPyr.levels[0], aw, ah,
                            curCx - curBw * 0.48f, curCy - curBh * 0.48f,
                            curCx + curBw * 0.48f, curCy + curBh * 0.48f,
                            ptsX, ptsY, maxCorners = 80, minDist = 5,
                        )
                        stepsSinceReseed = 0
                    } else if (occlusionSteps <= 3 && !lost) {
                        // Kalman occlusion bridging: coast predicted trajectory with decaying confidence
                        val dx = (kalman.x - curCx).coerceIn(-24f, 24f)
                        val dy = (kalman.y - curCy).coerceIn(-24f, 24f)
                        curCx = (curCx + dx).coerceIn(6f, aw - 6f)
                        curCy = (curCy + dy).coerceIn(6f, ah - 6f)
                        shiftScaleRotateQuad(curQuadX, curQuadY, dx, dy, 1f, 0f, curCx, curCy)
                        outConf[s] = (0.45f * (1f - occlusionSteps * 0.25f)).coerceAtLeast(0.12f)
                    } else {
                        lost = true
                        outConf[s] = 0f
                    }
                }

                val (fx, fy) = videoToFrameAt(curCx / aw, curCy / ah, gSample)
                outCx[s] = fx
                outCy[s] = fy
                outScale[s] = curScale
                outRot[s] = curRot
                outLost[s] = lost
                val qFrame = writeSampleHomography(s, curQuadX, curQuadY, gSample)

                if (onLiveBox != null && (stepsDone % 2 == 0 || lost)) {
                    onLiveBox(
                        LiveTrackBox(
                            cx = fx,
                            cy = fy,
                            bw = (curBw / aw * gSample[2].toFloat()).coerceIn(0.04f, 0.9f),
                            bh = (curBh / ah * gSample[3].toFloat()).coerceIn(0.04f, 0.9f),
                            rotDeg = curRot,
                            quad = qFrame,
                            frac = tFracs[s],
                            confidence = outConf[s],
                            lost = lost,
                        ),
                    )
                }

                val tmp = prevPyr; prevPyr = currPyr; currPyr = tmp
                if (totalSteps > 0 && stepsDone % 2 == 0) {
                    onProgress(progBase + (stepsDone.toFloat() / totalSteps) * progSpan)
                }
                s += dir
            }
        }

        val existing = if (retrackFromFrac != null) loadTrack(state.folder, "track-$trackId.bin") else null
        val preserveBackward = existing != null &&
            existing.tFrac.size == sampleCount &&
            existing.mode == mode &&
            anchorSampleIdx > 0
        if (preserveBackward && existing != null) {
            for (i in 0 until anchorSampleIdx) {
                outCx[i] = existing.cx[i]
                outCy[i] = existing.cy[i]
                outScale[i] = existing.scale[i]
                outRot[i] = existing.rotDeg[i]
                outConf[i] = existing.confidence[i]
                outLost[i] = existing.lost[i]
                if (outH != null && existing.homographies != null && existing.homographies.size >= (i + 1) * 9) {
                    val b = i * 9
                    for (k in 0 until 9) outH[b + k] = existing.homographies[b + k]
                }
            }
            runDirection(+1, 0.55f, 0.43f)
        } else {
            runDirection(+1, 0.55f, 0.25f)
            runDirection(-1, 0.80f, 0.18f)
        }

        var firstLost = -1f
        var minConf = 1f
        for (i in 0 until sampleCount) {
            if (outConf[i] < minConf) minConf = outConf[i]
            if (firstLost < 0f && outLost[i]) firstLost = tFracs[i]
        }

        val trackData = TrackData(
            tFrac = tFracs,
            cx = outCx,
            cy = outCy,
            scale = outScale,
            rotDeg = outRot,
            confidence = outConf,
            lost = outLost,
            mode = mode,
            sourceSig = trackSig,
            homographies = outH,
        )
        saveTrack(state.folder, "track-$trackId.bin", trackData)
        onProgress(1f)
        return TrackResultInfo(trackId, firstLost, minConf)
    }

    private fun shiftScaleRotateQuad(
        qx: FloatArray,
        qy: FloatArray,
        dx: Float,
        dy: Float,
        scale: Float,
        rotDeg: Float,
        pivotX: Float,
        pivotY: Float,
    ) {
        val rad = Math.toRadians(rotDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        for (k in 0 until 4) {
            val ux = (qx[k] - pivotX) * scale
            val uy = (qy[k] - pivotY) * scale
            qx[k] = pivotX + dx + ux * c - uy * s
            qy[k] = pivotY + dy + ux * s + uy * c
        }
    }

    // ─────────────────────────────── STABILIZATION HELPERS ───────────────────────────────

    private fun detectCorners(
        gray: FloatArray,
        w: Int,
        h: Int,
        outX: FloatArray,
        outY: FloatArray,
        maxCorners: Int,
        minDist: Int,
    ): Int {
        val margin = 8
        if (w <= margin * 2 + 4 || h <= margin * 2 + 4) return 0
        val scores = FloatArray(w * h)
        var maxScore = 0f
        for (y in margin until h - margin step 2) {
            val row = y * w
            for (x in margin until w - margin step 2) {
                var ixx = 0f; var iyy = 0f; var ixy = 0f
                for (ky in -1..1) {
                    val kr = (y + ky) * w
                    for (kx in -1..1) {
                        val idx = kr + x + kx
                        val gx = 0.5f * (gray[idx + 1] - gray[idx - 1])
                        val gy = 0.5f * (gray[idx + w] - gray[idx - w])
                        ixx += gx * gx
                        iyy += gy * gy
                        ixy += gx * gy
                    }
                }
                val trace = ixx + iyy
                val disc = sqrt(max(0f, (ixx - iyy) * (ixx - iyy) + 4f * ixy * ixy))
                val lambdaMin = 0.5f * (trace - disc)
                if (lambdaMin > 900f) {
                    scores[row + x] = lambdaMin
                    if (lambdaMin > maxScore) maxScore = lambdaMin
                }
            }
        }
        if (maxScore <= 900f) return 0
        val thresh = maxScore * 0.08f
        val candIdx = IntArray(w * h / 4)
        var nCand = 0
        for (y in margin until h - margin step 2) {
            val row = y * w
            for (x in margin until w - margin step 2) {
                if (scores[row + x] > thresh) candIdx[nCand++] = row + x
            }
        }
        if (nCand == 0) return 0
        // Simple partial selection of top corners honoring minDist
        val minDist2 = (minDist * minDist).toFloat()
        var picked = 0
        val used = BooleanArray(nCand)
        while (picked < maxCorners) {
            var bestK = -1
            var bestVal = 0f
            for (k in 0 until nCand) {
                if (used[k]) continue
                val s = scores[candIdx[k]]
                if (s > bestVal) { bestVal = s; bestK = k }
            }
            if (bestK < 0) break
            used[bestK] = true
            val pIdx = candIdx[bestK]
            val px = (pIdx % w).toFloat()
            val py = (pIdx / w).toFloat()
            var tooClose = false
            for (j in 0 until picked) {
                val dx = px - outX[j]
                val dy = py - outY[j]
                if (dx * dx + dy * dy < minDist2) { tooClose = true; break }
            }
            if (!tooClose) {
                outX[picked] = px
                outY[picked] = py
                picked++
            }
        }
        return picked
    }

    private fun sampleBilinear(img: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val x0 = x.toInt().coerceIn(0, w - 2)
        val y0 = y.toInt().coerceIn(0, h - 2)
        val fx = (x - x0).coerceIn(0f, 1f)
        val fy = (y - y0).coerceIn(0f, 1f)
        val r0 = y0 * w + x0
        val r1 = r0 + w
        val a = img[r0] + (img[r0 + 1] - img[r0]) * fx
        val b = img[r1] + (img[r1 + 1] - img[r1]) * fx
        return a + (b - a) * fy
    }

    private fun lkSingleDir(
        pyrA: GrayPyramid,
        pyrB: GrayPyramid,
        px: Float,
        py: Float,
        initDx: Float,
        initDy: Float,
    ): Long {
        var dx = initDx / (1 shl (pyrA.count - 1))
        var dy = initDy / (1 shl (pyrA.count - 1))
        val winR = 4
        var valid = true
        for (lvl in pyrA.count - 1 downTo 0) {
            val w = pyrA.widths[lvl]
            val h = pyrA.heights[lvl]
            val a = pyrA.levels[lvl]
            val b = pyrB.levels[lvl]
            val scale = 1f / (1 shl lvl)
            val lx = px * scale
            val ly = py * scale
            if (lx < winR + 2 || ly < winR + 2 || lx > w - winR - 3 || ly > h - winR - 3) {
                valid = false
                break
            }
            var gxx = 0f; var gxy = 0f; var gyy = 0f
            val ixPatch = FloatArray(81)
            val iyPatch = FloatArray(81)
            val tPatch = FloatArray(81)
            var p = 0
            for (ky in -winR..winR) {
                for (kx in -winR..winR) {
                    val sx = lx + kx
                    val sy = ly + ky
                    val tVal = sampleBilinear(a, w, h, sx, sy)
                    val gx = 0.5f * (sampleBilinear(a, w, h, sx + 1f, sy) - sampleBilinear(a, w, h, sx - 1f, sy))
                    val gy = 0.5f * (sampleBilinear(a, w, h, sx, sy + 1f) - sampleBilinear(a, w, h, sx, sy - 1f))
                    tPatch[p] = tVal
                    ixPatch[p] = gx
                    iyPatch[p] = gy
                    gxx += gx * gx
                    gxy += gx * gy
                    gyy += gy * gy
                    p++
                }
            }
            val det = gxx * gyy - gxy * gxy
            if (det < 1e-2f) { valid = false; break }
            val invDet = 1f / det
            for (iter in 0 until 5) {
                val cx = lx + dx
                val cy = ly + dy
                if (cx < winR + 1 || cy < winR + 1 || cx > w - winR - 2 || cy > h - winR - 2) {
                    valid = false
                    break
                }
                var bx = 0f; var by = 0f
                p = 0
                for (ky in -winR..winR) {
                    for (kx in -winR..winR) {
                        val diff = tPatch[p] - sampleBilinear(b, w, h, cx + kx, cy + ky)
                        bx += diff * ixPatch[p]
                        by += diff * iyPatch[p]
                        p++
                    }
                }
                val ux = (gyy * bx - gxy * by) * invDet
                val uy = (gxx * by - gxy * bx) * invDet
                dx += ux
                dy += uy
                if (ux * ux + uy * uy < 0.002f) break
            }
            if (!valid) break
            if (lvl > 0) { dx *= 2f; dy *= 2f }
        }
        return if (!valid) Long.MIN_VALUE else packTwoFloats(dx, dy)
    }

    private fun packTwoFloats(a: Float, b: Float): Long =
        (a.toRawBits().toLong() shl 32) or (b.toRawBits().toLong() and 0xFFFFFFFFL)

    private fun unpackA(v: Long): Float = Float.fromBits((v ushr 32).toInt())
    private fun unpackB(v: Long): Float = Float.fromBits((v and 0xFFFFFFFFL).toInt())

    private fun trackPointsLK(
        pyrPrev: GrayPyramid,
        pyrCurr: GrayPyramid,
        count: Int,
        ptsX: FloatArray,
        ptsY: FloatArray,
        outX: FloatArray,
        outY: FloatArray,
        status: BooleanArray,
        maxFbErr: Float = 1.8f,
    ) {
        val fbErr2 = maxFbErr * maxFbErr
        for (i in 0 until count) {
            val px = ptsX[i]
            val py = ptsY[i]
            val fwd = lkSingleDir(pyrPrev, pyrCurr, px, py, 0f, 0f)
            if (fwd == Long.MIN_VALUE) {
                status[i] = false
                continue
            }
            val dx = unpackA(fwd)
            val dy = unpackB(fwd)
            val nx = px + dx
            val ny = py + dy
            val bwd = lkSingleDir(pyrCurr, pyrPrev, nx, ny, -dx, -dy)
            if (bwd == Long.MIN_VALUE) {
                status[i] = false
                continue
            }
            val bx = nx + unpackA(bwd)
            val by = ny + unpackB(bwd)
            val ex = bx - px
            val ey = by - py
            if (ex * ex + ey * ey <= fbErr2) {
                outX[i] = nx
                outY[i] = ny
                status[i] = true
            } else {
                status[i] = false
            }
        }
    }

    private data class SimTransform(val tx: Double, val ty: Double, val rotRad: Double, val scale: Double, val inliers: Int)

    private fun fitSimilarityRansac(
        px: FloatArray,
        py: FloatArray,
        qx: FloatArray,
        qy: FloatArray,
        status: BooleanArray,
        count: Int,
        w: Int,
        h: Int,
    ): SimTransform? {
        val valid = IntArray(count)
        var nv = 0
        for (i in 0 until count) if (status[i]) valid[nv++] = i
        if (nv < 4) return null

        var bestInliers = 0
        var bestA = 1.0; var bestB = 0.0; var bestTx = 0.0; var bestTy = 0.0
        val thresh2 = 3.24 // 1.8^2 px

        var seed = 0x51A817E
        val trials = min(48, nv * (nv - 1) / 2)
        for (t in 0 until trials) {
            seed = seed * 1103515245 + 12345
            val i0 = valid[abs(seed) % nv]
            seed = seed * 1103515245 + 12345
            val i1 = valid[abs(seed) % nv]
            if (i0 == i1) continue
            val dpx = (px[i1] - px[i0]).toDouble()
            val dpy = (py[i1] - py[i0]).toDouble()
            val denom = dpx * dpx + dpy * dpy
            if (denom < 144.0) continue
            val dqx = (qx[i1] - qx[i0]).toDouble()
            val dqy = (qy[i1] - qy[i0]).toDouble()
            val a = (dpx * dqx + dpy * dqy) / denom
            val b = (dpx * dqy - dpy * dqx) / denom
            val s2 = a * a + b * b
            if (s2 < 0.85 * 0.85 || s2 > 1.15 * 1.15) continue
            val tx = qx[i0] - (a * px[i0] - b * py[i0])
            val ty = qy[i0] - (b * px[i0] + a * py[i0])

            var inliers = 0
            for (k in 0 until nv) {
                val idx = valid[k]
                val ex = (a * px[idx] - b * py[idx] + tx) - qx[idx]
                val ey = (b * px[idx] + a * py[idx] + ty) - qy[idx]
                if (ex * ex + ey * ey <= thresh2) inliers++
            }
            if (inliers > bestInliers) {
                bestInliers = inliers
                bestA = a; bestB = b; bestTx = tx; bestTy = ty
            }
        }
        if (bestInliers < 4) return null

        // Refit over all inliers around frame center to minimize rotation-translation coupling
        val cx = w * 0.5
        val cy = h * 0.5
        var sX = 0.0; var sY = 0.0; var sQx = 0.0; var sQy = 0.0
        var nIn = 0
        for (k in 0 until nv) {
            val idx = valid[k]
            val ex = (bestA * px[idx] - bestB * py[idx] + bestTx) - qx[idx]
            val ey = (bestB * px[idx] + bestA * py[idx] + bestTy) - qy[idx]
            if (ex * ex + ey * ey <= thresh2) {
                sX += px[idx] - cx
                sY += py[idx] - cy
                sQx += qx[idx] - cx
                sQy += qy[idx] - cy
                nIn++
            }
        }
        if (nIn < 4) return null
        val mx = sX / nIn; val my = sY / nIn
        val mqx = sQx / nIn; val mqy = sQy / nIn
        var numA = 0.0; var numB = 0.0; var den = 0.0
        for (k in 0 until nv) {
            val idx = valid[k]
            val ex = (bestA * px[idx] - bestB * py[idx] + bestTx) - qx[idx]
            val ey = (bestB * px[idx] + bestA * py[idx] + bestTy) - qy[idx]
            if (ex * ex + ey * ey <= thresh2) {
                val ux = (px[idx] - cx) - mx
                val uy = (py[idx] - cy) - my
                val vx = (qx[idx] - cx) - mqx
                val vy = (qy[idx] - cy) - mqy
                numA += ux * vx + uy * vy
                numB += ux * vy - uy * vx
                den += ux * ux + uy * uy
            }
        }
        if (den < 1e-4) return null
        val a = numA / den
        val b = numB / den
        val txCenter = mqx - (a * mx - b * my)
        val tyCenter = mqy - (b * mx + a * my)
        val rot = atan2(b, a).coerceIn(-0.12, 0.12)
        val scale = hypot(a, b).coerceIn(0.97, 1.03)
        return SimTransform(
            tx = txCenter.coerceIn(-w * 0.25, w * 0.25),
            ty = tyCenter.coerceIn(-h * 0.25, h * 0.25),
            rotRad = rot,
            scale = scale,
            inliers = nIn,
        )
    }

    private data class BoxMotion(val dx: Float, val dy: Float, val scale: Float, val rotDeg: Float, val inliers: Int)

    private fun seedBoxPoints(
        cx: Float,
        cy: Float,
        bw: Float,
        bh: Float,
        w: Int,
        h: Int,
        outX: FloatArray,
        outY: FloatArray,
    ): Int {
        var idx = 0
        val hw = max(6f, bw * 0.42f)
        val hh = max(6f, bh * 0.42f)
        for (gy in -2..2) {
            for (gx in -2..2) {
                if (idx >= outX.size) break
                val x = (cx + gx * 0.45f * hw).coerceIn(6f, w - 7f)
                val y = (cy + gy * 0.45f * hh).coerceIn(6f, h - 7f)
                outX[idx] = x
                outY[idx] = y
                idx++
            }
        }
        return idx
    }

    private fun fitBoxMotion(
        px: FloatArray,
        py: FloatArray,
        qx: FloatArray,
        qy: FloatArray,
        status: BooleanArray,
        count: Int,
        cx: Float,
        cy: Float,
    ): BoxMotion? {
        val dxs = FloatArray(count)
        val dys = FloatArray(count)
        var nv = 0
        for (i in 0 until count) {
            if (status[i]) {
                dxs[nv] = qx[i] - px[i]
                dys[nv] = qy[i] - py[i]
                nv++
            }
        }
        if (nv < 4) return null
        // Median displacement robustly filters background bleed
        val sx = dxs.copyOf(nv).apply { sort() }
        val sy = dys.copyOf(nv).apply { sort() }
        val medDx = sx[nv / 2]
        val medDy = sy[nv / 2]

        var uxSum = 0.0; var uySum = 0.0; var vxSum = 0.0; var vySum = 0.0
        var numA = 0.0; var numB = 0.0; var den = 0.0
        var inliers = 0
        for (i in 0 until count) {
            if (!status[i]) continue
            val ex = (qx[i] - px[i]) - medDx
            val ey = (qy[i] - py[i]) - medDy
            if (ex * ex + ey * ey <= 25.0) {
                val ux = (px[i] - cx).toDouble()
                val uy = (py[i] - cy).toDouble()
                val vx = (qx[i] - (cx + medDx)).toDouble()
                val vy = (qy[i] - (cy + medDy)).toDouble()
                uxSum += ux; uySum += uy; vxSum += vx; vySum += vy
                numA += ux * vx + uy * vy
                numB += ux * vy - uy * vx
                den += ux * ux + uy * uy
                inliers++
            }
        }
        if (inliers < 4) return null
        val (scale, rotDeg) = if (den > 10.0) {
            val a = numA / den
            val b = numB / den
            hypot(a, b).toFloat().coerceIn(0.92f, 1.08f) to Math.toDegrees(atan2(b, a)).toFloat().coerceIn(-8f, 8f)
        } else 1f to 0f
        return BoxMotion(medDx, medDy, scale, rotDeg, inliers)
    }

    private fun extractPatch(gray: ByteArray, w: Int, h: Int, cx: Float, cy: Float, radius: Int): FloatArray {
        val side = radius * 2 + 1
        val out = FloatArray(side * side)
        var p = 0
        var sum = 0f
        val ix = cx.roundToInt()
        val iy = cy.roundToInt()
        for (dy in -radius..radius) {
            val yy = (iy + dy).coerceIn(0, h - 1) * w
            for (dx in -radius..radius) {
                val xx = (ix + dx).coerceIn(0, w - 1)
                val v = (gray[yy + xx].toInt() and 0xFF).toFloat()
                out[p++] = v
                sum += v
            }
        }
        val mean = sum / out.size
        var norm = 0f
        for (i in out.indices) {
            out[i] -= mean
            norm += out[i] * out[i]
        }
        val inv = if (norm > 1f) 1f / sqrt(norm) else 0f
        if (inv > 0f) for (i in out.indices) out[i] *= inv
        return out
    }

    private fun patchCorrelation(gray: ByteArray, w: Int, h: Int, cx: Float, cy: Float, ref: FloatArray, radius: Int): Float {
        var sum = 0f
        val n = ref.size
        val ix = cx.roundToInt()
        val iy = cy.roundToInt()
        val buf = FloatArray(n)
        var p = 0
        for (dy in -radius..radius) {
            val yy = (iy + dy).coerceIn(0, h - 1) * w
            for (dx in -radius..radius) {
                val xx = (ix + dx).coerceIn(0, w - 1)
                val v = (gray[yy + xx].toInt() and 0xFF).toFloat()
                buf[p++] = v
                sum += v
            }
        }
        val mean = sum / n
        var norm = 0f
        for (i in 0 until n) {
            buf[i] -= mean
            norm += buf[i] * buf[i]
        }
        if (norm < 1f) return 0f
        var dot = 0f
        for (i in 0 until n) dot += buf[i] * ref[i]
        return (dot / sqrt(norm)).coerceIn(-1f, 1f)
    }

    private fun gaussianSmooth(values: DoubleArray, sigma: Double): DoubleArray {
        val n = values.size
        val out = DoubleArray(n)
        val r = (sigma * 2.5).roundToInt().coerceIn(1, 60)
        val weights = DoubleArray(r * 2 + 1) { k ->
            val d = (k - r).toDouble()
            exp(-(d * d) / (2.0 * sigma * sigma))
        }
        for (i in 0 until n) {
            var num = 0.0
            var den = 0.0
            for (k in -r..r) {
                val j = (i + k).coerceIn(0, n - 1)
                val w = weights[k + r]
                num += values[j] * w
                den += w
            }
            out[i] = num / den
        }
        return out
    }

    private class LongArrayList(cap: Int) {
        private var arr = LongArray(cap)
        var size = 0; private set
        fun add(v: Long) {
            if (size == arr.size) arr = arr.copyOf(arr.size * 2)
            arr[size++] = v
        }
        operator fun get(i: Int) = arr[i]
        fun toArray() = arr.copyOf(size)
    }

    private class DoubleArrayList(cap: Int) {
        private var arr = DoubleArray(cap)
        var size = 0; private set
        fun add(v: Double) {
            if (size == arr.size) arr = arr.copyOf(arr.size * 2)
            arr[size++] = v
        }
        operator fun get(i: Int) = arr[i]
    }
}
