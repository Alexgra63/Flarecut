package io.github.artcraftandroid.capcraft.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class ReframeEngineTest {

    private val width = 320
    private val height = 240

    private fun richTexture(x: Double, y: Double): Float {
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

    /**
     * Generates a synthetic 15-frame sequence where frame `i` is warped by forward homography
     * `H_refToCurPx(t)` relative to `refIdx = 7`, then tracks and solves Reframe locks.
     */
    private fun runSyntheticModel(
        motionModel: String,
        targetCount: Int,
        hRefToCurAt: (t: Double) -> DoubleArray,
    ): Pair<ReframeSidecarData, SolvedReframeTrack> {
        val n = 15
        val refIdx = 7
        val frames = ArrayList<Pair<Long, FloatArray>>(n)
        for (i in 0 until n) {
            val t = (i - refIdx).toDouble() / refIdx
            val hFwd = hRefToCurAt(t)
            val hInv = TrackingMath.invert3x3(hFwd)!!
            val ptsUs = i * 33_333L
            val lum = renderWarped { x, y -> TrackingMath.transformPoint(hInv, x, y) }
            frames.add(ptsUs to lum)
        }
        val targets = listOf(
            ReframeTarget(0.35f, 0.35f, 0.09f),
            ReframeTarget(0.65f, 0.35f, 0.09f),
            ReframeTarget(0.35f, 0.65f, 0.09f),
            ReframeTarget(0.65f, 0.65f, 0.09f),
        )
        val seg = ReframeSegmentConfig(
            id = "test",
            refUs = frames[refIdx].first,
            maskMode = "none",
            trackMode = "advanced",
            motionModel = motionModel,
            targetCount = targetCount,
            trackerType = "flow",
            resolution = "720p",
            targets = targets,
            lockTo = "pin",
            lockPos = true,
            lockScale = true,
            lockRot = true,
            lockPersp = true,
            smoothness = 0,
            maxShiftPct = 100,
            edgesMode = "fit",
            lostBehavior = "hold",
        )
        val sc = ReframeEngine.trackSyntheticSequence(frames, width, height, refIdx, seg)
        val solved = ReframeEngine.solveLocks(sc, seg)
        return sc to solved
    }

    private fun verifyAnchorErrorSubpixel(
        hRefToCurAt: (Double) -> DoubleArray,
        solved: SolvedReframeTrack,
        maxErrPx: Double,
    ) {
        val n = solved.srcUs.size
        val refIdx = n / 2
        val anchorU = 0.50
        val anchorV = 0.50
        for (i in 0 until n) {
            val t = (i - refIdx).toDouble() / refIdx
            val hPx = hRefToCurAt(t)
            val (curX, curY) = TrackingMath.transformPoint(hPx, anchorU * width, anchorV * height)
            val hSrcToOut = DoubleArray(9) { k -> solved.hSrcToOut[i * 9 + k].toDouble() }
            val (outU, outV) = TrackingMath.transformPoint(hSrcToOut, curX / width, curY / height)
            val errPx = hypot((outU - anchorU) * width, (outV - anchorV) * height)
            assertTrue(
                "Frame $i anchor residual error was $errPx px (expected < $maxErrPx px)",
                errPx < maxErrPx,
            )
        }
    }

    @Test
    fun translationModel_locksAnchorWithinOnePixel() {
        val hFn: (Double) -> DoubleArray = { t ->
            doubleArrayOf(
                1.0, 0.0, 14.0 * t,
                0.0, 1.0, -9.0 * t,
                0.0, 0.0, 1.0,
            )
        }
        val (_, solved) = runSyntheticModel("translation", 1, hFn)
        verifyAnchorErrorSubpixel(hFn, solved, maxErrPx = 1.0)
    }

    @Test
    fun similarityModel_locksPanZoomAndRotationWithinOnePixel() {
        val cx = width * 0.5
        val cy = height * 0.5
        val hFn: (Double) -> DoubleArray = { t ->
            val sc = 1.0 + 0.09 * t
            val rad = Math.toRadians(6.5 * t)
            val a = sc * cos(rad)
            val b = sc * sin(rad)
            val dx = 11.0 * t
            val dy = -7.0 * t
            val tx = (cx + dx) - (a * cx - b * cy)
            val ty = (cy + dy) - (b * cx + a * cy)
            doubleArrayOf(a, -b, tx, b, a, ty, 0.0, 0.0, 1.0)
        }
        val (_, solved) = runSyntheticModel("similarity", 2, hFn)
        verifyAnchorErrorSubpixel(hFn, solved, maxErrPx = 1.0)
    }

    @Test
    fun affineModel_locksShearAndScaleWithinOnePixel() {
        val cx = width * 0.5
        val cy = height * 0.5
        val hFn: (Double) -> DoubleArray = { t ->
            val a00 = 1.0 + 0.07 * t
            val a01 = 0.04 * t
            val a10 = -0.025 * t
            val a11 = 1.0 - 0.05 * t
            val dx = 8.0 * t
            val dy = 5.5 * t
            val tx = (cx + dx) - (a00 * cx + a01 * cy)
            val ty = (cy + dy) - (a10 * cx + a11 * cy)
            doubleArrayOf(a00, a01, tx, a10, a11, ty, 0.0, 0.0, 1.0)
        }
        val (_, solved) = runSyntheticModel("affine", 3, hFn)
        verifyAnchorErrorSubpixel(hFn, solved, maxErrPx = 1.0)
    }

    @Test
    fun perspectiveModel_locksPlanarHomographyWithinOnePixel() {
        val cx = width * 0.5
        val cy = height * 0.5
        val hFn: (Double) -> DoubleArray = { t ->
            val a00 = 1.0 + 0.04 * t
            val a01 = -0.04 * t
            val a10 = 0.04 * t
            val a11 = 1.0 + 0.04 * t
            val p20 = 0.00028 * t
            val p21 = -0.00022 * t
            val dx = 9.0 * t
            val dy = -6.0 * t
            // Center-relative matrix T(cx+dx, cy+dy) * H0 * T(-cx, -cy)
            val tTo = doubleArrayOf(1.0, 0.0, cx + dx, 0.0, 1.0, cy + dy, 0.0, 0.0, 1.0)
            val h0 = doubleArrayOf(a00, a01, 0.0, a10, a11, 0.0, p20, p21, 1.0)
            val tFrom = doubleArrayOf(1.0, 0.0, -cx, 0.0, 1.0, -cy, 0.0, 0.0, 1.0)
            TrackingMath.multiply3x3(tTo, TrackingMath.multiply3x3(h0, tFrom))
        }
        val (_, solved) = runSyntheticModel("perspective", 4, hFn)
        verifyAnchorErrorSubpixel(hFn, solved, maxErrPx = 1.0)
    }

    @Test
    fun lockModes_pinVsCentre_andComponentToggles() {
        val n = 9
        val refIdx = 4
        val srcUs = LongArray(n) { it * 33_333L }
        val hArr = FloatArray(n * 9)
        val tx = FloatArray(n)
        val ty = FloatArray(n)
        val q = FloatArray(n) { 1f }
        val st = ByteArray(n) { ReframeSidecarData.STATE_GOOD }
        val cCnt = IntArray(n)
        val cXY = FloatArray(n * ReframeSidecarData.MAX_CLOUD * 2)

        for (i in 0 until n) {
            val d = (i - refIdx) * 0.015f
            hArr[i * 9 + 0] = 1f; hArr[i * 9 + 2] = d
            hArr[i * 9 + 4] = 1f; hArr[i * 9 + 5] = -d
            hArr[i * 9 + 8] = 1f
            tx[i] = 0.35f + d
            ty[i] = 0.40f - d
        }
        val sc = ReframeSidecarData(
            sig = "unit",
            refUs = srcUs[refIdx],
            aspect = 16f / 9f,
            targetCount = 1,
            srcUs = srcUs,
            hRefToCur = hArr,
            targetX = tx,
            targetY = ty,
            quality = q,
            state = st,
            cloudCount = cCnt,
            cloudXY = cXY,
        )

        val pinSeg = ReframeSegmentConfig(lockTo = "pin", smoothness = 0, edgesMode = "fit")
        val pinSolved = ReframeEngine.solveLocks(sc, pinSeg)
        for (i in 0 until n) {
            assertEquals(0.35f, pinSolved.targetOutX[i], 0.005f)
            assertEquals(0.40f, pinSolved.targetOutY[i], 0.005f)
        }

        val centreSeg = pinSeg.copy(lockTo = "centre")
        val centreSolved = ReframeEngine.solveLocks(sc, centreSeg)
        for (i in 0 until n) {
            assertEquals(0.50f, centreSolved.targetOutX[i], 0.005f)
            assertEquals(0.50f, centreSolved.targetOutY[i], 0.005f)
        }

        // Disabling lockPos leaves translation un-locked
        val noPosSolved = ReframeEngine.solveLocks(sc, pinSeg.copy(lockPos = false))
        assertTrue(abs(noPosSolved.targetOutX[n - 1] - tx[n - 1]) < 0.002f)

        // Smoothness=75 introduces gentle drift rather than hard 0-drift lock
        val smoothSolved = ReframeEngine.solveLocks(sc, pinSeg.copy(smoothness = 75))
        assertTrue(abs(smoothSolved.targetOutX[n - 1] - 0.35f) > 0.005f)
    }

    @Test
    fun autoZoom_keepsAllCornersInsideSourceBounds_andWhenLostHoldVsFade() {
        val n = 10
        val refIdx = 0
        val srcUs = LongArray(n) { it * 100_000L }
        val hArr = FloatArray(n * 9)
        val tx = FloatArray(n)
        val ty = FloatArray(n)
        val q = FloatArray(n)
        val st = ByteArray(n)
        val cCnt = IntArray(n)
        val cXY = FloatArray(n * ReframeSidecarData.MAX_CLOUD * 2)

        for (i in 0 until n) {
            if (i < 5) {
                val d = i * 0.025f
                hArr[i * 9 + 0] = 1f; hArr[i * 9 + 2] = d
                hArr[i * 9 + 4] = 1f; hArr[i * 9 + 5] = d * 0.5f
                hArr[i * 9 + 8] = 1f
                tx[i] = 0.5f + d; ty[i] = 0.5f + d * 0.5f
                q[i] = 0.9f; st[i] = ReframeSidecarData.STATE_GOOD
            } else {
                // Occluded / lost frames
                hArr[i * 9 + 0] = 1f; hArr[i * 9 + 4] = 1f; hArr[i * 9 + 8] = 1f
                tx[i] = 0.5f; ty[i] = 0.5f
                q[i] = 0.1f; st[i] = ReframeSidecarData.STATE_LOST
            }
        }
        val sc = ReframeSidecarData(
            sig = "lost",
            refUs = 0L,
            aspect = 16f / 9f,
            targetCount = 1,
            srcUs = srcUs,
            hRefToCur = hArr,
            targetX = tx,
            targetY = ty,
            quality = q,
            state = st,
            cloudCount = cCnt,
            cloudXY = cXY,
        )

        val autoZoomSeg = ReframeSegmentConfig(edgesMode = "autoZoom", smoothness = 0, lostBehavior = "hold")
        val azSolved = ReframeEngine.solveLocks(sc, autoZoomSeg)
        assertTrue("Expected autoZoomPct > 105%, got ${azSolved.globalAutoZoomPct}", azSolved.globalAutoZoomPct > 105f)
        for (i in 0 until n) {
            val m = DoubleArray(9) { k -> azSolved.hOutToSrc[i * 9 + k].toDouble() }
            for ((cx, cy) in listOf(0.0 to 0.0, 1.0 to 0.0, 1.0 to 1.0, 0.0 to 1.0)) {
                val (su, sv) = TrackingMath.transformPoint(m, cx, cy)
                assertTrue("Corner ($cx,$cy) frame $i out of [0..1] bounds: ($su,$sv)", su in -0.002..1.002 && sv in -0.002..1.002)
            }
        }

        // Hold vs Fade on lost frames
        val holdSolved = ReframeEngine.solveLocks(sc, autoZoomSeg.copy(edgesMode = "fit", lostBehavior = "hold"))
        val fadeSolved = ReframeEngine.solveLocks(sc, autoZoomSeg.copy(edgesMode = "fit", lostBehavior = "fade"))
        val lastGoodShift = holdSolved.hOutToSrc[4 * 9 + 2]
        assertEquals(lastGoodShift, holdSolved.hOutToSrc[9 * 9 + 2], 1e-4f)
        assertTrue(
            "Fade should decay shift toward 0 on lost frames",
            abs(fadeSolved.hOutToSrc[9 * 9 + 2]) < abs(lastGoodShift) * 0.6f,
        )
    }

    @Test
    fun znccSearchWindow_recoversSubpixelOffset() {
        val w = 160
        val h = 120
        val base = FloatArray(w * h) { idx ->
            val x = (idx % w).toDouble()
            val y = (idx / w).toDouble()
            richTexture(x, y)
        }
        val radius = 12
        val cx0 = 80f
        val cy0 = 60f
        val tpl = TrackingMath.extractTemplate(base, w, h, cx0, cy0, radius)

        // Shift texture forward by (+0.35, -0.28) px -> feature moves to (80.35, 59.72)
        val dxTrue = 0.35
        val dyTrue = -0.28
        val shifted = FloatArray(w * h) { idx ->
            val x = (idx % w) - dxTrue
            val y = (idx / w) - dyTrue
            richTexture(x, y)
        }
        val match = TrackingMath.znccSearchWindow(shifted, w, h, cx0, cy0, searchR = 6, tpl = tpl, radius = radius)
        assertTrue("Expected ZNCC > 0.90, got ${match.score}", match.score > 0.90f)
        val errPx = hypot(match.cx - (cx0 + dxTrue), match.cy - (cy0 + dyTrue))
        assertTrue("Expected sub-pixel error < 0.25 px, got $errPx px", errPx < 0.25)
    }

    @Test
    fun boundedLostGap_interpolatesSmoothlyBetweenGoodNeighbors() {
        val n = 9
        val srcUs = LongArray(n) { it * 33_333L }
        val hArr = FloatArray(n * 9)
        val tx = FloatArray(n)
        val ty = FloatArray(n)
        val q = FloatArray(n)
        val st = ByteArray(n)
        for (i in 0 until n) {
            val lost = i in 3..5
            val d = if (lost) 0f else i * 0.02f
            hArr[i * 9 + 0] = 1f; hArr[i * 9 + 2] = d
            hArr[i * 9 + 4] = 1f; hArr[i * 9 + 5] = 0f
            hArr[i * 9 + 8] = 1f
            tx[i] = 0.5f + d
            ty[i] = 0.5f
            q[i] = if (lost) 0.1f else 0.95f
            st[i] = if (lost) ReframeSidecarData.STATE_LOST else ReframeSidecarData.STATE_GOOD
        }
        val sc = ReframeSidecarData(
            sig = "bridge",
            refUs = 0L,
            aspect = 16f / 9f,
            targetCount = 1,
            srcUs = srcUs,
            hRefToCur = hArr,
            targetX = tx,
            targetY = ty,
            quality = q,
            state = st,
            cloudCount = IntArray(n),
            cloudXY = FloatArray(n * ReframeSidecarData.MAX_CLOUD * 2),
        )
        val solved = ReframeEngine.solveLocks(
            sc,
            ReframeSegmentConfig(lockTo = "pin", smoothness = 0, edgesMode = "fit", lostBehavior = "hold"),
        )
        val shiftBeforeGap = solved.hOutToSrc[2 * 9 + 2]
        val shiftMidGap = solved.hOutToSrc[4 * 9 + 2]
        val shiftAfterGap = solved.hOutToSrc[6 * 9 + 2]
        val expectedMid = (shiftBeforeGap + shiftAfterGap) * 0.5f
        assertEquals(expectedMid, shiftMidGap, 0.004f)
    }

    @Test
    fun horizonLevel_frameOffset_andDeadzone() {
        val n = 9
        val refIdx = 4
        val aspect = 16.0 / 9.0
        val srcUs = LongArray(n) { it * 33_333L }
        val hArr = FloatArray(n * 9)
        val tx = FloatArray(n)
        val ty = FloatArray(n)
        val q = FloatArray(n) { 1f }
        val st = ByteArray(n) { ReframeSidecarData.STATE_GOOD }
        val tIso = doubleArrayOf(aspect, 0.0, -0.5 * aspect, 0.0, 1.0, -0.5, 0.0, 0.0, 1.0)
        val tIsoInv = doubleArrayOf(1.0 / aspect, 0.0, 0.5, 0.0, 1.0, 0.5, 0.0, 0.0, 1.0)

        for (i in 0 until n) {
            val rollRad = Math.toRadians((i - refIdx) * 1.8)
            val cs = cos(rollRad); val sn = sin(rollRad)
            val dx = (i - refIdx) * 0.008
            val hIso = doubleArrayOf(cs, -sn, dx, sn, cs, 0.0, 0.0, 0.0, 1.0)
            val hUv = TrackingMath.multiply3x3(tIsoInv, TrackingMath.multiply3x3(hIso, tIso))
            for (k in 0 until 9) hArr[i * 9 + k] = hUv[k].toFloat()
            val (px, py) = TrackingMath.transformPoint(hUv, 0.5, 0.5)
            tx[i] = px.toFloat()
            ty[i] = py.toFloat()
        }
        val sc = ReframeSidecarData(
            sig = "horizon",
            refUs = srcUs[refIdx],
            aspect = aspect.toFloat(),
            targetCount = 1,
            srcUs = srcUs,
            hRefToCur = hArr,
            targetX = tx,
            targetY = ty,
            quality = q,
            state = st,
            cloudCount = IntArray(n),
            cloudXY = FloatArray(n * ReframeSidecarData.MAX_CLOUD * 2),
        )

        // Composition framing offset places target at left 1/3 (~0.333)
        val compSolved = ReframeEngine.solveLocks(
            sc,
            ReframeSegmentConfig(lockTo = "centre", frameOffsetX = -0.167f, horizonLevel = true, lockRot = false, edgesMode = "fit"),
        )
        assertEquals(0.333f, compSolved.targetOutX[refIdx], 0.01f)
        assertTrue("Horizon level should apply roll correction", abs(compSolved.rollDegPerFrame[n - 1]) > 4.0f)

        // Deadzone damps small frame displacement relative to 0 deadzone
        val noDzSolved = ReframeEngine.solveLocks(sc, ReframeSegmentConfig(lockTo = "pin", deadzonePct = 0, smoothness = 0, edgesMode = "fit"))
        val dzSolved = ReframeEngine.solveLocks(sc, ReframeSegmentConfig(lockTo = "pin", deadzonePct = 35, smoothness = 0, edgesMode = "fit"))
        assertTrue(
            "Deadzone should yield smaller pan correction inside deadzone radius",
            abs(dzSolved.hOutToSrc[(n - 1) * 9 + 2]) < abs(noDzSolved.hOutToSrc[(n - 1) * 9 + 2]),
        )
    }
}
