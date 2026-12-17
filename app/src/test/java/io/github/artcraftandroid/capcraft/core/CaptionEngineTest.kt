package io.github.artcraftandroid.capcraft.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionEngineTest {

    @Test
    fun emptyAndBlankInputsReturnEmpty() {
        assertTrue(CaptionBuilder.groupWords(emptyList()).isEmpty())
        val blankWords = listOf(CaptionWord("   ", 0L, 500_000L))
        assertTrue(CaptionBuilder.groupWords(blankWords).isEmpty())

        val blankCue = CaptionCue("c1", "   ", 0L, 2_000_000L)
        val outcome = CaptionSplitter.splitAtCursor(blankCue, 1)
        assertTrue(outcome is SplitOutcome.Unchanged)
    }

    @Test
    fun cursorAtEdgesAndSingleWordCannotSplit() {
        val cue = CaptionCue("c1", "Hello world today", 0L, 3_000_000L)
        assertTrue(CaptionSplitter.splitAtCursor(cue, 0) is SplitOutcome.Unchanged)
        assertTrue(CaptionSplitter.splitAtCursor(cue, cue.text.length) is SplitOutcome.Unchanged)

        val single = CaptionCue("c2", "Supercalifragilistic", 0L, 2_000_000L)
        assertTrue(CaptionSplitter.splitAtCursor(single, 6) is SplitOutcome.Unchanged)
    }

    @Test
    fun cursorInsideWordSnapsToNearestWordBoundaryNoMidWordSplit() {
        val cue = CaptionCue(
            id = "c1",
            text = "Hello beautiful world",
            startUs = 1_000_000L,
            endUs = 4_000_000L,
            wordStart = 0,
            wordEnd = 3,
        )
        val words = listOf(
            CaptionWord("Hello", 1_000_000L, 1_500_000L),
            CaptionWord("beautiful", 1_600_000L, 2_800_000L),
            CaptionWord("world", 2_900_000L, 4_000_000L),
        )
        // Cursor in middle of "beautiful" (around index 8) -> snaps cleanly to word boundary
        val outcome = CaptionSplitter.splitAtCursor(cue, 8, words, newRightId = "c1_b")
        assertTrue(outcome is SplitOutcome.Split)
        val split = outcome as SplitOutcome.Split
        assertEquals("Hello", split.left.text)
        assertEquals("beautiful world", split.right.text)
        assertEquals(1_000_000L, split.left.startUs)
        assertEquals(split.left.endUs, split.right.startUs)
        assertEquals(4_000_000L, split.right.endUs)
        assertTrue(split.left.durationUs >= CaptionSplitter.MIN_DURATION_US)
        assertTrue(split.right.durationUs >= CaptionSplitter.MIN_DURATION_US)
    }

    @Test
    fun handlesDoubleSpacesAndPunctuation() {
        val cue = CaptionCue("c1", "Wait,   what  happened!", 0L, 3_000_000L)
        val outcome = CaptionSplitter.splitAtCursor(cue, 7)
        assertTrue(outcome is SplitOutcome.Split)
        val split = outcome as SplitOutcome.Split
        assertEquals("Wait,", split.left.text)
        assertEquals("what happened!", split.right.text)

        val words = listOf(
            CaptionWord("Hi.", 0L, 400_000L),
            CaptionWord("Next", 450_000L, 900_000L),
            CaptionWord("sentence!", 920_000L, 1_500_000L),
        )
        val grouped = CaptionBuilder.groupWords(words, CaptionGroupConfig(maxWords = 6, breakOnPunctuation = true))
        assertEquals(2, grouped.size)
        assertEquals("Hi.", grouped[0].text)
        assertEquals("Next sentence!", grouped[1].text)
    }

    @Test
    fun handlesEmojiAndSurrogatePairsWithoutSplittingSurrogate() {
        val cue = CaptionCue("c1", "Go \uD83D\uDE80 fast now", 0L, 3_000_000L)
        val rocketLowSurrogateIdx = 4 // inside the surrogate pair for 🚀
        val outcome = CaptionSplitter.splitAtCursor(cue, rocketLowSurrogateIdx)
        assertTrue(outcome is SplitOutcome.Split)
        val split = outcome as SplitOutcome.Split
        // Surrogate pair remains completely intact
        assertTrue(split.left.text.contains("\uD83D\uDE80") || split.right.text.contains("\uD83D\uDE80"))
        assertEquals(
            cue.text.replace(Regex("\\s+"), " ").trim(),
            CaptionBuilder.joinTokens(listOf(split.left.text, split.right.text)),
        )
    }

    @Test
    fun handlesCjkTextSplittingAndJoining() {
        val cue = CaptionCue("c1", "你好世界！", 0L, 3_000_000L)
        val outcome = CaptionSplitter.splitAtCursor(cue, 2)
        assertTrue(outcome is SplitOutcome.Split)
        val split = outcome as SplitOutcome.Split
        assertEquals("你好", split.left.text)
        assertEquals("世界！", split.right.text)
    }

    @Test
    fun splitIntoSingleWordsAndMergeRestoresOuterBoundsAndMinDuration() {
        val cue = CaptionCue(
            id = "c1",
            text = "One two three four",
            startUs = 500_000L,
            endUs = 2_500_000L,
        )
        val parts = CaptionSplitter.splitIntoSingleWords(cue)
        assertEquals(4, parts.size)
        assertEquals(500_000L, parts.first().startUs)
        assertEquals(2_500_000L, parts.last().endUs)
        for (i in parts.indices) {
            assertTrue(parts[i].startUs < parts[i].endUs)
            assertTrue(parts[i].durationUs >= CaptionSplitter.MIN_DURATION_US)
            if (i > 0) assertTrue(parts[i - 1].endUs <= parts[i].startUs)
        }

        // Merge back sequentially
        var merged = parts
        while (merged.size > 1) {
            merged = CaptionSplitter.mergeWithNext(merged, 0)
        }
        assertEquals(1, merged.size)
        assertEquals("One two three four", merged.first().text)
        assertEquals(500_000L, merged.first().startUs)
        assertEquals(2_500_000L, merged.first().endUs)
    }

    @Test
    fun normalizeAndValidateFixesOverlapAndMinimumDuration() {
        val cues = listOf(
            CaptionCue("b", "Second", 1_000_000L, 1_100_000L),
            CaptionCue("a", "First", 200_000L, 1_500_000L),
        )
        val norm = CaptionBuilder.normalizeAndValidate(cues)
        assertEquals(2, norm.size)
        assertEquals("a", norm[0].id)
        assertEquals("b", norm[1].id)
        assertTrue(norm[0].durationUs >= CaptionBuilder.MIN_CUE_DURATION_US)
        assertTrue(norm[1].durationUs >= CaptionBuilder.MIN_CUE_DURATION_US)
        assertTrue(norm[0].endUs <= norm[1].startUs)
    }

    @Test
    fun srtAndVttRoundTripPreservesEditedTextAndOrder() {
        val cues = listOf(
            CaptionCue("c1", "First line\nsecond line", 500_000L, 2_100_000L),
            CaptionCue("c2", "Third line!", 2_500_000L, 4_000_000L),
        )
        val srt = SrtVttCodec.formatSrt(cues)
        val parsedSrt = SrtVttCodec.parseSrtOrVtt(srt)
        assertEquals(2, parsedSrt.size)
        assertEquals("First line\nsecond line", parsedSrt[0].text)
        assertEquals(500_000L, parsedSrt[0].startUs)
        assertEquals(2_100_000L, parsedSrt[0].endUs)

        val vtt = SrtVttCodec.formatVtt(cues)
        assertTrue(vtt.startsWith("WEBVTT"))
        val parsedVtt = SrtVttCodec.parseSrtOrVtt(vtt)
        assertEquals(2, parsedVtt.size)
        assertEquals("Third line!", parsedVtt[1].text)
        assertEquals(2_500_000L, parsedVtt[1].startUs)
    }
}
