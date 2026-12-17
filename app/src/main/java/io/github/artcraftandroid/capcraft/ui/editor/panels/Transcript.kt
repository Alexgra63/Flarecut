package io.github.artcraftandroid.capcraft.ui.editor.panels

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.core.AiFeature
import io.github.artcraftandroid.capcraft.core.AudioExtractRenderer
import io.github.artcraftandroid.capcraft.core.AudioExtractSource
import io.github.artcraftandroid.capcraft.core.CaptionBuilder
import io.github.artcraftandroid.capcraft.core.CaptionSidecarData
import io.github.artcraftandroid.capcraft.core.CaptionSidecarStore
import io.github.artcraftandroid.capcraft.core.CaptionWord
import io.github.artcraftandroid.capcraft.core.PreparedAudioPlan
import io.github.artcraftandroid.capcraft.core.RelayCallHandle
import io.github.artcraftandroid.capcraft.core.RelayClient
import io.github.artcraftandroid.capcraft.core.RelayTranscribeResult
import io.github.artcraftandroid.capcraft.core.TranscriptLine
import io.github.artcraftandroid.capcraft.core.secToUs
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.clock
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
import org.json.JSONObject
import java.io.File

/**
 * The transcript: what is said on the timeline, line by line, to edit the video by its words.
 * Uses Relay `/api/transcribe` ONLY on explicit user tap; loads cached sidecar with 0 API calls.
 */
@Composable
fun TranscriptPanel(vm: EditorViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var langIdx by remember { mutableIntStateOf(0) }
    var statusLabel by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var activeHandle by remember { mutableStateOf<RelayCallHandle?>(null) }
    var cooldownSec by remember { mutableIntStateOf(0) }
    var cooldownTick by remember { mutableLongStateOf(0L) }
    var cachedWords by remember { mutableStateOf<List<CaptionWord>>(emptyList()) }

    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var editingDraft by remember { mutableStateOf("") }
    var confirmAction by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var pendingPlanConfirm by remember { mutableStateOf<Pair<PreparedAudioPlan, () -> Unit>?>(null) }

    val lines = vm.transcript

    // Load cached sidecar with 0 API calls when panel opens
    LaunchedEffect(vm.path) {
        val loaded = withContext(Dispatchers.IO) {
            CaptionSidecarStore.load(File(vm.path), "transcript")
                ?: CaptionSidecarStore.load(File(vm.path), "all")
        }
        if (loaded != null) {
            cachedWords = loaded.words
            if (vm.transcript == null && loaded.lines.isNotEmpty()) {
                vm.transcript = loaded.lines
            }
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

    fun persistTranscriptSidecar(newLines: List<TranscriptLine>, words: List<CaptionWord> = cachedWords) {
        val dur = (newLines.maxOfOrNull { it.endUs } ?: 0L) / 1_000_000.0
        val data = CaptionSidecarData(
            sourceId = "transcript",
            sourceKind = "all",
            sourceClipId = "",
            language = RELAY_TRANSCRIBE_LANGUAGES.getOrElse(langIdx) { null to "" }.first.orEmpty(),
            durationSec = dur,
            text = newLines.joinToString(" ") { it.text },
            words = words,
            lines = newLines,
            lyricsMode = false,
        )
        scope.launch(Dispatchers.IO) {
            CaptionSidecarStore.save(File(vm.path), data)
        }
    }

    fun isFormatError(msg: String): Boolean {
        val m = msg.lowercase()
        val netOrCredit = "timeout" in m || "internet" in m || "server" in m ||
            "limit" in m || "credit" in m || "quota" in m || "wait " in m
        if (netOrCredit) return false
        return "format" in m || "decode" in m || "unsupported" in m || "invalid" in m || "codec" in m || "400" in m || "415" in m
    }

    fun wordsFromResult(res: RelayTranscribeResult, offsetSec: Double, durSec: Double): List<CaptionWord> {
        if (res.words.isNotEmpty()) {
            return res.words.map { w ->
                CaptionWord(
                    w.text,
                    secToUs((offsetSec + w.startSec).coerceAtLeast(0.0)),
                    secToUs((offsetSec + w.endSec).coerceAtLeast(offsetSec + w.startSec + 0.04)),
                )
            }
        }
        val clean = res.text.trim()
        if (clean.isEmpty()) return emptyList()
        val toks = clean.split(Regex("\\s+")).filter { it.isNotBlank() }
        val span = res.durationSec.takeIf { it > 0.1 } ?: durSec.coerceAtLeast(0.5)
        val step = span / toks.size.coerceAtLeast(1)
        return toks.mapIndexed { idx, t ->
            CaptionWord(t, secToUs(offsetSec + idx * step), secToUs(offsetSec + idx * step + step * 0.92))
        }
    }

    fun runPlan(plan: PreparedAudioPlan, handle: RelayCallHandle) {
        val lang = RELAY_TRANSCRIBE_LANGUAGES.getOrElse(langIdx) { null to "" }.first
        scope.launch {
            var chunks = plan.chunks
            val accWords = mutableListOf<CaptionWord>()
            try {
                var i = 0
                while (i < chunks.size) {
                    if (handle.isCancelled()) throw CancellationException("Cancelled")
                    val waitMs = RelayClient.cooldownRemainingMs(AiFeature.TRANSCRIBE)
                    if (waitMs > 0L) {
                        statusLabel = "Cooldown before part ${i + 1}/${chunks.size}…"
                        delay(waitMs)
                    }
                    if (handle.isCancelled()) throw CancellationException("Cancelled")
                    statusLabel = if (chunks.size > 1) "Transcribing part ${i + 1}/${chunks.size}…" else "Transcribing…"
                    val c = chunks[i]
                    val res = try {
                        RelayClient.transcribeFile(context, c.file, c.mimeType, lang, handle)
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        if (i == 0 && c.mimeType != "audio/wav" && isFormatError(e.userMessage)) {
                            statusLabel = "Retrying as WAV…"
                            val wav = withContext(Dispatchers.IO) {
                                AudioExtractRenderer.rebuildAsWavChunks(plan) { handle.isCancelled() }
                            }
                            if (wav.isNotEmpty()) {
                                chunks = wav
                                val rem = RelayClient.cooldownRemainingMs(AiFeature.TRANSCRIBE)
                                if (rem > 0L) delay(rem)
                                RelayClient.transcribeFile(context, chunks[0].file, chunks[0].mimeType, lang, handle)
                            } else {
                                throw e
                            }
                        } else {
                            throw e
                        }
                    }
                    accWords.addAll(wordsFromResult(res, c.timelineOffsetSec, c.durationSec))
                    i++
                }
                val grouped = CaptionBuilder.groupWords(accWords, CaptionBuilder.configForSizeSlider(0.6f))
                val builtLines = grouped.map { TranscriptLine(it.startUs, it.endUs, it.text) }
                cachedWords = accWords
                vm.transcript = builtLines
                persistTranscriptSidecar(builtLines, accWords)
                statusLabel = null
                activeHandle = null
                cooldownTick++
                if (builtLines.isEmpty()) errorText = "No speech was found"
            } catch (_: CancellationException) {
                if (accWords.isNotEmpty()) {
                    val partial = CaptionBuilder.groupWords(accWords, CaptionBuilder.configForSizeSlider(0.6f))
                        .map { TranscriptLine(it.startUs, it.endUs, it.text) }
                    cachedWords = accWords
                    vm.transcript = partial
                    persistTranscriptSidecar(partial, accWords)
                }
                statusLabel = null
                activeHandle = null
                errorText = "Cancelled."
            } catch (t: Throwable) {
                if (accWords.isNotEmpty()) {
                    val partial = CaptionBuilder.groupWords(accWords, CaptionBuilder.configForSizeSlider(0.6f))
                        .map { TranscriptLine(it.startUs, it.endUs, it.text) }
                    cachedWords = accWords
                    vm.transcript = partial
                    persistTranscriptSidecar(partial, accWords)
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

    fun transcribe() {
        val s = vm.session ?: return
        errorText = null
        val handle = RelayCallHandle()
        activeHandle = handle
        statusLabel = "Preparing audio…"
        scope.launch {
            val res = withContext(Threads.commands) {
                runCatching { AudioExtractRenderer.prepareAudioPlan(s, AudioExtractSource.AllAudio) { handle.isCancelled() } }
            }
            res.onSuccess { plan ->
                if (handle.isCancelled()) {
                    withContext(Dispatchers.IO) { plan.cleanup() }
                    statusLabel = null
                    activeHandle = null
                    return@onSuccess
                }
                if (plan.chunks.size > 1) {
                    statusLabel = null
                    activeHandle = null
                    pendingPlanConfirm = plan to {
                        val nextHandle = RelayCallHandle()
                        activeHandle = nextHandle
                        runPlan(plan, nextHandle)
                    }
                } else {
                    runPlan(plan, handle)
                }
            }.onFailure {
                statusLabel = null
                activeHandle = null
                errorText = it.userMessage
            }
        }
    }

    fun cut(index: Int) {
        val all = vm.transcript ?: return
        val line = all.getOrNull(index) ?: return
        val gone = line.endUs - line.startUs
        vm.edit { cutRange(line.startUs, line.endUs) }
        val updated = all.filterIndexed { i, _ -> i != index }.map { l ->
            if (l.startUs >= line.endUs) TranscriptLine(l.startUs - gone, l.endUs - gone, l.text) else l
        }
        vm.transcript = updated
        persistTranscriptSidecar(updated)
    }

    fun applyTranscriptToCaptions() {
        val s = vm.session ?: return
        val curLines = vm.transcript.orEmpty()
        val words = if (cachedWords.isNotEmpty()) {
            cachedWords
        } else {
            curLines.flatMap { line ->
                val toks = line.text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                val dur = (line.endUs - line.startUs).coerceAtLeast(200_000L)
                val step = dur / toks.size.coerceAtLeast(1)
                toks.mapIndexed { idx, w -> CaptionWord(w, line.startUs + idx * step, line.startUs + (idx + 1) * step) }
            }
        }
        val cues = CaptionBuilder.groupWords(words, CaptionBuilder.configForSizeSlider(0.4f))
        if (cues.isEmpty()) {
            vm.message = "No words to turn into captions"
            return
        }
        val doApply = {
            scope.launch {
                val res = withContext(Threads.commands) {
                    runCatching {
                        s.applyGeneratedCaptions(
                            cues = cues,
                            styleJson = JSONObject().put("fontSize", 44),
                            sourceId = "transcript",
                            replace = true,
                            undoLabel = "Apply transcript captions",
                        )
                    }
                }
                res.onSuccess {
                    vm.applyView(it)
                    vm.message = "Captions applied (0 AI credits used)"
                }.onFailure { errorText = it.userMessage }
            }
            Unit
        }
        val handEdited = runCatching { s.hasHandEditedCaptions() }.getOrDefault(false)
        if (handEdited && s.captionCount() > 0u) {
            confirmAction = "Overwrite your manually edited captions with this transcript?" to doApply
        } else {
            doApply()
        }
    }

    editingIndex?.let { idx ->
        AlertDialog(
            onDismissRequest = { editingIndex = null },
            containerColor = Palette.Panel,
            titleContentColor = Palette.Text,
            textContentColor = Palette.Text,
            title = { Text("Edit line", style = Type.BodyStrong.copy(fontSize = 16.sp)) },
            text = {
                BasicTextField(
                    value = editingDraft,
                    onValueChange = { editingDraft = it },
                    textStyle = Type.Body.copy(color = Palette.Text, fontSize = 15.sp),
                    cursorBrush = SolidColor(Palette.Accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF2E2E2E))
                        .padding(12.dp),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = editingDraft.trim()
                    val all = vm.transcript
                    if (clean.isNotEmpty() && all != null && idx in all.indices) {
                        val targetLine = all[idx]
                        val updated = all.toMutableList().apply {
                            set(idx, targetLine.copy(text = clean))
                        }
                        vm.transcript = updated
                        persistTranscriptSidecar(updated)
                        val overlapping = runCatching { vm.session?.captionCuesSnapshot() }.getOrNull().orEmpty()
                            .firstOrNull { it.startUs < targetLine.endUs && it.endUs > targetLine.startUs }
                        if (overlapping != null) {
                            scope.launch {
                                val res = withContext(Threads.commands) {
                                    runCatching { vm.session?.editCaptionClipText(overlapping.id, clean) }
                                }
                                res.getOrNull()?.let { vm.applyView(it) }
                            }
                        }
                    }
                    editingIndex = null
                }) { Text("Save", color = Palette.Accent) }
            },
            dismissButton = {
                TextButton(onClick = { editingIndex = null }) { Text("Cancel", color = Palette.TextSecondary) }
            },
        )
    }

    confirmAction?.let { (msg, onProceed) ->
        AlertDialog(
            onDismissRequest = { confirmAction = null },
            containerColor = Palette.Panel,
            titleContentColor = Palette.Text,
            textContentColor = Palette.Text,
            title = { Text("Replace edited captions?", style = Type.BodyStrong.copy(fontSize = 16.sp)) },
            text = { Text(msg, style = Type.Body.copy(color = Palette.TextSecondary)) },
            confirmButton = {
                TextButton(onClick = { confirmAction = null; onProceed() }) { Text("Replace", color = Palette.Accent) }
            },
            dismissButton = {
                TextButton(onClick = { confirmAction = null }) { Text("Cancel", color = Palette.TextSecondary) }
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
                    "This audio exceeds 4 MB and will be sent in ${plan.chunks.size} requests (uses AI credits). Continue?",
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

    PanelFrame("Transcript", vm, tall = true, titleOnTop = true, left = {
        if (lines != null && statusLabel == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (cooldownSec > 0) "Wait ${cooldownSec}s" else "Again",
                    style = Type.Small.copy(color = if (cooldownSec == 0) Palette.DockText else Palette.Disabled),
                    modifier = Modifier.clickable(enabled = cooldownSec == 0) { transcribe() }.padding(6.dp),
                )
                Text(
                    "Pauses",
                    style = Type.Small.copy(color = Palette.Accent),
                    modifier = Modifier.clickable {
                        vm.edit {
                            val done = removePauses(400_000, lines)
                            scope.launch(Dispatchers.Main) {
                                vm.transcript = done.lines
                                persistTranscriptSidecar(done.lines)
                            }
                            done.view
                        }
                    }.padding(6.dp),
                )
                Text(
                    "To captions",
                    style = Type.Small.copy(color = Palette.Accent),
                    modifier = Modifier.clickable { applyTranscriptToCaptions() }.padding(6.dp),
                )
            }
        }
    }) {
        if (!errorText.isNullOrBlank()) {
            Text(
                errorText.orEmpty(),
                style = Type.Small.copy(color = Color(0xFFFF7A7A)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF3A1F1F))
                    .padding(10.dp),
            )
        }
        val running = statusLabel
        when {
            running != null -> Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(30.dp))
                Text(running, style = Type.BodyStrong)
                Spacer(Modifier.height(16.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF3A2525))
                        .clickable { activeHandle?.cancel() }
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                        .testTag("cancel_transcript_button"),
                ) {
                    Text("Cancel", style = Type.BodyStrong.copy(color = Color(0xFFFF8A8A)))
                }
            }

            lines == null -> Column(
                Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Glyph(LucideIcons.FileText, Palette.DockText, size = 32.dp)
                Spacer(Modifier.height(10.dp))
                Text(
                    "Transcribe timeline speech to edit by words or generate captions without re-uploading.",
                    style = Type.Body.copy(color = Palette.Text, textAlign = TextAlign.Center, fontSize = 14.sp),
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    RELAY_TRANSCRIBE_LANGUAGES.forEachIndexed { idx, (_, label) ->
                        val selected = idx == langIdx
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected) Palette.Text else Color(0xFF2E2E2E))
                                .clickable { langIdx = idx }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(label, style = Type.Small.copy(color = if (selected) Palette.Black else Palette.Text))
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                val ready = cooldownSec == 0
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (ready) Palette.AccentGradient else SolidColor(Color(0xFF3A3A3A)))
                        .clickable(enabled = ready) { transcribe() }
                        .testTag("transcribe_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (cooldownSec > 0) "Wait ${cooldownSec}s…" else "Transcribe",
                        style = Type.BodyStrong.copy(fontSize = 16.sp, color = if (ready) Palette.OnAccent else Palette.Text),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text("Uses AI credits · Cached for instant caption regrouping", style = Type.Tiny.copy(color = Palette.TextSecondary))
            }

            lines.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No speech was found", style = Type.Body.copy(color = Palette.TextSecondary))
            }

            else -> LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
                itemsIndexed(lines, key = { i, l -> "${i}_${l.startUs}_${l.text}" }) { i, line ->
                    val now = vm.playhead in line.startUs until line.endUs
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (now) Color(0xFF3A311D) else Color.Transparent)
                            .clickable { vm.scrub(line.startUs) }
                            .padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(clock(line.startUs), style = Type.Small.copy(fontSize = 12.sp, color = Palette.TextSecondary), modifier = Modifier.width(44.dp))
                        Text(
                            line.text,
                            style = Type.Body.copy(fontSize = 15.sp, color = if (now) Palette.Accent else Palette.Text),
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            Modifier.size(38.dp).clip(CircleShape).clickable {
                                editingDraft = line.text
                                editingIndex = i
                            },
                            contentAlignment = Alignment.Center,
                        ) { Glyph(LucideIcons.Pencil, Palette.TextSecondary, size = 16.dp, description = "Edit line") }
                        Box(
                            Modifier.size(38.dp).clip(CircleShape).clickable { cut(i) },
                            contentAlignment = Alignment.Center,
                        ) { Glyph(LucideIcons.Trash2, Palette.TextSecondary, size = 18.dp, description = "Cut this line") }
                    }
                }
            }
        }
    }
}
