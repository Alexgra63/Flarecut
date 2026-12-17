package io.github.artcraftandroid.capcraft.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal object TrackModes {
    const val POS = "pos"
    const val POS_SCALE = "pos_scale"
    const val POS_SCALE_ROT = "pos_scale_rot"
    const val AFFINE = "affine"
    const val PLANE = "plane"
}

/** 2D Gaussian pyramid over primitive FloatArrays for fast pyramidal Lucas-Kanade optical flow. */
internal class GrayPyramid(val baseW: Int, val baseH: Int, val count: Int = 4) {
    val widths = IntArray(count) { (baseW shr it).coerceAtLeast(8) }
    val heights = IntArray(count) { (baseH shr it).coerceAtLeast(8) }
    val levels = Array(count) { lvl -> FloatArray(widths[lvl] * heights[lvl]) }

    fun build(src: FloatArray) {
        src.copyInto(levels[0], 0, 0, min(src.size, levels[0].size))
        for (l in 1 until count) {
            val pw = widths[l - 1]
            val ph = heights[l - 1]
            val prev = levels[l - 1]
            val w = widths[l]
            val h = heights[l]
            val dst = levels[l]
            for (y in 0 until h) {
                val sy = (y * 2).coerceAtMost(ph - 2)
                val r0 = sy * pw
                val r1 = (sy + 1) * pw
                val dOff = y * w
                for (x in 0 until w) {
                    val sx = (x * 2).coerceAtMost(pw - 2)
                    dst[dOff + x] = 0.25f * (prev[r0 + sx] + prev[r0 + sx + 1] + prev[r1 + sx] + prev[r1 + sx + 1])
                }
            }
        }
    }

    fun buildFromBytes(src: ByteArray, scratch: FloatArray) {
        val lim = min(src.size, scratch.size)
        for (i in 0 until lim) scratch[i] = (src[i].toInt() and 0xFF).toFloat()
        build(scratch)
    }
}

/** Constant-velocity 2D Kalman filter for predictive search & occlusion bridging. */
internal class Kalman2D(
    initX: Float,
    initY: Float,
    private val processNoisePos: Float = 0.8f,
    private val processNoiseVel: Float = 1.6f,
    private val measNoiseBase: Float = 2.0f,
) {
    var x = initX
        private set
    var y = initY
        private set
    var vx = 0f
        private set
    var vy = 0f
        private set

    private var pXX = 4f
    private var pXV = 0f
    private var pVV = 4f

    fun reset(nx: Float, ny: Float) {
        x = nx
        y = ny
        vx = 0f
        vy = 0f
        pXX = 4f
        pXV = 0f
        pVV = 4f
    }

    fun predict(dtSteps: Float = 1f) {
        x += vx * dtSteps
        y += vy * dtSteps
        val p00 = pXX + 2f * pXV * dtSteps + pVV * dtSteps * dtSteps + processNoisePos
        val p01 = pXV + pVV * dtSteps
        val p11 = pVV + processNoiseVel
        pXX = p00
        pXV = p01
        pVV = p11
    }

    fun update(measX: Float, measY: Float, confidence: Float) {
        val conf = confidence.coerceIn(0.15f, 1f)
        val r = measNoiseBase / conf
        val s = pXX + r
        val k0 = pXX / s
        val k1 = pXV / s
        val ix = measX - x
        val iy = measY - y
        x += k0 * ix
        y += k0 * iy
        vx = (vx + k1 * ix).coerceIn(-60f, 60f)
        vy = (vy + k1 * iy).coerceIn(-60f, 60f)
        val nextPxx = (1f - k0) * pXX
        val nextPxv = (1f - k0) * pXV
        val nextPvv = pVV - k1 * pXV
        pXX = nextPxx
        pXV = nextPxv
        pVV = max(0.05f, nextPvv)
    }

    fun suggestedSearchRadius(minR: Float, maxR: Float): Float =
        (sqrt(max(1f, pXX)) * 3.5f + hypot(vx, vy) * 1.4f + minR).coerceIn(minR, maxR)
}

internal data class MotionFit(
    val dx: Float,
    val dy: Float,
    val scale: Float,
    val rotDeg: Float,
    val homography: DoubleArray?, // 9 elements, normalized in pixel coords relative to box step
    val inliers: Int,
)

internal data class ZnccMatch(
    val cx: Float,
    val cy: Float,
    val score: Float,
)

internal object TrackingMath {

    /**
     * Detects up to [maxCorners] Shi-Tomasi corners inside rectangle `[rx0..rx1, ry0..ry1]`
     * enforcing [minDist] spacing. Optional circular mask regions support Subject / Background masks.
     */
    fun detectMaskedShiTomasiCorners(
        gray: FloatArray,
        w: Int,
        h: Int,
        rx0: Float,
        ry0: Float,
        rx1: Float,
        ry1: Float,
        outX: FloatArray,
        outY: FloatArray,
        maxCorners: Int = 80,
        minDist: Int = 5,
        maskMode: String = "none",
        maskCx: FloatArray? = null,
        maskCy: FloatArray? = null,
        maskR: FloatArray? = null,
        maskCount: Int = 0,
        minLambda: Float = 25f,
        balancedGrid: Boolean = true,
    ): Int {
        val x0 = rx0.roundToInt().coerceIn(5, w - 7)
        val y0 = ry0.roundToInt().coerceIn(5, h - 7)
        val x1 = rx1.roundToInt().coerceIn(x0 + 2, w - 6)
        val y1 = ry1.roundToInt().coerceIn(y0 + 2, h - 6)
        val rw = x1 - x0 + 1
        val rh = y1 - y0 + 1
        if (rw < 4 || rh < 4) return 0

        val useMask = maskCount > 0 && maskCx != null && maskCy != null && maskR != null && (maskMode == "subject" || maskMode == "background")
        fun allowed(px: Float, py: Float): Boolean {
            if (!useMask) return true
            var inside = false
            for (m in 0 until maskCount) {
                val dx = px - maskCx[m]
                val dy = py - maskCy[m]
                val r = maskR[m]
                if (dx * dx + dy * dy <= r * r) {
                    inside = true
                    break
                }
            }
            return if (maskMode == "subject") inside else !inside
        }

        val area = rw * rh
        val candIdx = IntArray(area)
        val candScore = FloatArray(area)
        var nCand = 0
        var maxScore = 0f

        val step = if (area > 40_000) 3 else if (area > 9000) 2 else 1
        for (y in y0..y1 step step) {
            for (x in x0..x1 step step) {
                if (useMask && !allowed(x.toFloat(), y.toFloat())) continue
                var ixx = 0f
                var iyy = 0f
                var ixy = 0f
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
                if (lambdaMin > minLambda) {
                    candIdx[nCand] = y * w + x
                    candScore[nCand] = lambdaMin
                    nCand++
                    if (lambdaMin > maxScore) maxScore = lambdaMin
                }
            }
        }
        if (nCand == 0) return 0

        val thresh = max(minLambda, maxScore * 0.02f)
        val limit = min(maxCorners, outX.size)
        val minDist2 = (minDist * minDist).toFloat()
        var picked = 0
        val used = BooleanArray(nCand)

        fun tryAccept(k: Int): Boolean {
            used[k] = true
            val pIdx = candIdx[k]
            val px = (pIdx % w).toFloat()
            val py = (pIdx / w).toFloat()
            for (j in 0 until picked) {
                val dx = px - outX[j]
                val dy = py - outY[j]
                if (dx * dx + dy * dy < minDist2) return false
            }
            outX[picked] = px
            outY[picked] = py
            picked++
            return true
        }

        // Spatial 4x4 stratified pass so corners span all quadrants instead of clustering on one edge.
        if (balancedGrid && limit >= 16 && rw >= 32 && rh >= 32) {
            val gridN = 4
            val perCellCap = max(1, limit / (gridN * gridN))
            val cellCounts = IntArray(gridN * gridN)
            val order = (0 until nCand).sortedByDescending { candScore[it] }
            for (k in order) {
                if (picked >= limit) break
                if (candScore[k] <= thresh) break
                val pIdx = candIdx[k]
                val px = (pIdx % w).toFloat()
                val py = (pIdx / w).toFloat()
                val gx = (((px - x0) / rw) * gridN).toInt().coerceIn(0, gridN - 1)
                val gy = (((py - y0) / rh) * gridN).toInt().coerceIn(0, gridN - 1)
                val cell = gy * gridN + gx
                if (cellCounts[cell] < perCellCap && tryAccept(k)) {
                    cellCounts[cell]++
                }
            }
        }

        while (picked < limit) {
            var bestK = -1
            var bestVal = thresh
            for (k in 0 until nCand) {
                if (!used[k] && candScore[k] > bestVal) {
                    bestVal = candScore[k]
                    bestK = k
                }
            }
            if (bestK < 0) break
            tryAccept(bestK)
        }

        // If box interior is low-texture, top up on stratified grid keeping at least 24 pts for stability
        if (picked < 24 && picked < limit) {
            val cols = 6
            val rows = 6
            for (gy in 0 until rows) {
                for (gx in 0 until cols) {
                    if (picked >= min(limit, 36)) break
                    val px = x0 + ((gx + 0.5f) / cols) * rw
                    val py = y0 + ((gy + 0.5f) / rows) * rh
                    if (useMask && !allowed(px, py)) continue
                    var close = false
                    for (j in 0 until picked) {
                        val dx = px - outX[j]
                        val dy = py - outY[j]
                        if (dx * dx + dy * dy < 9f) {
                            close = true
                            break
                        }
                    }
                    if (!close) {
                        outX[picked] = px
                        outY[picked] = py
                        picked++
                    }
                }
            }
        }
        return picked
    }

    /**
     * Detects up to [maxCorners] Shi-Tomasi corners inside rectangle `[rx0..rx1, ry0..ry1]`
     * enforcing [minDist] spacing. Falls back to stratified texture-strong samples if corners are sparse.
     */
    fun detectBoxShiTomasiCorners(
        gray: FloatArray,
        w: Int,
        h: Int,
        rx0: Float,
        ry0: Float,
        rx1: Float,
        ry1: Float,
        outX: FloatArray,
        outY: FloatArray,
        maxCorners: Int = 80,
        minDist: Int = 5,
    ): Int = detectMaskedShiTomasiCorners(
        gray, w, h, rx0, ry0, rx1, ry1, outX, outY, maxCorners, minDist,
    )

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

    private fun packTwoFloats(a: Float, b: Float): Long =
        (a.toRawBits().toLong() shl 32) or (b.toRawBits().toLong() and 0xFFFFFFFFL)

    private fun unpackA(v: Long): Float = Float.fromBits((v ushr 32).toInt())
    private fun unpackB(v: Long): Float = Float.fromBits((v and 0xFFFFFFFFL).toInt())

    private fun lkSingleDir(
        pyrA: GrayPyramid,
        pyrB: GrayPyramid,
        px: Float,
        py: Float,
        initDx: Float,
        initDy: Float,
        maxIters: Int = 5,
        winR: Int = 4,
    ): Long {
        val topShift = 1 shl (pyrA.count - 1)
        var dx = initDx / topShift
        var dy = initDy / topShift
        var valid = true
        val patchLen = (winR * 2 + 1) * (winR * 2 + 1)
        val ixPatch = FloatArray(patchLen)
        val iyPatch = FloatArray(patchLen)
        val tPatch = FloatArray(patchLen)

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
            var gxx = 0f
            var gxy = 0f
            var gyy = 0f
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
            if (det < 1e-2f) {
                valid = false
                break
            }
            val invDet = 1f / det
            for (iter in 0 until maxIters) {
                val cx = lx + dx
                val cy = ly + dy
                if (cx < winR + 1 || cy < winR + 1 || cx > w - winR - 2 || cy > h - winR - 2) {
                    valid = false
                    break
                }
                var bx = 0f
                var by = 0f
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
                if (ux * ux + uy * uy < 0.0015f) break
            }
            if (!valid) break
            if (lvl > 0) {
                dx *= 2f
                dy *= 2f
            }
        }
        return if (!valid) Long.MIN_VALUE else packTwoFloats(dx, dy)
    }

    /** Pyramidal Lucas-Kanade with initial velocity prediction & optional forward-backward consistency check. */
    fun trackPointsLK(
        pyrPrev: GrayPyramid,
        pyrCurr: GrayPyramid,
        count: Int,
        ptsX: FloatArray,
        ptsY: FloatArray,
        outX: FloatArray,
        outY: FloatArray,
        status: BooleanArray,
        initDx: Float = 0f,
        initDy: Float = 0f,
        maxFbErr: Float = 2.0f,
        maxIters: Int = 5,
        fbCheck: Boolean = true,
        winR: Int = 4,
    ) {
        val fbErr2 = maxFbErr * maxFbErr
        val lim = min(count, min(ptsX.size, min(outX.size, status.size)))
        for (i in 0 until lim) {
            val px = ptsX[i]
            val py = ptsY[i]
            val fwd = lkSingleDir(pyrPrev, pyrCurr, px, py, initDx, initDy, maxIters, winR)
            if (fwd == Long.MIN_VALUE) {
                status[i] = false
                continue
            }
            val dx = unpackA(fwd)
            val dy = unpackB(fwd)
            val nx = px + dx
            val ny = py + dy
            if (!fbCheck) {
                outX[i] = nx
                outY[i] = ny
                status[i] = true
                continue
            }
            val bwd = lkSingleDir(pyrCurr, pyrPrev, nx, ny, -dx, -dy, maxIters, winR)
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

    /** Dispatches RANSAC + LS fitting for the chosen tracking mode ([TrackModes]). */
    fun fitMotion(
        mode: String,
        px: FloatArray,
        py: FloatArray,
        qx: FloatArray,
        qy: FloatArray,
        status: BooleanArray,
        count: Int,
        cx: Float,
        cy: Float,
    ): MotionFit? = when (mode) {
        TrackModes.POS -> fitTranslationRansac(px, py, qx, qy, status, count)
        TrackModes.POS_SCALE -> fitScaleTranslationRansac(px, py, qx, qy, status, count, cx, cy)
        TrackModes.AFFINE -> fitAffineRansac(px, py, qx, qy, status, count, cx, cy)
            ?: fitSimilarityRansac(px, py, qx, qy, status, count, cx, cy)
        TrackModes.PLANE -> fitHomographyRansac(px, py, qx, qy, status, count, cx, cy)
            ?: fitAffineRansac(px, py, qx, qy, status, count, cx, cy)
            ?: fitSimilarityRansac(px, py, qx, qy, status, count, cx, cy)
        else -> fitSimilarityRansac(px, py, qx, qy, status, count, cx, cy)
    }

    private fun fitTranslationRansac(
        px: FloatArray,
        py: FloatArray,
        qx: FloatArray,
        qy: FloatArray,
        status: BooleanArray,
        count: Int,
    ): MotionFit? {
        val valid = IntArray(count)
        var nv = 0
        for (i in 0 until count) if (status[i]) valid[nv++] = i
        if (nv < 3) return null

        val thresh2 = 4.0f
        var bestInliers = 0
        var bestDx = 0f
        var bestDy = 0f
        for (k in 0 until nv) {
            val idx = valid[k]
            val dx = qx[idx] - px[idx]
            val dy = qy[idx] - py[idx]
            var inliers = 0
            for (j in 0 until nv) {
                val jIdx = valid[j]
                val ex = (qx[jIdx] - px[jIdx]) - dx
                val ey = (qy[jIdx] - py[jIdx]) - dy
                if (ex * ex + ey * ey <= thresh2) inliers++
            }
            if (inliers > bestInliers) {
                bestInliers = inliers
                bestDx = dx
                bestDy = dy
            }
        }
        if (bestInliers < 3) return null
        var sumDx = 0.0
        var sumDy = 0.0
        var nIn = 0
        for (k in 0 until nv) {
            val idx = valid[k]
            val dx = qx[idx] - px[idx]
            val dy = qy[idx] - py[idx]
            val ex = dx - bestDx
            val ey = dy - bestDy
            if (ex * ex + ey * ey <= thresh2) {
                sumDx += dx
                sumDy += dy
                nIn++
            }
        }
        if (nIn < 3) return null
        return MotionFit((sumDx / nIn).toFloat(), (sumDy / nIn).toFloat(), 1f, 0f, null, nIn)
    }

    private fun fitScaleTranslationRansac(
        px: FloatArray,
        py: FloatArray,
        qx: FloatArray,
        qy: FloatArray,
        status: BooleanArray,
        count: Int,
        cx: Float,
        cy: Float,
    ): MotionFit? {
        val valid = IntArray(count)
        var nv = 0
        for (i in 0 until count) if (status[i]) valid[nv++] = i
        if (nv < 4) return null

        val thresh2 = 4.5f
        var bestInliers = 0
        var bestScale = 1.0
        var bestTx = 0.0
        var bestTy = 0.0

        var seed = 0x5CA1E
        val trials = min(64, nv * (nv - 1) / 2)
        for (t in 0 until trials) {
            seed = seed * 1103515245 + 12345
            val i0 = valid[abs(seed) % nv]
            seed = seed * 1103515245 + 12345
            val i1 = valid[abs(seed) % nv]
            if (i0 == i1) continue
            val dpx = (px[i1] - px[i0]).toDouble()
            val dpy = (py[i1] - py[i0]).toDouble()
            val den = dpx * dpx + dpy * dpy
            if (den < 36.0) continue
            val dqx = (qx[i1] - qx[i0]).toDouble()
            val dqy = (qy[i1] - qy[i0]).toDouble()
            val s = sqrt((dqx * dqx + dqy * dqy) / den).coerceIn(0.88, 1.12)
            val tx = qx[i0] - s * px[i0]
            val ty = qy[i0] - s * py[i0]
            var inliers = 0
            for (k in 0 until nv) {
                val idx = valid[k]
                val ex = (s * px[idx] + tx) - qx[idx]
                val ey = (s * py[idx] + ty) - qy[idx]
                if (ex * ex + ey * ey <= thresh2) inliers++
            }
            if (inliers > bestInliers) {
                bestInliers = inliers
                bestScale = s
                bestTx = tx
                bestTy = ty
            }
        }
        if (bestInliers < 4) return fitTranslationRansac(px, py, qx, qy, status, count)

        var sPx = 0.0; var sPy = 0.0; var sQx = 0.0; var sQy = 0.0
        var nIn = 0
        for (k in 0 until nv) {
            val idx = valid[k]
            val ex = (bestScale * px[idx] + bestTx) - qx[idx]
            val ey = (bestScale * py[idx] + bestTy) - qy[idx]
            if (ex * ex + ey * ey <= thresh2) {
                sPx += px[idx] - cx
                sPy += py[idx] - cy
                sQx += qx[idx] - cx
                sQy += qy[idx] - cy
                nIn++
            }
        }
        if (nIn < 4) return null
        val mx = sPx / nIn; val my = sPy / nIn
        val mqx = sQx / nIn; val mqy = sQy / nIn
        var num = 0.0; var den = 0.0
        for (k in 0 until nv) {
            val idx = valid[k]
            val ex = (bestScale * px[idx] + bestTx) - qx[idx]
            val ey = (bestScale * py[idx] + bestTy) - qy[idx]
            if (ex * ex + ey * ey <= thresh2) {
                val ux = (px[idx] - cx) - mx
                val uy = (py[idx] - cy) - my
                val vx = (qx[idx] - cx) - mqx
                val vy = (qy[idx] - cy) - mqy
                num += ux * vx + uy * vy
                den += ux * ux + uy * uy
            }
        }
        val sc = if (den > 10.0) (num / den).coerceIn(0.88, 1.12) else 1.0
        val dx = mqx - sc * mx
        val dy = mqy - sc * my
        return MotionFit(dx.toFloat(), dy.toFloat(), sc.toFloat(), 0f, null, nIn)
    }

    private fun fitSimilarityRansac(
        px: FloatArray,
        py: FloatArray,
        qx: FloatArray,
        qy: FloatArray,
        status: BooleanArray,
        count: Int,
        cx: Float,
        cy: Float,
    ): MotionFit? {
        val valid = IntArray(count)
        var nv = 0
        for (i in 0 until count) if (status[i]) valid[nv++] = i
        if (nv < 4) return fitTranslationRansac(px, py, qx, qy, status, count)

        var bestInliers = 0
        var bestA = 1.0; var bestB = 0.0; var bestTx = 0.0; var bestTy = 0.0
        val thresh2 = 4.5

        var seed = 0x51A817E
        val trials = min(64, nv * (nv - 1) / 2)
        for (t in 0 until trials) {
            seed = seed * 1103515245 + 12345
            val i0 = valid[abs(seed) % nv]
            seed = seed * 1103515245 + 12345
            val i1 = valid[abs(seed) % nv]
            if (i0 == i1) continue
            val dpx = (px[i1] - px[i0]).toDouble()
            val dpy = (py[i1] - py[i0]).toDouble()
            val denom = dpx * dpx + dpy * dpy
            if (denom < 36.0) continue
            val dqx = (qx[i1] - qx[i0]).toDouble()
            val dqy = (qy[i1] - qy[i0]).toDouble()
            val a = (dpx * dqx + dpy * dqy) / denom
            val b = (dpx * dqy - dpy * dqx) / denom
            val s2 = a * a + b * b
            if (s2 < 0.80 * 0.80 || s2 > 1.25 * 1.25) continue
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
        if (bestInliers < 4) return fitTranslationRansac(px, py, qx, qy, status, count)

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
        if (den < 10.0) {
            return MotionFit(mqx.toFloat(), mqy.toFloat(), 1f, 0f, null, nIn)
        }
        val a = numA / den
        val b = numB / den
        val dx = mqx - (a * mx - b * my)
        val dy = mqy - (b * mx + a * my)
        val rotDeg = Math.toDegrees(atan2(b, a)).toFloat().coerceIn(-25f, 25f)
        val sc = hypot(a, b).toFloat().coerceIn(0.75f, 1.30f)
        // Build 3x3 similarity matrix in pixel coordinates centered at (cx, cy)
        val tx = (cx + dx) - (a * cx - b * cy)
        val ty = (cy + dy) - (b * cx + a * cy)
        val hSim = doubleArrayOf(a, -b, tx, b, a, ty, 0.0, 0.0, 1.0)
        return MotionFit(dx.toFloat(), dy.toFloat(), sc, rotDeg, hSim, nIn)
    }

    /**
     * Fits a 6-DOF affine transform `[a0, a1, a2; b0, b1, b2; 0, 0, 1]` via 3-point RANSAC + normalized LS refit.
     */
    fun fitAffineRansac(
        px: FloatArray,
        py: FloatArray,
        qx: FloatArray,
        qy: FloatArray,
        status: BooleanArray,
        count: Int,
        cx: Float,
        cy: Float,
    ): MotionFit? {
        val valid = IntArray(count)
        var nv = 0
        for (i in 0 until count) if (status[i]) valid[nv++] = i
        if (nv < 4) return null

        val sx3 = DoubleArray(3)
        val sy3 = DoubleArray(3)
        val dx3 = DoubleArray(3)
        val dy3 = DoubleArray(3)
        val thresh2 = 4.5
        var bestInliers = 0
        var bestH: DoubleArray? = null
        var seed = 0xAF11E
        val trials = min(84, nv * 3)

        for (t in 0 until trials) {
            var ok = true
            val picks = IntArray(3)
            for (k in 0 until 3) {
                var attempt = 0
                while (true) {
                    seed = seed * 1103515245 + 12345
                    val cand = valid[abs(seed) % nv]
                    var dup = false
                    for (j in 0 until k) if (picks[j] == cand) { dup = true; break }
                    if (!dup) { picks[k] = cand; break }
                    if (++attempt > 10) { ok = false; break }
                }
                if (!ok) break
            }
            if (!ok) continue
            for (k in 0 until 3) {
                val idx = picks[k]
                sx3[k] = px[idx].toDouble()
                sy3[k] = py[idx].toDouble()
                dx3[k] = qx[idx].toDouble()
                dy3[k] = qy[idx].toDouble()
            }
            val area2 = abs((sx3[1] - sx3[0]) * (sy3[2] - sy3[0]) - (sy3[1] - sy3[0]) * (sx3[2] - sx3[0]))
            if (area2 < 12.0) continue
            val h = solveAffineNPoints(sx3, sy3, dx3, dy3, 3) ?: continue
            var inliers = 0
            for (k in 0 until nv) {
                val idx = valid[k]
                val x = px[idx].toDouble()
                val y = py[idx].toDouble()
                val mx = h[0] * x + h[1] * y + h[2]
                val my = h[3] * x + h[4] * y + h[5]
                val ex = mx - qx[idx]
                val ey = my - qy[idx]
                if (ex * ex + ey * ey <= thresh2) inliers++
            }
            if (inliers > bestInliers) {
                bestInliers = inliers
                bestH = h
            }
        }
        val model = bestH ?: return null
        if (bestInliers < 4) return null

        val inSx = DoubleArray(nv)
        val inSy = DoubleArray(nv)
        val inDx = DoubleArray(nv)
        val inDy = DoubleArray(nv)
        var nIn = 0
        for (k in 0 until nv) {
            val idx = valid[k]
            val x = px[idx].toDouble()
            val y = py[idx].toDouble()
            val mx = model[0] * x + model[1] * y + model[2]
            val my = model[3] * x + model[4] * y + model[5]
            val ex = mx - qx[idx]
            val ey = my - qy[idx]
            if (ex * ex + ey * ey <= thresh2) {
                inSx[nIn] = x
                inSy[nIn] = y
                inDx[nIn] = qx[idx].toDouble()
                inDy[nIn] = qy[idx].toDouble()
                nIn++
            }
        }
        val refit = if (nIn >= 3) solveAffineNPoints(inSx, inSy, inDx, inDy, nIn) ?: model else model
        val ncx = refit[0] * cx + refit[1] * cy + refit[2]
        val ncy = refit[3] * cx + refit[4] * cy + refit[5]
        val det = refit[0] * refit[4] - refit[1] * refit[3]
        val sc = sqrt(max(0.01, abs(det))).toFloat().coerceIn(0.75f, 1.35f)
        val rotDeg = Math.toDegrees(atan2(refit[3], refit[0])).toFloat().coerceIn(-25f, 25f)
        return MotionFit((ncx - cx).toFloat(), (ncy - cy).toFloat(), sc, rotDeg, refit, nIn)
    }

    /** Normalized 6-DOF affine solver for `n >= 3` point pairs `(sx, sy) -> (dx, dy)`. */
    fun solveAffineNPoints(
        sx: DoubleArray,
        sy: DoubleArray,
        dx: DoubleArray,
        dy: DoubleArray,
        n: Int,
    ): DoubleArray? {
        if (n < 3) return null
        var msx = 0.0; var msy = 0.0; var mdx = 0.0; var mdy = 0.0
        for (i in 0 until n) {
            msx += sx[i]; msy += sy[i]; mdx += dx[i]; mdy += dy[i]
        }
        msx /= n; msy /= n; mdx /= n; mdy /= n

        var ds = 0.0; var dd = 0.0
        for (i in 0 until n) {
            ds += hypot(sx[i] - msx, sy[i] - msy)
            dd += hypot(dx[i] - mdx, dy[i] - mdy)
        }
        if (ds < 1e-5 || dd < 1e-5) return null
        val sScale = (sqrt(2.0) * n) / ds
        val dScale = (sqrt(2.0) * n) / dd

        val xtx = Array(3) { DoubleArray(3) }
        val xtu = DoubleArray(3)
        val xtv = DoubleArray(3)
        for (i in 0 until n) {
            val x = (sx[i] - msx) * sScale
            val y = (sy[i] - msy) * sScale
            val u = (dx[i] - mdx) * dScale
            val v = (dy[i] - mdy) * dScale
            val row = doubleArrayOf(x, y, 1.0)
            for (a in 0 until 3) {
                xtu[a] += row[a] * u
                xtv[a] += row[a] * v
                for (b in 0 until 3) xtx[a][b] += row[a] * row[b]
            }
        }
        for (a in 0 until 3) xtx[a][a] += 1e-9
        val xtxInv = invert3x3(
            doubleArrayOf(
                xtx[0][0], xtx[0][1], xtx[0][2],
                xtx[1][0], xtx[1][1], xtx[1][2],
                xtx[2][0], xtx[2][1], xtx[2][2],
            ),
        ) ?: return null
        val a0 = xtxInv[0] * xtu[0] + xtxInv[1] * xtu[1] + xtxInv[2] * xtu[2]
        val a1 = xtxInv[3] * xtu[0] + xtxInv[4] * xtu[1] + xtxInv[5] * xtu[2]
        val a2 = xtxInv[6] * xtu[0] + xtxInv[7] * xtu[1] + xtxInv[8] * xtu[2]
        val b0 = xtxInv[0] * xtv[0] + xtxInv[1] * xtv[1] + xtxInv[2] * xtv[2]
        val b1 = xtxInv[3] * xtv[0] + xtxInv[4] * xtv[1] + xtxInv[5] * xtv[2]
        val b2 = xtxInv[6] * xtv[0] + xtxInv[7] * xtv[1] + xtxInv[8] * xtv[2]

        val hn = doubleArrayOf(a0, a1, a2, b0, b1, b2, 0.0, 0.0, 1.0)
        val ts = doubleArrayOf(sScale, 0.0, -sScale * msx, 0.0, sScale, -sScale * msy, 0.0, 0.0, 1.0)
        val tdInv = doubleArrayOf(1.0 / dScale, 0.0, mdx, 0.0, 1.0 / dScale, mdy, 0.0, 0.0, 1.0)
        return multiply3x3(tdInv, multiply3x3(hn, ts)).also { it[6] = 0.0; it[7] = 0.0; it[8] = 1.0 }
    }

    /** Exact least-squares 4-DOF similarity solver for `n >= 2` point pairs `(sx, sy) -> (dx, dy)`. */
    fun solveSimilarityNPoints(
        sx: DoubleArray,
        sy: DoubleArray,
        dx: DoubleArray,
        dy: DoubleArray,
        n: Int,
    ): DoubleArray? {
        if (n < 1) return null
        var msx = 0.0; var msy = 0.0; var mdx = 0.0; var mdy = 0.0
        for (i in 0 until n) {
            msx += sx[i]; msy += sy[i]; mdx += dx[i]; mdy += dy[i]
        }
        msx /= n; msy /= n; mdx /= n; mdy /= n
        if (n == 1) {
            return doubleArrayOf(1.0, 0.0, mdx - msx, 0.0, 1.0, mdy - msy, 0.0, 0.0, 1.0)
        }
        var numA = 0.0; var numB = 0.0; var den = 0.0
        for (i in 0 until n) {
            val ux = sx[i] - msx
            val uy = sy[i] - msy
            val vx = dx[i] - mdx
            val vy = dy[i] - mdy
            numA += ux * vx + uy * vy
            numB += ux * vy - uy * vx
            den += ux * ux + uy * uy
        }
        if (den < 1e-6) {
            return doubleArrayOf(1.0, 0.0, mdx - msx, 0.0, 1.0, mdy - msy, 0.0, 0.0, 1.0)
        }
        val a = numA / den
        val b = numB / den
        val tx = mdx - (a * msx - b * msy)
        val ty = mdy - (b * msx + a * msy)
        return doubleArrayOf(a, -b, tx, b, a, ty, 0.0, 0.0, 1.0)
    }

    fun solveTranslationNPoints(
        sx: DoubleArray,
        sy: DoubleArray,
        dx: DoubleArray,
        dy: DoubleArray,
        n: Int,
    ): DoubleArray? {
        if (n < 1) return null
        var sdx = 0.0; var sdy = 0.0
        for (i in 0 until n) {
            sdx += dx[i] - sx[i]
            sdy += dy[i] - sy[i]
        }
        return doubleArrayOf(1.0, 0.0, sdx / n, 0.0, 1.0, sdy / n, 0.0, 0.0, 1.0)
    }

    /**
     * Fits a 3x3 perspective homography via RANSAC + normalized DLT least-squares refit over all inliers.
     * Returned matrix maps source pixel `(x, y)` -> destination pixel `(x', y')`.
     */
    private fun fitHomographyRansac(
        px: FloatArray,
        py: FloatArray,
        qx: FloatArray,
        qy: FloatArray,
        status: BooleanArray,
        count: Int,
        cx: Float,
        cy: Float,
    ): MotionFit? {
        val valid = IntArray(count)
        var nv = 0
        for (i in 0 until count) if (status[i]) valid[nv++] = i
        if (nv < 6) return null

        val sx4 = DoubleArray(4)
        val sy4 = DoubleArray(4)
        val dx4 = DoubleArray(4)
        val dy4 = DoubleArray(4)
        val thresh2 = 5.0

        var bestInliers = 0
        var bestH: DoubleArray? = null
        var seed = 0x40A09F

        val trials = min(90, nv * 3)
        for (t in 0 until trials) {
            var okPick = true
            val picks = IntArray(4)
            for (k in 0 until 4) {
                var attempt = 0
                while (true) {
                    seed = seed * 1103515245 + 12345
                    val cand = valid[abs(seed) % nv]
                    var dup = false
                    for (j in 0 until k) if (picks[j] == cand) { dup = true; break }
                    if (!dup) {
                        picks[k] = cand
                        break
                    }
                    if (++attempt > 10) { okPick = false; break }
                }
                if (!okPick) break
            }
            if (!okPick) continue
            for (k in 0 until 4) {
                val idx = picks[k]
                sx4[k] = px[idx].toDouble()
                sy4[k] = py[idx].toDouble()
                dx4[k] = qx[idx].toDouble()
                dy4[k] = qy[idx].toDouble()
            }
            // Reject degenerate near-collinear quads
            if (!nonCollinear4(sx4, sy4) || !nonCollinear4(dx4, dy4)) continue
            val h = solveHomographyNPoints(sx4, sy4, dx4, dy4, 4) ?: continue

            var inliers = 0
            for (k in 0 until nv) {
                val idx = valid[k]
                val x = px[idx].toDouble()
                val y = py[idx].toDouble()
                val denom = h[6] * x + h[7] * y + h[8]
                if (abs(denom) < 1e-4) continue
                val mx = (h[0] * x + h[1] * y + h[2]) / denom
                val my = (h[3] * x + h[4] * y + h[5]) / denom
                val ex = mx - qx[idx]
                val ey = my - qy[idx]
                if (ex * ex + ey * ey <= thresh2) inliers++
            }
            if (inliers > bestInliers) {
                bestInliers = inliers
                bestH = h
            }
        }

        val model = bestH ?: return null
        if (bestInliers < 5) return null

        // Least-squares refit on all inliers using normalized normal equations A^T A h = A^T b
        val inSx = DoubleArray(nv)
        val inSy = DoubleArray(nv)
        val inDx = DoubleArray(nv)
        val inDy = DoubleArray(nv)
        var nIn = 0
        for (k in 0 until nv) {
            val idx = valid[k]
            val x = px[idx].toDouble()
            val y = py[idx].toDouble()
            val denom = model[6] * x + model[7] * y + model[8]
            if (abs(denom) < 1e-4) continue
            val mx = (model[0] * x + model[1] * y + model[2]) / denom
            val my = (model[3] * x + model[4] * y + model[5]) / denom
            val ex = mx - qx[idx]
            val ey = my - qy[idx]
            if (ex * ex + ey * ey <= thresh2) {
                inSx[nIn] = x
                inSy[nIn] = y
                inDx[nIn] = qx[idx].toDouble()
                inDy[nIn] = qy[idx].toDouble()
                nIn++
            }
        }
        val refit = if (nIn >= 4) solveHomographyNPoints(inSx, inSy, inDx, inDy, nIn) ?: model else model

        val wCenter = refit[6] * cx + refit[7] * cy + refit[8]
        if (abs(wCenter) < 1e-4) return null
        val ncx = (refit[0] * cx + refit[1] * cy + refit[2]) / wCenter
        val ncy = (refit[3] * cx + refit[4] * cy + refit[5]) / wCenter

        // Extract approximate local Jacobian at box center for fallback scale/rot reporting
        val wx = (refit[0] * (cx + 1.0) + refit[1] * cy + refit[2]) / (refit[6] * (cx + 1.0) + refit[7] * cy + refit[8]).let { if (abs(it) < 1e-4) 1e-4 else it } - ncx
        val wy = (refit[3] * (cx + 1.0) + refit[4] * cy + refit[5]) / (refit[6] * (cx + 1.0) + refit[7] * cy + refit[8]).let { if (abs(it) < 1e-4) 1e-4 else it } - ncy
        val rotDeg = Math.toDegrees(atan2(wy, wx)).toFloat().coerceIn(-18f, 18f)
        val sc = hypot(wx, wy).toFloat().coerceIn(0.80f, 1.25f)

        return MotionFit((ncx - cx).toFloat(), (ncy - cy).toFloat(), sc, rotDeg, refit, nIn)
    }

    private fun nonCollinear4(x: DoubleArray, y: DoubleArray): Boolean {
        for (skip in 0 until 4) {
            val i0 = (skip + 1) % 4
            val i1 = (skip + 2) % 4
            val i2 = (skip + 3) % 4
            val area2 = abs((x[i1] - x[i0]) * (y[i2] - y[i0]) - (y[i1] - y[i0]) * (x[i2] - x[i0]))
            if (area2 < 8.0) return false
        }
        return true
    }

    /**
     * Normalized least-squares homography solver mapping [n] points `(sx, sy) -> (dx, dy)`.
     * Solves `h[8] = 1` normalized coordinates via 8x8 normal equations `(A^T A + eps*I) u = A^T b`.
     */
    fun solveHomographyNPoints(
        sx: DoubleArray,
        sy: DoubleArray,
        dx: DoubleArray,
        dy: DoubleArray,
        n: Int,
    ): DoubleArray? {
        if (n < 4) return null
        var msx = 0.0; var msy = 0.0; var mdx = 0.0; var mdy = 0.0
        for (i in 0 until n) {
            msx += sx[i]; msy += sy[i]; mdx += dx[i]; mdy += dy[i]
        }
        msx /= n; msy /= n; mdx /= n; mdy /= n

        var ds = 0.0; var dd = 0.0
        for (i in 0 until n) {
            ds += hypot(sx[i] - msx, sy[i] - msy)
            dd += hypot(dx[i] - mdx, dy[i] - mdy)
        }
        if (ds < 1e-5 || dd < 1e-5) return null
        val sScale = (sqrt(2.0) * n) / ds
        val dScale = (sqrt(2.0) * n) / dd

        val ata = Array(8) { DoubleArray(8) }
        val atb = DoubleArray(8)
        val r0 = DoubleArray(8)
        val r1 = DoubleArray(8)

        for (i in 0 until n) {
            val x = (sx[i] - msx) * sScale
            val y = (sy[i] - msy) * sScale
            val u = (dx[i] - mdx) * dScale
            val v = (dy[i] - mdy) * dScale

            r0[0] = x; r0[1] = y; r0[2] = 1.0; r0[3] = 0.0; r0[4] = 0.0; r0[5] = 0.0; r0[6] = -u * x; r0[7] = -u * y
            r1[0] = 0.0; r1[1] = 0.0; r1[2] = 0.0; r1[3] = x; r1[4] = y; r1[5] = 1.0; r1[6] = -v * x; r1[7] = -v * y

            for (a in 0 until 8) {
                val r0a = r0[a]
                val r1a = r1[a]
                atb[a] += r0a * u + r1a * v
                for (b in 0 until 8) {
                    ata[a][b] += r0a * r0[b] + r1a * r1[b]
                }
            }
        }
        for (a in 0 until 8) ata[a][a] += 1e-9

        val sol = solveLinear8x8(ata, atb) ?: return null
        val hn = doubleArrayOf(sol[0], sol[1], sol[2], sol[3], sol[4], sol[5], sol[6], sol[7], 1.0)

        // Denormalize: H = T_d^-1 * H_norm * T_s
        val ts = doubleArrayOf(sScale, 0.0, -sScale * msx, 0.0, sScale, -sScale * msy, 0.0, 0.0, 1.0)
        val tdInv = doubleArrayOf(1.0 / dScale, 0.0, mdx, 0.0, 1.0 / dScale, mdy, 0.0, 0.0, 1.0)
        val h = multiply3x3(tdInv, multiply3x3(hn, ts))
        val norm = if (abs(h[8]) > 1e-6) h[8] else 1.0
        for (i in 0 until 9) h[i] /= norm
        return h
    }

    private fun solveLinear8x8(aIn: Array<DoubleArray>, bIn: DoubleArray): DoubleArray? {
        val m = Array(8) { r -> DoubleArray(9) { c -> if (c < 8) aIn[r][c] else bIn[r] } }
        for (col in 0 until 8) {
            var piv = col
            var best = abs(m[col][col])
            for (r in col + 1 until 8) {
                val v = abs(m[r][col])
                if (v > best) { best = v; piv = r }
            }
            if (best < 1e-11) return null
            if (piv != col) {
                val tmp = m[col]; m[col] = m[piv]; m[piv] = tmp
            }
            val div = m[col][col]
            for (c in col until 9) m[col][c] /= div
            for (r in 0 until 8) {
                if (r == col) continue
                val f = m[r][col]
                if (abs(f) < 1e-12) continue
                for (c in col until 9) m[r][c] -= f * m[col][c]
            }
        }
        return DoubleArray(8) { m[it][8] }
    }

    fun multiply3x3(a: DoubleArray, b: DoubleArray): DoubleArray = doubleArrayOf(
        a[0] * b[0] + a[1] * b[3] + a[2] * b[6],
        a[0] * b[1] + a[1] * b[4] + a[2] * b[7],
        a[0] * b[2] + a[1] * b[5] + a[2] * b[8],
        a[3] * b[0] + a[4] * b[3] + a[5] * b[6],
        a[3] * b[1] + a[4] * b[4] + a[5] * b[7],
        a[3] * b[2] + a[4] * b[5] + a[5] * b[8],
        a[6] * b[0] + a[7] * b[3] + a[8] * b[6],
        a[6] * b[1] + a[7] * b[4] + a[8] * b[7],
        a[6] * b[2] + a[7] * b[5] + a[8] * b[8],
    )

    fun identity3x3(): DoubleArray = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

    fun invert3x3(m: DoubleArray): DoubleArray? {
        val a00 = m[0]; val a01 = m[1]; val a02 = m[2]
        val a10 = m[3]; val a11 = m[4]; val a12 = m[5]
        val a20 = m[6]; val a21 = m[7]; val a22 = m[8]

        val c00 = a11 * a22 - a12 * a21
        val c01 = -(a10 * a22 - a12 * a20)
        val c02 = a10 * a21 - a11 * a20
        val det = a00 * c00 + a01 * c01 + a02 * c02
        if (abs(det) < 1e-12 || !det.isFinite()) return null

        val c10 = -(a01 * a22 - a02 * a21)
        val c11 = a00 * a22 - a02 * a20
        val c12 = -(a00 * a21 - a01 * a20)
        val c20 = a01 * a12 - a02 * a11
        val c21 = -(a00 * a12 - a02 * a10)
        val c22 = a00 * a11 - a01 * a10

        val invDet = 1.0 / det
        return doubleArrayOf(
            c00 * invDet, c10 * invDet, c20 * invDet,
            c01 * invDet, c11 * invDet, c21 * invDet,
            c02 * invDet, c12 * invDet, c22 * invDet,
        )
    }

    fun transformPoint(h: DoubleArray, x: Double, y: Double): Pair<Double, Double> {
        val w = h[6] * x + h[7] * y + h[8]
        if (abs(w) < 1e-6) return x to y
        return ((h[0] * x + h[1] * y + h[2]) / w) to ((h[3] * x + h[4] * y + h[5]) / w)
    }

    /** Zero-mean normalized template extracted around `(cx, cy)` with radius [radius]. */
    fun extractTemplate(gray: FloatArray, w: Int, h: Int, cx: Float, cy: Float, radius: Int): FloatArray {
        val side = radius * 2 + 1
        val out = FloatArray(side * side)
        var sum = 0f
        var p = 0
        for (dy in -radius..radius) {
            val yy = (cy + dy).coerceIn(0f, h - 1.01f)
            for (dx in -radius..radius) {
                val xx = (cx + dx).coerceIn(0f, w - 1.01f)
                val v = sampleBilinear(gray, w, h, xx, yy)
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

    fun templateScore(gray: FloatArray, w: Int, h: Int, cx: Float, cy: Float, tpl: FloatArray, radius: Int): Float {
        val side = radius * 2 + 1
        val n = side * side
        if (tpl.size != n) return 0f
        val ix = cx.roundToInt()
        val iy = cy.roundToInt()
        var sum = 0f
        var sumSq = 0f
        var dot = 0f
        var p = 0
        for (dy in -radius..radius) {
            val yy = (iy + dy).coerceIn(0, h - 1) * w
            for (dx in -radius..radius) {
                val xx = (ix + dx).coerceIn(0, w - 1)
                val v = gray[yy + xx]
                val t = tpl[p++]
                sum += v
                sumSq += v * v
                dot += v * t
            }
        }
        val variance = sumSq - (sum * sum) / n
        if (variance <= 4f) return 0f
        return (dot / sqrt(variance)).coerceIn(-1f, 1f)
    }

    private fun templateScoreBilinear(gray: FloatArray, w: Int, h: Int, cx: Float, cy: Float, tpl: FloatArray, radius: Int): Float {
        val side = radius * 2 + 1
        val n = side * side
        if (tpl.size != n) return 0f
        var sum = 0f
        var sumSq = 0f
        var dot = 0f
        var p = 0
        for (dy in -radius..radius) {
            val yy = (cy + dy).coerceIn(0f, h - 1.01f)
            for (dx in -radius..radius) {
                val xx = (cx + dx).coerceIn(0f, w - 1.01f)
                val v = sampleBilinear(gray, w, h, xx, yy)
                val t = tpl[p++]
                sum += v
                sumSq += v * v
                dot += v * t
            }
        }
        val variance = sumSq - (sum * sum) / n
        if (variance <= 4f) return 0f
        return (dot / sqrt(variance)).coerceIn(-1f, 1f)
    }

    /**
     * Coarse-to-fine ZNCC search inside `[predCx - searchR .. predCx + searchR]` x `[predCy - searchR .. predCy + searchR]`
     * for occlusion recovery and drift verification.
     */
    fun znccSearchWindow(
        gray: FloatArray,
        w: Int,
        h: Int,
        predCx: Float,
        predCy: Float,
        searchR: Int,
        tpl: FloatArray,
        radius: Int,
    ): ZnccMatch {
        val minX = max(radius + 1, (predCx - searchR).roundToInt())
        val maxX = min(w - radius - 2, (predCx + searchR).roundToInt())
        val minY = max(radius + 1, (predCy - searchR).roundToInt())
        val maxY = min(h - radius - 2, (predCy + searchR).roundToInt())
        if (maxX < minX || maxY < minY) return ZnccMatch(predCx, predCy, 0f)

        var bestX = predCx.roundToInt().coerceIn(minX, maxX)
        var bestY = predCy.roundToInt().coerceIn(minY, maxY)
        var bestScore = -1f

        val coarseStep = if (searchR > 14) 2 else 1
        for (y in minY..maxY step coarseStep) {
            for (x in minX..maxX step coarseStep) {
                val s = templateScore(gray, w, h, x.toFloat(), y.toFloat(), tpl, radius)
                if (s > bestScore) {
                    bestScore = s
                    bestX = x
                    bestY = y
                }
            }
        }
        if (coarseStep > 1) {
            val rX0 = max(minX, bestX - 2)
            val rX1 = min(maxX, bestX + 2)
            val rY0 = max(minY, bestY - 2)
            val rY1 = min(maxY, bestY + 2)
            for (y in rY0..rY1) {
                for (x in rX0..rX1) {
                    val s = templateScore(gray, w, h, x.toFloat(), y.toFloat(), tpl, radius)
                    if (s > bestScore) {
                        bestScore = s
                        bestX = x
                        bestY = y
                    }
                }
            }
        }
        // Two-stage 2D bilinear sub-pixel refinement around the integer winner
        var fx = bestX.toFloat()
        var fy = bestY.toFloat()
        var fScore = bestScore
        if (bestScore > 0.35f) {
            for (step in floatArrayOf(0.45f, 0.18f, 0.08f)) {
                var winX = fx
                var winY = fy
                for (oy in -1..1) {
                    for (ox in -1..1) {
                        if (ox == 0 && oy == 0) continue
                        val cx = (fx + ox * step).coerceIn(radius + 1f, w - radius - 2f)
                        val cy = (fy + oy * step).coerceIn(radius + 1f, h - radius - 2f)
                        val s = templateScoreBilinear(gray, w, h, cx, cy, tpl, radius)
                        if (s > fScore) {
                            fScore = s
                            winX = cx
                            winY = cy
                        }
                    }
                }
                fx = winX
                fy = winY
            }
        }
        return ZnccMatch(fx, fy, fScore)
    }

    /** Guards single-frame homography increments against degenerate scale collapse or erratic bursts. */
    fun isValidStepHomography(
        hPx: DoubleArray,
        frameW: Int,
        frameH: Int,
        maxStepTransPx: Double = max(frameW, frameH) * 0.25,
    ): Boolean {
        val cx = frameW * 0.5
        val cy = frameH * 0.5
        val w0 = hPx[6] * cx + hPx[7] * cy + hPx[8]
        if (!w0.isFinite() || abs(w0) < 0.25) return false
        val nx = (hPx[0] * cx + hPx[1] * cy + hPx[2]) / w0
        val ny = (hPx[3] * cx + hPx[4] * cy + hPx[5]) / w0
        if (!nx.isFinite() || !ny.isFinite()) return false
        if (hypot(nx - cx, ny - cy) > maxStepTransPx) return false
        val det2x2 = (hPx[0] * hPx[4] - hPx[1] * hPx[3]) / (w0 * w0)
        if (!det2x2.isFinite() || det2x2 < 0.55 || det2x2 > 1.75) return false
        val rot = abs(atan2(hPx[3], hPx[0]))
        return rot <= 0.35 // <= ~20 deg in a single frame step
    }
}
