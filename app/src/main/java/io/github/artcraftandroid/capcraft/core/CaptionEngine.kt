package io.github.artcraftandroid.capcraft.core

import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

data class CaptionWord(
    val text: String,
    val startUs: Long,
    val endUs: Long,
)

data class CaptionCue(
    val id: String,
    val text: String,
    val startUs: Long,
    val endUs: Long,
    val wordStart: Int = -1,
    val wordEnd: Int = -1,
    val handEdited: Boolean = false,
    val captionGroupId: String = "",
    val sourceClipId: String = "",
) {
    val durationUs: Long
        get() = (endUs - startUs).coerceAtLeast(0L)
}

data class CaptionGroupConfig(
    val maxWords: Int = 4,
    val maxCharsPerLine: Int = 24,
    val maxLines: Int = 2,
    val maxDurationUs: Long = 2_500_000L,
    val breakOnPunctuation: Boolean = true,
    val breakOnPauseUs: Long = 350_000L,
    val minDurationUs: Long = 300_000L,
) {
    fun normalized(): CaptionGroupConfig = copy(
        maxWords = maxWords.coerceIn(1, 12),
        maxCharsPerLine = maxCharsPerLine.coerceIn(10, 48),
        maxLines = maxLines.coerceIn(1, 2),
        maxDurationUs = maxDurationUs.coerceIn(800_000L, 10_000_000L),
        breakOnPauseUs = breakOnPauseUs.coerceAtLeast(100_000L),
        minDurationUs = minDurationUs.coerceIn(200_000L, 1_500_000L),
    )
}

sealed interface SplitOutcome {
    data class Split(val left: CaptionCue, val right: CaptionCue) : SplitOutcome
    data class Unchanged(val cue: CaptionCue, val reason: String) : SplitOutcome
}

object CaptionBuilder {
    const val MIN_CUE_DURATION_US: Long = 200_000L

    /** Maps UI slider 0f (compact) .. 1f (detailed) to grouping config with sensible defaults near 0.4f. */
    fun configForSizeSlider(level: Float): CaptionGroupConfig {
        val t = level.coerceIn(0f, 1f)
        return when {
            t < 0.25f -> CaptionGroupConfig(
                maxWords = 2,
                maxCharsPerLine = 16,
                maxLines = 1,
                maxDurationUs = 1_600_000L,
            )
            t < 0.55f -> CaptionGroupConfig(
                maxWords = 4,
                maxCharsPerLine = 24,
                maxLines = 2,
                maxDurationUs = 2_500_000L,
            )
            t < 0.8f -> CaptionGroupConfig(
                maxWords = 7,
                maxCharsPerLine = 30,
                maxLines = 2,
                maxDurationUs = 3_500_000L,
            )
            else -> CaptionGroupConfig(
                maxWords = 11,
                maxCharsPerLine = 36,
                maxLines = 2,
                maxDurationUs = 5_000_000L,
            )
        }
    }

    fun groupWords(
        words: List<CaptionWord>,
        config: CaptionGroupConfig = CaptionGroupConfig(),
        sourceClipId: String = "",
        captionGroupId: String = "grp_1",
        idPrefix: String = "cap_",
        lyricsPrefix: Boolean = false,
    ): List<CaptionCue> {
        val cfg = config.normalized()
        val cleanWords = words.mapNotNull { w ->
            val t = w.text.trim()
            if (t.isEmpty()) null else CaptionWord(t, w.startUs.coerceAtLeast(0L), max(w.startUs + 20_000L, w.endUs))
        }
        if (cleanWords.isEmpty()) return emptyList()

        val rawCues = ArrayList<CaptionCue>()
        var idx = 0
        var cueNum = 1
        while (idx < cleanWords.size) {
            val groupStartIdx = idx
            val groupWords = ArrayList<CaptionWord>(cfg.maxWords)
            while (idx < cleanWords.size) {
                val candidate = cleanWords[idx]
                if (groupWords.isEmpty()) {
                    groupWords.add(candidate)
                    idx++
                    if (shouldEndAfterWord(candidate.text, cfg)) break
                    continue
                }
                val prev = groupWords.last()
                val pauseUs = candidate.startUs - prev.endUs
                if (pauseUs > cfg.breakOnPauseUs) break
                if (groupWords.size >= cfg.maxWords) break
                val spanUs = candidate.endUs - groupWords.first().startUs
                if (spanUs > cfg.maxDurationUs) break

                val tentative = groupWords + candidate
                val formatted = formatLines(tentative.map { it.text }, cfg.maxCharsPerLine, cfg.maxLines)
                if (formatted == null) break

                groupWords.add(candidate)
                idx++
                if (shouldEndAfterWord(candidate.text, cfg)) break
            }

            val joined = formatLinesStrict(groupWords.map { it.text }, cfg.maxCharsPerLine, cfg.maxLines)
            val content = if (lyricsPrefix && !joined.startsWith("♪")) "♪ $joined" else joined
            val s = groupWords.first().startUs
            val e = max(s + cfg.minDurationUs, groupWords.last().endUs)
            rawCues.add(
                CaptionCue(
                    id = "$idPrefix${cueNum++}",
                    text = content,
                    startUs = s,
                    endUs = e,
                    wordStart = groupStartIdx,
                    wordEnd = idx,
                    handEdited = false,
                    captionGroupId = captionGroupId,
                    sourceClipId = sourceClipId,
                ),
            )
        }
        return normalizeAndValidate(rawCues, minDurationUs = MIN_CUE_DURATION_US)
    }

    private fun shouldEndAfterWord(token: String, cfg: CaptionGroupConfig): Boolean {
        if (!cfg.breakOnPunctuation) return false
        val trimmed = token.trimEnd()
        if (trimmed.isEmpty()) return false
        val last = trimmed.last()
        return last == '.' || last == '!' || last == '?' ||
            last == '。' || last == '！' || last == '？' ||
            last == ';' || last == '；'
    }

    internal fun containsCjkOrNoSpaceScript(text: String): Boolean {
        for (i in text.indices) {
            val cp = text.codePointAt(i)
            val block = Character.UnicodeBlock.of(cp)
            if (block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
                block == Character.UnicodeBlock.HIRAGANA ||
                block == Character.UnicodeBlock.KATAKANA ||
                block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
                block == Character.UnicodeBlock.THAI
            ) {
                return true
            }
        }
        return false
    }

    internal fun joinTokens(tokens: List<String>): String {
        if (tokens.isEmpty()) return ""
        val sb = StringBuilder()
        for (t in tokens) {
            val clean = t.trim()
            if (clean.isEmpty()) continue
            if (sb.isEmpty()) {
                sb.append(clean)
            } else {
                val prevChar = sb.last()
                val nextChar = clean.first()
                val noSpace = (containsCjkOrNoSpaceScript(prevChar.toString()) && containsCjkOrNoSpaceScript(clean)) ||
                    (nextChar in setOf('.', ',', '!', '?', ';', ':', '。', '，', '！', '？', '、', '；', '：'))
                if (!noSpace) sb.append(' ')
                sb.append(clean)
            }
        }
        return sb.toString()
    }

    private fun formatLines(tokens: List<String>, maxCharsPerLine: Int, maxLines: Int): String? {
        val single = joinTokens(tokens)
        if (single.length <= maxCharsPerLine) return single
        if (maxLines < 2 || tokens.size < 2) return null

        var bestSplit = -1
        var bestBalance = Int.MAX_VALUE
        for (split in 1 until tokens.size) {
            val line1 = joinTokens(tokens.subList(0, split))
            val line2 = joinTokens(tokens.subList(split, tokens.size))
            if (line1.length <= maxCharsPerLine && line2.length <= maxCharsPerLine) {
                val diff = abs(line1.length - line2.length)
                if (diff < bestBalance) {
                    bestBalance = diff
                    bestSplit = split
                }
            }
        }
        if (bestSplit < 0) return null
        val l1 = joinTokens(tokens.subList(0, bestSplit))
        val l2 = joinTokens(tokens.subList(bestSplit, tokens.size))
        return "$l1\n$l2"
    }

    private fun formatLinesStrict(tokens: List<String>, maxCharsPerLine: Int, maxLines: Int): String {
        return formatLines(tokens, maxCharsPerLine, maxLines) ?: joinTokens(tokens)
    }

    /** Enforces sorted, non-overlapping cues with start < end and duration >= minDurationUs. */
    fun normalizeAndValidate(
        cues: List<CaptionCue>,
        minDurationUs: Long = MIN_CUE_DURATION_US,
    ): List<CaptionCue> {
        if (cues.isEmpty()) return emptyList()
        val sorted = cues.sortedBy { it.startUs }.toMutableList()
        val out = ArrayList<CaptionCue>(sorted.size)
        for (i in sorted.indices) {
            val cur = sorted[i]
            val prevEnd = out.lastOrNull()?.endUs ?: 0L
            val nextStart = sorted.getOrNull(i + 1)?.startUs ?: Long.MAX_VALUE
            var s = max(cur.startUs, prevEnd)
            var e = max(s + minDurationUs, cur.endUs)
            if (nextStart < Long.MAX_VALUE && e > nextStart) {
                // Keep non-overlapping: shrink end down to nextStart if still >= minDurationUs,
                // otherwise push nextStart in next iteration cleanly without compressing below minDurationUs.
                if (nextStart - s >= minDurationUs) {
                    e = nextStart
                }
            }
            out.add(cur.copy(startUs = s, endUs = e))
        }
        return out
    }
}

object CaptionSplitter {
    const val MIN_DURATION_US: Long = CaptionBuilder.MIN_CUE_DURATION_US

    internal data class TextToken(
        val text: String,
        val charStart: Int,
        val charEnd: Int,
        val wordIndex: Int,
    )

    internal fun tokenizeText(raw: String): List<TextToken> {
        val text = raw
        if (text.isBlank()) return emptyList()
        val out = ArrayList<TextToken>()
        var i = 0
        var wordIdx = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (Character.isWhitespace(cp)) {
                i += Character.charCount(cp)
                continue
            }
            if (isCjkLetter(cp)) {
                // Consume CJK ideograph plus any immediately trailing punctuation as one unit
                val start = i
                i += Character.charCount(cp)
                while (i < text.length) {
                    val nextCp = text.codePointAt(i)
                    if (isCjkTrailingPunctuation(nextCp)) {
                        i += Character.charCount(nextCp)
                    } else {
                        break
                    }
                }
                out.add(TextToken(text.substring(start, i), start, i, wordIdx++))
            } else {
                val start = i
                while (i < text.length) {
                    val curCp = text.codePointAt(i)
                    if (Character.isWhitespace(curCp) || isCjkLetter(curCp)) break
                    i += Character.charCount(curCp)
                }
                val seg = text.substring(start, i)
                out.add(TextToken(seg, start, i, wordIdx++))
            }
        }
        return out
    }

    private fun isCjkLetter(cp: Int): Boolean {
        val block = Character.UnicodeBlock.of(cp)
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.HANGUL_SYLLABLES
    }

    private fun isCjkTrailingPunctuation(cp: Int): Boolean =
        cp == '。'.code || cp == '，'.code || cp == '！'.code || cp == '？'.code ||
            cp == '、'.code || cp == '；'.code || cp == '：'.code

    /**
     * Resolves timestamps for the cue's [tokens] using [sidecarWords] when aligned,
     * falling back to proportional character-length timing across [cue.startUs, cue.endUs].
     */
    private fun wordRangesForCue(cue: CaptionCue, sidecarWords: List<CaptionWord>, tokens: List<TextToken>): List<Pair<Long, Long>> {
        if (tokens.isEmpty()) return emptyList()
        if (cue.wordStart >= 0 && cue.wordEnd > cue.wordStart && cue.wordEnd <= sidecarWords.size) {
            val slice = sidecarWords.subList(cue.wordStart, cue.wordEnd)
            if (slice.size == tokens.size) {
                return slice.mapIndexed { idx, w ->
                    val s = if (idx == 0) cue.startUs else w.startUs.coerceIn(cue.startUs, cue.endUs)
                    val e = if (idx == slice.lastIndex) cue.endUs else w.endUs.coerceIn(s, cue.endUs)
                    s to e
                }
            }
        }
        val totalDur = (cue.endUs - cue.startUs).coerceAtLeast(1L)
        val weights = tokens.map { graphemeCount(it.text).coerceAtLeast(1) }
        val totalWeight = weights.sum().coerceAtLeast(1)
        var cursorUs = cue.startUs
        var accWeight = 0
        return tokens.mapIndexed { idx, _ ->
            val s = cursorUs
            accWeight += weights[idx]
            val e = if (idx == tokens.lastIndex) {
                cue.endUs
            } else {
                cue.startUs + ((totalDur.toDouble() * accWeight) / totalWeight).roundToLong()
            }
            cursorUs = max(s, e)
            s to cursorUs
        }
    }

    private fun graphemeCount(s: String): Int {
        val it = BreakIterator.getCharacterInstance(Locale.ROOT)
        it.setText(s)
        var count = 0
        while (it.next() != BreakIterator.DONE) count++
        return count
    }

    /** Snaps raw character index onto a valid UTF-16 grapheme boundary inside [0, text.length]. */
    private fun snapToGraphemeBoundary(text: String, cursorIndex: Int): Int {
        if (cursorIndex <= 0) return 0
        if (cursorIndex >= text.length) return text.length
        val it = BreakIterator.getCharacterInstance(Locale.ROOT)
        it.setText(text)
        val following = it.following(cursorIndex.coerceIn(0, text.length - 1))
        val prev = it.previous()
        return if (abs(cursorIndex - prev) <= abs(following - cursorIndex)) prev else following
    }

    /**
     * Splits [cue] at [cursorIndex] ONLY at word boundaries using API word timestamps when available.
     * Never splits inside an alphabetic word or surrogate pair / emoji.
     * Enforces outer boundaries, start < end, and >= 0.2s per part.
     */
    fun splitAtCursor(
        cue: CaptionCue,
        cursorIndex: Int,
        sidecarWords: List<CaptionWord> = emptyList(),
        newRightId: String = "${cue.id}_b",
    ): SplitOutcome {
        val text = cue.text
        if (text.isBlank()) return SplitOutcome.Unchanged(cue, "Caption text is empty.")
        val safeCursor = snapToGraphemeBoundary(text, cursorIndex)
        if (safeCursor <= 0 || safeCursor >= text.length) {
            return SplitOutcome.Unchanged(cue, "Move the cursor inside the caption to split.")
        }
        if (cue.durationUs < MIN_DURATION_US * 2) {
            return SplitOutcome.Unchanged(cue, "Caption is too short to split (min 0.4s).")
        }

        val tokens = tokenizeText(text)
        if (tokens.size < 2) {
            return SplitOutcome.Unchanged(cue, "Single-word captions cannot be split at cursor.")
        }

        // Choose nearest word boundary split index k in 1 until tokens.size
        var bestK = 1
        var bestDist = Int.MAX_VALUE
        for (k in 1 until tokens.size) {
            val prevEnd = tokens[k - 1].charEnd
            val nextStart = tokens[k].charStart
            val dist = when {
                safeCursor in prevEnd..nextStart -> 0
                safeCursor < prevEnd -> prevEnd - safeCursor
                else -> safeCursor - nextStart
            }
            if (dist < bestDist) {
                bestDist = dist
                bestK = k
            }
        }

        val leftText = CaptionBuilder.joinTokens(tokens.subList(0, bestK).map { it.text })
        val rightText = CaptionBuilder.joinTokens(tokens.subList(bestK, tokens.size).map { it.text })
        if (leftText.isBlank() || rightText.isBlank()) {
            return SplitOutcome.Unchanged(cue, "Cannot create an empty caption.")
        }

        val ranges = wordRangesForCue(cue, sidecarWords, tokens)
        val rawBoundaryUs = (ranges[bestK - 1].second + ranges[bestK].first) / 2L
        val splitUs = rawBoundaryUs.coerceIn(cue.startUs + MIN_DURATION_US, cue.endUs - MIN_DURATION_US)

        val hasWords = cue.wordStart >= 0 && cue.wordEnd > cue.wordStart && (cue.wordEnd - cue.wordStart) == tokens.size
        val splitWordIdx = if (hasWords) cue.wordStart + bestK else -1

        val left = cue.copy(
            text = leftText,
            endUs = splitUs,
            wordEnd = if (hasWords) splitWordIdx else cue.wordEnd,
        )
        val right = cue.copy(
            id = newRightId,
            text = rightText,
            startUs = splitUs,
            endUs = cue.endUs,
            wordStart = if (hasWords) splitWordIdx else cue.wordStart,
            wordEnd = cue.wordEnd,
        )
        return SplitOutcome.Split(left, right)
    }

    fun splitAtPlayhead(
        cue: CaptionCue,
        playheadUs: Long,
        sidecarWords: List<CaptionWord> = emptyList(),
        newRightId: String = "${cue.id}_b",
    ): SplitOutcome {
        if (cue.durationUs < MIN_DURATION_US * 2) {
            return SplitOutcome.Unchanged(cue, "Caption is too short to split (min 0.4s).")
        }
        val clampedUs = playheadUs.coerceIn(cue.startUs + MIN_DURATION_US, cue.endUs - MIN_DURATION_US)
        if (playheadUs <= cue.startUs + 30_000L || playheadUs >= cue.endUs - 30_000L) {
            return SplitOutcome.Unchanged(cue, "Move the playhead inside the caption to split it.")
        }

        val tokens = tokenizeText(cue.text)
        if (tokens.size < 2) {
            val left = cue.copy(endUs = clampedUs, handEdited = true)
            val right = cue.copy(id = newRightId, startUs = clampedUs, endUs = cue.endUs, handEdited = true)
            return SplitOutcome.Split(left, right)
        }

        val ranges = wordRangesForCue(cue, sidecarWords, tokens)
        var bestK = 1
        var bestDist = Long.MAX_VALUE
        for (k in 1 until tokens.size) {
            val boundaryUs = (ranges[k - 1].second + ranges[k].first) / 2L
            val d = abs(boundaryUs - clampedUs)
            if (d < bestDist) {
                bestDist = d
                bestK = k
            }
        }
        val leftText = CaptionBuilder.joinTokens(tokens.subList(0, bestK).map { it.text })
        val rightText = CaptionBuilder.joinTokens(tokens.subList(bestK, tokens.size).map { it.text })
        val hasWords = cue.wordStart >= 0 && cue.wordEnd > cue.wordStart && (cue.wordEnd - cue.wordStart) == tokens.size
        val splitWordIdx = if (hasWords) cue.wordStart + bestK else -1

        val left = cue.copy(
            text = leftText,
            endUs = clampedUs,
            wordEnd = if (hasWords) splitWordIdx else cue.wordEnd,
        )
        val right = cue.copy(
            id = newRightId,
            text = rightText,
            startUs = clampedUs,
            endUs = cue.endUs,
            wordStart = if (hasWords) splitWordIdx else cue.wordStart,
            wordEnd = cue.wordEnd,
        )
        return SplitOutcome.Split(left, right)
    }

    fun splitIntoSingleWords(
        cue: CaptionCue,
        sidecarWords: List<CaptionWord> = emptyList(),
        idProvider: (Int) -> String = { idx -> "${cue.id}_w$idx" },
    ): List<CaptionCue> {
        val tokens = tokenizeText(cue.text)
        if (tokens.size <= 1) return listOf(cue)
        val maxParts = (cue.durationUs / MIN_DURATION_US).toInt()
        if (maxParts < 2) return listOf(cue)

        // If total duration supports 1 word per cue (>= 0.2s each), do exact 1 word per cue;
        // otherwise pack adjacent words so every part meets MIN_DURATION_US without violating outer bounds.
        val groupCount = min(tokens.size, maxParts)
        val ranges = wordRangesForCue(cue, sidecarWords, tokens)

        val buckets = ArrayList<MutableList<Int>>(groupCount)
        if (groupCount == tokens.size) {
            for (i in tokens.indices) buckets.add(mutableListOf(i))
        } else {
            val step = tokens.size.toDouble() / groupCount
            for (g in 0 until groupCount) {
                val startIdx = (g * step).toInt().coerceIn(0, tokens.lastIndex)
                val endIdx = if (g == groupCount - 1) tokens.size else ((g + 1) * step).toInt().coerceIn(startIdx + 1, tokens.size)
                buckets.add((startIdx until endIdx).toMutableList())
            }
        }

        // Compute raw ends from API timestamps and redistribute cleanly so each cue >= MIN_DURATION_US
        val rawDurations = LongArray(buckets.size) { idx ->
            val b = buckets[idx]
            val s = if (idx == 0) cue.startUs else ranges[b.first()].first
            val e = if (idx == buckets.lastIndex) cue.endUs else (ranges[b.last()].second + ranges[buckets[idx + 1].first()].first) / 2L
            (e - s).coerceAtLeast(MIN_DURATION_US)
        }
        val excess = rawDurations.sum() - cue.durationUs
        if (excess > 0L) {
            var remainingToTrim = excess
            while (remainingToTrim > 0L) {
                var trimmedAny = false
                for (i in rawDurations.indices) {
                    val slack = rawDurations[i] - MIN_DURATION_US
                    if (slack > 0L) {
                        val take = min(slack, max(1L, remainingToTrim / rawDurations.size))
                        rawDurations[i] -= take
                        remainingToTrim -= take
                        trimmedAny = true
                        if (remainingToTrim <= 0L) break
                    }
                }
                if (!trimmedAny) break
            }
        } else if (excess < 0L) {
            rawDurations[rawDurations.lastIndex] += -excess
        }

        val hasWords = cue.wordStart >= 0 && cue.wordEnd > cue.wordStart && (cue.wordEnd - cue.wordStart) == tokens.size
        val out = ArrayList<CaptionCue>(buckets.size)
        var cursorUs = cue.startUs
        buckets.forEachIndexed { idx, wordIndices ->
            val dur = if (idx == buckets.lastIndex) (cue.endUs - cursorUs) else rawDurations[idx]
            val endUs = (cursorUs + dur).coerceAtMost(cue.endUs)
            val txt = CaptionBuilder.joinTokens(wordIndices.map { tokens[it].text })
            out.add(
                cue.copy(
                    id = if (idx == 0) cue.id else idProvider(idx),
                    text = txt,
                    startUs = cursorUs,
                    endUs = if (idx == buckets.lastIndex) cue.endUs else endUs,
                    wordStart = if (hasWords) cue.wordStart + wordIndices.first() else cue.wordStart,
                    wordEnd = if (hasWords) cue.wordStart + wordIndices.last() + 1 else cue.wordEnd,
                ),
            )
            cursorUs = endUs
        }
        return out
    }

    fun mergeWithNext(cues: List<CaptionCue>, index: Int): List<CaptionCue> {
        val sorted = cues.sortedBy { it.startUs }
        if (index !in 0 until sorted.lastIndex) return sorted
        val a = sorted[index]
        val b = sorted[index + 1]
        val mergedText = CaptionBuilder.joinTokens(listOf(a.text, b.text))
        val ws = if (a.wordStart >= 0 && b.wordStart >= 0) min(a.wordStart, b.wordStart) else -1
        val we = if (a.wordEnd >= 0 && b.wordEnd >= 0) max(a.wordEnd, b.wordEnd) else -1
        val merged = a.copy(
            text = mergedText,
            endUs = max(a.endUs, b.endUs),
            wordStart = ws,
            wordEnd = we,
            handEdited = a.handEdited || b.handEdited,
        )
        return sorted.mapIndexedNotNull { idx, c ->
            when (idx) {
                index -> merged
                index + 1 -> null
                else -> c
            }
        }
    }

    fun deleteCue(cues: List<CaptionCue>, index: Int): List<CaptionCue> {
        val sorted = cues.sortedBy { it.startUs }
        if (index !in sorted.indices) return sorted
        return sorted.filterIndexed { i, _ -> i != index }
    }

    fun editText(cue: CaptionCue, newText: String): CaptionCue {
        val cleaned = newText.trim()
        return cue.copy(text = cleaned.ifEmpty { cue.text }, handEdited = true)
    }
}

object SrtVttCodec {
    private val TIME_LINE_REGEX = Regex(
        """^\s*(?:(\d{1,3}):)?(\d{2}):(\d{2})[,.](\d{3})\s*-->\s*(?:(\d{1,3}):)?(\d{2}):(\d{2})[,.](\d{3})(?:[ \t].*)?$""",
    )
    private val HTML_TAG_REGEX = Regex("""</?(?:b|i|u|c(?:\.[^>\s]+)?|ruby|rt|v(?:\s+[^>]*)?)>""", RegexOption.IGNORE_CASE)

    fun formatSrt(cues: List<CaptionCue>): String {
        val sorted = cues.sortedBy { it.startUs }
        val sb = StringBuilder()
        sorted.forEachIndexed { idx, cue ->
            sb.append(idx + 1).append('\n')
            sb.append(formatTimestamp(cue.startUs, comma = true))
                .append(" --> ")
                .append(formatTimestamp(cue.endUs, comma = true))
                .append('\n')
            sb.append(cue.text.trim()).append("\n\n")
        }
        return sb.toString()
    }

    fun formatVtt(cues: List<CaptionCue>): String {
        val sorted = cues.sortedBy { it.startUs }
        val sb = StringBuilder("WEBVTT\n\n")
        sorted.forEach { cue ->
            sb.append(formatTimestamp(cue.startUs, comma = false))
                .append(" --> ")
                .append(formatTimestamp(cue.endUs, comma = false))
                .append('\n')
            sb.append(cue.text.trim()).append("\n\n")
        }
        return sb.toString()
    }

    fun parseSrtOrVtt(raw: String, sourceClipId: String = "imported", groupId: String = "grp_import"): List<CaptionCue> {
        val normalized = raw
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        val lines = normalized.lines()
        val out = ArrayList<CaptionCue>()
        var i = 0
        var cueNum = 1
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty() || line.startsWith("WEBVTT") || line.startsWith("NOTE") || line.startsWith("STYLE") || line.startsWith("REGION")) {
                if (line.startsWith("NOTE") || line.startsWith("STYLE") || line.startsWith("REGION")) {
                    while (i < lines.size && lines[i].isNotBlank()) i++
                }
                i++
                continue
            }
            val match = TIME_LINE_REGEX.matchEntire(lines[i])
            if (match == null) {
                i++
                continue
            }
            val startUs = parseTimestamp(match, 1)
            val endUs = parseTimestamp(match, 5)
            i++
            val bodyLines = ArrayList<String>()
            while (i < lines.size && lines[i].isNotBlank()) {
                val clean = lines[i].replace(HTML_TAG_REGEX, "").trim()
                if (clean.isNotEmpty()) bodyLines.add(clean)
                i++
            }
            val body = bodyLines.joinToString("\n").trim()
            if (body.isNotEmpty() && endUs > startUs) {
                out.add(
                    CaptionCue(
                        id = "imp_${cueNum++}",
                        text = body,
                        startUs = startUs,
                        endUs = max(startUs + CaptionBuilder.MIN_CUE_DURATION_US, endUs),
                        captionGroupId = groupId,
                        sourceClipId = sourceClipId,
                    ),
                )
            }
        }
        return CaptionBuilder.normalizeAndValidate(out)
    }

    private fun formatTimestamp(us: Long, comma: Boolean): String {
        val ms = (us / 1000L).coerceAtLeast(0L)
        val h = ms / 3_600_000L
        val m = (ms % 3_600_000L) / 60_000L
        val s = (ms % 60_000L) / 1000L
        val rem = ms % 1000L
        val sep = if (comma) ',' else '.'
        return String.format(Locale.US, "%02d:%02d:%02d%c%03d", h, m, s, sep, rem)
    }

    private fun parseTimestamp(m: MatchResult, groupOffset: Int): Long {
        val h = m.groupValues[groupOffset].toLongOrNull() ?: 0L
        val min = m.groupValues[groupOffset + 1].toLong()
        val sec = m.groupValues[groupOffset + 2].toLong()
        val ms = m.groupValues[groupOffset + 3].toLong()
        return ((h * 3600L + min * 60L + sec) * 1000L + ms) * 1000L
    }
}
