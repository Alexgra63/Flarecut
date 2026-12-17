package io.github.artcraftandroid.capcraft.ui.editor.panels

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.core.AiFeature
import io.github.artcraftandroid.capcraft.core.CaptionCue
import io.github.artcraftandroid.capcraft.core.MediaProbe
import io.github.artcraftandroid.capcraft.core.RelayCallHandle
import io.github.artcraftandroid.capcraft.core.RelayClient
import io.github.artcraftandroid.capcraft.core.RelayVoices
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.userMessage
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Lines of our own for Try an example: a short script, a caption a line. */
private const val EXAMPLE = "Morning light over the harbour.\n" +
    "The boats head out before the town wakes.\n" +
    "By noon the market is full of voices.\n" +
    "And at dusk, everyone comes back to the water."

/**
 * Enter captions: script typed or pasted in, one caption per line from playhead.
 * When Voiceover is OFF -> 0 API calls (plain timed captions).
 * When Voiceover is ON -> Relay `/api/speech` with chosen voice (`eve` default), matching each caption's
 * duration to its real generated `.mp3` duration and placing named audio on the audio track.
 */
@Composable
fun EnterCaptionsPage(vm: EditorViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var words by remember { mutableStateOf("") }
    var voiceover by remember { mutableStateOf(true) }
    var voiceId by remember { mutableStateOf(RelayVoices.DEFAULT.id) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var activeHandle by remember { mutableStateOf<RelayCallHandle?>(null) }
    var cooldownSec by remember { mutableIntStateOf(0) }
    var cooldownTick by remember { mutableLongStateOf(0L) }
    var confirmLines by remember { mutableStateOf<List<String>?>(null) }

    var writing by remember { mutableStateOf(false) }
    if (writing) FullTextEditor(words, onBack = { writing = false }) { typed ->
        words = typed.take(4000)
        writing = false
    }

    LaunchedEffect(cooldownTick, statusText) {
        while (true) {
            val rem = RelayClient.cooldownRemainingMs(AiFeature.SPEECH)
            cooldownSec = if (rem > 0L) ((rem + 999L) / 1000L).toInt() else 0
            if (cooldownSec <= 0) break
            delay(250L)
        }
    }

    DisposableEffect(Unit) {
        onDispose { activeHandle?.cancel() }
    }

    fun generateSpokenLines(lines: List<String>) {
        val s = vm.session ?: return
        val voice = RelayVoices.find(voiceId)
        val atUs = vm.playhead.coerceAtLeast(0L)
        val destDir = File(vm.path, "media").apply { mkdirs() }
        val handle = RelayCallHandle()
        activeHandle = handle
        errorText = null

        scope.launch {
            val synthesized = mutableListOf<Triple<String, File, Long>>()
            try {
                for ((idx, line) in lines.withIndex()) {
                    if (handle.isCancelled()) throw CancellationException("Cancelled")
                    val waitMs = RelayClient.cooldownRemainingMs(AiFeature.SPEECH)
                    if (waitMs > 0L) {
                        statusText = "Waiting for cooldown (${idx + 1}/${lines.size})…"
                        delay(waitMs)
                    }
                    if (handle.isCancelled()) throw CancellationException("Cancelled")
                    statusText = "Generating voice ${idx + 1}/${lines.size}…"
                    val res = RelayClient.synthesizeSpeech(
                        context = context,
                        text = line,
                        voiceId = voice.id,
                        language = "en",
                        speed = 1.0,
                        destDir = destDir,
                        handle = handle,
                    )
                    val durUs = withContext(Threads.commands) {
                        runCatching { MediaProbe.probe(res.file.absolutePath).durationUs }
                            .getOrDefault((line.split(Regex("\\s+")).size * 420_000L).coerceIn(1_200_000L, 5_000_000L))
                    }.coerceAtLeast(400_000L)
                    synthesized.add(Triple(line, res.file, durUs))
                }

                val cues = mutableListOf<CaptionCue>()
                var cursorUs = atUs
                val view = withContext(Threads.commands) {
                    for ((idx, item) in synthesized.withIndex()) {
                        val (lineText, file, durUs) = item
                        val media = s.importSound(file.absolutePath)
                        s.addAudio(media.id, cursorUs, clipName = "Voice: ${voice.displayName}")
                        cues.add(
                            CaptionCue(
                                id = "ec_$idx",
                                text = lineText,
                                startUs = cursorUs,
                                endUs = cursorUs + durUs,
                                handEdited = true,
                                captionGroupId = "grp_enter_voice",
                            ),
                        )
                        cursorUs += durUs + 100_000L
                    }
                    s.applyGeneratedCaptions(
                        cues = cues,
                        styleJson = JSONObject().put("fontSize", 44),
                        sourceId = "entered_voiceover",
                        replace = false,
                        undoLabel = "Enter spoken captions",
                    )
                }
                statusText = null
                activeHandle = null
                cooldownTick++
                vm.applyView(view)
                vm.panel = null
                vm.message = "Spoken captions added"
            } catch (_: CancellationException) {
                statusText = null
                activeHandle = null
                errorText = "Cancelled."
            } catch (t: Throwable) {
                statusText = null
                activeHandle = null
                cooldownTick++
                errorText = t.userMessage
            }
        }
    }

    fun make() {
        val lines = words.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) {
            errorText = "Type one caption per line."
            return
        }
        if (!voiceover) {
            val atUs = vm.playhead
            vm.edit { enterCaptions(words, atUs) }
            vm.panel = null
            vm.message = "Captions added"
            return
        }
        val tooLong = lines.indexOfFirst { it.length > 600 }
        if (tooLong >= 0) {
            errorText = "Line ${tooLong + 1} is over 600 characters. Split it onto separate lines for voiceover."
            return
        }
        if (lines.size > 1) {
            confirmLines = lines
        } else {
            generateSpokenLines(lines)
        }
    }

    confirmLines?.let { lines ->
        AlertDialog(
            onDismissRequest = { confirmLines = null },
            containerColor = Palette.Panel,
            titleContentColor = Palette.Text,
            textContentColor = Palette.Text,
            title = { Text("Generate voiceover?", style = Type.BodyStrong.copy(fontSize = 16.sp)) },
            text = {
                Text(
                    "Send ${lines.size} separate AI speech requests (1 per line, uses AI credits)?",
                    style = Type.Body.copy(color = Palette.TextSecondary),
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmLines = null; generateSpokenLines(lines) }) {
                    Text("Generate (${lines.size})", color = Palette.Accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmLines = null }) { Text("Cancel", color = Palette.TextSecondary) }
            },
        )
    }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = {
            activeHandle?.cancel()
            vm.panel = null
        },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xFF332914), Color(0xFF1A1A1A), Color(0xFF161616))))
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(48.dp).clickable {
                        activeHandle?.cancel()
                        vm.panel = null
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(LucideIcons.X, Palette.Text, size = 24.dp, description = "Close")
                }
                Spacer(Modifier.weight(1f))
                val ready = words.isNotBlank() && statusText == null && (!voiceover || cooldownSec == 0)
                Text(
                    if (voiceover && cooldownSec > 0) "Wait ${cooldownSec}s" else "Next",
                    style = Type.BodyStrong.copy(fontSize = 15.sp, color = if (ready) Palette.OnAccent else Color(0x99000000)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (ready) Palette.AccentGradient else SolidColor(Palette.Accent.copy(alpha = 0.45f)))
                        .clickable(enabled = ready) { make() }
                        .padding(horizontal = 22.dp, vertical = 10.dp)
                        .testTag("enter_captions_next_button"),
                )
            }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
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
                Column(
                    Modifier
                        .fillMaxWidth()
                        .height(340.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Brush.verticalGradient(listOf(Color(0xFF3A3D44), Color(0xFF2A2B2E))))
                        .padding(16.dp),
                ) {
                    Glyph(LucideIcons.Quote, Color(0xFF6C6F76), size = 26.dp)
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth().weight(1f).clickable { writing = true }) {
                        if (words.isNotEmpty()) {
                            Text(words, style = Type.Body.copy(fontSize = 16.sp, color = Palette.Text, lineHeight = 24.sp))
                        } else {
                            Column {
                                Text("Enter text", style = Type.Body.copy(fontSize = 16.sp, color = Palette.TextSecondary))
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Type or paste a script. Each line becomes a caption of its own.",
                                    style = Type.Body.copy(fontSize = 16.sp, color = Palette.TextSecondary, lineHeight = 24.sp),
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    "Try an example",
                                    style = Type.Body.copy(color = Palette.Text),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .border(1.dp, Color(0xFF6C6F76), RoundedCornerShape(8.dp))
                                        .clickable { words = EXAMPLE }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(20.dp))
                Row(
                    Modifier.clickable { voiceover = !voiceover }.padding(vertical = 6.dp).testTag("enter_captions_voiceover_toggle"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .then(if (voiceover) Modifier.background(Palette.Accent) else Modifier.border(1.5.dp, Palette.TextSecondary, CircleShape)),
                        contentAlignment = Alignment.Center,
                    ) { if (voiceover) Glyph(LucideIcons.Check, Color.Black, size = 14.dp) }
                    Spacer(Modifier.width(10.dp))
                    Text("Voiceover", style = Type.Body.copy(fontSize = 16.sp, color = Palette.Text))
                }
                if (voiceover) {
                    Spacer(Modifier.height(8.dp))
                    val activeVoice = RelayVoices.find(voiceId)
                    Text(
                        "Voice: ${activeVoice.displayName} (${activeVoice.description}) · Uses AI credits",
                        style = Type.Small.copy(color = Palette.TextSecondary),
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        RelayVoices.ALL.forEach { v ->
                            val on = voiceId == v.id
                            Box(
                                Modifier
                                    .size(width = 76.dp, height = 60.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF2C2C2C))
                                    .then(if (on) Modifier.border(2.dp, Color.White, RoundedCornerShape(8.dp)) else Modifier)
                                    .clickable { voiceId = v.id }
                                    .padding(4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    v.displayName,
                                    style = Type.Small.copy(color = if (on) Palette.Text else Palette.TextSecondary, fontWeight = FontWeight.Medium),
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                )
                            }
                        }
                    }
                }
                statusText?.let { status ->
                    Spacer(Modifier.height(20.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(status, style = Type.Small.copy(color = Palette.Text), modifier = Modifier.weight(1f))
                        Text(
                            "Cancel",
                            style = Type.BodyStrong.copy(color = Color(0xFFFF8A8A)),
                            modifier = Modifier.clickable { activeHandle?.cancel() }.padding(8.dp),
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
