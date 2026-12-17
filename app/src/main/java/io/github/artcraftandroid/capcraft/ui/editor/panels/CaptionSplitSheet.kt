package io.github.artcraftandroid.capcraft.ui.editor.panels

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.core.CaptionBuilder
import io.github.artcraftandroid.capcraft.core.CaptionCue
import io.github.artcraftandroid.capcraft.core.CaptionSplitter
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.clock
import io.github.artcraftandroid.capcraft.engine.userMessage
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import androidx.compose.runtime.rememberCoroutineScope

/**
 * Word-accurate Caption Splitter & Editor sheet:
 * lets users pick a word boundary visually (tappable boundary markers or cursor slider),
 * split at cursor or playhead, merge with next, split into single words, edit text, or delete.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CaptionSplitSheet(vm: EditorViewModel, clipId: String) {
    val scope = rememberCoroutineScope()
    val clip = vm.clip(clipId) ?: run { vm.panel = null; return }
    val cuesSnapshot = remember(vm.timeline?.revision, clipId) {
        runCatching { vm.session?.captionCuesSnapshot() }.getOrNull().orEmpty()
    }
    val curIdx = cuesSnapshot.indexOfFirst { it.id == clipId }
    val hasNext = curIdx >= 0 && curIdx < cuesSnapshot.lastIndex
    val tokens = remember(clip.text) { CaptionSplitter.tokenizeText(clip.text) }

    // Default cursor near the middle word boundary
    val defaultBoundaryCursor = remember(clip.id, clip.text) {
        if (tokens.size >= 2) {
            val mid = tokens.size / 2
            (tokens[mid - 1].charEnd + tokens[mid].charStart) / 2
        } else {
            (clip.text.length / 2).coerceAtLeast(0)
        }
    }
    var cursorPos by remember(clip.id, clip.text) { mutableIntStateOf(defaultBoundaryCursor) }
    var editingDialog by remember { mutableStateOf(false) }
    var draftText by remember(clip.id, clip.text) { mutableStateOf(clip.text) }
    var inlineError by remember { mutableStateOf<String?>(null) }

    val ph = vm.playhead
    val playheadInside = ph > clip.startUs + 30_000L && ph < clip.startUs + clip.durationUs - 30_000L

    val boundaryOptions = remember(tokens, clip.text) {
        if (tokens.size < 2) emptyList()
        else (1 until tokens.size).map { k ->
            val pos = (tokens[k - 1].charEnd + tokens[k].charStart) / 2
            val left = CaptionBuilder.joinTokens(tokens.subList(0, k).map { it.text })
            val right = CaptionBuilder.joinTokens(tokens.subList(k, tokens.size).map { it.text })
            Triple(pos, left, right)
        }
    }

    val activePreview = remember(cursorPos, boundaryOptions) {
        boundaryOptions.minByOrNull { kotlin.math.abs(it.first - cursorPos) }
    }

    fun runSplitAction(label: String, action: io.github.artcraftandroid.capcraft.core.MobileSession.() -> Pair<io.github.artcraftandroid.capcraft.core.TimelineView, String?>) {
        val s = vm.session ?: return
        inlineError = null
        scope.launch {
            val res = withContext(Threads.commands) { runCatching { s.action() } }
            res.onSuccess { (view, err) ->
                if (err != null) {
                    inlineError = err
                } else {
                    vm.applyView(view, select = view.createdId.ifEmpty { clip.id })
                    vm.message = label
                    vm.panel = null
                }
            }.onFailure {
                inlineError = it.userMessage
            }
        }
    }

    if (editingDialog) {
        AlertDialog(
            onDismissRequest = { editingDialog = false },
            containerColor = Palette.Panel,
            titleContentColor = Palette.Text,
            textContentColor = Palette.Text,
            title = { Text("Edit caption", style = Type.BodyStrong.copy(fontSize = 16.sp)) },
            text = {
                BasicTextField(
                    value = draftText,
                    onValueChange = { draftText = it },
                    textStyle = Type.Body.copy(color = Palette.Text, fontSize = 15.sp),
                    cursorBrush = SolidColor(Palette.Accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF2E2E2E))
                        .padding(12.dp)
                        .testTag("caption_edit_input"),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val cleaned = draftText.trim()
                        if (cleaned.isEmpty()) {
                            inlineError = "Caption text cannot be empty."
                            return@TextButton
                        }
                        val s = vm.session ?: return@TextButton
                        editingDialog = false
                        scope.launch {
                            val res = withContext(Threads.commands) { runCatching { s.editCaptionClipText(clip.id, cleaned) } }
                            res.onSuccess { view ->
                                vm.applyView(view, select = clip.id)
                                vm.message = "Caption updated"
                            }.onFailure { inlineError = it.userMessage }
                        }
                    },
                    modifier = Modifier.testTag("caption_edit_save_button"),
                ) { Text("Save", color = Palette.Accent) }
            },
            dismissButton = {
                TextButton(onClick = { editingDialog = false }) { Text("Cancel", color = Palette.TextSecondary) }
            },
        )
    }

    PanelFrame("Split & edit caption", vm, tall = true, titleOnTop = true, left = {
        Text(
            "${clock(clip.startUs)} – ${clock(clip.startUs + clip.durationUs)}",
            style = Type.Small.copy(color = Palette.TextSecondary),
        )
    }) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!inlineError.isNullOrBlank()) {
                Text(
                    inlineError.orEmpty(),
                    style = Type.Small.copy(color = Color(0xFFFF6B6B)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF3A2020))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }

            // Tappable word-boundary tokens
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF2A2A2A))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (tokens.size >= 2) "Tap a word break or drag the cursor" else "Single-word caption",
                    style = Type.Small.copy(color = Palette.TextSecondary),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    tokens.forEachIndexed { idx, tok ->
                        val isLeftSide = activePreview != null && idx <= tokens.indexOfFirst { it.charEnd >= activePreview.first }
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (isLeftSide || tokens.size == 1) Color(0xFF3E3520) else Color(0xFF353535))
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Text(tok.text, style = Type.Body.copy(color = Palette.Text, fontSize = 14.sp))
                        }
                        if (idx < tokens.lastIndex) {
                            val boundaryPos = (tok.charEnd + tokens[idx + 1].charStart) / 2
                            val selectedBoundary = activePreview?.first == boundaryPos
                            Box(
                                Modifier
                                    .size(width = 24.dp, height = 32.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (selectedBoundary) Palette.Accent else Color(0xFF3D3D3D))
                                    .clickable { cursorPos = boundaryPos }
                                    .testTag("caption_boundary_$idx"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "|",
                                    style = Type.BodyStrong.copy(
                                        color = if (selectedBoundary) Palette.OnAccent else Palette.TextSecondary,
                                        fontSize = 14.sp,
                                    ),
                                )
                            }
                        }
                    }
                }

                if (tokens.size >= 2 && clip.text.isNotEmpty()) {
                    CapSlider(
                        value = cursorPos.toFloat(),
                        range = 0f..clip.text.length.toFloat(),
                        label = null,
                        onChange = { cursorPos = it.toInt().coerceIn(0, clip.text.length) },
                        onDone = {},
                    )
                    if (activePreview != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF202020))
                                    .padding(8.dp),
                            ) {
                                Text("Part 1", style = Type.Tiny.copy(color = Palette.Accent, fontWeight = FontWeight.SemiBold))
                                Spacer(Modifier.height(2.dp))
                                Text(activePreview.second, style = Type.Small.copy(color = Palette.Text), maxLines = 2)
                            }
                            Column(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF202020))
                                    .padding(8.dp),
                            ) {
                                Text("Part 2", style = Type.Tiny.copy(color = Palette.TextSecondary, fontWeight = FontWeight.SemiBold))
                                Spacer(Modifier.height(2.dp))
                                Text(activePreview.third, style = Type.Small.copy(color = Palette.Text), maxLines = 2)
                            }
                        }
                    }
                }
            }

            // Action grid
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SplitActionBtn(
                    icon = LucideIcons.Split,
                    label = "Split at cursor",
                    enabled = tokens.size >= 2 && clip.durationUs >= 400_000L,
                    accent = true,
                    modifier = Modifier.weight(1f).testTag("split_at_cursor_button"),
                ) {
                    val pos = activePreview?.first ?: cursorPos
                    runSplitAction("Caption split at word boundary") { splitCaptionAtCursor(clip.id, pos) }
                }
                SplitActionBtn(
                    icon = LucideIcons.SquareSplitHorizontal,
                    label = "Split at playhead",
                    enabled = playheadInside && clip.durationUs >= 400_000L,
                    accent = false,
                    modifier = Modifier.weight(1f).testTag("split_at_playhead_button"),
                ) {
                    runSplitAction("Caption split at playhead") { splitCaptionAtPlayhead(clip.id, ph) }
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SplitActionBtn(
                    icon = LucideIcons.Merge,
                    label = "Merge with next",
                    enabled = hasNext,
                    accent = false,
                    modifier = Modifier.weight(1f).testTag("merge_next_button"),
                ) {
                    runSplitAction("Merged with next caption") { mergeCaptionWithNext(clip.id) }
                }
                SplitActionBtn(
                    icon = LucideIcons.ScanText,
                    label = "Single words",
                    enabled = tokens.size >= 2 && clip.durationUs >= 400_000L,
                    accent = false,
                    modifier = Modifier.weight(1f).testTag("split_single_words_button"),
                ) {
                    runSplitAction("Split into word captions") { splitCaptionIntoSingleWords(clip.id) }
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SplitActionBtn(
                    icon = LucideIcons.Pencil,
                    label = "Edit text",
                    enabled = true,
                    accent = false,
                    modifier = Modifier.weight(1f).testTag("edit_caption_text_button"),
                ) {
                    draftText = clip.text
                    editingDialog = true
                }
                SplitActionBtn(
                    icon = LucideIcons.Trash2,
                    label = "Delete",
                    enabled = true,
                    accent = false,
                    danger = true,
                    modifier = Modifier.weight(1f).testTag("delete_caption_button"),
                ) {
                    vm.edit { delete(listOf(clip.id)) }
                    vm.select(null)
                    vm.panel = null
                }
            }
        }
    }
}

@Composable
private fun SplitActionBtn(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    accent: Boolean,
    danger: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg = when {
        !enabled -> Color(0xFF262626)
        accent -> Color(0xFF3E3114)
        danger -> Color(0xFF3A2222)
        else -> Color(0xFF2F2F2F)
    }
    val fg = when {
        !enabled -> Palette.Disabled
        accent -> Palette.Accent
        danger -> Color(0xFFFF6B6B)
        else -> Palette.Text
    }
    Row(
        modifier
            .height(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .then(if (accent && enabled) Modifier.border(1.dp, Palette.Accent.copy(alpha = 0.5f), RoundedCornerShape(8.dp)) else Modifier)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Glyph(icon, fg, size = 18.dp)
        Spacer(Modifier.width(6.dp))
        Text(label, style = Type.Small.copy(color = fg, fontWeight = FontWeight.Medium), maxLines = 1)
    }
}
