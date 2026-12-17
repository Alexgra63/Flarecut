package io.github.artcraftandroid.capcraft.core

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.artcraftandroid.capcraft.ui.editor.EditorMetrics
import io.github.artcraftandroid.capcraft.ui.editor.clampBitmapSrcRect
import io.github.artcraftandroid.capcraft.ui.editor.computeEditorLayoutHeights
import io.github.artcraftandroid.capcraft.ui.editor.isPlayheadBetweenKeyframes
import io.github.artcraftandroid.capcraft.ui.editor.previewTierBadgeText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAndUiFixesTest {

    private fun clipWithKeys(vararg keysUs: Long) = ClipView(
        id = "c1",
        trackId = "tr_main",
        kind = "video",
        mediaId = "",
        name = "clip",
        path = "",
        startUs = 1_000_000L,
        durationUs = 4_000_000L,
        sourceStartUs = 0L,
        mediaDurationUs = 4_000_000L,
        mediaWidth = 1080u,
        mediaHeight = 1920u,
        speed = 1.0,
        curved = false,
        volume = 1.0,
        fadeInUs = 0L,
        fadeOutUs = 0L,
        audible = false,
        muted = false,
        text = "",
        effectId = "",
        transitionId = "",
        transitionUs = 0L,
        keysUs = keysUs.toList(),
        json = "{}",
    )

    // --- Part 1: Blank timeline & bitmap clamping ---

    @Test
    fun clampBitmapSrcRectNeverExceedsSourceDimensions() {
        val (offset, size) = clampBitmapSrcRect(
            sx = 199.8f,
            sy = 99.8f,
            sw = 50f,
            sh = 50f,
            bmpW = 200,
            bmpH = 100,
        )
        assertEquals(IntOffset(199, 99), offset)
        assertEquals(IntSize(1, 1), size)
        assertTrue(offset.x + size.width <= 200)
        assertTrue(offset.y + size.height <= 100)

        val (negOffset, negSize) = clampBitmapSrcRect(
            sx = -12f,
            sy = -5f,
            sw = 500f,
            sh = 500f,
            bmpW = 120,
            bmpH = 80,
        )
        assertEquals(IntOffset(0, 0), negOffset)
        assertEquals(IntSize(120, 80), negSize)
    }

    @Test
    fun computeEditorLayoutHeightsGuaranteesTimelineVisibleOnCompactPhones() {
        val (previewH, timelineH) = computeEditorLayoutHeights(
            maxHeight = 760.dp,
            topBarTotal = 56.dp,
            collapsedDockTotal = EditorMetrics.CollapsedDockTotalHeight,
        )
        assertTrue("Timeline must be >= 220dp (was $timelineH)", timelineH >= EditorMetrics.MinTimelineHeight)
        assertTrue(
            "Preview must fit PlayBar + MinPreviewHeight (was $previewH)",
            previewH >= EditorMetrics.PlayBarHeight + EditorMetrics.MinPreviewHeight,
        )
    }

    // --- Part 2: Decoder preference ordering & PTS tolerance ---

    @Test
    fun sortDecoderCandidatesPrioritizesRequestedFamily() {
        val list = listOf(
            DecoderCandidateInfo("c2.android.avc.decoder", isHardware = false),
            DecoderCandidateInfo("OMX.MTK.VIDEO.DECODER.AVC", isHardware = true),
            DecoderCandidateInfo("c2.mtk.avc.decoder", isHardware = true),
        )

        assertEquals(
            "c2.mtk.avc.decoder",
            sortDecoderCandidates(list, DecoderPreference.AUTO).first().name,
        )
        assertEquals(
            "OMX.MTK.VIDEO.DECODER.AVC",
            sortDecoderCandidates(list, DecoderPreference.HARDWARE_OMX).first().name,
        )
        assertEquals(
            "c2.android.avc.decoder",
            sortDecoderCandidates(list, DecoderPreference.SOFTWARE).first().name,
        )
        assertEquals(DecoderPreference.HARDWARE_OMX, DecoderPreference.fromKey("hw_omx"))
        assertEquals(DecoderPreference.AUTO, DecoderPreference.fromKey("unknown"))
    }

    @Test
    fun ptsToleranceMatchesFirstFrameWithoutSkipping() {
        // GlPreviewView queries frame 0 at 8_333 us for 30fps; frame 0 has pts 0 us.
        assertTrue(isPtsAtOrAfterTarget(ptsUs = 0L, targetUs = 8_333L, toleranceUs = 30_000L))
        // Frame 1 (pts = 33_333 us) matches target 41_666 us.
        assertTrue(isPtsAtOrAfterTarget(ptsUs = 33_333L, targetUs = 41_666L, toleranceUs = 30_000L))
        // Older frame well behind target is skipped cleanly.
        assertFalse(isPtsAtOrAfterTarget(ptsUs = 0L, targetUs = 66_666L, toleranceUs = 30_000L))
    }

    @Test
    fun audioResamplerUsesLinearInterpolationFor48kTo44k() {
        // 4-frame mono ramp at 48kHz -> resampled to 44.1kHz stereo
        val input = shortArrayOf(0, 1000, 2000, 3000)
        val out = resampleToStereo44k(input, channels = 1, srcRate = 48000, targetRate = 44100)
        assertTrue(out.size >= 6)
        // First sample matches 0 stereo
        assertEquals(0.toShort(), out[0])
        assertEquals(0.toShort(), out[1])
        // Second output sample is at ratio 48000/44100 ~= 1.0884 -> strictly between 1000 and 2000 (not truncated)
        assertTrue("Expected interpolated sample in 1050..1150, got ${out[2]}", out[2] in 1050..1150)
        assertEquals(out[2], out[3])
    }

    // --- Part 3: Split timing & integrity report formatting ---

    @Test
    fun benchmarkReportIncludesSplitMetricsAndIntegritySummary() {
        val result = BenchmarkResult(
            title = BenchmarkMode.FULL_30S.title,
            avgFps = 29.8f,
            p50FrameMs = 14.2f,
            p95FrameMs = 24.6f,
            droppedFrames = 2,
            presentedFrames = 890,
            decodeMs = 5.4f,
            compositeMs = 3.1f,
            presentMs = 2.0f,
            gcDelta = 1,
            gcTotal = 4,
            peakMemoryMb = 142.5f,
            activeTier = "480p",
            compositor = "GL",
            decoder = "c2.mtk.avc.decoder",
            buildType = "benchmark",
            durationSec = 30.0f,
            soc = "MT6789",
            asyncMode = true,
            decodeInputWaitMs = 1.2f,
            decodeOutputWaitMs = 4.2f,
            pacingWaitMs = 0.8f,
            updateTexImageMs = 0.9f,
            glDrawMs = 2.1f,
            swapMs = 1.1f,
            gpuMs = 1.7f,
            texUploadsPerFrame = 0.0f,
            texUploadKbPerFrame = 0.0f,
            readbackFallbacks = 0,
            integrityChecks = 30,
            integrityMismatches = 0,
            integrityMaxMae = 1.8f,
        )
        val report = result.formatReport()
        assertTrue(report.contains("GL (async)"))
        assertTrue(report.contains("UpdateTex/Pace"))
        assertTrue(report.contains("GLDraw / Swap"))
        assertTrue(report.contains("GPU 1.70"))
        assertTrue(report.contains("Readbacks      : 0"))
        assertTrue(report.contains("Integrity chk  : 30/30 ok (mismatch 0, maxMAE 1.8)"))
    }

    // --- Part 4: Quality badge & transport labels ---

    @Test
    fun qualityBadgeLabelsMatchDropdownOptions() {
        assertEquals("Auto", previewTierBadgeText(PreviewTier.AUTO))
        assertEquals("480p", previewTierBadgeText(PreviewTier.P480))
        assertEquals("720p", previewTierBadgeText(PreviewTier.P720))
        assertEquals("FHD", previewTierBadgeText(PreviewTier.FULL))
    }

    @Test
    fun isPlayheadBetweenKeyframesMatchesOnlyStrictlyBetweenTwoKeys() {
        val clip = clipWithKeys(500_000L, 2_500_000L)
        assertTrue(isPlayheadBetweenKeyframes(clip, 2_000_000L))
        assertFalse(isPlayheadBetweenKeyframes(clip, 1_500_000L))
        assertFalse(isPlayheadBetweenKeyframes(clip, 1_200_000L))
        assertFalse(isPlayheadBetweenKeyframes(clip, 3_800_000L))
    }
}
