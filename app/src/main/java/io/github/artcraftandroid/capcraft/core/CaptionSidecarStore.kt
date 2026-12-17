package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class CaptionSidecarData(
    val sourceId: String,
    val sourceKind: String,
    val sourceClipId: String,
    val language: String,
    val durationSec: Double,
    val text: String,
    val words: List<CaptionWord>,
    val lines: List<TranscriptLine>,
    val lyricsMode: Boolean = false,
)

internal object CaptionSidecarStore {
    private const val DIR_NAME = "captions"

    private fun sidecarFile(projectFolder: File, sourceId: String): File {
        val clean = sourceId.replace(Regex("[^A-Za-z0-9._-]+"), "_").ifEmpty { "default" }
        return File(File(projectFolder, DIR_NAME).apply { mkdirs() }, "$clean.json")
    }

    fun save(projectFolder: File, data: CaptionSidecarData) {
        val obj = JSONObject()
            .put("sourceId", data.sourceId)
            .put("sourceKind", data.sourceKind)
            .put("sourceClipId", data.sourceClipId)
            .put("language", data.language)
            .put("durationSec", data.durationSec)
            .put("text", data.text)
            .put("lyricsMode", data.lyricsMode)
            .put("updatedAt", System.currentTimeMillis())

        val wordsArr = JSONArray()
        data.words.forEach { w ->
            wordsArr.put(
                JSONObject()
                    .put("text", w.text)
                    .put("startUs", w.startUs)
                    .put("endUs", w.endUs),
            )
        }
        obj.put("words", wordsArr)

        val linesArr = JSONArray()
        data.lines.forEach { l ->
            linesArr.put(
                JSONObject()
                    .put("startUs", l.startUs)
                    .put("endUs", l.endUs)
                    .put("text", l.text),
            )
        }
        obj.put("lines", linesArr)

        val target = sidecarFile(projectFolder, data.sourceId)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(obj.toString(2), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(obj.toString(2), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun load(projectFolder: File, sourceId: String): CaptionSidecarData? {
        val file = sidecarFile(projectFolder, sourceId)
        if (!file.isFile) return null
        return runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val wordsArr = obj.optJSONArray("words") ?: JSONArray()
            val words = ArrayList<CaptionWord>(wordsArr.length())
            for (i in 0 until wordsArr.length()) {
                val w = wordsArr.optJSONObject(i) ?: continue
                val txt = w.optString("text")
                if (txt.isEmpty()) continue
                val sUs = if (w.has("startUs")) w.optLong("startUs") else secToUs(w.optDouble("start", 0.0))
                val eUs = if (w.has("endUs")) w.optLong("endUs") else secToUs(w.optDouble("end", 0.0))
                words.add(CaptionWord(txt, sUs, eUs.coerceAtLeast(sUs + 20_000L)))
            }
            val linesArr = obj.optJSONArray("lines") ?: JSONArray()
            val lines = ArrayList<TranscriptLine>(linesArr.length())
            for (i in 0 until linesArr.length()) {
                val l = linesArr.optJSONObject(i) ?: continue
                val txt = l.optString("text")
                if (txt.isEmpty()) continue
                lines.add(
                    TranscriptLine(
                        startUs = l.optLong("startUs", 0L),
                        endUs = l.optLong("endUs", 0L),
                        text = txt,
                    ),
                )
            }
            CaptionSidecarData(
                sourceId = obj.optString("sourceId", sourceId),
                sourceKind = obj.optString("sourceKind", "all"),
                sourceClipId = obj.optString("sourceClipId"),
                language = obj.optString("language"),
                durationSec = obj.optDouble("durationSec", 0.0),
                text = obj.optString("text"),
                words = words,
                lines = lines,
                lyricsMode = obj.optBoolean("lyricsMode", false),
            )
        }.getOrNull()
    }
}
