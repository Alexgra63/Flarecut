package io.github.artcraftandroid.capcraft.playback

import io.github.artcraftandroid.capcraft.playback.gl.Lut2DPacker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlaybackStage1Test {
    @Test
    fun driftControllerDeadbandNudgeAndSeek() {
        val frameDur = 33_333L // ~30 fps -> 2 frames = 66,666 us

        // Within +/-15ms deadband -> KeepNominal
        assertEquals(
            DriftController.Action.KeepNominal,
            DriftController.evaluate(videoTimelineUs = 1_010_000L, masterClockUs = 1_000_000L, frameDurationUs = frameDur, desiredTimelineUsToSourceUs = 1_000_000L),
        )
        assertEquals(
            DriftController.Action.KeepNominal,
            DriftController.evaluate(videoTimelineUs = 988_000L, masterClockUs = 1_000_000L, frameDurationUs = frameDur, desiredTimelineUsToSourceUs = 1_000_000L),
        )

        // Video ahead by +30ms (between 15ms and 66.6ms) -> slow video slightly (< 1.0, >= 0.97)
        val ahead = DriftController.evaluate(1_030_000L, 1_000_000L, frameDur, 1_000_000L)
        assertTrue(ahead is DriftController.Action.SpeedNudge)
        val aheadMult = (ahead as DriftController.Action.SpeedNudge).multiplier
        assertTrue("Expected multiplier in [0.97, 1.0), got $aheadMult", aheadMult in 0.97f..0.999f)

        // Video behind by -35ms -> speed video slightly (> 1.0, <= 1.03)
        val behind = DriftController.evaluate(965_000L, 1_000_000L, frameDur, 1_000_000L)
        assertTrue(behind is DriftController.Action.SpeedNudge)
        val behindMult = (behind as DriftController.Action.SpeedNudge).multiplier
        assertTrue("Expected multiplier in (1.0, 1.03], got $behindMult", behindMult in 1.001f..1.03f)

        // Drift > 2 frames (120ms) -> SeekCatchUp
        val far = DriftController.evaluate(1_120_000L, 1_000_000L, frameDur, 2_500_000L)
        assertEquals(DriftController.Action.SeekCatchUp(2_500_000L), far)
    }

    @Test
    fun codecSelectorClassificationAndOrdering() {
        assertTrue(CodecSelectorUtil.isSoftwareCodec("c2.android.avc.decoder"))
        assertTrue(CodecSelectorUtil.isSoftwareCodec("OMX.google.h264.decoder"))
        assertFalse(CodecSelectorUtil.isSoftwareCodec("c2.qti.avc.decoder"))
        assertFalse(CodecSelectorUtil.isSoftwareCodec("OMX.MTK.VIDEO.DECODER.AVC"))

        assertTrue(CodecSelectorUtil.isC2Codec("c2.qti.avc.decoder"))
        assertTrue(CodecSelectorUtil.isC2Codec("c2.mtk.avc.decoder"))
        assertFalse(CodecSelectorUtil.isC2Codec("OMX.Exynos.avc.dec"))
    }

    @Test
    fun videoTransformMathRotationParAndStMatrixGuard() {
        // Landscape 1920x1080 rotated 90 deg, identity stMatrix -> manual rotation 90 and swapped display 1080x1920
        val idMatrix = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )
        val rot90 = VideoTransformMath.computeDisplayInfo(1920, 1080, 90, 1f, idMatrix)
        assertEquals(1080, rot90.displayWidth)
        assertEquals(1920, rot90.displayHeight)
        assertEquals(90, rot90.manualRotationDeg)

        // If SurfaceTexture transform matrix ALREADY contains 90-deg swap, manualRotationDeg must stay 0 (avoid double rotation)
        val swappedSt = floatArrayOf(
            0f, -1f, 0f, 0f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )
        val preRotated = VideoTransformMath.computeDisplayInfo(1920, 1080, 90, 1f, swappedSt)
        assertEquals(1080, preRotated.displayWidth)
        assertEquals(1920, preRotated.displayHeight)
        assertEquals(0, preRotated.manualRotationDeg)

        // Anamorphic PAR 720x480 with PAR 4/3 -> 960x480
        val parInfo = VideoTransformMath.computeDisplayInfo(720, 480, 0, 4f / 3f, idMatrix)
        assertEquals(960, parInfo.displayWidth)
        assertEquals(480, parInfo.displayHeight)
        assertEquals(0, parInfo.manualRotationDeg)
    }

    @Test
    fun selfTestPatternDecoderValidatesAndRejectsBrokenFrames() {
        fun argb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        fun synthesizeFrame(index: Int, flipVertical: Boolean = false): IntArray {
            val w = 320
            val h = 240
            val px = IntArray(w * h) { argb(18, 18, 22) }
            fun fill(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
                for (y in y0 until y1) {
                    val outY = if (flipVertical) h - 1 - y else y
                    for (x in x0 until x1) px[outY * w + x] = color
                }
            }
            fill(0, 0, 48, 48, argb(240, 16, 16)) // TL Red
            fill(272, 0, 320, 48, argb(16, 240, 16)) // TR Green
            fill(0, 192, 48, 240, argb(16, 16, 240)) // BL Blue
            fill(272, 192, 320, 240, argb(240, 240, 16)) // BR Yellow
            val parity = (Integer.bitCount(index) % 2) == 1
            for (b in 0 until 8) {
                val on = when (b) {
                    in 0..5 -> ((index shr b) and 1) == 1
                    6 -> parity
                    else -> true
                }
                val c = if (on) argb(235, 235, 235) else argb(20, 20, 20)
                val x0 = 40 + b * 30
                fill(x0, 80, x0 + 30, 160, c)
            }
            return px
        }

        val validSeq = (0..5).map { idx ->
            val decoded = SelfTestPatternDecoder.decodeFrame(synthesizeFrame(idx), 320, 240)
            assertTrue("Frame $idx should decode validly (${decoded.reason})", decoded.isValid)
            assertEquals(idx, decoded.frameIndex)
            decoded
        }
        assertTrue(SelfTestPatternDecoder.verifySequence(validSeq).passed)

        // Blank frame fails
        val blank = SelfTestPatternDecoder.decodeFrame(IntArray(320 * 240), 320, 240)
        assertFalse(blank.isValid)
        assertFalse(blank.cornersOk)

        // Vertically flipped frame fails corner orientation check
        val flipped = SelfTestPatternDecoder.decodeFrame(synthesizeFrame(3, flipVertical = true), 320, 240)
        assertFalse(flipped.cornersOk)

        // Stuck / repeated frame sequence fails unique check
        val stuckSeq = List(6) { SelfTestPatternDecoder.decodeFrame(synthesizeFrame(2), 320, 240) }
        assertFalse(SelfTestPatternDecoder.verifySequence(stuckSeq).passed)
    }

    @Test
    fun lut2dPackerAndPrecisionHeaderAndDeviceKey() {
        assertEquals("#version 100\nprecision highp float;\n", Lut2DPacker.buildPrecisionHeader(true))
        assertEquals("#version 100\nprecision mediump float;\n", Lut2DPacker.buildPrecisionHeader(false))

        // Size=8 with maxTextureSize=32 -> 4 tiles/row x 2 tile rows -> 32x16 texture
        val s = 8
        val data = FloatArray(s * s * s * 3)
        for (b in 0 until s) {
            for (g in 0 until s) {
                for (r in 0 until s) {
                    val idx = ((b * s + g) * s + r) * 3
                    data[idx] = r / 7f
                    data[idx + 1] = g / 7f
                    data[idx + 2] = b / 7f
                }
            }
        }
        val packed = Lut2DPacker.pack3dLutTo2d(s, data, maxTextureSize = 32)
        assertEquals(4, packed.tilesPerRow)
        assertEquals(32, packed.texWidth)
        assertEquals(16, packed.texHeight)
        // Corner blue=7 (tileX=3, tileY=1 -> baseX=24, baseY=8), r=7, g=7 -> max white (255,255,255,255)
        val pxOff = ((8 + 7) * 32 + (24 + 7)) * 4
        assertEquals(255, packed.rgbaBytes[pxOff].toInt() and 0xFF)
        assertEquals(255, packed.rgbaBytes[pxOff + 1].toInt() and 0xFF)
        assertEquals(255, packed.rgbaBytes[pxOff + 2].toInt() and 0xFF)

        assertEquals("samsung/b0q_1000099", DeviceProfileStore.computeDeviceKey("samsung/b0q", 1000099))
        assertEquals(PipelineMode.P2_EXO_SW, PipelineMode.fromId("p2_sw"))
        assertEquals(PipelineMode.AUTO, PipelineMode.fromId("nonexistent"))
    }

    @Test
    fun bundledSelfTestMp4ExistsAndNonEmpty() {
        val candidates = listOf(
            File("src/main/assets/selftest_h264.mp4"),
            File("app/src/main/assets/selftest_h264.mp4"),
        )
        val asset = candidates.firstOrNull { it.isFile }
        assertTrue("Expected bundled selftest_h264.mp4 asset to exist", asset != null && asset.length() > 4096L)
    }
}
