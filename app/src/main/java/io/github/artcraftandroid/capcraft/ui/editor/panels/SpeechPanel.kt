package io.github.artcraftandroid.capcraft.ui.editor.panels

import android.media.MediaPlayer
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.core.AiFeature
import io.github.artcraftandroid.capcraft.core.MediaProbe
import io.github.artcraftandroid.capcraft.core.RelayCallHandle
import io.github.artcraftandroid.capcraft.core.RelayClient
import io.github.artcraftandroid.capcraft.core.RelayVoices
import io.github.artcraftandroid.capcraft.core.SpeechTools
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.userMessage
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import io.github.artcraftandroid.capcraft.ui.glass.SquircleShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private const val TTS_HISTORY_EXTRA = "capcraftTtsHistory"

private data class TtsHistoryEntry(
    val id: String,
    val text: String,
    val voiceId: String,
    val language: String,
    val speed: Double,
    val path: String,
    val durationSec: Double,
    val createdAt: Long,
)

private fun loadTtsHistory(vm: EditorViewModel): List<TtsHistoryEntry> {
    val raw = runCatching { vm.session?.extra(TTS_HISTORY_EXTRA) }.getOrNull() ?: return emptyList()
    if (raw.isBlank()) return emptyList()
    val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    val out = ArrayList<TtsHistoryEntry>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val path = o.optString("path")
        if (path.isBlank() || !File(path).isFile) continue
        out.add(
            TtsHistoryEntry(
                id = o.optString("id", "tts_$i"),
                text = o.optString("text"),
                voiceId = o.optString("voiceId", RelayVoices.DEFAULT.id),
                language = o.optString("language", "en"),
                speed = o.optDouble("speed", 1.0),
                path = path,
                durationSec = o.optDouble("durationSec", 1.0),
                createdAt = o.optLong("createdAt", 0L),
            ),
        )
    }
    return out
}

private fun saveTtsHistory(vm: EditorViewModel, items: List<TtsHistoryEntry>) {
    val arr = JSONArray()
    items.take(24).forEach { e ->
        arr.put(
            JSONObject()
                .put("id", e.id)
                .put("text", e.text)
                .put("voiceId", e.voiceId)
                .put("language", e.language)
                .put("speed", e.speed)
                .put("path", e.path)
                .put("durationSec", e.durationSec)
                .put("createdAt", e.createdAt),
        )
    }
    vm.command(
        JSONObject()
            .put("op", "setTimelineExtra")
            .put("key", TTS_HISTORY_EXTRA)
            .put("value", if (arr.length() == 0) JSONObject.NULL else arr),
    )
}

/**
 * Online Text to Speech via Relay `/api/speech`.
 * Top title & tick, text input with auto-detected language, Generate directly below input,
 * and a centered Voices | History tab bar (tab 0 = 3-column voices grid, tab 1 = result + project history).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SpeechPanel(vm: EditorViewModel, clipId: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initialText = remember(clipId) { clipId?.let { vm.clip(it)?.text }.orEmpty() }

    var text by remember(clipId) { mutableStateOf(initialText) }
    var voiceId by remember { mutableStateOf(RelayVoices.DEFAULT.id) }
    val detectedLang = remember(text) { SpeechTools.detectLanguage(text) }

    // 0 = Voices (3-column grid), 1 = History
    var activeTab by remember { mutableIntStateOf(0) }
    var parts by remember { mutableStateOf<List<String>?>(null) }
    var running by remember { mutableStateOf(false) }
    var activeHandle by remember { mutableStateOf<RelayCallHandle?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var cooldownSec by remember { mutableIntStateOf(0) }
    var cooldownTick by remember { mutableLongStateOf(0L) }

    var currentResult by remember { mutableStateOf<TtsHistoryEntry?>(null) }
    var playingPath by remember { mutableStateOf<String?>(null) }
    val playerRef = remember { mutableStateOf<MediaPlayer?>(null) }

    val history = remember(vm.timeline?.revision) { loadTtsHistory(vm) }
    val featuredResult = currentResult ?: history.firstOrNull()

    LaunchedEffect(cooldownTick, running) {
        while (true) {
            val rem = RelayClient.cooldownRemainingMs(AiFeature.SPEECH)
            cooldownSec = if (rem > 0L) ((rem + 999L) / 1000L).toInt() else 0
            if (cooldownSec <= 0) break
            delay(250L)
        }
    }

    fun stopPreview() {
        runCatching {
            playerRef.value?.stop()
            playerRef.value?.release()
        }
        playerRef.value = null
        playingPath = null
    }

    fun togglePreview(path: String) {
        if (playingPath == path) {
            stopPreview()
            return
        }
        stopPreview()
        val f = File(path)
        if (!f.isFile) {
            errorText = "Audio file is no longer available."
            return
        }
        runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(f.absolutePath)
                setOnCompletionListener {
                    playingPath = null
                    runCatching { release() }
                    if (playerRef.value === this) playerRef.value = null
                }
                setOnErrorListener { _, _, _ ->
                    playingPath = null
                    runCatching { release() }
                    if (playerRef.value === this) playerRef.value = null
                    true
                }
                prepare()
                start()
            }
            playerRef.value = mp
            playingPath = path
        }.onFailure {
            errorText = "Could not play preview."
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeHandle?.cancel()
            stopPreview()
        }
    }

    fun addEntryToTimeline(entry: TtsHistoryEntry) {
        val s = vm.session ?: return
        val voice = RelayVoices.find(entry.voiceId)
        val atUs = vm.playhead
        scope.launch {
            val res = withContext(Threads.commands) {
                runCatching {
                    val m = s.importSound(entry.path)
                    s.addAudio(m.id, atUs, clipName = "Voice: ${voice.displayName}")
                }
            }
            res.onSuccess { view ->
                vm.applyView(view, select = view.createdId.ifEmpty { null })
                vm.message = "Added Voice: ${voice.displayName}"
            }.onFailure {
                errorText = it.userMessage
            }
        }
    }

    fun generateSpeech(speechText: String) {
        val clean = speechText.trim()
        if (clean.isEmpty() || clean.length > 600 || running || cooldownSec > 0) return
        errorText = null
        running = true
        val handle = RelayCallHandle()
        activeHandle = handle
        val destDir = File(vm.path, "media").apply { mkdirs() }
        val chosenVoice = RelayVoices.find(voiceId)
        val chosenLang = SpeechTools.detectLanguage(clean).code

        scope.launch {
            try {
                val res = RelayClient.synthesizeSpeech(
                    context = context,
                    text = clean,
                    voiceId = chosenVoice.id,
                    language = chosenLang,
                    speed = 1.0,
                    destDir = destDir,
                    handle = handle,
                )
                val probeDur = withContext(Threads.commands) {
                    runCatching { MediaProbe.probe(res.file.absolutePath).durationUs / 1_000_000.0 }.getOrDefault(1.5)
                }
                val entry = TtsHistoryEntry(
                    id = "tts_${System.currentTimeMillis()}",
                    text = clean,
                    voiceId = chosenVoice.id,
                    language = chosenLang,
                    speed = 1.0,
                    path = res.file.absolutePath,
                    durationSec = probeDur,
                    createdAt = System.currentTimeMillis(),
                )
                currentResult = entry
                val updatedHistory = listOf(entry) + loadTtsHistory(vm).filter { it.path != entry.path }
                saveTtsHistory(vm, updatedHistory)
                activeTab = 1
                running = false
                activeHandle = null
                cooldownTick++
            } catch (_: CancellationException) {
                running = false
                activeHandle = null
                errorText = "Cancelled."
            } catch (t: Throwable) {
                running = false
                activeHandle = null
                cooldownTick++
                errorText = t.userMessage
            }
        }
    }

    val title = if (clipId == null) "Text to audio" else "Text to speech"
    PanelFrame(
        title = title,
        vm = vm,
        towering = true,
        titleOnTop = true,
        tint = Color(0xD80A0A0A),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!errorText.isNullOrBlank()) {
                Text(
                    errorText.orEmpty(),
                    style = Type.Small.copy(color = Color(0xFFFF7A7A)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(SquircleShape(10.dp))
                        .background(Color(0xFF3A1F1F))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            // Text input + live counter + auto-detected language
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(SquircleShape(12.dp))
                    .background(Color(0xFF1A1A1A))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), SquircleShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                BasicTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        if (it.length <= 600) parts = null
                    },
                    textStyle = Type.Body.copy(color = Color.White, fontSize = 14.5.sp),
                    cursorBrush = SolidColor(Palette.Accent),
                    decorationBox = { inner ->
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp, max = 72.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            if (text.isEmpty()) {
                                Text(
                                    "Enter text to convert to speech (up to 600 chars)",
                                    style = Type.Body.copy(color = Palette.TextSecondary, fontSize = 14.sp),
                                )
                            }
                            inner()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("tts_text_input"),
                )
                Spacer(Modifier.height(6.dp))
                val over = text.length > 600
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${text.length} / 600",
                        style = Type.Small.copy(
                            color = if (over) Color(0xFFFF7A7A) else Palette.TextSecondary,
                            fontWeight = if (over) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = 12.sp,
                        ),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Auto · ${detectedLang.label}",
                        style = Type.Small.copy(color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        modifier = Modifier.testTag("tts_detected_language"),
                    )
                    Spacer(Modifier.weight(1f))
                    if (over) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Palette.Accent)
                                .clickable { parts = SpeechTools.splitSpeechIntoParts(text, 600) }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                .testTag("split_into_parts_button"),
                        ) {
                            Text("Split into parts", style = Type.Tiny.copy(color = Palette.OnAccent, fontWeight = FontWeight.SemiBold, fontSize = 11.sp))
                        }
                    }
                }
            }

            // Generate / Cancel row directly below input
            val canGenerate = text.trim().isNotEmpty() && text.length <= 600 && !running && cooldownSec == 0
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(SquircleShape(12.dp))
                        .background(if (canGenerate) Palette.AccentGradient else SolidColor(Color(0xFF242424)))
                        .clickable(enabled = canGenerate) { generateSpeech(text) }
                        .testTag("generate_speech_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when {
                            running -> "Generating voice…"
                            cooldownSec > 0 -> "Wait ${cooldownSec}s…"
                            text.length > 600 -> "Over 600 chars — split first"
                            else -> "Generate"
                        },
                        style = Type.BodyStrong.copy(
                            color = if (canGenerate) Palette.OnAccent else Color(0xFFD4D4D4),
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }
                if (running) {
                    Box(
                        Modifier
                            .height(48.dp)
                            .clip(SquircleShape(12.dp))
                            .background(Color(0xFF3A2525))
                            .clickable { activeHandle?.cancel() }
                            .padding(horizontal = 16.dp)
                            .testTag("cancel_speech_button"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Cancel", style = Type.BodyStrong.copy(color = Color(0xFFFF8A8A)))
                    }
                }
            }

            // If user tapped "Split into parts", show parts strip
            val splitParts = parts
            if (!splitParts.isNullOrEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 110.dp)
                        .clip(SquircleShape(10.dp))
                        .background(Color(0xFF1A1A1A))
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Parts (${splitParts.size})", style = Type.Tiny.copy(color = Palette.Accent, fontWeight = FontWeight.SemiBold))
                    splitParts.forEachIndexed { idx, partText ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(SquircleShape(8.dp))
                                .background(Color(0xFF262626))
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${idx + 1}. $partText",
                                style = Type.Tiny.copy(color = Color.White, fontSize = 11.sp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(6.dp))
                            val canGen = !running && cooldownSec == 0
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (canGen) Palette.AccentGradient else SolidColor(Color(0xFF3A3A3A)))
                                    .clickable(enabled = canGen) { generateSpeech(partText) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    if (cooldownSec > 0) "${cooldownSec}s" else "Generate",
                                    style = Type.Tiny.copy(color = if (canGen) Palette.OnAccent else Palette.TextSecondary, fontWeight = FontWeight.SemiBold),
                                )
                            }
                        }
                    }
                }
            }

            // Two-tab switcher: Voices (left) | History (right), matching screenshot
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf("Voices", "History").forEachIndexed { idx, label ->
                    val selected = activeTab == idx
                    Column(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 42.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { activeTab = idx }
                            .padding(vertical = 6.dp)
                            .testTag(if (idx == 0) "tts_tab_voices" else "tts_tab_history"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            label,
                            style = Type.Body.copy(
                                color = if (selected) Color.White else Palette.TextSecondary,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 15.sp,
                            ),
                        )
                        Spacer(Modifier.height(4.dp))
                        Box(
                            Modifier
                                .size(width = 28.dp, height = 2.5.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (selected) Palette.Accent else Color.Transparent),
                        )
                    }
                }
            }

            // Tab content area
            AnimatedContent(
                targetState = activeTab,
                transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(110)) },
                label = "tts-tab-content",
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) { tab ->
                if (tab == 0) {
                    // Tab 0: 3-column Voices Grid
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("voices_grid"),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 6.dp),
                    ) {
                        items(RelayVoices.ALL, key = { it.id }) { v ->
                            val selected = v.id == voiceId
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 54.dp)
                                    .clip(SquircleShape(10.dp))
                                    .background(if (selected) Palette.Accent.copy(alpha = 0.16f) else Color(0xFF1D1D1D))
                                    .border(
                                        width = if (selected) 1.5.dp else 1.dp,
                                        color = if (selected) Palette.Accent else Color.White.copy(alpha = 0.09f),
                                        shape = SquircleShape(10.dp),
                                    )
                                    .clickable { voiceId = v.id }
                                    .padding(horizontal = 8.dp, vertical = 8.dp)
                                    .testTag("voice_chip_${v.id}"),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text(
                                    v.displayName,
                                    style = Type.Small.copy(
                                        color = if (selected) Palette.Accent else Color.White,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    v.description,
                                    style = Type.Tiny.copy(
                                        color = Palette.TextSecondary,
                                        fontSize = 10.sp,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                } else {
                    // Tab 1: Featured Result Card + This project History list (matching screenshot)
                    if (featuredResult == null && history.isEmpty()) {
                        Box(
                            Modifier.fillMaxSize().testTag("tts_history_empty"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Glyph(LucideIcons.AudioLines, Color.White.copy(alpha = 0.45f), size = 26.dp)
                                Text(
                                    "No generated clips yet",
                                    style = Type.Small.copy(color = Color.White.copy(alpha = 0.78f), fontWeight = FontWeight.Medium),
                                )
                                Text(
                                    "Enter text and tap Generate to hear it here",
                                    style = Type.Tiny.copy(color = Palette.TextSecondary),
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("tts_history_list"),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = 8.dp),
                        ) {
                            featuredResult?.let { res ->
                                item(key = "featured_${res.id}") {
                                    val isPlayingThis = playingPath == res.path
                                    val voice = RelayVoices.find(res.voiceId)
                                    Column(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(SquircleShape(14.dp))
                                            .background(Color(0xFF1F1F1F))
                                            .border(1.dp, Palette.Accent.copy(alpha = 0.55f), SquircleShape(14.dp))
                                            .padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Box(
                                                Modifier
                                                    .size(44.dp)
                                                    .clip(CircleShape)
                                                    .background(Palette.Accent)
                                                    .clickable { togglePreview(res.path) }
                                                    .testTag("tts_preview_play_button"),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Glyph(
                                                    if (isPlayingThis) LucideIcons.Pause else LucideIcons.Play,
                                                    Palette.OnAccent,
                                                    size = 20.dp,
                                                    description = if (isPlayingThis) "Pause" else "Play preview",
                                                )
                                            }
                                            Spacer(Modifier.width(12.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    "Voice: ${voice.displayName}",
                                                    style = Type.BodyStrong.copy(color = Color.White, fontSize = 15.sp),
                                                )
                                                Spacer(Modifier.height(2.dp))
                                                Text(
                                                    "%.1fs · ${res.text}".format(res.durationSec),
                                                    style = Type.Small.copy(color = Palette.TextSecondary, fontSize = 12.5.sp),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Box(
                                                Modifier
                                                    .weight(1f)
                                                    .height(44.dp)
                                                    .clip(SquircleShape(10.dp))
                                                    .background(Palette.AccentGradient)
                                                    .clickable { addEntryToTimeline(res) }
                                                    .testTag("tts_add_to_timeline_button"),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    "Add to timeline",
                                                    style = Type.BodyStrong.copy(color = Palette.OnAccent, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp),
                                                )
                                            }
                                            val canRegen = !running && cooldownSec == 0 && res.text.length <= 600
                                            Box(
                                                Modifier
                                                    .height(44.dp)
                                                    .clip(SquircleShape(10.dp))
                                                    .background(Color(0xFF2E2E2E))
                                                    .clickable(enabled = canRegen) { generateSpeech(res.text) }
                                                    .padding(horizontal = 16.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    "Regenerate",
                                                    style = Type.Small.copy(
                                                        color = if (canRegen) Color.White else Palette.Disabled,
                                                        fontWeight = FontWeight.Medium,
                                                        fontSize = 13.sp,
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (history.isNotEmpty()) {
                                item(key = "history_caption") {
                                    Text(
                                        "This project (tap play or add · long-press removes)",
                                        style = Type.Tiny.copy(color = Palette.TextSecondary, fontSize = 11.5.sp),
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                                items(history, key = { it.id }) { item ->
                                    val v = RelayVoices.find(item.voiceId)
                                    val isPlayingItem = playingPath == item.path
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(SquircleShape(10.dp))
                                            .background(Color(0xFF1F1F1F))
                                            .combinedClickable(
                                                onClick = {
                                                    currentResult = item
                                                    togglePreview(item.path)
                                                },
                                                onLongClick = {
                                                    if (playingPath == item.path) stopPreview()
                                                    if (currentResult?.id == item.id) currentResult = null
                                                    saveTtsHistory(vm, history.filterNot { it.id == item.id })
                                                },
                                            )
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Glyph(
                                            if (isPlayingItem) LucideIcons.Pause else LucideIcons.Play,
                                            Palette.Accent,
                                            size = 17.dp,
                                            description = if (isPlayingItem) "Pause" else "Play",
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                "${v.displayName} · %.1fs".format(item.durationSec),
                                                style = Type.Small.copy(color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp),
                                            )
                                            Text(
                                                item.text,
                                                style = Type.Tiny.copy(color = Palette.TextSecondary, fontSize = 11.5.sp),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        Box(
                                            Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(Color(0xFF2E2E2E))
                                                .clickable { addEntryToTimeline(item) }
                                                .padding(horizontal = 12.dp, vertical = 7.dp),
                                        ) {
                                            Text(
                                                "Add",
                                                style = Type.Tiny.copy(color = Palette.Accent, fontWeight = FontWeight.SemiBold, fontSize = 12.sp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
