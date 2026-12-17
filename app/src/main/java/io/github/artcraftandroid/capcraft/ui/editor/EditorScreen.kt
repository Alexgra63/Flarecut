package io.github.artcraftandroid.capcraft.ui.editor

import android.app.Activity
import android.app.Application
import android.graphics.BlurMaskFilter
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.artcraftandroid.capcraft.core.AppSettings
import io.github.artcraftandroid.capcraft.core.Motion
import io.github.artcraftandroid.capcraft.core.PerfMonitor
import io.github.artcraftandroid.capcraft.core.PreviewTier
import io.github.artcraftandroid.capcraft.engine.Media
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.clock
import io.github.artcraftandroid.capcraft.engine.intoBitmap
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LocalGlassDarkTheme
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.MaterialIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.common.Toast
import io.github.artcraftandroid.capcraft.ui.editor.panels.PanelHost
import io.github.artcraftandroid.capcraft.ui.export.ExportScreen
import io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults
import io.github.artcraftandroid.capcraft.ui.glass.GlassSurface
import io.github.artcraftandroid.capcraft.ui.glass.GlassTopBar
import io.github.artcraftandroid.capcraft.ui.glass.SquircleShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
fun EditorScreen(path: String, incoming: List<Uri>, then: String? = null, close: () -> Unit) {
    val app = LocalContext.current.applicationContext as Application
    val vm: EditorViewModel = viewModel(key = path, factory = EditorViewModel.Factory(app, path))
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }

    // Keep light status/navigation bar icons over the dark frosted editor chrome.
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        }
    }

    LaunchedEffect(Unit) { vm.open(incoming, then) }
    // the picker marks what this project holds already
    androidx.compose.runtime.DisposableEffect(path) {
        io.github.artcraftandroid.capcraft.ui.common.MediaPick.project = path
        onDispose { io.github.artcraftandroid.capcraft.ui.common.MediaPick.project = null }
    }
    // a project gets its cover as soon as it has a picture, in case the app is not left cleanly
    val hasMedia = (vm.timeline?.durationUs ?: 0L) > 0L
    LaunchedEffect(hasMedia) {
        if (hasMedia && !java.io.File(vm.path, "cover.jpg").exists()) saveCover(vm)
    }

    // Pause playback cleanly on pause, and save + release heavy decoder caches when backgrounded.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> {
                    vm.stop()
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    vm.stop()
                    vm.previewEngine.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                    scope.launch {
                        saveCover(vm)
                        vm.saveNow()
                    }
                }
                else -> Unit
            }
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }

    fun leave() {
        scope.launch {
            vm.stop()
            saveCover(vm)
            vm.close()
            close()
        }
    }

    fun openExportOptions() {
        vm.stop()
        if ((vm.timeline?.durationUs ?: 0L) <= 0L) {
            vm.message = "Add media first"
        } else {
            vm.panel = null
            vm.exportSheet = true
        }
    }

    fun startExportNow() {
        vm.stop()
        if ((vm.timeline?.durationUs ?: 0L) <= 0L) vm.message = "Add media first" else exporting = true
    }

    BackHandler {
        when {
            renaming -> renaming = false
            exporting -> exporting = false
            vm.editingCover -> vm.editingCover = false
            vm.fullscreen -> vm.fullscreen = false
            vm.exportSheet -> vm.exportSheet = false
            vm.panel != null -> vm.panel = null
            vm.dockExpanded -> vm.dockExpanded = false
            vm.selected != null -> vm.select(null)
            vm.dock.size > 1 -> vm.dock = vm.dock.dropLast(1)
            else -> leave()
        }
    }

    // Pause background thumbnail/filmstrip/waveform generation while playing or scrubbing.
    LaunchedEffect(vm.playing, vm.scrubbingGesture) {
        Thumbs.setPausedForMotion(vm.playing || vm.scrubbingGesture)
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { Thumbs.setPausedForMotion(false) }
    }

    // The player's audio-locked master clock, paced directly by Choreographer vsync.
    androidx.compose.runtime.DisposableEffect(vm.playing) {
        if (!vm.playing) return@DisposableEffect onDispose {}
        val choreographer = android.view.Choreographer.getInstance()
        val cb = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!vm.playing) return
                vm.tick(frameTimeNanos)
                if (vm.playing) choreographer.postFrameCallback(this)
            }
        }
        choreographer.postFrameCallback(cb)
        onDispose { choreographer.removeFrameCallback(cb) }
    }

    // how far above the screen's foot the preview ends: a notice shows just above it, as the reference's do
    var belowPreview by remember { mutableStateOf(0f) }
    val density = LocalDensity.current
    val statusTopDp = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottomDp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val topBarTotalDp = statusTopDp + GlassDefaults.TopBarContentHeight
    val collapsedDockTotalDp = EditorMetrics.DockHandleHeight + EditorMetrics.DockHeight + navBottomDp
    val collapsedDockTotalPx = with(density) { collapsedDockTotalDp.toPx() }

    CompositionLocalProvider(
        LocalGlassDarkTheme provides true,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Palette.Black)) {
            val (previewAreaHeight, timelineVisibleHeight) = computeEditorLayoutHeights(
                maxHeight = maxHeight,
                topBarTotal = topBarTotalDp,
                collapsedDockTotal = collapsedDockTotalDp,
            )
            vm.timelineHeight = timelineVisibleHeight
            vm.areaHeight = (maxHeight - topBarTotalDp - collapsedDockTotalDp).coerceAtLeast(timelineVisibleHeight)

            // Primary editor stack: bounded Preview + PlayBar above, Timeline filling the full lower viewport (extending under Dock).
            Column(Modifier.fillMaxSize().background(Palette.Black)) {
                Spacer(Modifier.fillMaxWidth().height(topBarTotalDp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .height(previewAreaHeight)
                        .clipToBounds(),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clipToBounds()
                            .onGloballyPositioned { at ->
                                val root = at.findRootCoordinates().size.height
                                belowPreview = root - at.boundsInRoot().bottom
                            },
                    ) {
                        // under the full-screen player or Reframe screen it is hidden, so frames render only once
                        if (!vm.fullscreen && vm.panel != Panel.AutoReframe) {
                            Preview(vm, Modifier.fillMaxSize(), transparentSurround = true)
                        }
                    }
                    PlayBar(vm)
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clipToBounds(),
                ) {
                    Timeline(
                        vm = vm,
                        modifier = Modifier.fillMaxSize(),
                        bottomInsetPx = collapsedDockTotalPx,
                        onScrubbingChange = { vm.scrubbingGesture = it },
                    )
                }
            }

            // Layer 3: Frosted glass TOP bar (expands smoothly on Export click) and BOTTOM dock.
            AnimatedVisibility(
                visible = vm.exportSheet,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(140)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color(0x66000000))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { vm.exportSheet = false },
                )
            }

            TopBar(
                vm = vm,
                onClose = {
                    vm.exportSheet = false
                    leave()
                },
                onRename = {
                    vm.exportSheet = false
                    vm.stop()
                    renaming = true
                },
                onExportClick = {
                    if (vm.exportSheet) {
                        vm.exportSheet = false
                        startExportNow()
                    } else {
                        openExportOptions()
                    }
                },
                modifier = Modifier.align(Alignment.TopCenter),
            )

            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                Dock(vm)
            }

            PanelHost(vm)
            if (vm.recording && vm.prompter.isNotBlank()) Teleprompter(vm.prompter)
            if (vm.toolSearch) ToolSearch(vm) { vm.toolSearch = false }
            if (vm.fullscreen) FullscreenPreview(vm)
            if (vm.editingCover) CoverEditor(vm, onClose = { vm.editingCover = false })
            if (vm.panel == Panel.AutoReframe) io.github.artcraftandroid.capcraft.ui.editor.panels.ReframeScreen(vm)
            if (renaming) {
                RenameProjectDialog(
                    initialName = vm.timeline?.name?.ifBlank { "Untitled" } ?: "Untitled",
                    onDismiss = { renaming = false },
                    onConfirm = { newName ->
                        renaming = false
                        vm.renameProject(newName)
                    },
                )
            }
            vm.busy?.let { Busy(it) }
            vm.compatibleCopyOffer?.let { (mediaPath, reason) ->
                io.github.artcraftandroid.capcraft.ui.common.ConfirmDialog(
                    text = "$reason\n\nConvert a 720p 8-bit H.264 compatible copy for editing & tracking?",
                    confirm = "Create compatible copy",
                    onDismiss = { vm.compatibleCopyOffer = null },
                    onConfirm = { vm.createCompatibleCopy(mediaPath) },
                )
            }
            if (exporting) {
                ExportScreen(vm, onClose = { exporting = false }, onHome = { exporting = false; leave() })
            }
            Toast(vm.message, bottom = with(density) { belowPreview.toDp() } + 28.dp) { vm.message = null }
        }
    }
}

/**
 * Computes (previewAreaHeight, timelineVisibleHeight) from real viewport height and insets so
 * Preview aspect-fits without starving the timeline, giving Timeline >= 220 dp whenever space allows.
 */
internal fun computeEditorLayoutHeights(
    maxHeight: androidx.compose.ui.unit.Dp,
    topBarTotal: androidx.compose.ui.unit.Dp,
    collapsedDockTotal: androidx.compose.ui.unit.Dp,
): Pair<androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp> {
    val available = (maxHeight - topBarTotal - collapsedDockTotal).coerceAtLeast(0.dp)
    val minTimeline = EditorMetrics.MinTimelineHeight
    val minPreviewArea = EditorMetrics.PlayBarHeight + EditorMetrics.MinPreviewHeight
    if (available >= minTimeline + minPreviewArea) {
        val preferredTimeline = maxOf(EditorMetrics.TimelineHeight, (available - EditorMetrics.PlayBarHeight) * 0.42f)
        val timelineH = preferredTimeline.coerceAtMost(available - minPreviewArea).coerceAtLeast(minTimeline)
        val previewH = (available - timelineH).coerceAtLeast(minPreviewArea)
        return previewH to timelineH
    }
    if (available >= minTimeline + EditorMetrics.PlayBarHeight) {
        val timelineH = minTimeline
        val previewH = (available - timelineH).coerceAtLeast(EditorMetrics.PlayBarHeight)
        return previewH to timelineH
    }
    val timelineH = (available * 0.55f).coerceAtLeast(if (available > 0.dp) 1.dp else 0.dp)
    val previewH = (available - timelineH).coerceAtLeast(0.dp)
    return previewH to timelineH
}

/** Sizes shared by the editor's parts. */
object EditorMetrics {
    val TopBarHeight = GlassDefaults.TopBarContentHeight
    val PlayBarHeight = 40.dp
    val MinPreviewHeight = 96.dp
    val MinTimelineHeight = 220.dp
    val TimelineHeight = 236.dp
    val DockHandleHeight = 20.dp
    val DockHeight = 58.dp
    val CollapsedDockTotalHeight = DockHandleHeight + DockHeight
}

@Composable
private fun TopBar(
    vm: EditorViewModel,
    onClose: () -> Unit,
    onRename: () -> Unit,
    onExportClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = vm.timeline
    val projectName = t?.name?.ifBlank { "Untitled" } ?: "Untitled"
    val expanded = vm.exportSheet
    GlassTopBar(
        modifier = modifier,
        darkTheme = true,
        tint = Color(0xFF0A0A0A),
        expanded = expanded,
        navigationContent = {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(SquircleShape(14.dp))
                    .testTag("editor_close_button")
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(LucideIcons.X, Color.White, size = 24.dp, description = "Close")
            }
        },
        titleContent = {
            // Project name pill (tap to rename)
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 2.dp)
                    .clip(SquircleShape(12.dp))
                    .testTag("project_name_pill")
                    .clickable(onClick = onRename),
                contentAlignment = Alignment.CenterStart,
            ) {
                Row(
                    Modifier
                        .clip(SquircleShape(12.dp))
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(1.dp, Color.White.copy(alpha = 0.14f), SquircleShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        projectName,
                        style = Type.BodyStrong.copy(color = Color.White, fontSize = 13.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 148.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Glyph(LucideIcons.Pencil, Color.White.copy(alpha = 0.72f), size = 12.dp, description = "Rename project")
                }
            }
        },
        actionsContent = {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(SquircleShape(14.dp))
                    .testTag("tool_search_button")
                    .clickable {
                        vm.exportSheet = false
                        vm.stop()
                        vm.toolSearch = true
                    },
                contentAlignment = Alignment.Center,
            ) {
                Glyph(LucideIcons.Search, Color.White, size = 22.dp, description = "Find a tool")
            }
            Spacer(Modifier.width(4.dp))
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .testTag("export_button")
                    .clickable(onClick = onExportClick),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier
                        .height(34.dp)
                        .drawBehind {
                            val r = 10.dp.toPx()
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                drawIntoCanvas { canvas ->
                                    val paint = Paint().apply {
                                        isAntiAlias = true
                                        color = Palette.Accent.copy(alpha = 0.45f)
                                    }
                                    paint.asFrameworkPaint().maskFilter =
                                        BlurMaskFilter(12.dp.toPx(), BlurMaskFilter.Blur.NORMAL)
                                    canvas.drawRoundRect(0f, 1.dp.toPx(), size.width, size.height + 1.dp.toPx(), r, r, paint)
                                }
                            } else {
                                drawRoundRect(
                                    color = Palette.Accent.copy(alpha = 0.25f),
                                    topLeft = Offset(-2.dp.toPx(), -1.dp.toPx()),
                                    size = Size(size.width + 4.dp.toPx(), size.height + 3.dp.toPx()),
                                    cornerRadius = CornerRadius(r + 2.dp.toPx()),
                                )
                            }
                        }
                        .clip(SquircleShape(10.dp))
                        .background(Palette.AccentGradient)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Glyph(LucideIcons.Upload, Palette.OnAccent, size = 15.dp)
                    Spacer(Modifier.width(5.dp))
                    Text(
                        "Export",
                        style = Type.BodyStrong.copy(color = Palette.OnAccent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        },
        expandedContent = {
            ExportQualityOptions(vm)
        },
    )
}

@Composable
private fun RenameProjectDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initialName) { mutableStateOf(initialName) }
    Dialog(onDismissRequest = onDismiss) {
        GlassSurface(
            shape = GlassDefaults.PopupShape,
            modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
            darkTheme = true,
            tintOnly = true,
        ) {
            Column(Modifier.padding(20.dp)) {
                Text("Rename project", style = Type.BodyStrong.copy(fontSize = 16.sp, color = Color.White))
                Spacer(Modifier.height(14.dp))
                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    textStyle = Type.Body.copy(color = Color.White, fontSize = 15.sp),
                    cursorBrush = SolidColor(Palette.Accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(SquircleShape(10.dp))
                        .background(Color.White.copy(alpha = 0.09f))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), SquircleShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 12.dp)
                        .testTag("rename_project_input"),
                )
                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(SquircleShape(10.dp))
                            .clickable(onClick = onDismiss)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Cancel", style = Type.Body.copy(color = Palette.TextSecondary))
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(SquircleShape(10.dp))
                            .clickable(enabled = text.trim().isNotEmpty()) { onConfirm(text.trim()) }
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "Save",
                            style = Type.BodyStrong.copy(
                                color = if (text.trim().isNotEmpty()) Palette.Accent else Palette.Disabled,
                            ),
                        )
                    }
                }
            }
        }
    }
}

/** "1080P" for a 1080-pixel short side, "2K"/"4K" above. */
fun resolutionLabel(short: Int): String = when {
    short >= 2160 -> "4K"
    short >= 1440 -> "2K"
    else -> "${short}P"
}

/**
 * The composited frame at the playhead. While paused, every playhead or edit change asks for a new
 * frame (the newest wins); while playing, each frame of the timeline is drawn once, when the display reaches it.
 */
@Composable
fun Preview(vm: EditorViewModel, modifier: Modifier, transparentSurround: Boolean = false) {
    BoxWithConstraints(
        modifier.then(if (transparentSurround) Modifier else Modifier.background(Palette.Black)),
        contentAlignment = Alignment.Center,
    ) {
        val t = vm.timeline
        if (t == null) {
            CircularProgressIndicator(color = Palette.Accent, modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
            return@BoxWithConstraints
        }
        val density = LocalDensity.current
        val boxW = with(density) { maxWidth.toPx() }
        val boxH = with(density) { maxHeight.toPx() }
        val aspect = t.width.toFloat() / t.height.toFloat().coerceAtLeast(1f)
        val (shownW, shownH) = if (boxW / boxH > aspect) (boxH * aspect) to boxH else boxW to (boxW / aspect)
        // Full project resolution, capped to the screen size (Compositor scales down further by PreviewTier).
        val projW = t.width.toFloat().coerceAtLeast(16f)
        val projH = t.height.toFloat().coerceAtLeast(16f)
        val cap = min(1f, min(projW / shownW.coerceAtLeast(1f), projH / shownH.coerceAtLeast(1f)))
        val frameW = ((shownW * cap).roundToInt() / 2 * 2).coerceAtLeast(16)
        val frameH = ((shownH * cap).roundToInt() / 2 * 2).coerceAtLeast(16)
        val previewState by vm.previewEngine.state.collectAsState()
        // Populate vm.lastFrame asynchronously only for paused frames or color-picker/brush tools
        val p = vm.panel
        val needsLiveBitmap = vm.pickColor != null || p == Panel.Chroma || p == Panel.CustomCutout ||
            p == Panel.BodyEffects || p == Panel.RemoveBg || p == Panel.AutoReframe
        LaunchedEffect(vm.playing, vm.playhead, vm.timeline?.revision, vm.settleTick, needsLiveBitmap) {
            if (!vm.playing && (needsLiveBitmap || vm.lastFrame == null)) {
                val snap = withContext(kotlinx.coroutines.Dispatchers.Default) {
                    vm.previewEngine.captureLiveFrame(540)
                }
                if (snap != null) vm.lastFrame = snap
            }
        }
        // Settle SCRUB seek to EXACT after scrubbing rests
        LaunchedEffect(vm.scrubbedAt, vm.playhead, vm.playing) {
            if (!vm.playing && vm.scrubbedAt > 0L) {
                delay(SCRUB_REST_MS)
                vm.previewEngine.seekTo(vm.playhead, io.github.artcraftandroid.capcraft.playback.SeekMode.EXACT)
            }
        }
        Box(
            Modifier
                .size(with(density) { shownW.toDp() }, with(density) { shownH.toDp() })
                .background(Color.Black),
        ) {
            io.github.artcraftandroid.capcraft.playback.PreviewTextureHost(
                engine = vm.previewEngine,
                modifier = Modifier.fillMaxSize(),
            )
            // while drawing, the finger draws on the frame instead of moving what is on it
            // the eyedropper's tap goes to the picture, not into a stroke
            if (vm.panel == Panel.Draw && vm.pickColor == null) {
                io.github.artcraftandroid.capcraft.ui.editor.panels.DrawSurface(Modifier.fillMaxSize())
            } else if (vm.panel == Panel.Tracking) {
                io.github.artcraftandroid.capcraft.ui.editor.panels.TrackSurface(Modifier.fillMaxSize())
            } else if (vm.panel == Panel.Chroma && io.github.artcraftandroid.capcraft.ui.editor.panels.ChromaPick.at != null) {
                io.github.artcraftandroid.capcraft.ui.editor.panels.ChromaSurface(vm, Modifier.fillMaxSize())
            } else if (vm.panel == Panel.Mask) {
                io.github.artcraftandroid.capcraft.ui.editor.panels.MaskSurface(vm, Modifier.fillMaxSize())
            } else if (vm.panel == Panel.CustomCutout) {
                io.github.artcraftandroid.capcraft.ui.editor.panels.CutoutSurface(vm, Modifier.fillMaxSize())
            } else if (vm.panel == Panel.AutoReframe) {
                Unit
            } else {
                PreviewOverlay(vm, Modifier.fillMaxSize())
            }
        }
        val proxy = vm.proxyStatus
        if (proxy.active) {
            // Over video preview: tint-only glass (never read back the video surface).
            GlassSurface(
                shape = GlassDefaults.PopupShape,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                tintOnly = true,
                shadowElevation = 4.dp,
            ) {
                Row(
                    Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        progress = { proxy.fraction.coerceIn(0.05f, 1f) },
                        color = Palette.Accent,
                        trackColor = Palette.Divider,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "Proxy ${proxy.completed + 1}/${proxy.total.coerceAtLeast(1)} ${(proxy.fraction * 100).roundToInt()}%",
                        style = Type.Tiny.copy(color = Color.White, fontWeight = FontWeight.Medium),
                    )
                }
            }
        }
        if (AppSettings.debugHud) {
            DebugPerfHud(previewState, Modifier.align(Alignment.TopEnd).padding(8.dp))
        }
        if (t.rows.all { it.clips.isEmpty() }) {
            Text("Add media to start editing", style = Type.Small)
        }
    }
}

@Composable
private fun DebugPerfHud(
    previewState: io.github.artcraftandroid.capcraft.playback.PreviewState,
    modifier: Modifier = Modifier,
) {
    var snap by remember { mutableStateOf(PerfMonitor.snapshot()) }
    LaunchedEffect(Unit) {
        while (isActive) {
            snap = PerfMonitor.snapshot()
            delay(250)
        }
    }
    GlassSurface(
        shape = SquircleShape(10.dp),
        modifier = modifier.testTag("debug_perf_hud"),
        tintOnly = true,
        shadowElevation = 4.dp,
    ) {
        val modeTag = "${previewState.activePipeline.shortLabel} (${previewState.activeDecoder})"
        Column(Modifier.padding(horizontal = 8.dp, vertical = 5.dp)) {
            Text(
                "%s | %s%s | %s".format(
                    modeTag,
                    snap.activeTier,
                    if (snap.smoothModeActive) " (Smooth)" else "",
                    snap.buildType,
                ),
                style = Type.Tiny.copy(
                    color = if (snap.presentedFps >= 24f || snap.presentedFps == 0f) Palette.Accent else Palette.Danger,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 10.sp,
                ),
            )
            Text(
                "FPS %.1f  p50 %.1f  p95 %.1f  Drop %d  Q %d".format(
                    snap.presentedFps,
                    snap.p50FrameMs,
                    snap.p95FrameMs,
                    snap.droppedFrames,
                    snap.queueDepth,
                ),
                style = Type.Tiny.copy(color = Color.White, fontSize = 10.sp),
            )
            Text(
                "Dec %.1f (In %.1f Out %.1f)  Tex %.1f  Draw %.1f  Swap %.1f".format(
                    snap.decodeMs,
                    snap.decodeInputWaitMs,
                    snap.decodeOutputWaitMs,
                    snap.updateTexImageMs,
                    snap.glDrawMs,
                    snap.swapMs,
                ),
                style = Type.Tiny.copy(color = Color.White, fontSize = 9.5.sp),
            )
            Text(
                "Up %.1f (%.0fKB)  RB %d%s | T:%d D:%d P:%d | %.0fMB".format(
                    snap.texUploadsPerFrame,
                    snap.texUploadKbPerFrame,
                    snap.readbackFallbacks,
                    if (snap.gpuMs >= 0f) "  GPU %.1f".format(snap.gpuMs) else "",
                    snap.timelineRecompPerSec,
                    snap.dockRecompPerSec,
                    snap.playBarRecompPerSec,
                    snap.peakMemoryMb,
                ),
                style = Type.Tiny.copy(color = Color(0xFFD0D4DC), fontSize = 9.5.sp),
            )
        }
    }
}

/** How long the playhead rests after a scrub before the monitor shows the exact frame, milliseconds. */
private const val SCRUB_REST_MS = 150L

@Composable
private fun PlayBar(vm: EditorViewModel) {
    SideEffect { PerfMonitor.recordRecomposition("playbar") }
    val t = vm.timeline
    val sel = vm.selectedClip
    val showDiamond = sel != null && (sel.kind != "layer" || vm.panel == Panel.Mask || sel.keysUs.isNotEmpty())
    val showGraphs by remember(sel, showDiamond) {
        androidx.compose.runtime.derivedStateOf {
            showDiamond && sel != null && isPlayheadBetweenKeyframes(sel, vm.playhead)
        }
    }
    Row(
        Modifier.fillMaxWidth().height(EditorMetrics.PlayBarHeight).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(42.dp, 40.dp).clickable { vm.fullscreen = true },
                contentAlignment = Alignment.Center,
            ) {
                Glyph(LucideIcons.Expand, Palette.DockText, size = 21.dp, description = "Full screen")
            }
            PreviewTierButton(vm)
        }
        Spacer(Modifier.weight(1f))
        Box(
            Modifier.size(44.dp, 40.dp).testTag("play_pause_button").clickable { vm.togglePlay() },
            contentAlignment = Alignment.Center,
        ) {
            Glyph(
                if (vm.playing) LucideIcons.Pause else LucideIcons.Play,
                Color.White,
                size = 25.dp,
                description = if (vm.playing) "Pause" else "Play",
            )
        }
        Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            val canUndo = t?.canUndo == true
            val canRedo = t?.canRedo == true
            if (showGraphs && sel != null) {
                GraphsTransportButton(vm)
            }
            if (showDiamond && sel != null) {
                KeyframeDiamondButton(vm, sel)
            }
            Box(Modifier.size(34.dp, 40.dp).clickable(enabled = canUndo) { vm.stop(); vm.step(back = true) }, contentAlignment = Alignment.Center) {
                Glyph(LucideIcons.Undo2, if (canUndo) Palette.DockText else Palette.Disabled, size = 21.dp, description = "Undo")
            }
            Box(Modifier.size(34.dp, 40.dp).clickable(enabled = canRedo) { vm.stop(); vm.step(back = false) }, contentAlignment = Alignment.Center) {
                Glyph(LucideIcons.Redo2, if (canRedo) Palette.DockText else Palette.Disabled, size = 21.dp, description = "Redo")
            }
        }
    }
}

/** True only when [playheadUs] sits strictly in the middle between two distinct keyframes on [clip]. */
internal fun isPlayheadBetweenKeyframes(
    clip: io.github.artcraftandroid.capcraft.core.ClipView,
    playheadUs: Long,
    toleranceUs: Long = 34_000L,
): Boolean {
    if (clip.keysUs.size < 2) return false
    val sorted = clip.keysUs.sorted()
    val distinctAbs = ArrayList<Long>(sorted.size)
    for (k in sorted) {
        val absUs = clip.startUs + k
        if (distinctAbs.isEmpty() || absUs - distinctAbs.last() > 15_000L) {
            distinctAbs.add(absUs)
        }
    }
    if (distinctAbs.size < 2) return false
    val onKey = distinctAbs.any { kotlin.math.abs(it - playheadUs) <= toleranceUs }
    if (onKey) return false
    val hasBefore = distinctAbs.any { it < playheadUs - toleranceUs }
    val hasAfter = distinctAbs.any { it > playheadUs + toleranceUs }
    return hasBefore && hasAfter
}

@Composable
private fun GraphsTransportButton(vm: EditorViewModel) {
    val active = vm.panel == Panel.Graphs
    Box(
        Modifier
            .size(34.dp, 40.dp)
            .semantics { contentDescription = "Graphs" }
            .testTag("graphs_transport_button")
            .clickable {
                vm.stop()
                vm.panel = if (active) null else Panel.Graphs
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(28.dp)
                .clip(SquircleShape(6.dp))
                .background(if (active) Color(0xFF222222) else Color.Transparent)
                .then(
                    if (active) Modifier.border(1.dp, Color.White.copy(alpha = 0.25f), SquircleShape(6.dp))
                    else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            GraphsIconGlyph(Modifier.size(20.dp))
        }
    }
}

/** Dotted rounded square with S-curve and horizontal tangent handles matching the user's icon. */
@Composable
private fun GraphsIconGlyph(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val pad = size.minDimension * 0.14f
        val left = pad
        val top = pad
        val right = size.width - pad
        val bottom = size.height - pad
        val w = right - left
        val h = bottom - top
        val cx = left + w * 0.5f

        drawRoundRect(
            color = Color(0xFF8E8E93),
            topLeft = Offset(left, top),
            size = Size(w, h),
            cornerRadius = CornerRadius(1.5.dp.toPx()),
            style = Stroke(
                width = 1.4.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.2.dp.toPx()), 0f),
            ),
        )

        val strokeW = 1.9.dp.toPx()
        // Tangent handle lines from bottom-left -> bottom-center and top-right -> top-center.
        drawLine(Color.White, Offset(left, bottom), Offset(cx, bottom), strokeW, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(right, top), Offset(cx, top), strokeW, cap = StrokeCap.Round)

        // Smooth cubic S-curve from bottom-left to top-right.
        val curve = Path().apply {
            moveTo(left, bottom)
            cubicTo(cx, bottom, cx, top, right, top)
        }
        drawPath(curve, Color.White, style = Stroke(width = strokeW, cap = StrokeCap.Round))

        val dotR = 2.4.dp.toPx()
        drawCircle(Color.White, radius = dotR, center = Offset(cx, bottom))
        drawCircle(Color.White, radius = dotR, center = Offset(cx, top))
    }
}

@Composable
private fun KeyframeDiamondButton(vm: EditorViewModel, sel: io.github.artcraftandroid.capcraft.core.ClipView) {
    val onKey by remember(sel) {
        androidx.compose.runtime.derivedStateOf {
            sel.keysUs.any { kotlin.math.abs(sel.startUs + it - vm.playhead) <= 34_000 }
        }
    }
    val inside by remember(sel) {
        androidx.compose.runtime.derivedStateOf {
            vm.playhead >= sel.startUs && vm.playhead <= sel.startUs + sel.durationUs
        }
    }
    Box(
        Modifier
            .size(36.dp, 40.dp)
            .semantics { contentDescription = if (onKey) "Remove keyframe" else "Add keyframe" }
            .testTag("keyframe_diamond_button")
            .clickable(enabled = inside) {
                vm.stop()
                vm.edit {
                    if (vm.panel == Panel.Mask || sel.kind == "layer") {
                        toggleMaskKeyframe(sel.id, vm.playhead)
                    } else {
                        toggleKeyframe(sel.id, vm.playhead)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(22.dp)) {
            val side = size.minDimension * 0.68f
            val r = 2.6.dp.toPx()
            val topLeft = Offset((size.width - side) / 2f, (size.height - side) / 2f)
            if (inside) {
                rotate(45f, pivot = center) {
                    drawRoundRect(
                        color = Palette.Accent,
                        topLeft = topLeft,
                        size = Size(side, side),
                        cornerRadius = CornerRadius(r),
                    )
                }
                val arm = size.minDimension * 0.21f
                val stroke = 2.dp.toPx()
                drawLine(Color.Black, Offset(center.x - arm, center.y), Offset(center.x + arm, center.y), stroke, cap = StrokeCap.Round)
                if (!onKey) {
                    drawLine(Color.Black, Offset(center.x, center.y - arm), Offset(center.x, center.y + arm), stroke, cap = StrokeCap.Round)
                }
            } else {
                rotate(45f, pivot = center) {
                    drawRoundRect(
                        color = Palette.Disabled,
                        topLeft = topLeft,
                        size = Size(side, side),
                        cornerRadius = CornerRadius(r),
                        style = Stroke(1.6.dp.toPx()),
                    )
                }
                val arm = size.minDimension * 0.19f
                val stroke = 1.6.dp.toPx()
                drawLine(Palette.Disabled, Offset(center.x - arm, center.y), Offset(center.x + arm, center.y), stroke, cap = StrokeCap.Round)
                drawLine(Palette.Disabled, Offset(center.x, center.y - arm), Offset(center.x, center.y + arm), stroke, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun FullscreenPreview(vm: EditorViewModel) {
    Column(Modifier.fillMaxSize().background(Palette.Black).statusBarsPadding().navigationBarsPadding()) {
        Box(Modifier.weight(1f).fillMaxWidth()) { Preview(vm, Modifier.fillMaxSize()) }
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clickable { vm.togglePlay() }, contentAlignment = Alignment.Center) {
                Glyph(if (vm.playing) LucideIcons.Pause else LucideIcons.Play, Palette.Text, size = 26.dp, description = if (vm.playing) "Pause" else "Play")
            }
            PlayheadClock(vm)
            Box(Modifier.weight(1f).padding(horizontal = 12.dp)) { Scrubber(vm) }
            Text(clock(vm.timeline?.durationUs ?: 0), style = Type.Small)
            Spacer(Modifier.width(8.dp))
            PreviewTierButton(vm)
            Box(Modifier.size(48.dp).clickable { vm.fullscreen = false }, contentAlignment = Alignment.Center) {
                Glyph(LucideIcons.Minimize, Palette.Text, size = 20.dp, description = "Exit full screen")
            }
        }
    }
}

internal fun previewTierBadgeText(tier: PreviewTier): String = tier.label

@Composable
private fun PreviewTierButton(vm: EditorViewModel) {
    var menu by remember { mutableStateOf(false) }
    val tier = vm.previewTier
    Box {
        Box(
            Modifier
                .minimumInteractiveComponentSize()
                .testTag("preview_tier_button")
                .clickable { menu = true },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .height(26.dp)
                    .clip(SquircleShape(6.dp))
                    .background(Color.Transparent)
                    .border(1.dp, Color(0xFFD0D4DC), SquircleShape(6.dp))
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    previewTierBadgeText(tier),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                    style = Type.Tiny.copy(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                    ),
                )
            }
        }
        DropdownMenu(
            expanded = menu,
            onDismissRequest = { menu = false },
            containerColor = Color.Transparent,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Box(
                Modifier
                    .clip(SquircleShape(10.dp))
                    .background(Color(0xF00D0E11))
                    .border(0.75.dp, Color(0x28FFFFFF), SquircleShape(10.dp)),
            ) {
                Column(Modifier.padding(vertical = 4.dp)) {
                    PreviewTier.entries.forEach { entry ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    entry.label,
                                    style = Type.Body.copy(
                                        color = if (entry == tier) Palette.Accent else Color.White,
                                        fontWeight = if (entry == tier) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                )
                            },
                            onClick = {
                                vm.choosePreviewTier(entry)
                                menu = false
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayheadClock(vm: EditorViewModel) {
    val label by remember(vm) { androidx.compose.runtime.derivedStateOf { clock(vm.playhead) } }
    Text(label, style = Type.Small.copy(color = Palette.Text))
}

/** The full-screen player's scrubber: a thin line, white as far as the playhead, and a ring there. */
@Composable
private fun Scrubber(vm: EditorViewModel) {
    val end = (vm.timeline?.durationUs ?: 0L).coerceAtLeast(1L)
    androidx.compose.foundation.Canvas(
        Modifier.fillMaxWidth().height(32.dp).pointerInput(end) {
            val r = 8.dp.toPx()
            fun at(x: Float) = ((x - r) / (size.width - 2 * r)).coerceIn(0f, 1f)
            awaitEachGesture {
                val down = awaitFirstDown()
                vm.scrub((at(down.position.x) * end).toLong())
                while (true) {
                    val e = awaitPointerEvent()
                    val c = e.changes.firstOrNull { it.id == down.id } ?: break
                    if (!c.pressed) break
                    vm.scrub((at(c.position.x) * end).toLong())
                    c.consume()
                }
            }
        },
    ) {
        val fraction = (vm.playhead.toFloat() / end).coerceIn(0f, 1f)
        val pad = 4.dp.toPx()
        val cy = size.height / 2
        val trackH = 6.dp.toPx()
        val trackW = (size.width - 2 * pad).coerceAtLeast(1f)
        val r = CornerRadius(trackH / 2, trackH / 2)
        drawRoundRect(
            color = Color(0xFF454545),
            topLeft = Offset(pad, cy - trackH / 2),
            size = Size(trackW, trackH),
            cornerRadius = r,
        )
        val x = pad + trackW * fraction
        val activeW = (x - pad).coerceAtLeast(0f)
        if (activeW > 0.5f) {
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Palette.AccentStart, Palette.AccentEnd),
                    startX = pad,
                    endX = x.coerceAtLeast(pad + 1f),
                ),
                topLeft = Offset(pad, cy - trackH / 2),
                size = Size(activeW, trackH),
                cornerRadius = r,
            )
        }
        val thumbW = 4.dp.toPx()
        val thumbH = 20.dp.toPx()
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(x - thumbW / 2, cy - thumbH / 2),
            size = Size(thumbW, thumbH),
            cornerRadius = CornerRadius(thumbW / 2, thumbW / 2),
        )
    }
}

@Composable
private fun Busy(label: String) {
    Box(
        Modifier.fillMaxSize().background(Color(0x88000000)).clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            enabled = true,
            onClick = {},
        ),
        contentAlignment = Alignment.Center,
    ) {
        GlassSurface(shape = GlassDefaults.PopupShape, darkTheme = true) {
            Column(
                Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(color = Palette.Accent, modifier = Modifier.size(32.dp), strokeWidth = 2.5.dp)
                Spacer(Modifier.height(12.dp))
                Text(label, style = Type.Body.copy(color = Color.White))
            }
        }
    }
}

/** The project's cover: its first frame, small, saved beside the document for the home screen. */
private suspend fun saveCover(vm: EditorViewModel) {
    // a picture from the album, chosen in the cover editor, is kept as it is
    if (vm.coverAt < 0) return
    val s = vm.session ?: return
    val t = vm.timeline ?: return
    if (t.durationUs <= 0) return
    withContext(Threads.preview) {
        runCatching {
            val w = 240
            val h = ((w * t.height.toFloat() / t.width.toFloat()).roundToInt() / 2 * 2).coerceAtLeast(2)
            val at = vm.coverAt.coerceIn(0, (t.durationUs - 1).coerceAtLeast(0))
            val bmp = vm.previewEngine.renderStill(at, w, h)
                ?: s.frame(at, w.toUInt(), h.toUInt(), Motion.STILL).intoBitmap(null)
            bmp?.let { Media.saveCover(vm.path, it) }
        }
    }
}

@Suppress("unused")
private fun Modifier.fullHeight() = this.fillMaxHeight()

/** The teleprompter: the script in a dark band over the top of the picture, rolling up slowly. */
@Composable
private fun Teleprompter(script: String) {
    val scroll = androidx.compose.foundation.rememberScrollState()
    LaunchedEffect(script) {
        // about four words a second, as people read aloud
        val words = script.split(Regex("\\s+")).size
        delay(800)
        scroll.animateScrollTo(scroll.maxValue, androidx.compose.animation.core.tween(durationMillis = words * 250, easing = androidx.compose.animation.core.LinearEasing))
    }
    Box(Modifier.fillMaxSize().statusBarsPadding().padding(top = EditorMetrics.TopBarHeight + 8.dp, start = 16.dp, end = 16.dp)) {
        GlassSurface(
            shape = GlassDefaults.PopupShape,
            modifier = Modifier.fillMaxWidth().height(180.dp),
            tintOnly = true,
            darkTheme = true,
        ) {
            Box(Modifier.fillMaxSize().verticalScroll(scroll, enabled = false).padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(script, style = Type.Title.copy(fontSize = 22.sp, lineHeight = 30.sp, color = Color.White))
            }
        }
    }
}
