package io.github.artcraftandroid.capcraft.core

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

class TrackingEngineTest {

    private val width = 320
    private val height = 240

    private fun richTexture(x: Double, y: Double): Float {
        // Aperiodic multi-scale synthetic image: low-freq shading + non-harmonic waves + localized landmarks
        val gx = (x - 160.0) * 0.011
        val gy = (y - 120.0) * 0.013
        val v = 124.0 +
            28.0 * sin(x * 0.031 + y * 0.019) +
            24.0 * cos(x * 0.047 - y * 0.053) +
            26.0 * sin(x * 0.143 + 0.4 * cos(y * 0.071)) * cos(y * 0.167) +
            20.0 * sin(x * 0.29 - y * 0.23) +
            22.0 * kotlin.math.exp(-(gx * gx + gy * gy) * 1.4) * sin(x * 0.21 + y * 0.27)
        return v.toFloat().coerceIn(5f, 250f)
    }

    private fun renderWarped(invMap: (Double, Double) -> Pair<Double, Double>): FloatArray {
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val (sx, sy) = invMap(x.toDouble(), y.toDouble())
                out[row + x] = richTexture(sx, sy)
            }
        }
        return out
    }

    private fun renderTargetPatch(cx: Float, cy: Float, occluded: Boolean): FloatArray {
        val out = FloatArray(width * height) { 32f }
        // Add sparse background texture well away from the target path
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                out[row + x] = 32f + 6f * sin(x * 0.05f) * cos(y * 0.05f)
            }
        }
        if (occluded) {
            // Flat uniform occluder slab over the path region -> ZNCC variance/match drops near zero
            for (y in 70 until 155) {
                val row = y * width
                for (x in 80 until 190) {
                    out[row + x] = 135f
                }
            }
            return out
        }
        val r = 20
        val y0 = (cy - r).roundToInt().coerceIn(0, height - 1)
        val y1 = (cy + r).roundToInt().coerceIn(0, height - 1)
        val x0 = (cx - r).roundToInt().coerceIn(0, width - 1)
        val x1 = (cx + r).roundToInt().coerceIn(0, width - 1)
        for (y in y0..y1) {
            val row = y * width
            val dy = y - cy
            for (x in x0..x1) {
                val dx = x - cx
                val d = hypot(dx, dy)
                if (d <= r) {
                    // Asymmetric high-contrast fiducial pattern unique at center (cx, cy)
                    val pat = 125f +
                        75f * sin(dx * 0.42f + 0.5f) * cos(dy * 0.38f) +
                        35f * (if (dx > 0f && dy > 0f) 1f else -0.6f)
                    out[row + x] = pat.coerceIn(10f, 250f)
                }
            }
        }
        return out
    }

    @Test
    fun translationTracking_recoversSubpixelShift() {
        val dxTrue = 12.4
        val dyTrue = -7.8

        val frame0 = renderWarped { x, y -> x to y }
        val frame1 = renderWarped { x, y -> (x - dxTrue) to (y - dyTrue) }

        val pyr0 = GrayPyramid(width, height).apply { build(frame0) }
        val pyr1 = GrayPyramid(width, height).apply { build(frame1) }

        val ptsX = FloatArray(80)
        val ptsY = FloatArray(80)
        val count = TrackingMath.detectBoxShiTomasiCorners(
            frame0, width, height, 100f, 75f, 210f, 165f, ptsX, ptsY,
        )
        assertTrue("Expected rich corners >= 20, got $count", count >= 20)

        val outX = FloatArray(count)
        val outY = FloatArray(count)
        val status = BooleanArray(count)
        TrackingMath.trackPointsLK(pyr0, pyr1, count, ptsX, ptsY, outX, outY, status)

        val fit = TrackingMath.fitMotion(
            TrackModes.POS, ptsX, ptsY, outX, outY, status, count, 155f, 120f,
        )
        assertNotNull("Expected translation MotionFit", fit)
        fit!!
        assertTrue("Expected >= 12 inliers, got ${fit.inliers}", fit.inliers >= 12)
        val err = hypot(fit.dx - dxTrue, fit.dy - dyTrue)
        assertTrue("Translation error $err px (got dx=${fit.dx}, dy=${fit.dy})", err < 1.0)
    }

    @Test
    fun scaleTracking_recoversZoomFactor() {
        val cx = 160.0
        val cy = 120.0
        val scaleTrue = 1.12
        val dxTrue = 3.2
        val dyTrue = -2.4

        val frame0 = renderWarped { x, y -> x to y }
        val frame1 = renderWarped { x, y ->
            val sx = cx + (x - cx - dxTrue) / scaleTrue
            val sy = cy + (y - cy - dyTrue) / scaleTrue
            sx to sy
        }

        val pyr0 = GrayPyramid(width, height).apply { build(frame0) }
        val pyr1 = GrayPyramid(width, height).apply { build(frame1) }

        val ptsX = FloatArray(80)
        val ptsY = FloatArray(80)
        val count = TrackingMath.detectBoxShiTomasiCorners(
            frame0, width, height, 100f, 70f, 220f, 170f, ptsX, ptsY,
        )
        assertTrue(count >= 20)

        val outX = FloatArray(count)
        val outY = FloatArray(count)
        val status = BooleanArray(count)
        TrackingMath.trackPointsLK(pyr0, pyr1, count, ptsX, ptsY, outX, outY, status)

        val fit = TrackingMath.fitMotion(
            TrackModes.POS_SCALE, ptsX, ptsY, outX, outY, status, count, cx.toFloat(), cy.toFloat(),
        )
        assertNotNull("Expected scale MotionFit", fit)
        fit!!
        val scaleErr = kotlin.math.abs(fit.scale - scaleTrue.toFloat())
        val posErr = hypot(fit.dx - dxTrue, fit.dy - dyTrue)
        assertTrue("Scale error $scaleErr too high (got ${fit.scale})", scaleErr < 0.025f)
        assertTrue("Translation error $posErr too high (got ${fit.dx}, ${fit.dy})", posErr < 1.0)
    }

    @Test
    fun rotationTracking_recoversAngleAndTranslation() {
        val cx = 160.0
        val cy = 120.0
        val angleDeg = 8.5
        val rad = Math.toRadians(angleDeg)
        val cosA = cos(rad)
        val sinA = sin(rad)
        val dxTrue = -4.0
        val dyTrue = 2.5

        val frame0 = renderWarped { x, y -> x to y }
        // Forward: q = c + R(theta) * (p - c) + (dx, dy)
        // Inverse: p = c + R(-theta) * (q - c - (dx, dy))
        val frame1 = renderWarped { x, y ->
            val ux = x - cx - dxTrue
            val uy = y - cy - dyTrue
            val sx = cx + cosA * ux + sinA * uy
            val sy = cy - sinA * ux + cosA * uy
            sx to sy
        }

        val pyr0 = GrayPyramid(width, height).apply { build(frame0) }
        val pyr1 = GrayPyramid(width, height).apply { build(frame1) }

        val ptsX = FloatArray(80)
        val ptsY = FloatArray(80)
        val count = TrackingMath.detectBoxShiTomasiCorners(
            frame0, width, height, 100f, 70f, 220f, 170f, ptsX, ptsY,
        )
        assertTrue(count >= 20)

        val outX = FloatArray(count)
        val outY = FloatArray(count)
        val status = BooleanArray(count)
        TrackingMath.trackPointsLK(pyr0, pyr1, count, ptsX, ptsY, outX, outY, status)

        val fit = TrackingMath.fitMotion(
            TrackModes.POS_SCALE_ROT, ptsX, ptsY, outX, outY, status, count, cx.toFloat(), cy.toFloat(),
        )
        assertNotNull("Expected similarity MotionFit", fit)
        fit!!
        val rotErr = kotlin.math.abs(fit.rotDeg - angleDeg.toFloat())
        val posErr = hypot(fit.dx - dxTrue, fit.dy - dyTrue)
        assertTrue("Rotation error $rotErr deg too high (got ${fit.rotDeg})", rotErr < 0.6f)
        assertTrue("Position error $posErr px too high (got ${fit.dx}, ${fit.dy})", posErr < 1.0)
    }

    @Test
    fun planeTracking_recoversPerspectiveHomography() {
        val srcX = doubleArrayOf(110.0, 210.0, 210.0, 110.0)
        val srcY = doubleArrayOf(75.0, 75.0, 165.0, 165.0)
        val dstX = doubleArrayOf(114.0, 217.0, 205.0, 107.0)
        val dstY = doubleArrayOf(72.0, 80.0, 173.0, 159.0)

        val hInv = TrackingMath.solveHomographyNPoints(dstX, dstY, srcX, srcY, 4)
        assertNotNull(hInv)
        hInv!!

        val frame0 = renderWarped { x, y -> x to y }
        val frame1 = renderWarped { x, y -> TrackingMath.transformPoint(hInv, x, y) }

        val pyr0 = GrayPyramid(width, height).apply { build(frame0) }
        val pyr1 = GrayPyramid(width, height).apply { build(frame1) }

        val ptsX = FloatArray(80)
        val ptsY = FloatArray(80)
        val count = TrackingMath.detectBoxShiTomasiCorners(
            frame0, width, height, 110f, 75f, 210f, 165f, ptsX, ptsY,
        )
        assertTrue(count >= 20)

        val outX = FloatArray(count)
        val outY = FloatArray(count)
        val status = BooleanArray(count)
        TrackingMath.trackPointsLK(pyr0, pyr1, count, ptsX, ptsY, outX, outY, status)

        val fit = TrackingMath.fitMotion(
            TrackModes.PLANE, ptsX, ptsY, outX, outY, status, count, 160f, 120f,
        )
        assertNotNull("Expected plane homography MotionFit", fit)
        val h = fit!!.homography
        assertNotNull("Expected non-null homography matrix", h)
        h!!

        var maxCornerErr = 0.0
        for (i in 0 until 4) {
            val (px, py) = TrackingMath.transformPoint(h, srcX[i], srcY[i])
            val err = hypot(px - dstX[i], py - dstY[i])
            if (err > maxCornerErr) maxCornerErr = err
        }
        assertTrue("Perspective corner error $maxCornerErr px exceeded 1.0 px", maxCornerErr < 1.0)
    }

    @Test
    fun occlusionAndKalmanRecovery_coastsAndReacquiresTarget() {
        val radius = 12
        val vxTrue = 9f
        val vyTrue = 4f
        var cx = 90f
        var cy = 90f

        val f0 = renderTargetPatch(cx, cy, occluded = false)
        val tpl = TrackingMath.extractTemplate(f0, width, height, cx, cy, radius)
        val kalman = Kalman2D(cx, cy)

        // Frames 1..3: visible constant-velocity motion -> build Kalman velocity state
        for (step in 1..3) {
            cx += vxTrue
            cy += vyTrue
            val frame = renderTargetPatch(cx, cy, occluded = false)
            kalman.predict(1f)
            val sr = kalman.suggestedSearchRadius(14f, 44f).roundToInt()
            val match = TrackingMath.znccSearchWindow(frame, width, height, kalman.x, kalman.y, sr, tpl, radius)
            assertTrue("Visible frame $step ZNCC low: ${match.score}", match.score >= 0.85f)
            kalman.update(match.cx, match.cy, match.score)
        }

        // Frames 4..5: full occlusion -> ZNCC rejects occluder and Kalman coasts forward
        for (occStep in 4..5) {
            cx += vxTrue
            cy += vyTrue
            val occFrame = renderTargetPatch(cx, cy, occluded = true)
            kalman.predict(1f)
            val sr = kalman.suggestedSearchRadius(14f, 52f).roundToInt()
            val occMatch = TrackingMath.znccSearchWindow(occFrame, width, height, kalman.x, kalman.y, sr, tpl, radius)
            assertTrue("Occluded frame $occStep unexpectedly matched (${occMatch.score})", occMatch.score < 0.58f)
        }

        // Frame 6: target reappears along predicted path -> Kalman search window reacquires it
        cx += vxTrue
        cy += vyTrue
        val f6 = renderTargetPatch(cx, cy, occluded = false)
        kalman.predict(1f)
        val sr = kalman.suggestedSearchRadius(14f, 56f).roundToInt()
        val rec = TrackingMath.znccSearchWindow(f6, width, height, kalman.x, kalman.y, sr, tpl, radius)
        val err = hypot(rec.cx - cx, rec.cy - cy)
        assertTrue("Reacquisition ZNCC score too low: ${rec.score}", rec.score >= 0.8f)
        assertTrue("Reacquisition position error $err px (expected ($cx, $cy), got (${rec.cx}, ${rec.cy}))", err < 1.5f)
    }
}
