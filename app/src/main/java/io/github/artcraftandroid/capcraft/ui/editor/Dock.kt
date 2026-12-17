package io.github.artcraftandroid.capcraft.ui.editor

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import io.github.artcraftandroid.capcraft.core.ClipView
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.MaterialIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.common.MediaKinds
import io.github.artcraftandroid.capcraft.ui.common.MediaPick
import io.github.artcraftandroid.capcraft.ui.editor.panels.collage
import io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults
import io.github.artcraftandroid.capcraft.ui.glass.GlassSurface
import io.github.artcraftandroid.capcraft.ui.glass.SquircleShape

/** One tool of the bottom bar. */
data class Tool(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val enabled: Boolean = true,
    /** A thin line between groups of tools rather than a tool. */
    val divider: Boolean = false,
    val action: () -> Unit,
)

/**
 * The bar while several clips are chosen together: a new title set apart, then what can be done to
 * all of them at once, and Deselect all to stop choosing.
 */
private fun multiTools(vm: EditorViewModel): List<Tool> {
    val chosen = vm.chosen.orEmpty()
    return listOf(
        Tool("addtext", "Add text", LucideIcons.Type) {
            vm.chosen = null
            vm.select(null)
            vm.panel = Panel.Text(null)
        },
        divider("d-multi"),
        Tool("delete", "Delete", LucideIcons.Trash2, enabled = chosen.isNotEmpty()) {
            vm.edit { delete(chosen.toList()) }
            vm.chosen = null
        },
        Tool("deselect", if (chosen.isEmpty()) "Deselect all" else "Deselect all (${chosen.size})", LucideIcons.SquareCheckBig) { vm.chosen = null },
    )
}

/** The line between two groups of tools. */
private fun divider(id: String) = Tool(id, "", LucideIcons.X, divider = true) {}

/** The pickers the bottom bar starts. */
class Pickers(
    val visual: (onPicked: (List<Uri>) -> Unit) -> Unit,
    val single: (onPicked: (Uri) -> Unit) -> Unit,
    val audio: (onPicked: (Uri) -> Unit) -> Unit,
    val video: (onPicked: (Uri) -> Unit) -> Unit,
    /** A caption file, through the system's document picker. */
    val captions: (onPicked: (Uri) -> Unit) -> Unit,
    /** Where a SubRip or WebVTT file of the captions goes, through the system's save dialog. */
    val saveCaptions: (name: String, vtt: Boolean, onPicked: (Uri) -> Unit) -> Unit,
)

@Composable
fun rememberPickers(): Pickers {
    val audio = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { PickerCallbacks.audio?.invoke(it) }
    }
    val captions = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { PickerCallbacks.captions?.invoke(it) }
    }
    val saveSrt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        uri?.let { PickerCallbacks.saveCaptions?.invoke(it) }
    }
    val saveVtt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/vtt")) { uri ->
        uri?.let { PickerCallbacks.saveCaptions?.invoke(it) }
    }
    return Pickers(
        // pictures and videos come through the app's own picker
        visual = { cb -> MediaPick.open(MediaKinds.BOTH, multiple = true) { cb(it) } },
        single = { cb -> MediaPick.open(MediaKinds.BOTH, multiple = false) { cb(it.first()) } },
        audio = { cb -> PickerCallbacks.audio = cb; audio.launch(arrayOf("audio/*")) },
        video = { cb -> MediaPick.open(MediaKinds.VIDEO, multiple = false) { cb(it.first()) } },
        // caption files have no settled type: SubRip comes as text, as its own type or as bytes
        captions = { cb ->
            PickerCallbacks.captions = cb
            captions.launch(arrayOf("application/x-subrip", "text/vtt", "text/plain", "application/octet-stream"))
        },
        saveCaptions = { name, vtt, cb ->
            PickerCallbacks.saveCaptions = cb
            if (vtt) saveVtt.launch(name) else saveSrt.launch(name)
        },
    )
}

/** Where a picker's result goes (the launchers outlive the lambdas that start them). */
private object PickerCallbacks {
    var audio: ((Uri) -> Unit)? = null
    var captions: ((Uri) -> Unit)? = null
    var saveCaptions: ((Uri) -> Unit)? = null
}

@Composable
fun Dock(vm: EditorViewModel) {
    androidx.compose.runtime.SideEffect { io.github.artcraftandroid.capcraft.core.PerfMonitor.recordRecomposition("dock") }
    val pickers = rememberPickers()
    val selected = vm.selectedClip
    val row = vm.selectedRow
    val level = vm.dock.last()
    val choosing = vm.chosen != null
    val key = when {
        choosing -> "multi"
        selected != null -> "clip:${row}:${selected.kind}"
        level is DockLevel.Group -> "group:${level.id}"
        else -> "root"
    }
    val sub = vm.clipLevel
    val canFreeze by remember(selected?.id, selected?.startUs, selected?.durationUs, selected?.kind) {
        derivedStateOf {
            selected != null && selected.kind == "video" &&
                vm.playhead > selected.startUs + 30_000 &&
                vm.playhead < selected.startUs + selected.durationUs - 30_000
        }
    }
    var showExportFormatDialog by remember { mutableStateOf(false) }
    val tools = when {
        choosing -> multiTools(vm)
        selected != null && row != null && sub != null -> clipSubTools(vm, selected, sub)
        selected != null && row != null -> clipTools(vm, selected, row, pickers, canFreeze)
        level is DockLevel.Group -> groupTools(vm, level.id, pickers) { showExportFormatDialog = true }
        else -> rootTools(vm)
    }

    if (showExportFormatDialog) {
        Dialog(onDismissRequest = { showExportFormatDialog = false }) {
            GlassSurface(
                shape = GlassDefaults.PopupShape,
                modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
                darkTheme = true,
                tintOnly = true,
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Export captions format", style = Type.BodyStrong.copy(fontSize = 16.sp, color = Color.White))
                    Text("Choose subtitle format to save:", style = Type.Small.copy(color = Color(0xFFD4D4D4)))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(SquircleShape(10.dp))
                            .background(Palette.AccentGradient)
                            .clickable {
                                showExportFormatDialog = false
                                vm.exportCaptions("srt") { name -> pickers.saveCaptions(name, false) { vm.saveCaptions(it) } }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("SubRip (.srt)", style = Type.BodyStrong.copy(color = Palette.OnAccent))
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(SquircleShape(10.dp))
                            .background(Color.White.copy(alpha = 0.12f))
                            .border(1.dp, Color.White.copy(alpha = 0.18f), SquircleShape(10.dp))
                            .clickable {
                                showExportFormatDialog = false
                                vm.exportCaptions("vtt") { name -> pickers.saveCaptions(name, true) { vm.saveCaptions(it) } }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("WebVTT (.vtt)", style = Type.BodyStrong.copy(color = Color.White))
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(SquircleShape(10.dp))
                            .clickable { showExportFormatDialog = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Cancel", style = Type.Small.copy(color = Color(0xFFD4D4D4)))
                    }
                }
            }
        }
    }

    val expanded = vm.dockExpanded
    BackHandler(enabled = expanded) { vm.dockExpanded = false }

    val showBack = choosing || selected != null || level is DockLevel.Group
    val raised = choosing || selected != null || level is DockLevel.Group

    // Target heights for collapsed row vs translucent expanded grid over the timeline.
    val collapsedHeight = EditorMetrics.DockHeight
    val expandedHeight = (vm.timelineHeight + EditorMetrics.DockHeight - 16.dp).coerceIn(210.dp, 280.dp)
    val expandProgress by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.84f, stiffness = Spring.StiffnessMediumLow),
        label = "dock-expand-progress",
    )
    val bodyHeight = lerp(collapsedHeight, expandedHeight, expandProgress.coerceIn(0f, 1f))
    val dockTint by animateColorAsState(
        targetValue = when {
            expanded -> Color(0xFF0A0A0A)
            raised -> Color(0xFF101010)
            else -> Color(0xFF0E0E0E)
        },
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "dock-tint",
    )
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium),
        label = "dock-chevron",
    )
    val activeToolId = when {
        vm.panel is Panel.Collage -> "collage"
        vm.panel is Panel.AiImages -> "aiimages"
        vm.panel is Panel.Stickers -> "stickers"
        vm.panel is Panel.Transcript -> "transcript"
        vm.panel is Panel.Ratio -> "ratio"
        level is DockLevel.Group -> level.id
        else -> null
    }

    fun stepBack() {
        when {
            choosing -> vm.chosen = null
            selected != null && sub != null -> vm.clipLevel = null
            selected != null -> vm.select(null)
            else -> vm.dock = vm.dock.dropLast(1)
        }
    }

    GlassSurface(
        shape = GlassDefaults.DockShape,
        modifier = Modifier.fillMaxWidth(),
        tint = dockTint,
        darkTheme = true,
        shadowElevation = 14.dp,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            // Centered chevron handle: tap or vertical swipe expands / collapses the dock.
            var dragY by remember { mutableFloatStateOf(0f) }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(EditorMetrics.DockHandleHeight)
                    .pointerInput(expanded) {
                        detectVerticalDragGestures(
                            onDragStart = { dragY = 0f },
                            onVerticalDrag = { change, dragAmount ->
                                dragY += dragAmount
                                if (!expanded && dragY < -28f) {
                                    vm.dockExpanded = true
                                } else if (expanded && dragY > 28f) {
                                    vm.dockExpanded = false
                                }
                                change.consume()
                            },
                        )
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClickLabel = if (expanded) "Collapse tools" else "Expand tools",
                    ) { vm.dockExpanded = !expanded }
                    .testTag("dock_expand_handle"),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier.padding(horizontal = 24.dp),
                ) {
                    Glyph(
                        LucideIcons.ChevronUp,
                        Color.White.copy(alpha = 0.85f),
                        size = 18.dp,
                        description = if (expanded) "Collapse tools" else "Expand tools",
                        modifier = Modifier.rotate(chevronRotation),
                    )
                }
            }

            Box(
                Modifier
                    .fillMaxWidth()
                    .height(bodyHeight)
                    .clipToBounds(),
            ) {
                val p = expandProgress.coerceIn(0f, 1f)
                val collapsedAlpha = (1f - p * 1.85f).coerceIn(0f, 1f)
                val gridAlpha = ((p - 0.1f) / 0.9f).coerceIn(0f, 1f)

                if (collapsedAlpha > 0.01f) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(collapsedHeight)
                            .graphicsLayer {
                                alpha = collapsedAlpha
                                translationY = -10.dp.toPx() * p
                                val s = 1f - 0.04f * p
                                scaleX = s
                                scaleY = s
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (showBack) {
                            Box(
                                Modifier
                                    .padding(start = 6.dp, end = 2.dp)
                                    .size(48.dp)
                                    .clip(SquircleShape(14.dp))
                                    .background(Color.White.copy(alpha = 0.12f))
                                    .border(1.dp, Color.White.copy(alpha = 0.16f), SquircleShape(14.dp))
                                    .clickable(enabled = !expanded) { stepBack() },
                                contentAlignment = Alignment.Center,
                            ) {
                                val restingMain = selected != null && row == RowKind.MAIN && level !is DockLevel.Group
                                Glyph(
                                    if ((selected != null && !restingMain) || choosing) LucideIcons.ChevronsLeft else LucideIcons.ChevronLeft,
                                    Color.White,
                                    size = 20.dp,
                                    description = "Back",
                                )
                            }
                        }
                        AnimatedContent(
                            targetState = key + (sub ?: ""),
                            transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                            label = "dock",
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        ) { targetKey ->
                            val few = selected != null && tools.size <= 6 && tools.none { it.divider }
                            if (sub != null || few || (selected == null && level is DockLevel.Group && tools.size <= 4)) {
                                // a second level, a group of a few tools or a clip's short bar spreads them across it
                                Row(
                                    Modifier.fillMaxSize().padding(horizontal = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    tools.forEach { tool ->
                                        ToolItem(
                                            tool = tool,
                                            width = if (tools.size <= 4) 80.dp else 58.dp,
                                            selected = tool.id == activeToolId,
                                        )
                                    }
                                }
                            } else {
                                // a tool put before the first (a collage's Layout) shows from the start, not scrolled past
                                val listState = remember(targetKey, tools.firstOrNull()?.id) { androidx.compose.foundation.lazy.LazyListState() }
                                LazyRow(
                                    Modifier.fillMaxHeight(),
                                    state = listState,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    items(tools, key = { it.id }) { tool ->
                                        ToolItem(tool = tool, selected = tool.id == activeToolId)
                                    }
                                }
                            }
                        }
                    }
                }

                if (gridAlpha > 0.01f) {
                    val gridTools = remember(tools) { tools.filter { !it.divider } }
                    val gridScroll = rememberScrollState()
                    val restingMain = selected != null && row == RowKind.MAIN && level !is DockLevel.Group
                    val backIcon = if ((selected != null && !restingMain) || choosing) {
                        LucideIcons.ChevronsLeft
                    } else {
                        LucideIcons.ChevronLeft
                    }
                    // Build 4-column cells; when a layer/group is active, insert icon-only Back as cell 0.
                    val gridCells = remember(gridTools, showBack, backIcon) {
                        buildList<Tool?> {
                            if (showBack) add(null)
                            addAll(gridTools)
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = gridAlpha }
                            .verticalScroll(gridScroll, enabled = expanded)
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .testTag("dock_expanded_grid"),
                    ) {
                        gridCells.chunked(4).forEachIndexed { rowIdx, rowCells ->
                            val delayFrac = (rowIdx * 0.06f).coerceAtMost(0.36f)
                            val rowT = ((p - delayFrac) / (1f - delayFrac)).coerceIn(0f, 1f)
                            val rowScale = 0.88f + 0.12f * rowT
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 4.dp)
                                    .graphicsLayer {
                                        alpha = rowT
                                        translationY = (1f - rowT) * 16.dp.toPx()
                                        scaleX = rowScale
                                        scaleY = rowScale
                                    },
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                rowCells.forEach { cell ->
                                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                        if (cell == null) {
                                            BackGridTile(
                                                icon = backIcon,
                                                enabled = expanded,
                                                onClick = { stepBack() },
                                            )
                                        } else {
                                            ToolItem(
                                                tool = cell.copy(
                                                    action = {
                                                        if (expanded) {
                                                            vm.dockExpanded = false
                                                            cell.action()
                                                        }
                                                    },
                                                ),
                                                selected = cell.id == activeToolId,
                                                fillWidth = true,
                                            )
                                        }
                                    }
                                }
                                repeat(4 - rowCells.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackGridTile(
    icon: ImageVector,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.93f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "back-tile-scale",
    )
    val bg by animateColorAsState(
        targetValue = if (pressed) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.12f),
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "back-tile-bg",
    )
    Box(
        Modifier
            .size(54.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(GlassDefaults.TileHighlightShape)
            .background(bg)
            .border(1.dp, Color.White.copy(alpha = 0.18f), GlassDefaults.TileHighlightShape)
            .testTag("dock_grid_back_button")
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Glyph(icon, Color.White, size = 22.dp, description = "Back")
    }
}

@Composable
private fun ToolItem(
    tool: Tool,
    width: Dp = 60.dp,
    selected: Boolean = false,
    fillWidth: Boolean = false,
) {
    if (tool.divider) {
        Box(Modifier.padding(horizontal = 4.dp).size(1.dp, 22.dp).background(Color.White.copy(alpha = 0.16f)))
        return
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val highlighted = pressed || selected
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.93f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "tool-scale",
    )
    val pillBg by animateColorAsState(
        targetValue = when {
            pressed -> Color.White.copy(alpha = 0.22f)
            selected -> Color.White.copy(alpha = 0.15f)
            else -> Color.Transparent
        },
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "tool-bg",
    )
    val pillBorder by animateColorAsState(
        targetValue = if (highlighted) Color.White.copy(alpha = 0.24f) else Color.Transparent,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "tool-border",
    )

    val tint = if (tool.enabled) Color.White else Palette.Disabled
    Column(
        Modifier
            .then(if (fillWidth) Modifier.fillMaxWidth().heightIn(min = 54.dp) else Modifier.width(width).heightIn(min = 52.dp))
            .padding(horizontal = 1.dp, vertical = 1.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(GlassDefaults.TileHighlightShape)
            .background(pillBg)
            .border(1.dp, pillBorder, GlassDefaults.TileHighlightShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = tool.enabled,
                onClick = tool.action,
            )
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box {
            Glyph(tool.icon, tint, size = 20.dp)
            if (tool.id == "aiimages") {
                Glyph(
                    LucideIcons.Sparkles,
                    Palette.Accent,
                    size = 10.dp,
                    modifier = Modifier.align(Alignment.TopEnd),
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            tool.label,
            style = Type.DockLabel.copy(
                color = if (tool.enabled) Color(0xFFF0F0F2) else Palette.Disabled,
                textAlign = TextAlign.Center,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun rootTools(vm: EditorViewModel): List<Tool> = listOfNotNull(
    // a collage's layouts first, as its own editor starts with them
    if (vm.timeline != null && vm.session?.collage() != null) {
        Tool("collage", "Layout", LucideIcons.LayoutTemplate) { vm.panel = Panel.Collage }
    } else {
        null
    },
    Tool("edit", "Edit", LucideIcons.Scissors) {
        vm.mainClipAtPlayhead()?.let { vm.select(it.id) } ?: run { vm.message = "Add a clip first" }
    },
    Tool("audio", "Audio", LucideIcons.Music2) { vm.dock = vm.dock + DockLevel.Group("audio") },
    Tool("text", "Text", LucideIcons.Type) { vm.dock = vm.dock + DockLevel.Group("text") },
    Tool("effects", "Effects", LucideIcons.Star) { vm.dock = vm.dock + DockLevel.Group("effects") },
    Tool("overlay", "Overlay", LucideIcons.Image) { vm.dock = vm.dock + DockLevel.Group("overlay") },
    Tool("aiimages", "AI Images", LucideIcons.ImagePlus) { vm.select(null); vm.panel = Panel.AiImages },
    // the auto captions sheet opens straight over the group, as the reference does
    Tool("captions", "Captions", LucideIcons.Captions) {
        vm.select(null)
        vm.dock = vm.dock + DockLevel.Group("captions")
        vm.panel = Panel.Captions
    },
    // both open their sheet over a group of the two, as the reference does
    Tool("filters", "Filters", LucideIcons.Blend) {
        vm.select(null)
        vm.dock = vm.dock + DockLevel.Group("filters")
        vm.panel = Panel.Packages("filter", Panel.Target.Layer)
    },
    Tool("adjust", "Adjust", LucideIcons.Settings2) {
        vm.select(null)
        vm.dock = vm.dock + DockLevel.Group("filters")
        vm.panel = Panel.Adjust
    },
    Tool("stickers", "Stickers", LucideIcons.Sticker) { vm.panel = Panel.Stickers },
    Tool("transcript", "Transcript", LucideIcons.FileText) { vm.panel = Panel.Transcript },
    Tool("ratio", "Aspect ratio", LucideIcons.Square) { vm.panel = Panel.Ratio },
    Tool("background", "Background", MaterialIcons.Texture) { vm.dock = vm.dock + DockLevel.Group("background") },
)

private fun groupTools(vm: EditorViewModel, id: String, pickers: Pickers, onExportCaptions: () -> Unit = {}): List<Tool> = when (id) {
    "audio" -> listOf(
        Tool("extracted", "Extract", LucideIcons.AudioLines) { pickers.video { vm.addFile(it, asAudio = true) } },
        Tool("sounds", "Sounds", LucideIcons.Music2) { vm.panel = Panel.Sounds },
        Tool("soundfx", "Sound FX", LucideIcons.Sparkles) { vm.panel = Panel.SoundFx },
        Tool("voiceover", "Record", LucideIcons.Mic) { vm.panel = Panel.Voiceover },
        divider("d-audiomake"),
        Tool("texttoaudio", "Text to audio", LucideIcons.AudioLines) { vm.panel = Panel.Speech(null) },
    )
    "text" -> listOf(
        Tool("addtext", "Add text", LucideIcons.Type) { vm.select(null); vm.panel = Panel.Text(null) },
        Tool("autocaptions", "Auto Captions", LucideIcons.Captions) { vm.select(null); vm.panel = Panel.Captions },
        Tool("stickers", "Stickers", LucideIcons.Sticker) { vm.select(null); vm.panel = Panel.Stickers },
        Tool("draw", "Draw", LucideIcons.Paintbrush) { vm.select(null); vm.panel = Panel.Draw },
        divider("d-textmore"),
        // a new title starts on the text panel's templates
        Tool("texttemplate", "Text template", LucideIcons.LayoutTemplate) { vm.select(null); vm.panel = Panel.Text(null) },
        Tool("texttoaudio", "Text to audio", LucideIcons.AudioLines) { vm.select(null); vm.panel = Panel.Speech(null) },
        Tool("autolyrics", "Auto lyrics", LucideIcons.Music) { vm.select(null); vm.panel = Panel.Lyrics },
    )
    "overlay" -> listOf(
        Tool("addoverlay", "Add overlay", LucideIcons.SquarePlus) { vm.select(null); pickers.single { vm.addFile(it, asAudio = false) } },
    )
    "filters" -> listOf(
        Tool("filterlayer", "Filters", LucideIcons.Blend) { vm.select(null); vm.panel = Panel.Packages("filter", Panel.Target.Layer) },
        Tool("adjustlayer", "Adjust", LucideIcons.Settings2) { vm.select(null); vm.panel = Panel.Adjust },
    )
    "effects" -> listOf(
        Tool("videoeffects", "Video effects", LucideIcons.Star) { vm.select(null); vm.panel = Panel.Packages("effect", Panel.Target.Layer) },
        Tool("bodyeffects", "Body effects", LucideIcons.UserRound) { vm.panel = Panel.BodyEffects },
    )
    "background" -> listOf(
        Tool("bgcolor", "Color", LucideIcons.Palette) { vm.panel = Panel.Background(0) },
        Tool("bgimage", "Image", LucideIcons.Image) { vm.panel = Panel.Background(1) },
        Tool("bgblur", "Blur", LucideIcons.Droplet) { vm.panel = Panel.Background(2) },
    )
    "captions" -> listOf(
        Tool("entercaptions", "Enter captions", LucideIcons.TextCursorInput) { vm.panel = Panel.EnterCaptions },
        Tool("autocaptions", "Auto Captions", LucideIcons.Captions) { vm.panel = Panel.Captions },
        Tool("captiontemplates", "Caption templates", LucideIcons.LayoutTemplate) { vm.panel = Panel.CaptionTemplates },
        Tool("autolyrics", "Auto lyrics", LucideIcons.Music) { vm.panel = Panel.Lyrics },
        Tool("importcaptions", "Import captions", LucideIcons.FolderOpen) { pickers.captions { vm.importCaptions(it) } },
        Tool("exportcaptions", "Export captions", LucideIcons.Download) {
            if (vm.captions.isEmpty()) vm.message = "No captions to export" else onExportCaptions()
        },
    )
    else -> emptyList()
}

/** The second level a clip tool opens: Speed's two kinds, Transform's three tools (Advanced the rulers), Remove BG's three, Effects' two. */
private fun clipSubTools(vm: EditorViewModel, clip: ClipView, level: String): List<Tool> = when (level) {
    // effects on the clip itself: the picture's, or those that treat the person apart
    "effects" -> listOf(
        Tool("videoeffects", "Video effects", LucideIcons.Star) { vm.panel = Panel.Packages("effect", Panel.Target.Clip) },
        Tool("bodyeffects", "Body effects", LucideIcons.UserRound) { vm.panel = Panel.BodyEffects },
    )
    "speed" -> listOf(
        Tool("normal", "Normal", LucideIcons.TrendingUp) { vm.panel = Panel.Speed(curve = false) },
        Tool("curve", "Curve", LucideIcons.ChartSpline) { vm.panel = Panel.Speed(curve = true) },
    )
    "transform" -> listOf(
        Tool("rotate", "Rotate", LucideIcons.RotateCw) { vm.rotate(clip) },
        Tool("mirror", "Mirror", LucideIcons.FlipVertical2) { vm.mirror(clip) },
        Tool("advanced", "Advanced", LucideIcons.SlidersHorizontal) { vm.panel = Panel.Basic },
    )
    // the model takes the background off, or a colour is keyed out; a new background then shows behind
    "removebg" -> listOf(
        Tool("autoremove", "Auto removal", LucideIcons.UserRoundX) { vm.panel = Panel.RemoveBg },
        Tool("customremove", "Custom removal", LucideIcons.Paintbrush) { vm.panel = Panel.CustomCutout },
        Tool("chroma", "Chroma key", LucideIcons.Pipette) { vm.panel = Panel.Chroma },
        Tool("changebg", "Change BG", LucideIcons.ImagePlus, enabled = io.github.artcraftandroid.capcraft.ui.editor.panels.cutoutOn(vm, clip)) {
            vm.panel = Panel.Background(0)
        },
    )
    else -> emptyList()
}

private fun clipTools(vm: EditorViewModel, clip: ClipView, row: RowKind, pickers: Pickers, canFreeze: Boolean): List<Tool> {
    // always offered, as the reference does; at a clip's very edge there is nothing to cut
    val split = Tool("split", "Split", LucideIcons.SquareSplitHorizontal) {
        val ph = vm.playhead
        val inside = ph > clip.startUs + 30_000 && ph < clip.startUs + clip.durationUs - 30_000
        if (inside) vm.edit { split(listOf(clip.id), ph) } else vm.message = "Move the playhead inside the clip to split it"
    }
    val delete = Tool("delete", "Delete", LucideIcons.Trash) {
        vm.edit { delete(listOf(clip.id)) }
        vm.select(null)
    }
    val duplicate = Tool("duplicate", "Duplicate", LucideIcons.Copy) { vm.edit(select = { it.createdId.ifEmpty { null } }) { duplicate(clip.id) } }
    val layer = Tool("layer", "Layers", LucideIcons.Layers) { vm.panel = Panel.Layer }
    if (clip.kind == "image" && row == RowKind.TEXT) {
        // a sticker, in the reference's order: another sticker set apart, the clip's edits, then the rest
        return listOfNotNull(
            Tool("stickers", "Stickers", LucideIcons.Sticker) {
                vm.select(null)
                vm.panel = Panel.Stickers
            },
            divider("d-stickers"),
            split,
            Tool("animation", "Animations", LucideIcons.SquarePlay) { vm.panel = Panel.Animation },
            duplicate,
            delete,
            Tool("mirror", "Mirror", LucideIcons.FlipVertical2) { vm.mirror(clip) },
            divider("d-stickermore"),
            // several titles and stickers at once, starting with this one
            Tool("multiselect", "Multi-select", LucideIcons.SquareCheckBig) {
                vm.select(null)
                vm.chosen = setOf(clip.id)
            },
            Tool("basic", "Basic", LucideIcons.SlidersHorizontal) { vm.panel = Panel.Basic },
            layer,
            Tool("tracking", "Tracking", LucideIcons.Crosshair) { vm.panel = Panel.Tracking },
        )
    }
    // a caption, with word-accurate splitting and batch editing
    if (clip.kind == "text" && clip.id in vm.captions) {
        return listOf(
            Tool("split", "Split", LucideIcons.SquareSplitHorizontal) { vm.panel = Panel.CaptionSplit(clip.id) },
            Tool("style", "Style", LucideIcons.ALargeSmall) { vm.panel = Panel.Text(clip.id) },
            // every caption's words in one list
            Tool("editcaptions", "Edit captions", LucideIcons.TextCursorInput) { vm.panel = Panel.BatchEdit },
            duplicate,
            delete,
            Tool("tts", "Text to speech", LucideIcons.AudioLines) { vm.panel = Panel.Speech(clip.id) },
            Tool("basic", "Basic", LucideIcons.SlidersHorizontal) { vm.panel = Panel.Basic },
            layer,
        )
    }
    return when (clip.kind) {
        "video", "image" -> buildList {
            val video = clip.kind == "video"
            val main = row == RowKind.MAIN
            // over the video, the bar starts with another overlay, set apart, as the reference's does
            if (!main) {
                add(Tool("addoverlay", "Add overlay", LucideIcons.SquarePlus) {
                    vm.select(null)
                    pickers.single { vm.addFile(it, asAudio = false) }
                })
                add(divider("d-addoverlay"))
            }
            add(split)
            // a picture with no sound of its own (none recorded, or taken out to a track) has no
            // Volume, and its Delete comes after Speed, as the reference lays such a clip's bar out
            val ownSound = video && (clip.audible || clip.muted) && !vm.extracted(clip)
            if (ownSound) add(Tool("volume", "Volume", LucideIcons.Volume2) { vm.panel = Panel.Volume })
            // how an overlay mixes with what is under it, under the reference's name for it
            if (!main) add(Tool("blend", "Splice", LucideIcons.Layers2) { vm.panel = Panel.Blend })
            if (main) {
                add(Tool("animation", "Animations", LucideIcons.SquarePlay) { vm.panel = Panel.Animation })
                add(Tool("effects", "Effects", LucideIcons.Star) { vm.clipLevel = "effects" })
                if (ownSound || !video) add(delete)
            } else {
                add(delete)
                add(Tool("animation", "Animations", LucideIcons.SquarePlay) { vm.panel = Panel.Animation })
                add(Tool("effects", "Effects", LucideIcons.Star) { vm.clipLevel = "effects" })
            }
            if (video) add(Tool("speed", "Speed", LucideIcons.Gauge) { vm.clipLevel = "speed" })
            if (main && video && !ownSound) add(delete)
            if (video) add(Tool("beats", "Beats", LucideIcons.Flag, enabled = clip.audible) { vm.panel = Panel.Beats })
            add(Tool("crop", "Crop", LucideIcons.Crop) { vm.panel = Panel.Crop })
            add(duplicate)
            add(Tool("replace", "Replace", LucideIcons.Repeat) { pickers.single { vm.replace(clip, it) } })
            if (main) add(Tool("tooverlay", "Overlay", LucideIcons.Shuffle) { vm.switchToOverlay(clip) })
            else add(Tool("tomain", "Maintrack", LucideIcons.Shuffle) { vm.switchToMain(clip) })
            add(Tool("adjust", "Adjust", LucideIcons.Settings2) { vm.panel = Panel.Adjust })
            add(Tool("filters", "Filters", LucideIcons.Blend) { vm.panel = Panel.Packages("filter", Panel.Target.Clip) })
            add(divider("d-look"))
            add(Tool("retouch", "Retouch", LucideIcons.Smile) { vm.panel = Panel.Retouch })
            // a clearer copy, for photos and footage alike
            add(Tool("enhancequality", "Video quality", MaterialIcons.Hd) { vm.panel = Panel.Quality })
            add(Tool("removebg", "Remove BG", LucideIcons.UserRoundX) { vm.clipLevel = "removebg" })
            // the picture lit again, on the main track as the reference offers it
            if (main) add(Tool("relight", "Relight", LucideIcons.Lightbulb) { vm.panel = Panel.Relight })
            add(Tool("opacity", "Opacity", LucideIcons.Droplet) { vm.panel = Panel.Opacity })
            if (video) add(Tool("motionblur", "Motion blur", LucideIcons.Wind) { vm.panel = Panel.MotionBlur })
            add(divider("d-shape"))
            add(Tool("transform", "Transform", LucideIcons.Crop) { vm.clipLevel = "transform" })
            if (!main) add(Tool("layer", "Layer", LucideIcons.Layers) { vm.panel = Panel.Layer })
            add(Tool("autoreframe", "Reframe", LucideIcons.Crosshair) { vm.panel = Panel.AutoReframe })
            if (video) {
                add(Tool("stabilize", "Stabilize", LucideIcons.Vibrate) { vm.panel = Panel.Stabilize })
            }
            // a picture over the video can follow what is under it
            if (!main) add(Tool("tracking", "Tracking", LucideIcons.Crosshair) { vm.panel = Panel.Tracking })
            if (video) {
                add(divider("d-sound"))
                // once its sound is out on a track of its own, the clip offers only to take it back
                if (vm.extracted(clip)) {
                    add(Tool("recover", "Recover audio", LucideIcons.Undo2) { vm.recoverAudio(clip) })
                } else {
                    add(Tool("extract", "Extract audio", LucideIcons.AudioLines, enabled = clip.audible) { vm.extractAudio(clip) })
                    add(Tool("isolate", "Isolate voice", LucideIcons.Speech, enabled = clip.audible) { vm.panel = Panel.IsolateVoice })
                    add(Tool("noise", "Reduce noise", LucideIcons.AudioWaveform, enabled = clip.audible) { vm.toggleCleaner(clip, "concat.denoise", "Noise reduction") })
                    add(Tool("voice", "Audio effects", LucideIcons.Headphones, enabled = clip.audible) { vm.panel = Panel.Packages("audio", Panel.Target.Clip) })
                    add(Tool("enhance", "Enhance voice", LucideIcons.MicVocal, enabled = clip.audible) { vm.toggleCleaner(clip, "concat.enhance-voice", "Voice enhancement") })
                }
            }
            add(divider("d-time"))
            if (video) {
                add(Tool("freeze", "Freeze", LucideIcons.GalleryHorizontal, enabled = canFreeze) { vm.freeze(clip) })
                add(Tool("reverse", "Reverse", LucideIcons.RotateCcw) { vm.reverse(clip) })
            }
            add(Tool("mask", "Mask", LucideIcons.CircleDashed) { vm.panel = Panel.Mask })
            if (video) add(Tool("transcript", "Transcript", LucideIcons.FileText) { vm.panel = Panel.Transcript })
        }
        // in the reference's order: a new recording set apart, the clip's edits, then its sound
        "audio" -> listOf(
            Tool("record", "Record", LucideIcons.Mic) {
                vm.select(null)
                vm.panel = Panel.Voiceover
            },
            divider("d-record"),
            split,
            Tool("volume", "Volume", LucideIcons.Volume2) { vm.panel = Panel.Volume },
            duplicate,
            delete,
            // another sound in its place, keeping where it sits and how long it plays
            Tool("replace", "Replace", LucideIcons.Repeat) {
                vm.replacingSound = clip.id
                vm.panel = Panel.Sounds
            },
            Tool("beats", "Beats", LucideIcons.Flag) { vm.panel = Panel.Beats },
            // a sound's speed is one ruler, no curve, as the reference has it
            Tool("speed", "Speed", LucideIcons.Gauge) { vm.panel = Panel.Speed(curve = false) },
            Tool("fade", "Fade", LucideIcons.ChartSpline) { vm.panel = Panel.Fade },
            Tool("isolate", "Isolate voice", LucideIcons.Speech) { vm.panel = Panel.IsolateVoice },
            Tool("voice", "Audio effects", LucideIcons.Headphones) { vm.panel = Panel.Packages("audio", Panel.Target.Clip) },
            Tool("enhance", "Enhance voice", LucideIcons.MicVocal) { vm.toggleCleaner(clip, "concat.enhance-voice", "Voice enhancement") },
            Tool("noise", "Reduce noise", LucideIcons.AudioWaveform) { vm.toggleCleaner(clip, "concat.denoise", "Noise reduction") },
            Tool("transcript", "Transcript", LucideIcons.FileText) { vm.panel = Panel.Transcript },
        )
        "text", "shape" -> listOf(
            // a new title from here too, set apart, as the reference starts this bar
            Tool("addtext", "Add text", LucideIcons.Type) {
                vm.select(null)
                vm.panel = Panel.Text(null)
            },
            divider("d-addtext"),
            split,
            Tool("style", "Style", LucideIcons.ALargeSmall) { vm.panel = if (clip.kind == "shape") Panel.ShapeStyle else Panel.Text(clip.id) },
            Tool("animation", "Animations", LucideIcons.SquarePlay) { vm.panel = Panel.Animation },
            delete,
            duplicate,
            divider("d-texttools"),
            Tool("tts", "Text to speech", LucideIcons.AudioLines, enabled = clip.kind == "text") { vm.panel = Panel.Speech(clip.id) },
            // on screen from the first frame to the last
            Tool("lasting", "Lasting text", LucideIcons.MoveHorizontal) {
                vm.edit(select = { clip.id }) { lastingText(clip.id) }
                vm.message = "The text now shows for the whole video"
            },
            Tool("texteffects", "Effects", LucideIcons.WandSparkles, enabled = clip.kind == "text") { vm.panel = Panel.Text(clip.id, tab = 4) },
            Tool("tracking", "Tracking", LucideIcons.Crosshair) { vm.panel = Panel.Tracking },
            // one clip per line or sentence, each for its share of the time
            Tool("autosplit", "Auto split", LucideIcons.SquareSplitHorizontal, enabled = clip.kind == "text") {
                vm.edit(select = { clip.id }) { autoSplitText(clip.id) }
            },
            layer,
            Tool("basic", "Basic", LucideIcons.SlidersHorizontal) { vm.panel = Panel.Basic },
            // several titles and stickers at once, starting with this one
            Tool("multiselect", "Multi-select", LucideIcons.SquareCheckBig) {
                vm.select(null)
                vm.chosen = setOf(clip.id)
            },
        )
        // a look on its row: its strength or its settings, then the clip tools
        else -> if (row == RowKind.FILTER) {
            val isAdjustLayer = clip.effectId == "concat.adjust" || clip.effectId == "capcraft.adjust-plus"
            listOf(
                Tool(
                    if (isAdjustLayer) "addadjust" else "addfilter",
                    if (isAdjustLayer) "Add adjust" else "Add filter",
                    if (isAdjustLayer) LucideIcons.Settings2 else LucideIcons.Blend,
                ) {
                    vm.select(null)
                    vm.panel = if (isAdjustLayer) Panel.Adjust else Panel.Packages("filter", Panel.Target.Layer)
                },
                divider("d-addfilter"),
                Tool("adjust", "Adjust", LucideIcons.SlidersHorizontal) {
                    vm.panel = if (isAdjustLayer) Panel.Adjust else Panel.Packages("filter", Panel.Target.Layer)
                },
                Tool("mask", "Mask", LucideIcons.CircleDashed) { vm.panel = Panel.Mask },
                duplicate,
                split,
                Tool("layer", "Layer", LucideIcons.Layers) { vm.panel = Panel.Layer },
                delete,
            )
        } else listOf(
            // an effect: adding a new layer, its settings, another in its place, and what it treats
            Tool("addeffect", "Add effect", LucideIcons.Star) {
                vm.select(null)
                vm.panel = Panel.Packages("effect", Panel.Target.Layer)
            },
            divider("d-addeffect"),
            Tool("adjust", "Adjust", LucideIcons.SlidersHorizontal) { vm.panel = Panel.LayerAdjust },
            Tool("mask", "Mask", LucideIcons.CircleDashed) { vm.panel = Panel.Mask },
            Tool("replace", "Replace", LucideIcons.Replace) { vm.panel = Panel.Packages("effect", Panel.Target.Layer) },
            duplicate,
            Tool("object", "Object", LucideIcons.Database) { vm.panel = Panel.EffectObject },
            delete,
            Tool("layer", "Layer", LucideIcons.Layers) { vm.panel = Panel.Layer },
        )
    }
}

/** The effects the search sheet shows as trending: our newest. */
private val TRENDING_EFFECTS = listOf("capcraft.disco-lights", "capcraft.confetti", "capcraft.twinkle", "capcraft.light-leak")

/**
 * The search, as the reference's: a sheet under the top bar with a box to say what to do. Empty,
 * it suggests a few things to do and shows trending effects and sounds; typed into, it finds the
 * tools (the selected clip's first, then the top level's and every group's) and the effects whose
 * names match. Choosing anything closes it and does it.
 */
@Composable
fun ToolSearch(vm: EditorViewModel, onClose: () -> Unit) {
    val pickers = rememberPickers()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    val selected = vm.selectedClip
    val row = vm.selectedRow
    val all = buildList {
        if (selected != null && row != null) {
            val canFreeze = selected.kind == "video" &&
                vm.playhead > selected.startUs + 30_000 &&
                vm.playhead < selected.startUs + selected.durationUs - 30_000
            addAll(clipTools(vm, selected, row, pickers, canFreeze))
        }
        addAll(rootTools(vm))
        for (group in listOf("audio", "text", "effects", "overlay", "captions", "filters", "background")) addAll(groupTools(vm, group, pickers))
    }.filter { !it.divider && it.enabled }.distinctBy { it.label }
    val effects = io.github.artcraftandroid.capcraft.ui.editor.panels.rememberPackages("effect")
        .filter { it.category !in setOf("Cutout", "Color", "Basic", "Text") }
    val words = query.trim()
    val tools = if (words.isEmpty()) emptyList() else all.filter { it.label.contains(words, ignoreCase = true) }
    val found = if (words.isEmpty()) emptyList() else effects.filter { it.name.contains(words, ignoreCase = true) }.take(8)

    /** The clip a suggestion acts on: the selected picture, or the main clip under the playhead. */
    fun target() = selected?.takeIf { it.kind == "video" || it.kind == "image" } ?: vm.mainClipAtPlayhead()

    BackHandler(onBack = onClose)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose),
    ) {
        GlassSurface(
            shape = GlassDefaults.DockShape,
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(top = 62.dp)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
            darkTheme = true,
            tintOnly = true,
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                Row(
                    Modifier.fillMaxWidth().height(60.dp).padding(start = 6.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        io.github.artcraftandroid.capcraft.ui.editor.panels.SearchField(query, { query = it }, "Describe what you want to do")
                    }
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(SquircleShape(10.dp))
                            .clickable(onClick = onClose)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "Done",
                            style = Type.BodyStrong.copy(color = Color.White, fontSize = 15.sp),
                        )
                    }
                }
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                    if (words.isEmpty()) {
                        SearchHeading("Recommended")
                        listOf<Pair<String, () -> Unit>>(
                            "Flip video horizontally" to { target()?.let { vm.mirror(it) } ?: run { vm.message = "Add a clip first" } },
                            "Add auto captions" to { vm.panel = Panel.Captions },
                            "Reduce video noise" to {
                                target()?.let { vm.toggleCleaner(it, "concat.denoise", "Noise reduction") } ?: run { vm.message = "Add a clip first" }
                            },
                        ).forEach { (line, act) ->
                            Text(
                                line,
                                style = Type.Body.copy(color = Palette.DockText, fontSize = 14.sp),
                                modifier = Modifier.fillMaxWidth().clickable { onClose(); act() }.padding(vertical = 12.dp),
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        SearchHeading("Trending")
                        SearchSubheading("Effects") {
                            onClose()
                            vm.panel = Panel.Packages("effect", Panel.Target.Layer)
                        }
                        EffectRow(vm, effects.filter { it.id in TRENDING_EFFECTS }.sortedBy { TRENDING_EFFECTS.indexOf(it.id) }) { e ->
                            onClose()
                            vm.addLayer(e.id, e.name)
                        }
                        Spacer(Modifier.height(16.dp))
                        SearchSubheading("Sounds") {
                            onClose()
                            vm.panel = Panel.SoundFx
                        }
                        io.github.artcraftandroid.capcraft.ui.editor.panels.TRENDING_SOUNDS.forEach { name ->
                            Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(52.dp).clip(SquircleShape(10.dp)).background(Color(0xFF3A3A3A)), contentAlignment = Alignment.Center) {
                                    Glyph(LucideIcons.Music, Palette.DockText, size = 22.dp)
                                }
                                Spacer(Modifier.width(14.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(name, style = Type.Body.copy(color = Color.White, fontSize = 15.sp))
                                    val seconds = io.github.artcraftandroid.capcraft.ui.editor.panels.soundFxSeconds(name) ?: 0.0
                                    Text("00:%02d".format(kotlin.math.ceil(seconds).toInt()), style = Type.Small.copy(fontSize = 12.sp, color = Color(0xFFD4D4D4)))
                                }
                                Box(
                                    Modifier.size(48.dp).clip(CircleShape).clickable {
                                        io.github.artcraftandroid.capcraft.ui.editor.panels.addSoundFx(vm, name, scope)
                                        onClose()
                                    },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        Modifier.size(36.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Glyph(LucideIcons.Plus, Color.White, size = 18.dp, description = "Add $name")
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                    } else {
                        if (tools.isEmpty() && found.isEmpty()) {
                            Text("Nothing by that name", style = Type.Small, modifier = Modifier.padding(vertical = 24.dp))
                        }
                        if (tools.isNotEmpty()) {
                            SearchHeading("Tools")
                            tools.chunked(4).forEach { line ->
                                Row(Modifier.fillMaxWidth()) {
                                    line.forEach { tool ->
                                        Box(Modifier.weight(1f).height(80.dp), contentAlignment = Alignment.Center) {
                                            ToolItem(tool.copy(action = { onClose(); tool.action() }), fillWidth = true)
                                        }
                                    }
                                    repeat(4 - line.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                        if (found.isNotEmpty()) {
                            Spacer(Modifier.height(12.dp))
                            SearchHeading("Effects")
                            found.chunked(4).forEach { line ->
                                EffectRow(vm, line) { e ->
                                    onClose()
                                    vm.addLayer(e.id, e.name)
                                }
                                Spacer(Modifier.height(10.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A section's title in the search sheet. */
@Composable
private fun SearchHeading(title: String) {
    Text(title, style = Type.BodyStrong.copy(color = Color.White, fontSize = 17.sp), modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
}

/** A trending shelf's name, and More at the right to open its whole panel. */
@Composable
private fun SearchSubheading(title: String, onMore: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = Type.Body.copy(color = Palette.DockText, fontSize = 14.sp), modifier = Modifier.weight(1f))
        Row(
            Modifier.heightIn(min = 40.dp).clickable(onClick = onMore).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("More", style = Type.Small.copy(color = Color(0xFFD4D4D4), fontSize = 13.sp))
            Glyph(LucideIcons.ChevronRight, Color(0xFFD4D4D4), size = 16.dp)
        }
    }
}

/** Up to four effects across: the frame at the playhead through each, its name under it. */
@Composable
private fun EffectRow(
    vm: EditorViewModel,
    line: List<io.github.artcraftandroid.capcraft.core.PackageInfo>,
    onPick: (io.github.artcraftandroid.capcraft.core.PackageInfo) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        line.forEach { e ->
            Column(Modifier.weight(1f).clickable { onPick(e) }, horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(6.dp))) {
                    io.github.artcraftandroid.capcraft.ui.editor.panels.PreviewTile(vm, e.id)
                }
                Spacer(Modifier.height(4.dp))
                Text(e.name, style = Type.Small.copy(color = Palette.TextSecondary, fontSize = 11.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        repeat(4 - line.size) { Spacer(Modifier.weight(1f)) }
    }
}
