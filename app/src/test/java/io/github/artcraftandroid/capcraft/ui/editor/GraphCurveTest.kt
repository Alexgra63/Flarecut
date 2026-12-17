package io.github.artcraftandroid.capcraft.ui.editor

import io.github.artcraftandroid.capcraft.core.ClipView
import io.github.artcraftandroid.capcraft.core.TimelineState
import io.github.artcraftandroid.capcraft.ui.editor.panels.GRAPH_PRESETS
import io.github.artcraftandroid.capcraft.ui.editor.panels.flipGraphPoints
import io.github.artcraftandroid.capcraft.ui.editor.panels.matchesGraphPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphCurveTest {

    private fun clipWithKeys(keysUs: List<Long>, startUs: Long = 1_000_000L, durationUs: Long = 4_000_000L) =
        ClipView(
            id = "c1",
            trackId = "tr1",
            kind = "video",
            mediaId = "m1",
            name = "clip",
            path = "",
            startUs = startUs,
            durationUs = durationUs,
            sourceStartUs = 0L,
            mediaDurationUs = durationUs,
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
            keysUs = keysUs,
            json = "{}",
        )

    @Test
    fun isPlayheadBetweenKeyframes_onlyTrueStrictlyBetweenTwoKeyframes() {
        val noKeys = clipWithKeys(emptyList())
        assertFalse(isPlayheadBetweenKeyframes(noKeys, 2_000_000L))

        val oneKey = clipWithKeys(listOf(500_000L))
        assertFalse(isPlayheadBetweenKeyframes(oneKey, 2_000_000L))

        val twoKeys = clipWithKeys(listOf(500_000L, 2_500_000L), startUs = 1_000_000L)
        // Before first keyframe (abs 1.5s)
        assertFalse(isPlayheadBetweenKeyframes(twoKeys, 1_200_000L))
        // On first keyframe
        assertFalse(isPlayheadBetweenKeyframes(twoKeys, 1_500_000L))
        // Near first keyframe within 34ms tolerance
        assertFalse(isPlayheadBetweenKeyframes(twoKeys, 1_520_000L))
        // Strictly between first (1.5s) and second (3.5s)
        assertTrue(isPlayheadBetweenKeyframes(twoKeys, 2_500_000L))
        // On second keyframe (3.5s)
        assertFalse(isPlayheadBetweenKeyframes(twoKeys, 3_500_000L))
        // After second keyframe
        assertFalse(isPlayheadBetweenKeyframes(twoKeys, 4_000_000L))
    }

    @Test
    fun flipGraphPoints_mirrorsEaseInAndEaseOut() {
        val easeIn = GRAPH_PRESETS.first { it.id == "ease_in" }.points
        val easeOut = GRAPH_PRESETS.first { it.id == "ease_out" }.points
        val flippedIn = flipGraphPoints(easeIn)
        assertTrue(matchesGraphPreset(flippedIn, easeOut))
        val flippedOut = flipGraphPoints(easeOut)
        assertTrue(matchesGraphPreset(flippedOut, easeIn))
    }

    @Test
    fun matchesGraphPreset_recognizesLegacyAndQuarterLinearAsSame() {
        val legacyLinear = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        val linearPreset = GRAPH_PRESETS.first { it.id == "linear" }.points
        assertTrue(matchesGraphPreset(legacyLinear, linearPreset))
        assertFalse(matchesGraphPreset(doubleArrayOf(0.42, 0.0, 1.0, 1.0), linearPreset))
    }

    @Test
    fun cubicBezierEase_evaluatesLinearEaseInEaseOutAndOvershoot() {
        val linearMid = TimelineState.cubicBezierEase(0.5, 0.25, 0.25, 0.75, 0.75)
        assertEquals(0.5, linearMid, 0.002)

        val easeInQuarter = TimelineState.cubicBezierEase(0.25, 0.42, 0.0, 1.0, 1.0)
        val easeOutQuarter = TimelineState.cubicBezierEase(0.25, 0.0, 0.0, 0.58, 1.0)
        // Ease-in starts slower than linear; ease-out starts faster than linear.
        assertTrue(easeInQuarter < 0.25)
        assertTrue(easeOutQuarter > 0.25)

        val overshootNearEnd = TimelineState.cubicBezierEase(0.75, 0.34, 1.56, 0.64, 1.0)
        assertTrue(overshootNearEnd > 1.0)

        assertEquals(0.0, TimelineState.cubicBezierEase(0.0, 0.42, 0.0, 0.58, 1.0), 1e-6)
        assertEquals(1.0, TimelineState.cubicBezierEase(1.0, 0.42, 0.0, 0.58, 1.0), 1e-6)
    }
}
