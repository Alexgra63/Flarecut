package io.github.artcraftandroid.capcraft.ui.editor.panels

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.core.AiFeature
import io.github.artcraftandroid.capcraft.core.AudioExtractRenderer
import io.github.artcraftandroid.capcraft.core.AudioExtractSource
import io.github.artcraftandroid.capcraft.core.CaptionBuilder
import io.github.artcraftandroid.capcraft.core.CaptionCue
import io.github.artcraftandroid.capcraft.core.CaptionSidecarData
import io.github.artcraftandroid.capcraft.core.CaptionSidecarStore
import io.github.artcraftandroid.capcraft.core.CaptionWord
import io.github.artcraftandroid.capcraft.core.PreparedAudioPlan
import io.github.artcraftandroid.capcraft.core.RelayCallHandle
import io.github.artcraftandroid.capcraft.core.RelayClient
import io.github.artcraftandroid.capcraft.core.RelayTranscribeResult
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.core.TranscriptLine
import io.github.artcraftandroid.capcraft.core.secToUs
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.userMessage
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A look for the captions about to be made: fill, outline, plate and shadow, and a face. */
internal class CaptionLook(
    val name: String,
    val color: String = "#ffffff",
    val stroke: String? = null,
    val plate: String? = null,
    val shadow: Boolean = false,
    val family: String? = null,
    val weight: Int = 700,
) {
    fun toTextJson(): JSONObject = JSONObject().apply {
        put("fontSize", 44)
        put("color", color)
        if (stroke != null) {
            put("strokeWidth", 0.004)
            put("strokeColor", stroke)
        } else {
            put("strokeWidth", 0.0)
        }
        put("background", plate ?: "")
        put("shadow", shadow)
        family?.let { put("fontFamily", it) }
        put("fontWeight", weight)
    }
}

internal val CAPTION_LOOKS = listOf(
    CaptionLook("Default"),
    CaptionLook("Outline", stroke = "#000000"),
    CaptionLook("Yellow", color = "#ffd60a", stroke = "#000000", family = "Montserrat", weight = 900),
    CaptionLook("Boxed", plate = "#000000"),
    CaptionLook("Pink", plate = "#ff2d55"),
    CaptionLook("Bold", shadow = true, family = "Anton", weight = 400),
    CaptionLook("Clean", color = "#000000", plate = "#ffffff"),
    CaptionLook("Soft", shadow = true, family = "Montserrat", weight = 700),
)

internal val RELAY_TRANSCRIBE_LANGUAGES: List<Pair<String?, String>> = listOf(
    null to "Auto detect",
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

private sealed interface SourceChoice {
    val label: String
    val sourceId: String
    data object AllAudio : SourceChoice {
        override val label = "All audio"
        override val sourceId = "all"
    }
    data class SelectedClip(val clipId: String, override val label: String) : SourceChoice {
        override val sourceId = "clip_$clipId"
    }
    data class AudioTrack(val trackId: String, override val label: String) : SourceChoice {
        override val sourceId = "track_$trackId"
    }
    data object AudioUrl : SourceChoice {
        override val label = "Audio URL"
        override val sourceId = "url"
    }
}

/** The timeline's captions, as Auto captions and the caption files keep their ids. */
private fun captionIds(vm: EditorViewModel): List<String> =
    runCatching { vm.session?.captionCuesSnapshot()?.map { it.id } }.getOrNull().orEmpty()

/** [look] put on every caption, in one step; true when there were any. */
private fun dressCaptions(vm: EditorViewModel, look: CaptionLook): Boolean {
    val batch = JSONArray()
    captionIds(vm).forEach { id ->
        val text = vm.clipJson(id)?.optJSONObject("text") ?: return@forEach
        text.put("color", look.color)
        if (look.stroke != null) {
            text.put("strokeWidth", 0.004)
            text.put("strokeColor", look.stroke)
        } else {
            text.put("strokeWidth", 0.0)
        }
        text.put("background", look.plate ?: "")
        text.put("shadow", look.shadow)
        look.family?.let { text.put("fontFamily", it) }
        text.put("fontWeight", look.weight)
        batch.put(JSONObject().put("op", "updateClip").put("clipId", id).put("patch", JSONObject().put("text", text)))
    }
    if (batch.length() > 0) vm.edit { applyBatch(batch.toString()) }
    return batch.length() > 0
}

/**
 * Caption templates: our looks for captions, four across, one tap putting a look on every caption
 * at once.
 */
@Composable
fun CaptionTemplatesPanel(vm: EditorViewModel) {
    var chosen by remember { mutableIntStateOf(-1) }
    val any = remember(vm.timeline?.revision) { captionIds(vm).isNotEmpty() }
    PanelFrame("Caption templates", vm, height = 260.dp) {
        if (!any) {
            Text(
                "Make captions first - with Auto captions, Enter captions or a caption file - then give them all a look here.",
                style = Type.Small,
                modifier = Modifier.padding(24.dp),
            )
            return@PanelFrame
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CAPTION_LOOKS.chunked(4).forEachIndexed { row, looks ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    looks.forEachIndexed { i, l ->
                        val index = row * 4 + i
                        LookChip(l, index == chosen) {
                            chosen = index
                            dressCaptions(vm, l)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Real online Auto captions & Auto lyrics via Relay `/api/transcribe`.
 * Never runs automatically on open or typing; only on explicit user tap.
 */
@Composable
fun AutoCaptionsSheet(vm: EditorViewModel, lyrics: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val sourceChoices = remember(vm.timeline?.revision, vm.selected) {
        buildList<SourceChoice> {
            add(SourceChoice.AllAudio)
            val sel = vm.selectedClip
            if (sel != null && (sel.audible || sel.kind == "audio")) {
                add(SourceChoice.SelectedClip(sel.id, "Selected clip (${sel.name.ifBlank { sel.kind }})"))
            }
            val audioRows = vm.timeline?.rows.orEmpty().filter { it.kind == RowKind.AUDIO && it.clips.isNotEmpty() }
            audioRows.forEachIndexed { idx, row ->
                add(SourceChoice.AudioTrack(row.trackId, "Audio track ${idx + 1}"))
            }
            add(SourceChoice.AudioUrl)
        }
    }

    var sourceIdx by remember { mutableIntStateOf(0) }
    val currentSource = sourceChoices.getOrElse(sourceIdx) { SourceChoice.AllAudio }
    var choosingSource by remember { mutableStateOf(false) }

    var langIdx by remember { mutableIntStateOf(0) }
    var choosingLang by remember { mutableStateOf(false) }

    var audioUrl by remember { mutableStateOf("") }
    var look by remember { mutableIntStateOf(0) }
    var captionSize by remember { mutableFloatStateOf(0.4f) }

    val existing = remember(vm.timeline?.revision) { runCatching { vm.session?.captionCount()?.toInt() }.getOrNull() ?: 0 }
    var replace by remember { mutableStateOf(true) }

    var statusLabel by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var activeHandle by remember { mutableStateOf<RelayCallHandle?>(null) }
    var cooldownSec by remember { mutableIntStateOf(0) }
    var cooldownTick by remember { mutableLongStateOf(0L) }

    var savedSidecar by remember { mutableStateOf<CaptionSidecarData?>(null) }
    var pendingConfirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var pendingPlanConfirm by remember { mutableStateOf<Pair<PreparedAudioPlan, () -> Unit>?>(null) }

    LaunchedEffect(currentSource.sourceId, vm.path) {
        savedSidecar = withContext(Dispatchers.IO) {
            CaptionSidecarStore.load(File(vm.path), currentSource.sourceId)
        }
    }

    LaunchedEffect(cooldownTick, statusLabel) {
        while (true) {
            val rem = RelayClient.cooldownRemainingMs(AiFeature.TRANSCRIBE)
            cooldownSec = if (rem > 0L) ((rem + 999L) / 1000L).toInt() else 0
            if (cooldownSec <= 0) break
            delay(250L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeHandle?.cancel()
            pendingPlanConfirm?.first?.cleanup()
        }
    }

    fun applyWordsToTimeline(
        words: List<CaptionWord>,
        sourceId: String,
        sourceClipId: String,
        replaceCurrent: Boolean,
        undoLabel: String,
    ) {
        val s = vm.session ?: return
        val cfg = CaptionBuilder.configForSizeSlider(captionSize)
        val cues = CaptionBuilder.groupWords(
            words = words,
            config = cfg,
            sourceClipId = sourceClipId,
            captionGroupId = "grp_${System.currentTimeMillis()}",
            lyricsPrefix = lyrics,
        )
        if (cues.isEmpty()) {
            errorText = "No spoken words were found in this audio."
            return
        }
        scope.launch {
            val res = withContext(Threads.commands) {
                runCatching {
                    s.applyGeneratedCaptions(
                        cues = cues,
                        styleJson = CAPTION_LOOKS[look].toTextJson(),
                        sourceId = sourceId,
                        replace = replaceCurrent && existing > 0,
                        undoLabel = undoLabel,
                    )
                }
            }
            res.onSuccess { view ->
                vm.applyView(view, select = view.createdId.ifEmpty { null })
                vm.panel = null
                vm.message = if (lyrics) "Lyrics added" else "Captions added"
            }.onFailure {
                errorText = it.userMessage
            }
        }
    }

    fun regroupFromSaved(sidecar: CaptionSidecarData) {
        if (sidecar.words.isEmpty()) return
        val run = {
            applyWordsToTimeline(
                words = sidecar.words,
                sourceId = sidecar.sourceId,
                sourceClipId = sidecar.sourceClipId,
                replaceCurrent = true,
                undoLabel = "Regroup captions",
            )
        }
        val handEdited = runCatching { vm.session?.hasHandEditedCaptions() == true }.getOrDefault(false)
        if (handEdited && existing > 0) {
            pendingConfirm = "Some captions were manually edited. Overwrite them with the new caption size?" to run
        } else {
            run()
        }
    }

    fun isFormatDecodeError(msg: String): Boolean {
        val m = msg.lowercase()
        val networkOrCredit = "timeout" in m || "internet" in m || "server" in m ||
            "limit" in m || "credit" in m || "quota" in m || "wait " in m
        if (networkOrCredit) return false
        return "format" in m || "decode" in m || "unsupported" in m || "invalid" in m || "codec" in m || "400" in m || "415" in m
    }

    fun extractResultWords(res: RelayTranscribeResult, offsetSec: Double, chunkDurSec: Double): List<CaptionWord> {
        if (res.words.isNotEmpty()) {
            return res.words.map { w ->
                val sUs = secToUs((offsetSec + w.startSec).coerceAtLeast(0.0))
                val eUs = secToUs((offsetSec + w.endSec).coerceAtLeast(offsetSec + w.startSec + 0.04))
                CaptionWord(w.text, sUs, eUs)
            }
        }
        val cleanText = res.text.trim()
        if (cleanText.isEmpty()) return emptyList()
        val tokens = cleanText.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()
        val safeDur = res.durationSec.takeIf { it > 0.1 } ?: chunkDurSec.coerceAtLeast(0.5)
        val step = safeDur / tokens.size
        return tokens.mapIndexed { idx, token ->
            val s = offsetSec + idx * step
            val e = s + step * 0.92
            CaptionWord(token, secToUs(s), secToUs(e))
        }
    }

    fun saveSidecar(
        sourceId: String,
        sourceKind: String,
        sourceClipId: String,
        lang: String,
        durSec: Double,
        words: List<CaptionWord>,
    ) {
        val grouped = CaptionBuilder.groupWords(
            words = words,
            config = CaptionBuilder.configForSizeSlider(captionSize),
            sourceClipId = sourceClipId,
            lyricsPrefix = lyrics,
        )
        val lines = grouped.map { TranscriptLine(it.startUs, it.endUs, it.text) }
        val data = CaptionSidecarData(
            sourceId = sourceId,
            sourceKind = sourceKind,
            sourceClipId = sourceClipId,
            language = lang,
            durationSec = durSec,
            text = words.joinToString(" ") { it.text },
            words = words,
            lines = lines,
            lyricsMode = lyrics,
        )
        CaptionSidecarStore.save(File(vm.path), data)
        savedSidecar = data
    }

    fun runTranscribePlan(plan: PreparedAudioPlan, sourceClipId: String, handle: RelayCallHandle) {
        val lang = RELAY_TRANSCRIBE_LANGUAGES.getOrElse(langIdx) { null to "" }.first
        scope.launch {
            var chunks = plan.chunks
            val accumulatedWords = mutableListOf<CaptionWord>()
            var detectedLang = lang.orEmpty()
            try {
                var i = 0
                while (i < chunks.size) {
                    if (handle.isCancelled()) throw CancellationException("Cancelled")
                    val waitMs = RelayClient.cooldownRemainingMs(AiFeature.TRANSCRIBE)
                    if (waitMs > 0L) {
                        statusLabel = if (chunks.size > 1) {
                            "Waiting for cooldown before part ${i + 1}/${chunks.size}…"
                        } else {
                            "Waiting for cooldown…"
                        }
                        delay(waitMs)
                    }
                    if (handle.isCancelled()) throw CancellationException("Cancelled")
                    statusLabel = if (chunks.size > 1) {
                        "Transcribing part ${i + 1}/${chunks.size}…"
                    } else {
                        if (lyrics) "Transcribing lyrics…" else "Transcribing speech…"
                    }
                    val chunk = chunks[i]
                    val res = try {
                        RelayClient.transcribeFile(context, chunk.file, chunk.mimeType, lang, handle)
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        if (i == 0 && chunk.mimeType != "audio/wav" && isFormatDecodeError(e.userMessage)) {
                            statusLabel = "Retrying as 16 kHz WAV…"
                            val wavChunks = withContext(Dispatchers.IO) {
                                AudioExtractRenderer.rebuildAsWavChunks(plan) { handle.isCancelled() }
                            }
                            if (wavChunks.isNotEmpty()) {
                                chunks = wavChunks
                                val remWav = RelayClient.cooldownRemainingMs(AiFeature.TRANSCRIBE)
                                if (remWav > 0L) delay(remWav)
                                RelayClient.transcribeFile(context, chunks[0].file, chunks[0].mimeType, lang, handle)
                            } else {
                                throw e
                            }
                        } else {
                            throw e
                        }
                    }
                    if (detectedLang.isEmpty() && res.language.isNotBlank()) detectedLang = res.language
                    accumulatedWords.addAll(extractResultWords(res, chunk.timelineOffsetSec, chunk.durationSec))
                    i++
                }

                withContext(Dispatchers.IO) {
                    saveSidecar(
                        sourceId = plan.sourceId,
                        sourceKind = currentSource.sourceId,
                        sourceClipId = sourceClipId,
                        lang = detectedLang,
                        durSec = plan.totalDurationSec,
                        words = accumulatedWords,
                    )
                }
                statusLabel = null
                activeHandle = null
                cooldownTick++

                if (accumulatedWords.isEmpty()) {
                    errorText = "No speech was found in the audio."
                } else {
                    applyWordsToTimeline(
                        words = accumulatedWords,
                        sourceId = plan.sourceId,
                        sourceClipId = sourceClipId,
                        replaceCurrent = replace,
                        undoLabel = if (lyrics) "Auto lyrics" else "Auto captions",
                    )
                }
            } catch (_: CancellationException) {
                if (accumulatedWords.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        saveSidecar(plan.sourceId, currentSource.sourceId, sourceClipId, detectedLang, plan.totalDurationSec, accumulatedWords)
                    }
                }
                statusLabel = null
                activeHandle = null
                errorText = "Cancelled."
            } catch (t: Throwable) {
                if (accumulatedWords.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        saveSidecar(plan.sourceId, currentSource.sourceId, sourceClipId, detectedLang, plan.totalDurationSec, accumulatedWords)
                    }
                }
                statusLabel = null
                activeHandle = null
                cooldownTick++
                errorText = t.userMessage
            } finally {
                withContext(Dispatchers.IO) { plan.cleanup() }
            }
        }
    }

    fun startTranscription() {
        val s = vm.session ?: return
        errorText = null
        val handle = RelayCallHandle()
        activeHandle = handle
        val lang = RELAY_TRANSCRIBE_LANGUAGES.getOrElse(langIdx) { null to "" }.first

        if (currentSource is SourceChoice.AudioUrl) {
            val url = audioUrl.trim()
            if (url.isEmpty()) {
                activeHandle = null
                errorText = "Enter a public audio URL first."
                return
            }
            statusLabel = "Transcribing audio URL…"
            scope.launch {
                try {
                    val res = RelayClient.transcribeUrl(context, url, lang, handle)
                    val words = extractResultWords(res, 0.0, res.durationSec)
                    withContext(Dispatchers.IO) {
                        saveSidecar("url", "url", "", res.language.ifBlank { lang.orEmpty() }, res.durationSec, words)
                    }
                    statusLabel = null
                    activeHandle = null
                    cooldownTick++
                    if (words.isEmpty()) {
                        errorText = "No speech was found at that URL."
                    } else {
                        applyWordsToTimeline(words, "url", "", replace, if (lyrics) "Auto lyrics" else "Auto captions")
                    }
                } catch (_: CancellationException) {
                    statusLabel = null
                    activeHandle = null
                    errorText = "Cancelled."
                } catch (t: Throwable) {
                    statusLabel = null
                    activeHandle = null
                    cooldownTick++
                    errorText = t.userMessage
                }
            }
            return
        }

        val extractSrc = when (currentSource) {
            SourceChoice.AllAudio -> AudioExtractSource.AllAudio
            is SourceChoice.SelectedClip -> AudioExtractSource.SelectedClip(currentSource.clipId)
            is SourceChoice.AudioTrack -> AudioExtractSource.AudioTrack(currentSource.trackId)
            SourceChoice.AudioUrl -> AudioExtractSource.AllAudio
        }
        val sourceClipId = (currentSource as? SourceChoice.SelectedClip)?.clipId.orEmpty()

        statusLabel = "Extracting audio…"
        scope.launch {
            val planResult = withContext(Threads.commands) {
                runCatching { AudioExtractRenderer.prepareAudioPlan(s, extractSrc) { handle.isCancelled() } }
            }
            planResult.onSuccess { plan ->
                if (handle.isCancelled()) {
                    withContext(Dispatchers.IO) { plan.cleanup() }
                    statusLabel = null
                    activeHandle = null
                    errorText = "Cancelled."
                    return@onSuccess
                }
                if (plan.chunks.size > 1) {
                    statusLabel = null
                    activeHandle = null
                    pendingPlanConfirm = plan to {
                        val nextHandle = RelayCallHandle()
                        activeHandle = nextHandle
                        runTranscribePlan(plan, sourceClipId, nextHandle)
                    }
                } else {
                    runTranscribePlan(plan, sourceClipId, handle)
                }
            }.onFailure { e ->
                statusLabel = null
                activeHandle = null
                errorText = e.userMessage
            }
        }
    }

    fun requestGenerate() {
        val handEdited = runCatching { vm.session?.hasHandEditedCaptions() == true }.getOrDefault(false)
        if (replace && existing > 0 && handEdited) {
            pendingConfirm = "You have manually edited captions. Replace them with new generated captions?" to ::startTranscription
        } else {
            startTranscription()
        }
    }

    pendingConfirm?.let { (msg, onProceed) ->
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            containerColor = Palette.Panel,
            titleContentColor = Palette.Text,
            textContentColor = Palette.Text,
            title = { Text("Replace edited captions?", style = Type.BodyStrong.copy(fontSize = 16.sp)) },
            text = { Text(msg, style = Type.Body.copy(color = Palette.TextSecondary)) },
            confirmButton = {
                TextButton(onClick = { pendingConfirm = null; onProceed() }) {
                    Text("Replace", color = Palette.Accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) { Text("Keep", color = Palette.TextSecondary) }
            },
        )
    }

    pendingPlanConfirm?.let { (plan, onProceed) ->
        AlertDialog(
            onDismissRequest = {
                plan.cleanup()
                pendingPlanConfirm = null
            },
            containerColor = Palette.Panel,
            titleContentColor = Palette.Text,
            textContentColor = Palette.Text,
            title = { Text("Multiple requests needed", style = Type.BodyStrong.copy(fontSize = 16.sp)) },
            text = {
                Text(
                    "This audio is larger than 4 MB and will be sent in ${plan.chunks.size} chunks (uses AI credits). Continue?",
                    style = Type.Body.copy(color = Palette.TextSecondary),
                )
            },
            confirmButton = {
                TextButton(onClick = { pendingPlanConfirm = null; onProceed() }) {
                    Text("Send ${plan.chunks.size} requests", color = Palette.Accent)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    plan.cleanup()
                    pendingPlanConfirm = null
                }) { Text("Cancel", color = Palette.TextSecondary) }
            },
        )
    }

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x99000000))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                    if (statusLabel == null) vm.panel = null
                },
        )
        io.github.artcraftandroid.capcraft.ui.glass.GlassSurface(
            shape = io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults.DockShape,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
            darkTheme = true,
            blurRadius = 28.dp,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
            ) {
            Box(Modifier.fillMaxWidth().height(54.dp), contentAlignment = Alignment.Center) {
                Text(
                    if (lyrics) "Auto lyrics" else "Auto captions",
                    style = Type.BodyStrong.copy(fontSize = 17.sp, color = Palette.Text),
                )
                Box(
                    Modifier
                        .align(Alignment.CenterEnd)
                        .size(48.dp)
                        .clickable {
                            activeHandle?.cancel()
                            vm.panel = null
                        },
                    contentAlignment = Alignment.CenterEnd,
                ) { Glyph(LucideIcons.X, Palette.Text, size = 24.dp, description = "Close") }
            }

            if (!errorText.isNullOrBlank()) {
                Text(
                    errorText.orEmpty(),
                    style = Type.Small.copy(color = Color(0xFFFF7A7A)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF3A1F1F))
                        .padding(10.dp),
                )
            }

            Card {
                SheetRow(LucideIcons.ScanText, "Generate from", currentSource.label, chevron = true, open = choosingSource) {
                    choosingSource = !choosingSource
                }
                if (choosingSource) {
                    sourceChoices.forEachIndexed { idx, opt ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .clickable { sourceIdx = idx; choosingSource = false }
                                .padding(start = 48.dp, end = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                opt.label,
                                style = Type.Body.copy(color = if (idx == sourceIdx) Palette.Accent else Palette.Text),
                            )
                        }
                    }
                }
                if (currentSource is SourceChoice.AudioUrl) {
                    BasicTextField(
                        value = audioUrl,
                        onValueChange = { audioUrl = it },
                        textStyle = Type.Body.copy(color = Palette.Text, fontSize = 14.sp),
                        cursorBrush = SolidColor(Palette.Accent),
                        decorationBox = { inner ->
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF222222))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                if (audioUrl.isEmpty()) {
                                    Text("https://example.com/audio.mp3", style = Type.Small.copy(color = Palette.TextSecondary))
                                }
                                inner()
                            }
                        },
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Card {
                val chosenLangLabel = RELAY_TRANSCRIBE_LANGUAGES.getOrElse(langIdx) { null to "Auto detect" }.second
                SheetRow(LucideIcons.Languages, "Spoken language", chosenLangLabel, chevron = true, open = choosingLang) {
                    choosingLang = !choosingLang
                }
                if (choosingLang) {
                    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                        RELAY_TRANSCRIBE_LANGUAGES.forEachIndexed { idx, (_, label) ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(42.dp)
                                    .clickable { langIdx = idx; choosingLang = false }
                                    .padding(start = 48.dp, end = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    label,
                                    style = Type.Body.copy(color = if (idx == langIdx) Palette.Accent else Palette.Text),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Card {
                val cfg = CaptionBuilder.configForSizeSlider(captionSize)
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Glyph(LucideIcons.SlidersHorizontal, Palette.Text, size = 18.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Caption size", style = Type.Body.copy(fontSize = 15.sp, color = Palette.Text), modifier = Modifier.weight(1f))
                        Text(
                            "${cfg.maxWords} words · ${cfg.maxLines} line${if (cfg.maxLines > 1) "s" else ""}",
                            style = Type.Small.copy(color = Palette.TextSecondary),
                        )
                    }
                    CapSlider(
                        value = captionSize,
                        range = 0f..1f,
                        label = null,
                        onChange = { captionSize = it },
                        onDone = {
                            val sc = savedSidecar
                            if (sc != null && existing > 0 && sc.words.isNotEmpty()) {
                                regroupFromSaved(sc)
                            }
                        },
                        modifier = Modifier.testTag("caption_size_slider"),
                    )
                    val sc = savedSidecar
                    if (sc != null && sc.words.isNotEmpty()) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF3A3A3A))
                                .clickable { regroupFromSaved(sc) }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("regroup_saved_captions_button"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Glyph(LucideIcons.Repeat, Palette.Accent, size = 14.dp)
                            Spacer(Modifier.width(6.dp))
                            Text("Regroup saved transcript (0 credits)", style = Type.Small.copy(color = Palette.Accent))
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Card {
                Row(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph(LucideIcons.Captions, Palette.Text, size = 20.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("Style", style = Type.Body.copy(fontSize = 16.sp, color = Palette.Text))
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CAPTION_LOOKS.forEachIndexed { i, l -> LookChip(l, i == look) { look = i } }
                }
            }

            if (existing > 0) {
                Spacer(Modifier.height(10.dp))
                Card {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .clickable { replace = !replace }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Glyph(LucideIcons.Replace, Palette.Text, size = 20.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Replace current captions", style = Type.Body.copy(fontSize = 16.sp, color = Palette.Text), modifier = Modifier.weight(1f))
                        Switch(replace)
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            val running = statusLabel != null
            val ready = !running && cooldownSec == 0
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (ready) Palette.AccentGradient else SolidColor(Color(0xFF3A3A3A)))
                        .clickable(enabled = ready) { requestGenerate() }
                        .testTag("generate_captions_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when {
                            running -> statusLabel.orEmpty()
                            cooldownSec > 0 -> "Wait ${cooldownSec}s…"
                            else -> "Generate"
                        },
                        style = Type.BodyStrong.copy(fontSize = 15.sp, color = if (ready) Palette.OnAccent else Palette.Text),
                    )
                }
                if (running) {
                    Box(
                        Modifier
                            .height(48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF3A2525))
                            .clickable { activeHandle?.cancel() }
                            .padding(horizontal = 16.dp)
                            .testTag("cancel_captions_button"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Cancel", style = Type.BodyStrong.copy(color = Color(0xFFFF8A8A)))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.align(Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Glyph(LucideIcons.Sparkles, Palette.Accent, size = 13.dp)
                Text(
                    "Uses AI credits · Sends extracted audio to Relay",
                    style = Type.Tiny.copy(color = Palette.TextSecondary),
                )
            }
            }
        }
    }
}

/** A rounded card on the sheet. */
@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF2E2E2E))) { content() }
}

/** One setting on the sheet: an icon, its name, and what it is set to, with a chevron when it opens. */
@Composable
private fun SheetRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String,
    chevron: Boolean,
    open: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clickable(enabled = chevron, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(icon, Palette.Text, size = 20.dp)
        Spacer(Modifier.width(12.dp))
        Text(label, style = Type.Body.copy(fontSize = 15.sp, color = Palette.Text), modifier = Modifier.weight(1f))
        Text(value, style = Type.Small.copy(color = Palette.TextSecondary))
        if (chevron) {
            Spacer(Modifier.width(4.dp))
            Glyph(if (open) LucideIcons.ChevronDown else LucideIcons.ChevronRight, Palette.TextSecondary, size = 18.dp)
        }
    }
}

/** A caption look's tile: sample words drawn in it, ringed when chosen. */
@Composable
private fun LookChip(l: CaptionLook, selected: Boolean, onClick: () -> Unit) {
    val faces = rememberFontFaces().toMap()
    Box(
        Modifier
            .size(76.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF3A3A3A))
            .then(if (selected) Modifier.border(2.dp, Color.White, RoundedCornerShape(8.dp)) else Modifier)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (l.name == "Default") {
            Text("Default", style = Type.Body.copy(color = Palette.Text))
            return@Box
        }
        val colour = runCatching { Color(android.graphics.Color.parseColor(l.color)) }.getOrDefault(Color.White)
        Box(
            Modifier
                .clip(RoundedCornerShape(3.dp))
                .background(l.plate?.let { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() } ?: Color.Transparent)
                .padding(horizontal = 4.dp, vertical = 1.dp),
        ) {
            val base = Type.BodyStrong.copy(
                fontSize = 15.sp,
                fontWeight = FontWeight(l.weight),
                fontFamily = l.family?.let { faces[it] },
                shadow = if (l.shadow) androidx.compose.ui.graphics.Shadow(Color(0xCC000000), androidx.compose.ui.geometry.Offset(2f, 3f), 6f) else null,
            )
            if (l.stroke != null) {
                Text("Hi there", style = base.copy(color = Color(android.graphics.Color.parseColor(l.stroke)), drawStyle = Stroke(width = 5f), shadow = null))
            }
            Text("Hi there", style = base.copy(color = colour))
        }
    }
}

/** A small on/off switch drawn as the editor's others are. */
@Composable
private fun Switch(on: Boolean) {
    Box(
        Modifier
            .size(40.dp, 24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (on) Palette.Accent else Color(0xFF555555))
            .padding(3.dp),
        contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
    ) { Box(Modifier.size(18.dp).clip(CircleShape).background(Color.White)) }
}
