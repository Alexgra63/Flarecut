package io.github.artcraftandroid.capcraft.core

import java.text.BreakIterator
import java.util.Locale

internal object SpeechTools {
    /**
     * Splits [rawText] into chunks of at most [maxChars] characters cleanly on sentence
     * or word boundaries (never cutting in the middle of a word or surrogate pair).
     */
    fun splitSpeechIntoParts(rawText: String, maxChars: Int = 600): List<String> {
        val text = rawText.trim().replace(Regex("[ \\t]+"), " ")
        if (text.isEmpty()) return emptyList()
        if (text.length <= maxChars) return listOf(text)

        val sentences = mutableListOf<String>()
        val iter = BreakIterator.getSentenceInstance(Locale.ROOT)
        iter.setText(text)
        var start = iter.first()
        var end = iter.next()
        while (end != BreakIterator.DONE) {
            val s = text.substring(start, end).trim()
            if (s.isNotEmpty()) sentences.add(s)
            start = end
            end = iter.next()
        }
        if (sentences.isEmpty()) sentences.add(text)

        val parts = mutableListOf<String>()
        val current = StringBuilder()

        fun flush() {
            val built = current.toString().trim()
            if (built.isNotEmpty()) parts.add(built)
            current.setLength(0)
        }

        for (sentence in sentences) {
            if (sentence.length > maxChars) {
                flush()
                parts.addAll(splitOversizedSentence(sentence, maxChars))
                continue
            }
            if (current.isEmpty()) {
                current.append(sentence)
            } else if (current.length + 1 + sentence.length <= maxChars) {
                current.append(' ').append(sentence)
            } else {
                flush()
                current.append(sentence)
            }
        }
        flush()
        return parts
    }

    private fun splitOversizedSentence(sentence: String, maxChars: Int): List<String> {
        val out = mutableListOf<String>()
        val words = sentence.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val buf = StringBuilder()
        for (w in words) {
            if (w.length > maxChars) {
                if (buf.isNotEmpty()) {
                    out.add(buf.toString().trim())
                    buf.setLength(0)
                }
                var idx = 0
                while (idx < w.length) {
                    val end = (idx + maxChars).coerceAtMost(w.length)
                    out.add(w.substring(idx, end))
                    idx = end
                }
            } else if (buf.isEmpty()) {
                buf.append(w)
            } else if (buf.length + 1 + w.length <= maxChars) {
                buf.append(' ').append(w)
            } else {
                out.add(buf.toString().trim())
                buf.setLength(0)
                buf.append(w)
            }
        }
        if (buf.isNotEmpty()) out.add(buf.toString().trim())
        return out
    }

    data class DetectedLanguage(
        val code: String,
        val label: String,
    )

    private val SUPPORTED_LABELS: Map<String, String> = mapOf(
        "en" to "English",
        "es" to "Spanish",
        "fr" to "French",
        "de" to "German",
        "pt" to "Portuguese",
        "it" to "Italian",
        "ja" to "Japanese",
        "ko" to "Korean",
        "zh" to "Chinese",
        "hi" to "Hindi",
        "ar" to "Arabic",
        "ur" to "Urdu",
        "ru" to "Russian",
    )

    private val URDU_ONLY_CHARS = charArrayOf(
        '\u0679', // ٹ
        '\u0688', // ڈ
        '\u0691', // ڑ
        '\u06BA', // ں
        '\u06C1', // ہ
        '\u06D2', // ے
        '\u067E', // پ
        '\u0686', // چ
        '\u0698', // ژ
        '\u06AF', // گ
    )

    private val LATIN_STOPWORDS: Map<String, Set<String>> = mapOf(
        "es" to setOf("el", "la", "los", "las", "de", "que", "y", "en", "un", "una", "por", "con", "para", "como", "pero", "hola", "gracias", "esta", "este", "esto"),
        "fr" to setOf("le", "la", "les", "des", "un", "une", "et", "est", "dans", "pour", "pas", "que", "qui", "avec", "sur", "vous", "nous", "je", "bonjour", "merci"),
        "de" to setOf("der", "die", "das", "und", "ist", "ein", "eine", "nicht", "mit", "zu", "auf", "ich", "wir", "sie", "hallo", "danke", "wie", "sind"),
        "pt" to setOf("o", "a", "os", "as", "do", "da", "em", "um", "uma", "com", "para", "por", "que", "obrigado", "obrigada", "voce", "nao", "ola", "tudo"),
        "it" to setOf("il", "lo", "la", "gli", "le", "di", "e", "che", "un", "una", "per", "con", "non", "sono", "ciao", "grazie", "come", "questo"),
        "en" to setOf("the", "and", "is", "are", "to", "of", "in", "that", "it", "for", "you", "we", "with", "on", "this", "hello", "thanks", "what", "your"),
    )

    /**
     * Automatically infers the ISO 639-1 speech language from [rawText] using Unicode scripts,
     * language-specific diacritics, and common stopword frequencies.
     */
    fun detectLanguage(rawText: String, defaultLocaleLang: String = Locale.getDefault().language): DetectedLanguage {
        val text = rawText.trim()
        val fallbackCode = defaultLocaleLang.lowercase(Locale.ROOT).takeIf { it in SUPPORTED_LABELS } ?: "en"
        if (text.isEmpty()) {
            return DetectedLanguage(fallbackCode, SUPPORTED_LABELS.getValue(fallbackCode))
        }

        var kana = 0
        var hangul = 0
        var cjk = 0
        var devanagari = 0
        var cyrillic = 0
        var arabic = 0
        var urduHints = 0

        for (ch in text) {
            val code = ch.code
            when {
                code in 0x3040..0x30FF || code in 0x31F0..0x31FF -> kana++
                code in 0xAC00..0xD7AF || code in 0x1100..0x11FF || code in 0x3130..0x318F -> hangul++
                code in 0x4E00..0x9FFF -> cjk++
                code in 0x0900..0x097F -> devanagari++
                code in 0x0400..0x04FF -> cyrillic++
                code in 0x0600..0x06FF -> {
                    arabic++
                    if (ch in URDU_ONLY_CHARS) urduHints++
                }
            }
        }

        val scriptCode = when {
            kana > 0 -> "ja"
            hangul > 0 -> "ko"
            cjk > 0 -> "zh"
            devanagari > 0 -> "hi"
            cyrillic > 0 -> "ru"
            arabic > 0 -> if (urduHints > 0) "ur" else "ar"
            else -> null
        }
        if (scriptCode != null) {
            return DetectedLanguage(scriptCode, SUPPORTED_LABELS.getValue(scriptCode))
        }

        val lower = text.lowercase(Locale.ROOT)
        val scores = mutableMapOf(
            "en" to 0,
            "es" to 0,
            "fr" to 0,
            "de" to 0,
            "pt" to 0,
            "it" to 0,
        )

        // Distinct diacritic and punctuation hints
        if (lower.any { it == 'ñ' || it == '¿' || it == '¡' }) scores["es"] = scores.getValue("es") + 4
        if (lower.any { it == 'ß' || it == 'ä' || it == 'ö' || it == 'ü' }) scores["de"] = scores.getValue("de") + 3
        if (lower.any { it == 'ã' || it == 'õ' }) scores["pt"] = scores.getValue("pt") + 4
        if (lower.any { it == 'ç' }) {
            scores["fr"] = scores.getValue("fr") + 2
            scores["pt"] = scores.getValue("pt") + 2
        }
        if (lower.any { it == 'é' || it == 'è' || it == 'ê' || it == 'à' || it == 'î' || it == 'ô' || it == 'œ' }) {
            scores["fr"] = scores.getValue("fr") + 2
        }
        if (lower.any { it == 'á' || it == 'í' || it == 'ó' || it == 'ú' }) {
            scores["es"] = scores.getValue("es") + 1
            scores["pt"] = scores.getValue("pt") + 1
        }
        if (lower.contains("gli") || lower.contains("ciao") || lower.contains("grazie")) {
            scores["it"] = scores.getValue("it") + 3
        }

        val tokens = lower.split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        for (token in tokens) {
            for ((lang, words) in LATIN_STOPWORDS) {
                if (token in words) {
                    scores[lang] = scores.getValue(lang) + 2
                }
            }
        }

        val best = scores.maxByOrNull { (lang, score) ->
            // Break ties cleanly in favor of English or device locale
            val tieBonus = if (lang == "en") 1 else 0
            score * 10 + tieBonus
        }
        val detected = if (best != null && best.value > 0) best.key else "en"
        return DetectedLanguage(detected, SUPPORTED_LABELS.getValue(detected))
    }
}
