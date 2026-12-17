package io.github.artcraftandroid.capcraft.ui.editor.panels

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import io.github.artcraftandroid.capcraft.core.ClipTiming
import io.github.artcraftandroid.capcraft.core.ClipView
import io.github.artcraftandroid.capcraft.core.ReframeClipConfig
import io.github.artcraftandroid.capcraft.core.ReframeEngine
import io.github.artcraftandroid.capcraft.core.ReframeEvalSample
import io.github.artcraftandroid.capcraft.core.ReframeLiveState
import io.github.artcraftandroid.capcraft.core.ReframeSegmentConfig
import io.github.artcraftandroid.capcraft.core.ReframeSidecarData
import io.github.artcraftandroid.capcraft.core.ReframeTarget
import io.github.artcraftandroid.capcraft.core.SpeechListener
import io.github.artcraftandroid.capcraft.core.TimelineView
import io.github.artcraftandroid.capcraft.core.cancelReframe
import io.github.artcraftandroid.capcraft.core.secToUs
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.clock
import io.github.artcraftandroid.capcraft.engine.userMessage
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.common.Divider
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import io.github.artcraftandroid.capcraft.ui.editor.Preview
import io.github.artcraftandroid.capcraft.ui.editor.Thumbs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private val DEFAULT_TARGET_LAYOUTS = listOf(
    ReframeTarget(0.50f, 0.50f, 0.085f),
    ReframeTarget(0.36f, 0.44f, 0.080f),
    ReframeTarget(0.64f, 0.44f, 0.080f),
    ReframeTarget(0.50f, 0.66f, 0.080f),
)

/**
 * Full-screen Camera Tracker & Lock UI (`Reframe`): locks the shot's camera motion onto 1..4 points,
 * background, or the whole frame, keeping selected points steady on screen (Pin or Centre).
 */
@Composable
fun ReframeScreen(vm: EditorViewModel) {
    val clip = vm.selectedClip ?: run { vm.panel = null; return }
    val t = vm.timeline ?: return
    val scope = rememberCoroutineScope()

    LaunchedEffect(clip.id) {
        if (clip.kind != "video") {
            vm.message = "Reframe camera tracking is for video clips"
            vm.panel = null
        }
    }
    if (clip.kind != "video") return

    val clipJson = remember(clip.json) { vm.clipJson(clip.id) ?: JSONObject() }
    val cfg = remember(clip.json) { ReframeClipConfig.fromClip(clipJson) }
    val clipDurUs = clip.durationUs.coerceAtLeast(33_333L)
    val curLocalUs = (vm.playhead - clip.startUs).coerceIn(0L, clipDurUs)
    val curFrac = (curLocalUs.toFloat() / clipDurUs).coerceIn(0f, 1f)
    val activeSeg = remember(cfg, curFrac) { cfg.segmentForFrac(curFrac) }

    var showOverlay by remember { mutableStateOf(true) }
    var showGuides by remember { mutableStateOf(false) }
    var expandedPreview by remember { mutableStateOf(false) }
    var sheetExpanded by remember { mutableStateOf(false) }
    var comparing by remember { mutableStateOf(false) }
    var trackingProgress by remember { mutableStateOf<Float?>(null) }
    var trackDirection by remember { mutableStateOf("whole") }
    var selectedTargetIdx by remember(activeSeg.id) { mutableIntStateOf(0) }
    var dragNorm by remember { mutableStateOf<Offset?>(null) }
    var draggingTarget by remember { mutableStateOf(false) }
    var infoPopup by remember { mutableStateOf<Pair<String, String>?>(null) }

    // Clamp selectedTargetIdx if targetCount shrinks
    val clampedTargetIdx = selectedTargetIdx.coerceIn(0, activeSeg.targetCount - 1)
    if (clampedTargetIdx != selectedTargetIdx) selectedTargetIdx = clampedTargetIdx

    // Live polling of tracking state while background analysis runs
    var liveTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(trackingProgress != null) {
        if (trackingProgress == null) return@LaunchedEffect
        while (isActive) {
            liveTick++
            delay(50)
        }
    }

    val mediaDurSec = remember(clip.path, clipJson) {
        clipJson.optDouble("mediaDuration", 0.0).takeIf { it > 0.0 }
            ?: (clip.durationUs * clip.speed / 1_000_000.0 + clip.sourceStartUs / 1_000_000.0)
    }
    val curSrcUs = remember(clipJson, curLocalUs, mediaDurSec) {
        ClipTiming.sourceTimeUs(clipJson, curLocalUs / 1_000_000.0, mediaDurSec)
    }
    val projectFolder = remember(vm.path) { File(vm.path) }

    val evalSample: ReframeEvalSample? = remember(
        clip.json, curSrcUs, comparing, vm.settleTick,
    ) {
        if (comparing) null else ReframeEngine.evaluateClipLock(projectFolder, clipJson, curSrcUs)
    }

    val qualityBuckets = remember(clip.json, vm.path, clip.sourceStartUs) {
        val t0 = ClipTiming.sourceTimeUs(clipJson, 0.0, mediaDurSec)
        val t1 = ClipTiming.sourceTimeUs(clipJson, clip.durationUs / 1_000_000.0, mediaDurSec)
        ReframeEngine.evaluateQualityStrip(projectFolder, clipJson, min(t0, t1), max(t0, t1), 72)
    }

    DisposableEffect(Unit) {
        onDispose {
            ReframeLiveState.compareOriginalClipId = null
            if (trackingProgress != null) runCatching { cancelReframe() }
        }
    }

    fun closeScreen() {
        if (trackingProgress != null) runCatching { cancelReframe() }
        ReframeLiveState.compareOriginalClipId = null
        vm.stop()
        vm.nudgePreview()
        vm.panel = null
    }

    BackHandler {
        when {
            infoPopup != null -> infoPopup = null
            sheetExpanded -> sheetExpanded = false
            expandedPreview -> expandedPreview = false
            else -> closeScreen()
        }
    }

    fun updateReframe(
        gesture: String? = null,
        mutate: (ReframeClipConfig, ReframeSegmentConfig) -> ReframeClipConfig,
    ) {
        val next = mutate(cfg, activeSeg)
        vm.patch(clip.id, JSONObject().put("reframe", next.toJson()), gesture = gesture)
    }

    fun updateActiveSeg(
        gesture: String? = null,
        clearSidecar: Boolean = false,
        transform: (ReframeSegmentConfig) -> ReframeSegmentConfig,
    ) {
        updateReframe(gesture = gesture) { curCfg, curSeg ->
            val mod = transform(curSeg).let { s ->
                if (clearSidecar) s.copy(sidecar = "", sig = "", autoZoomPct = 100f) else s
            }
            val list = curCfg.segments.map { if (it.id == curSeg.id) mod else it }
            curCfg.copy(enabled = true, activeSegmentId = curSeg.id, segments = list)
        }
    }

    val trackListener = remember {
        object : SpeechListener {
            override fun onProgress(fraction: Float, stage: String) {
                scope.launch(Dispatchers.Main) { trackingProgress = fraction }
            }

            override fun onDone(result: TimelineView?) {
                scope.launch(Dispatchers.Main) {
                    trackingProgress = null
                    result?.let { vm.applyView(it) }
                    vm.nudgePreview()
                }
            }

            override fun onFailed(message: String) {
                scope.launch(Dispatchers.Main) {
                    trackingProgress = null
                    if (message != "Cancelled") {
                        vm.message = message
                        vm.maybeOfferCompatibleCopy(clip.id, message)
                    }
                    vm.nudgePreview()
                }
            }
        }
    }

    fun startTracking(dir: String) {
        val s = vm.session ?: return
        if (trackingProgress != null) {
            runCatching { cancelReframe() }
            return
        }
        vm.stop()
        trackDirection = dir
        // Persist latest reference time if never tracked yet on this segment
        if (activeSeg.sidecar.isEmpty()) {
            updateActiveSeg { it.copy(refUs = curSrcUs) }
        }
        trackingProgress = 0.01f
        scope.launch(Threads.commands) {
            runCatching {
                s.reframeTrack(
                    clipId = clip.id,
                    segId = activeSeg.id,
                    direction = dir,
                    listener = trackListener,
                )
            }.onFailure { e ->
                launch(Dispatchers.Main) {
                    trackingProgress = null
                    vm.message = e.userMessage
                }
            }
        }
    }

    val aspect = t.width.toFloat() / t.height.toFloat().coerceAtLeast(1f)

    Box(
        Modifier
            .fillMaxSize()
            .background(Palette.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(Modifier.fillMaxSize()) {
            // ── Top bar: X, Reframe, (i), ✓ ──
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(48.dp)
                        .testTag("reframe_close_button")
                        .clickable { closeScreen() },
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(LucideIcons.X, Palette.Text, size = 22.dp, description = "Close Reframe")
                }
                Spacer(Modifier.weight(1f))
                Text(
                    "Reframe",
                    style = Type.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                )
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable {
                            infoPopup = "How Camera Tracking Works" to
                                "Place 1–4 targets on a spot you want locked (or choose Background / Frame), scrub to your reference frame, and tap Track.\n\n" +
                                "Long-press Track to run Forward, Backward, Both, or the Whole clip. When active, clip Stabilize is automatically bypassed to avoid double-correction."
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(LucideIcons.Info, Palette.TextSecondary, size = 18.dp, description = "Reframe Info")
                }
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier
                        .size(48.dp)
                        .testTag("reframe_confirm_button")
                        .clickable { closeScreen() },
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(LucideIcons.Check, Palette.Accent, size = 24.dp, description = "Confirm Reframe")
                }
            }

            // ── Large bordered Preview container + interactive target overlay + magnifier loupe ──
            BoxWithConstraints(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                val density = LocalDensity.current
                val boxW = with(density) { maxWidth.toPx() }
                val boxH = with(density) { maxHeight.toPx() }
                val (shownW, shownH) = if (boxW / boxH > aspect) (boxH * aspect) to boxH else boxW to (boxW / aspect)
                val wDp = with(density) { shownW.toDp() }
                val hDp = with(density) { shownH.toDp() }

                val displayTargets = remember(
                    trackingProgress, liveTick, draggingTarget, evalSample, activeSeg, comparing,
                ) {
                    when {
                        trackingProgress != null && ReframeLiveState.liveTargets.isNotEmpty() -> ReframeLiveState.liveTargets
                        draggingTarget || comparing || evalSample == null -> activeSeg.targets.take(activeSeg.targetCount)
                        else -> evalSample.targetsOut
                    }
                }
                val displayCloud = remember(trackingProgress, liveTick, evalSample, comparing, activeSeg) {
                    when {
                        trackingProgress != null -> ReframeLiveState.liveCloud
                        comparing -> emptyList()
                        else -> evalSample?.cloudOut.orEmpty()
                    }
                }
                val displayTrail = remember(trackingProgress, liveTick) {
                    if (trackingProgress != null) ReframeLiveState.liveTrail else emptyList()
                }
                val displayQuality = when {
                    trackingProgress != null -> ReframeLiveState.liveQuality
                    evalSample != null -> evalSample.quality
                    else -> 1f
                }

                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size(wDp, hDp)
                            .clip(RoundedCornerShape(4.dp))
                            .border(1.5.dp, Palette.Accent, RoundedCornerShape(4.dp))
                            .background(Color.Black),
                    ) {
                        Preview(vm, Modifier.fillMaxSize())

                        if (showOverlay || showGuides || trackingProgress != null || draggingTarget) {
                            ReframeTargetOverlay(
                                targets = displayTargets,
                                selectedIdx = clampedTargetIdx,
                                cloud = displayCloud,
                                trail = displayTrail,
                                quality = displayQuality,
                                isTracking = trackingProgress != null,
                                showCircles = showOverlay || trackingProgress != null || draggingTarget,
                                showGuides = showGuides,
                                frameOffsetX = activeSeg.frameOffsetX,
                                frameOffsetY = activeSeg.frameOffsetY,
                                deadzonePct = activeSeg.deadzonePct,
                                onSelect = { idx -> selectedTargetIdx = idx },
                                onMove = { idx, nx, ny, dragging ->
                                    draggingTarget = dragging
                                    dragNorm = if (dragging) Offset(nx, ny) else null
                                    val updatedList = activeSeg.targets.toMutableList()
                                    while (updatedList.size <= idx) {
                                        updatedList.add(DEFAULT_TARGET_LAYOUTS.getOrElse(updatedList.size) { ReframeTarget() })
                                    }
                                    updatedList[idx] = updatedList[idx].copy(
                                        cx = nx.coerceIn(0.05f, 0.95f),
                                        cy = ny.coerceIn(0.05f, 0.95f),
                                    )
                                    updateActiveSeg(
                                        gesture = if (dragging) "reframe-target" else null,
                                        clearSidecar = !dragging,
                                    ) { it.copy(targets = updatedList) }
                                    if (!dragging) vm.endGesture()
                                },
                                onResize = { idx, nr, dragging ->
                                    draggingTarget = dragging
                                    val updatedList = activeSeg.targets.toMutableList()
                                    while (updatedList.size <= idx) {
                                        updatedList.add(DEFAULT_TARGET_LAYOUTS.getOrElse(updatedList.size) { ReframeTarget() })
                                    }
                                    val cur = updatedList[idx]
                                    dragNorm = if (dragging) Offset(cur.cx, cur.cy) else null
                                    updatedList[idx] = cur.copy(r = nr.coerceIn(0.03f, 0.32f))
                                    updateActiveSeg(
                                        gesture = if (dragging) "reframe-resize" else null,
                                        clearSidecar = !dragging,
                                    ) { it.copy(targets = updatedList) }
                                    if (!dragging) vm.endGesture()
                                },
                            )
                        }

                        // Live camera telemetry HUD (Zoom / Roll / Confidence + jump to worst/lost frame)
                        val showTopHud = !comparing && (evalSample != null || trackingProgress != null) &&
                            (dragNorm == null || dragNorm!!.x < 0.5f)
                        if (showTopHud) {
                            val zoomPct = evalSample?.zoomPct ?: activeSeg.autoZoomPct
                            val rollDeg = evalSample?.rollDeg ?: 0f
                            val confPct = (displayQuality * 100f).roundToInt().coerceIn(0, 100)
                            val dotColor = when {
                                displayQuality >= 0.72f -> Color(0xFF34C759)
                                displayQuality >= 0.45f -> Color(0xFFFFB800)
                                else -> Color(0xFFFF453A)
                            }
                            val hasProblemFrames = trackingProgress == null &&
                                activeSeg.sidecar.isNotEmpty() &&
                                (activeSeg.lostCount > 0 || activeSeg.minQuality < 0.6f)
                            Column(
                                Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Row(
                                    Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color(0xB8101010))
                                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                                        .padding(horizontal = 9.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(dotColor),
                                    )
                                    Text(
                                        "Z ${zoomPct.roundToInt()}% · R ${"%.1f".format(rollDeg)}° · C $confPct%",
                                        style = Type.Tiny.copy(
                                            color = Color.White,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                    )
                                }
                                if (hasProblemFrames) {
                                    val jumpLabel = if (activeSeg.lostCount > 0) {
                                        "${activeSeg.lostCount} lost · Jump"
                                    } else {
                                        "Low conf · Jump"
                                    }
                                    Row(
                                        Modifier
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(Color(0xCC2A1412))
                                            .border(1.dp, Color(0x88FF453A), RoundedCornerShape(12.dp))
                                            .clickable {
                                                val frac = ReframeEngine.worstQualityLocalFrac(projectFolder, clipJson, mediaDurSec)
                                                if (frac != null) {
                                                    vm.stop()
                                                    vm.scrub(clip.startUs + (clipDurUs * frac).toLong())
                                                }
                                            }
                                            .padding(horizontal = 9.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Glyph(LucideIcons.TriangleAlert, Color(0xFFFF6961), size = 12.dp)
                                        Text(
                                            jumpLabel,
                                            style = Type.Tiny.copy(
                                                color = Color(0xFFFFB4AE),
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                        )
                                    }
                                }
                            }
                        }

                        // Original frame badge while press-and-hold Compare is active
                        if (comparing) {
                            Box(
                                Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = 8.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0xCC000000))
                                    .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(12.dp))
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    "Original",
                                    style = Type.Small.copy(color = Color.White, fontWeight = FontWeight.SemiBold),
                                )
                            }
                        }

                        // 3.5x circular magnifier loupe positioned opposite the finger
                        val dNorm = dragNorm
                        if (dNorm != null) {
                            val bmp = vm.lastFrame
                            if (bmp != null && !bmp.isRecycled) {
                                val placeRight = dNorm.x < 0.5f
                                ReframeMagnifierLoupe(
                                    bitmap = bmp,
                                    normPoint = dNorm,
                                    modifier = Modifier
                                        .align(if (placeRight) Alignment.TopEnd else Alignment.TopStart)
                                        .padding(10.dp),
                                )
                            }
                        }

                        // Bottom-right overlay controls: Guides toggle, Overlay toggle, Compare (press-and-hold), Expand
                        Row(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PreviewChipButton(
                                icon = LucideIcons.Grid3x3,
                                active = showGuides,
                                description = "Toggle framing guides",
                                modifier = Modifier.testTag("reframe_guides_toggle"),
                                onClick = { showGuides = !showGuides },
                            )
                            PreviewChipButton(
                                icon = if (showOverlay) LucideIcons.Eye else LucideIcons.EyeOff,
                                active = showOverlay,
                                description = "Toggle target overlay",
                                modifier = Modifier.testTag("reframe_overlay_toggle"),
                                onClick = { showOverlay = !showOverlay },
                            )
                            if (activeSeg.sidecar.isNotEmpty()) {
                                Box(
                                    Modifier
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(17.dp))
                                        .background(if (comparing) Palette.Accent else Color(0xAA181818))
                                        .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(17.dp))
                                        .testTag("reframe_compare_button")
                                        .pointerInput(clip.id) {
                                            awaitEachGesture {
                                                awaitFirstDown()
                                                comparing = true
                                                ReframeLiveState.compareOriginalClipId = clip.id
                                                vm.nudgePreview()
                                                while (true) {
                                                    val e = awaitPointerEvent()
                                                    if (e.changes.none { it.pressed }) break
                                                }
                                                comparing = false
                                                ReframeLiveState.compareOriginalClipId = null
                                                vm.nudgePreview()
                                            }
                                        }
                                        .padding(horizontal = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        "Compare",
                                        style = Type.Tiny.copy(
                                            color = if (comparing) Palette.OnAccent else Color.White,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 11.sp,
                                        ),
                                    )
                                }
                            }
                            PreviewChipButton(
                                icon = if (expandedPreview) LucideIcons.Minimize else LucideIcons.Expand,
                                active = expandedPreview,
                                description = if (expandedPreview) "Collapse preview" else "Expand preview",
                                modifier = Modifier.testTag("reframe_expand_button"),
                                onClick = { expandedPreview = !expandedPreview },
                            )
                        }
                    }
                }
            }

            if (!expandedPreview) {
                // ── Transport bar: Play/Pause, Prev/Next frame, Undo, Redo, Clock ──
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(40.dp)
                            .testTag("reframe_play_button")
                            .clickable {
                                if (vm.playing) vm.stop() else vm.start()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(
                            if (vm.playing) LucideIcons.Pause else LucideIcons.Play,
                            Palette.Text,
                            size = 22.dp,
                            description = if (vm.playing) "Pause" else "Play",
                        )
                    }
                    Box(
                        Modifier
                            .size(38.dp)
                            .clickable {
                                vm.scrub((vm.playhead - 33_333L).coerceIn(clip.startUs, clip.startUs + clipDurUs))
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(LucideIcons.ChevronLeft, Palette.DockText, size = 20.dp, description = "Previous frame")
                    }
                    Box(
                        Modifier
                            .size(38.dp)
                            .clickable {
                                vm.scrub((vm.playhead + 33_333L).coerceIn(clip.startUs, clip.startUs + clipDurUs))
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(LucideIcons.ChevronRight, Palette.DockText, size = 20.dp, description = "Next frame")
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        "${clock(curLocalUs)} / ${clock(clipDurUs)}",
                        style = Type.Small.copy(color = Palette.Text, fontWeight = FontWeight.Medium),
                    )
                    Spacer(Modifier.weight(1f))
                    val canUndo = t.canUndo
                    val canRedo = t.canRedo
                    Box(
                        Modifier
                            .size(36.dp)
                            .clickable(enabled = canUndo) { vm.stop(); vm.step(back = true) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(LucideIcons.Undo2, if (canUndo) Palette.DockText else Palette.Disabled, size = 20.dp, description = "Undo")
                    }
                    Box(
                        Modifier
                            .size(36.dp)
                            .clickable(enabled = canRedo) { vm.stop(); vm.step(back = false) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(LucideIcons.Redo2, if (canRedo) Palette.DockText else Palette.Disabled, size = 20.dp, description = "Redo")
                    }
                }

                // ── Filmstrip timeline + Quality bar + Floating Track pill ──
                ReframeFilmstripSection(
                    vm = vm,
                    clip = clip,
                    cfg = cfg,
                    activeSeg = activeSeg,
                    curFrac = curFrac,
                    qualityBuckets = qualityBuckets,
                    trackingProgress = trackingProgress,
                    trackDirection = trackDirection,
                    onTapTrack = { startTracking(trackDirection) },
                    onPickTrackDirection = { dir -> startTracking(dir) },
                )

                // ── 4-button bottom action bar: Split, Delete, Adjust, Clear ──
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(58.dp)
                        .background(Palette.Timeline)
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ReframeBottomAction(
                        icon = LucideIcons.Split,
                        label = "Split",
                        enabled = trackingProgress == null && curFrac > activeSeg.startFrac + 0.03f && curFrac < activeSeg.endFrac - 0.03f,
                        testTag = "reframe_split_button",
                    ) {
                        vm.edit { reframeSplitSegment(clip.id, curFrac) }
                    }
                    ReframeBottomAction(
                        icon = LucideIcons.Trash2,
                        label = "Delete",
                        enabled = trackingProgress == null && cfg.segments.size > 1,
                        testTag = "reframe_delete_button",
                    ) {
                        vm.edit { reframeDeleteSegment(clip.id, activeSeg.id) }
                    }
                    ReframeBottomAction(
                        icon = LucideIcons.SlidersHorizontal,
                        label = "Adjust",
                        selected = sheetExpanded,
                        enabled = true,
                        testTag = "reframe_adjust_button",
                    ) {
                        sheetExpanded = !sheetExpanded
                    }
                    ReframeBottomAction(
                        icon = LucideIcons.CircleX,
                        label = "Clear",
                        enabled = trackingProgress == null && (clipJson.optJSONObject("reframe") != null),
                        testTag = "reframe_clear_button",
                    ) {
                        vm.edit { reframeClear(clip.id) }
                        vm.nudgePreview()
                    }
                }
            }
        }

        // ── Draggable Settings Sheet (image 2 style) ──
        if (!expandedPreview) {
            ReframeSettingsSheet(
                expanded = sheetExpanded,
                onToggleExpanded = { sheetExpanded = it },
                seg = activeSeg,
                curSrcUs = curSrcUs,
                clipDurSec = clipDurUs / 1_000_000.0,
                onSetRefHere = {
                    updateActiveSeg(clearSidecar = true) { it.copy(refUs = curSrcUs) }
                    vm.message = "Reference frame set at ${clock(curLocalUs)}"
                },
                onUpdateSeg = { clearSidecar, gesture, fn ->
                    updateActiveSeg(gesture = gesture, clearSidecar = clearSidecar, transform = fn)
                },
                onEndGesture = { vm.endGesture() },
                onBakeKeyframes = {
                    val batch = ReframeEngine.buildBakeKeyframeCommands(projectFolder, clipJson, mediaDurSec)
                    if (batch != null) {
                        vm.edit { applyBatch(batch.toString()) }
                        sheetExpanded = false
                        vm.message = "Camera track baked to keyframes"
                        vm.panel = null
                    } else {
                        vm.message = "Run Track first to bake keyframes"
                    }
                },
                onShowInfo = { title, body -> infoPopup = title to body },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        // ── Info popup dialog ──
        infoPopup?.let { (title, body) ->
            Dialog(onDismissRequest = { infoPopup = null }) {
                Column(
                    Modifier
                        .widthIn(max = 320.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Palette.Panel)
                        .padding(18.dp),
                ) {
                    Text(title, style = Type.Title.copy(fontSize = 16.sp))
                    Spacer(Modifier.height(10.dp))
                    Text(body, style = Type.Body.copy(color = Palette.TextSecondary, lineHeight = 20.sp))
                    Spacer(Modifier.height(16.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Palette.AccentGradient)
                            .clickable { infoPopup = null },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Got it", style = Type.BodyStrong.copy(color = Palette.OnAccent))
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewChipButton(
    icon: ImageVector,
    active: Boolean,
    description: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(if (active) Color(0xCC242424) else Color(0xAA141414))
            .border(1.dp, if (active) Palette.Accent else Color(0x44FFFFFF), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Glyph(icon, if (active) Palette.Accent else Color.White, size = 17.dp, description = description)
    }
}

@Composable
private fun ReframeTargetOverlay(
    targets: List<ReframeTarget>,
    selectedIdx: Int,
    cloud: List<Pair<Float, Float>>,
    trail: List<Pair<Float, Float>>,
    quality: Float,
    isTracking: Boolean,
    showCircles: Boolean,
    showGuides: Boolean,
    frameOffsetX: Float,
    frameOffsetY: Float,
    deadzonePct: Int,
    onSelect: (Int) -> Unit,
    onMove: (idx: Int, cx: Float, cy: Float, dragging: Boolean) -> Unit,
    onResize: (idx: Int, r: Float, dragging: Boolean) -> Unit,
) {
    val measurer = rememberTextMeasurer()
    var activeIdx by remember { mutableIntStateOf(selectedIdx) }
    LaunchedEffect(selectedIdx) { activeIdx = selectedIdx }

    Canvas(
        Modifier
            .fillMaxSize()
            .pointerInput(isTracking, showCircles, targets.size, selectedIdx) {
                if (isTracking || !showCircles) return@pointerInput
                val w = size.width.toFloat().coerceAtLeast(1f)
                val h = size.height.toFloat().coerceAtLeast(1f)
                val minDim = min(w, h)
                val touchReach = 28.dp.toPx()

                awaitEachGesture {
                    val down = awaitFirstDown()
                    val pos = down.position

                    // Check if user grabbed the resize handle of the currently selected circle (bottom-right 45deg)
                    val selT = targets.getOrNull(selectedIdx)
                    if (selT != null && showCircles) {
                        val cxPx = selT.cx * w
                        val cyPx = selT.cy * h
                        val rPx = selT.r * minDim
                        val handleX = cxPx + rPx * 0.7071f
                        val handleY = cyPx + rPx * 0.7071f
                        if (hypot(pos.x - handleX, pos.y - handleY) <= touchReach) {
                            while (true) {
                                val ev = awaitPointerEvent()
                                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed) {
                                    val nr = (hypot(ch.position.x - cxPx, ch.position.y - cyPx) / minDim).coerceIn(0.03f, 0.32f)
                                    onResize(selectedIdx, nr, false)
                                    break
                                }
                                val nr = (hypot(ch.position.x - cxPx, ch.position.y - cyPx) / minDim).coerceIn(0.03f, 0.32f)
                                onResize(selectedIdx, nr, true)
                                ch.consume()
                            }
                            return@awaitEachGesture
                        }
                    }

                    // Hit-test existing target circles
                    var hitIdx = -1
                    var bestDist = Float.MAX_VALUE
                    targets.forEachIndexed { idx, tgt ->
                        val cxPx = tgt.cx * w
                        val cyPx = tgt.cy * h
                        val rPx = tgt.r * minDim
                        val d = hypot(pos.x - cxPx, pos.y - cyPx)
                        if (d <= rPx + 14.dp.toPx() && d < bestDist) {
                            bestDist = d
                            hitIdx = idx
                        }
                    }

                    val targetIndex = if (hitIdx >= 0) {
                        onSelect(hitIdx)
                        hitIdx
                    } else {
                        // Tap outside moves the selected target circle immediately to tapped spot
                        onMove(selectedIdx, pos.x / w, pos.y / h, true)
                        selectedIdx
                    }

                    val tgt0 = targets.getOrElse(targetIndex) { ReframeTarget() }
                    val grabOffset = if (hitIdx >= 0) {
                        Offset(tgt0.cx * w - pos.x, tgt0.cy * h - pos.y)
                    } else {
                        Offset.Zero
                    }
                    var lastR = tgt0.r
                    var prevPinchSpan = -1f

                    while (true) {
                        val ev = awaitPointerEvent()
                        val pressed = ev.changes.filter { it.pressed }
                        if (pressed.isEmpty()) {
                            if (prevPinchSpan > 0f) {
                                onResize(targetIndex, lastR, false)
                            } else {
                                val lastCh = ev.changes.firstOrNull { it.id == down.id }
                                val finalPos = (lastCh?.position ?: pos) + grabOffset
                                onMove(targetIndex, finalPos.x / w, finalPos.y / h, false)
                            }
                            break
                        }
                        if (pressed.size >= 2) {
                            val span = (pressed[0].position - pressed[1].position).getDistance()
                            if (prevPinchSpan > 0f && span > 4f) {
                                lastR = (lastR * (span / prevPinchSpan)).coerceIn(0.03f, 0.32f)
                                onResize(targetIndex, lastR, true)
                            }
                            prevPinchSpan = span
                            pressed.forEach { it.consume() }
                        } else {
                            val ch = pressed.first()
                            val np = ch.position + grabOffset
                            onMove(targetIndex, np.x / w, np.y / h, true)
                            ch.consume()
                        }
                    }
                }
            },
    ) {
        val w = size.width
        val h = size.height
        val minDim = min(w, h)

        // Rule-of-Thirds composition grid + framing offset reticle + deadzone circle
        if (showGuides) {
            val gridColor = Color.White.copy(alpha = 0.26f)
            val stroke = 1.dp.toPx()
            drawLine(gridColor, Offset(w / 3f, 0f), Offset(w / 3f, h), stroke)
            drawLine(gridColor, Offset(w * 2f / 3f, 0f), Offset(w * 2f / 3f, h), stroke)
            drawLine(gridColor, Offset(0f, h / 3f), Offset(w, h / 3f), stroke)
            drawLine(gridColor, Offset(0f, h * 2f / 3f), Offset(w, h * 2f / 3f), stroke)

            val fx = (0.5f + frameOffsetX).coerceIn(0.1f, 0.9f) * w
            val fy = (0.5f + frameOffsetY).coerceIn(0.1f, 0.9f) * h
            val arm = 8.dp.toPx()
            drawLine(Palette.Accent.copy(alpha = 0.85f), Offset(fx - arm, fy), Offset(fx + arm, fy), 1.4.dp.toPx())
            drawLine(Palette.Accent.copy(alpha = 0.85f), Offset(fx, fy - arm), Offset(fx, fy + arm), 1.4.dp.toPx())
            if (deadzonePct > 0) {
                val dzR = (deadzonePct / 100f) * 0.45f * minDim
                drawCircle(
                    color = Palette.Accent.copy(alpha = 0.45f),
                    radius = dzR,
                    center = Offset(fx, fy),
                    style = Stroke(
                        width = 1.3.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx())),
                    ),
                )
            }
        }

        // Trajectory trail while tracking
        if (trail.size >= 2) {
            val p = Path()
            trail.forEachIndexed { idx, (tx, ty) ->
                val pt = Offset(tx * w, ty * h)
                if (idx == 0) p.moveTo(pt.x, pt.y) else p.lineTo(pt.x, pt.y)
            }
            drawPath(
                p,
                color = Palette.Accent.copy(alpha = 0.85f),
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
            )
        }

        // Point cloud dots colored by live quality
        if (cloud.isNotEmpty()) {
            val cloudColor = when {
                quality >= 0.72f -> Color(0xCC34C759)
                quality >= 0.45f -> Color(0xCCFFB800)
                else -> Color(0xCCFF453A)
            }
            val dotR = 2.5.dp.toPx()
            cloud.forEach { (ux, uy) ->
                drawCircle(cloudColor, radius = dotR, center = Offset(ux * w, uy * h))
            }
        }

        if (showCircles) {
            val dash = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()))
            targets.forEachIndexed { idx, tgt ->
                val cx = tgt.cx * w
                val cy = tgt.cy * h
                val r = tgt.r * minDim
                val isSel = idx == selectedIdx
                val strokeColor = if (isSel) Color.White else Color.White.copy(alpha = 0.70f)

                // Dark halo + dashed white ring
                drawCircle(
                    color = Color(0x66000000),
                    radius = r,
                    center = Offset(cx, cy),
                    style = Stroke(width = if (isSel) 3.4.dp.toPx() else 2.4.dp.toPx()),
                )
                drawCircle(
                    color = strokeColor,
                    radius = r,
                    center = Offset(cx, cy),
                    style = Stroke(width = if (isSel) 2.dp.toPx() else 1.4.dp.toPx(), pathEffect = dash),
                )

                // Center crosshair
                val cross = 7.dp.toPx()
                drawLine(strokeColor, Offset(cx - cross, cy), Offset(cx + cross, cy), 1.6.dp.toPx())
                drawLine(strokeColor, Offset(cx, cy - cross), Offset(cx, cy + cross), 1.6.dp.toPx())

                // Resize handle on selected circle rim (45 deg bottom-right)
                if (isSel && !isTracking) {
                    val hx = cx + r * 0.7071f
                    val hy = cy + r * 0.7071f
                    drawCircle(Color.Black, 6.5.dp.toPx(), Offset(hx, hy))
                    drawCircle(Palette.Accent, 5.dp.toPx(), Offset(hx, hy))
                }

                // Target number badge when 2..4 targets
                if (targets.size > 1) {
                    val badge = measurer.measure(
                        "${idx + 1}",
                        TextStyle(color = Palette.OnAccent, fontSize = 10.sp, fontWeight = FontWeight.Bold),
                    )
                    val bx = (cx - r * 0.7071f).coerceIn(10f, w - 18f)
                    val by = (cy - r * 0.7071f).coerceIn(10f, h - 18f)
                    drawCircle(if (isSel) Palette.Accent else Color.White, 8.5.dp.toPx(), Offset(bx, by))
                    drawText(badge, topLeft = Offset(bx - badge.size.width / 2f, by - badge.size.height / 2f))
                }
            }
        }
    }
}

@Composable
private fun ReframeMagnifierLoupe(
    bitmap: Bitmap,
    normPoint: Offset,
    modifier: Modifier = Modifier,
) {
    val imgBitmap: ImageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    val sizeDp = 92.dp
    Box(
        modifier
            .size(sizeDp)
            .shadow(6.dp, CircleShape)
            .clip(CircleShape)
            .background(Color.Black)
            .border(2.dp, Color.White, CircleShape),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val bw = imgBitmap.width.toFloat()
            val bh = imgBitmap.height.toFloat()
            val cx = (normPoint.x * bw).coerceIn(0f, bw - 1f)
            val cy = (normPoint.y * bh).coerceIn(0f, bh - 1f)
            // 3.5x zoom crop around normPoint
            val cropW = (bw / 3.5f).coerceAtLeast(16f)
            val cropH = (bh / 3.5f).coerceAtLeast(16f)
            val sx = (cx - cropW / 2f).roundToInt().coerceIn(0, (bw - cropW).roundToInt().coerceAtLeast(0))
            val sy = (cy - cropH / 2f).roundToInt().coerceIn(0, (bh - cropH).roundToInt().coerceAtLeast(0))
            val sw = cropW.roundToInt().coerceIn(1, imgBitmap.width - sx)
            val sh = cropH.roundToInt().coerceIn(1, imgBitmap.height - sy)

            val circlePath = Path().apply { addOval(androidx.compose.ui.geometry.Rect(Offset.Zero, size)) }
            clipPath(circlePath) {
                drawImage(
                    image = imgBitmap,
                    srcOffset = IntOffset(sx, sy),
                    srcSize = IntSize(sw, sh),
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                )
            }
            val mid = Offset(size.width / 2f, size.height / 2f)
            val cLen = 10.dp.toPx()
            drawLine(Palette.Accent, Offset(mid.x - cLen, mid.y), Offset(mid.x + cLen, mid.y), 1.6.dp.toPx())
            drawLine(Palette.Accent, Offset(mid.x, mid.y - cLen), Offset(mid.x, mid.y + cLen), 1.6.dp.toPx())
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReframeFilmstripSection(
    vm: EditorViewModel,
    clip: ClipView,
    cfg: ReframeClipConfig,
    activeSeg: ReframeSegmentConfig,
    curFrac: Float,
    qualityBuckets: FloatArray?,
    trackingProgress: Float?,
    trackDirection: String,
    onTapTrack: () -> Unit,
    onPickTrackDirection: (String) -> Unit,
) {
    var dirMenu by remember { mutableStateOf(false) }
    val stripHeightPx = with(LocalDensity.current) { 52.dp.roundToPx().coerceAtLeast(32) }
    val thumbVer = Thumbs.version.intValue
    val stripBmp = remember(clip.path, clip.sourceStartUs, clip.durationUs, clip.speed, thumbVer) {
        val from = clip.sourceStartUs
        val to = clip.sourceStartUs + (clip.durationUs * clip.speed).toLong()
        Thumbs.strip(clip.path, from, max(from + 100_000L, to), 12, stripHeightPx)
    }

    Box(
        Modifier
            .fillMaxWidth()
            .height(92.dp)
            .background(Color(0xFF141414))
            .padding(horizontal = 16.dp),
    ) {
        // Filmstrip + Quality strip + Segment boundaries
        Box(
            Modifier
                .fillMaxWidth()
                .height(60.dp)
                .align(Alignment.TopCenter)
                .padding(top = 6.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF232323))
                .pointerInput(clip.id, clip.startUs, clip.durationUs) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        fun scrubAt(x: Float) {
                            val f = (x / size.width.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                            val targetUs = clip.startUs + (clip.durationUs * f).toLong()
                            vm.scrub(targetUs)
                        }
                        scrubAt(down.position.x)
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) break
                            scrubAt(ch.position.x)
                            ch.consume()
                        }
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val stripH = h - 7.dp.toPx()

                if (stripBmp != null) {
                    val img = stripBmp.asImageBitmap()
                    drawImage(
                        image = img,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(img.width, img.height),
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(w.roundToInt(), stripH.roundToInt()),
                    )
                }

                // Active segment outline
                val ax0 = activeSeg.startFrac * w
                val ax1 = activeSeg.endFrac * w
                drawRect(
                    color = Palette.Accent.copy(alpha = 0.85f),
                    topLeft = Offset(ax0, 1f),
                    size = Size((ax1 - ax0).coerceAtLeast(2f), stripH - 2f),
                    style = Stroke(1.5.dp.toPx()),
                )

                // Quality strip (green/yellow/red along bottom)
                val qTop = stripH + 1.dp.toPx()
                val qH = (h - qTop).coerceAtLeast(3.dp.toPx())
                if (qualityBuckets != null && qualityBuckets.isNotEmpty()) {
                    val bw = w / qualityBuckets.size
                    for (i in qualityBuckets.indices) {
                        val q = qualityBuckets[i]
                        val col = when {
                            q < 0f -> Color(0xFF3A3A3A)
                            q >= 0.72f -> Color(0xFF34C759)
                            q >= 0.45f -> Color(0xFFFFB800)
                            else -> Color(0xFFFF453A)
                        }
                        drawRect(col, Offset(i * bw, qTop), Size(bw + 0.5f, qH))
                    }
                } else {
                    drawRect(Color(0xFF383838), Offset(0f, qTop), Size(w, qH))
                }

                // Segment dividers
                cfg.segments.drop(1).forEach { seg ->
                    val sx = seg.startFrac * w
                    drawLine(Color.White, Offset(sx, 0f), Offset(sx, stripH), 2.dp.toPx())
                }

                // White playhead needle
                val px = (curFrac * w).coerceIn(1f, w - 1f)
                drawLine(Color.White, Offset(px, 0f), Offset(px, h), 2.5.dp.toPx())
            }
        }

        // Floating white "Track" pill overlapping bottom of filmstrip
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp)) {
            val isRunning = trackingProgress != null
            Row(
                Modifier
                    .height(34.dp)
                    .shadow(6.dp, RoundedCornerShape(17.dp))
                    .clip(RoundedCornerShape(17.dp))
                    .background(if (isRunning) Palette.Accent else Color.White)
                    .testTag("reframe_track_pill")
                    .combinedClickable(
                        onClick = onTapTrack,
                        onLongClick = { if (!isRunning) dirMenu = true },
                    )
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                if (isRunning) {
                    CircularProgressIndicator(
                        progress = { (trackingProgress ?: 0f).coerceIn(0.05f, 1f) },
                        color = Palette.OnAccent,
                        trackColor = Color(0x33000000),
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Stop · ${((trackingProgress ?: 0f) * 100).roundToInt()}%",
                        style = Type.BodyStrong.copy(color = Palette.OnAccent, fontSize = 13.sp, fontWeight = FontWeight.Bold),
                    )
                } else {
                    Glyph(LucideIcons.Crosshair, Color(0xFF141414), size = 15.dp)
                    Spacer(Modifier.width(6.dp))
                    val dirTag = when (trackDirection) {
                        "forward" -> " · Fwd"
                        "backward" -> " · Back"
                        "both" -> " · Both"
                        else -> ""
                    }
                    Text(
                        "Track$dirTag",
                        style = Type.BodyStrong.copy(color = Color(0xFF141414), fontSize = 13.sp, fontWeight = FontWeight.Bold),
                    )
                }
            }

            DropdownMenu(
                expanded = dirMenu,
                onDismissRequest = { dirMenu = false },
                modifier = Modifier.background(Palette.Panel),
            ) {
                listOf(
                    "forward" to "Forward",
                    "backward" to "Backward",
                    "both" to "Both",
                    "whole" to "Whole clip",
                ).forEach { (dirKey, title) ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                title,
                                style = Type.Body.copy(
                                    color = if (trackDirection == dirKey) Palette.Accent else Palette.Text,
                                    fontWeight = if (trackDirection == dirKey) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                            )
                        },
                        onClick = {
                            dirMenu = false
                            onPickTrackDirection(dirKey)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ReframeBottomAction(
    icon: ImageVector,
    label: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    testTag: String,
    onClick: () -> Unit,
) {
    val tint = when {
        !enabled -> Palette.Disabled
        selected -> Palette.Accent
        else -> Palette.DockText
    }
    Column(
        Modifier
            .widthIn(min = 64.dp)
            .height(52.dp)
            .clip(RoundedCornerShape(8.dp))
            .testTag(testTag)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Glyph(icon, tint, size = 20.dp, description = label)
        Spacer(Modifier.height(3.dp))
        Text(label, style = Type.Tiny.copy(color = tint, fontSize = 11.sp))
    }
}

@Composable
private fun ReframeSettingsSheet(
    expanded: Boolean,
    onToggleExpanded: (Boolean) -> Unit,
    seg: ReframeSegmentConfig,
    curSrcUs: Long,
    clipDurSec: Double,
    onSetRefHere: () -> Unit,
    onUpdateSeg: (clearSidecar: Boolean, gesture: String?, (ReframeSegmentConfig) -> ReframeSegmentConfig) -> Unit,
    onEndGesture: () -> Unit,
    onBakeKeyframes: () -> Unit,
    onShowInfo: (String, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragAccum by remember { mutableFloatStateOf(0f) }

    AnimatedVisibility(
        visible = expanded,
        enter = fadeIn(tween(140)),
        exit = fadeOut(tween(140)),
        modifier = modifier,
    ) {
        io.github.artcraftandroid.capcraft.ui.glass.GlassSurface(
            shape = io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults.DockShape,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .testTag("reframe_settings_sheet"),
            darkTheme = true,
            tintOnly = true,
        ) {
            Column(Modifier.fillMaxWidth()) {
            // Drag handle + header
            Column(
                Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { dragAccum = 0f },
                            onDrag = { change, dragAmount ->
                                dragAccum += dragAmount.y
                                if (dragAccum > 60f) {
                                    onToggleExpanded(false)
                                }
                                change.consume()
                            },
                        )
                    }
                    .padding(top = 8.dp, bottom = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .width(38.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(0xFF525252)),
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Camera Tracking Settings",
                        style = Type.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "Done",
                        style = Type.BodyStrong.copy(color = Palette.Accent, fontSize = 14.sp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onToggleExpanded(false) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
            Divider()

            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // 0. Camera Tracking Presets
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingLabel(
                        title = "Presets",
                        infoTitle = "Camera Presets",
                        infoBody = "Quick-apply tuned combinations of tracker type, motion model, horizon leveling, smoothness, and deadzone.",
                        onShowInfo = onShowInfo,
                    )
                    val activePreset = when {
                        seg.trackerType == "frame" && seg.lockTo == "pin" && seg.lockPos && seg.lockRot && seg.smoothness <= 5 -> "tripod"
                        seg.trackerType == "object" && seg.lockTo == "centre" && seg.horizonLevel && !seg.adaptiveZoom && seg.deadzonePct in 10..18 -> "follow"
                        seg.trackerType == "object" && seg.lockTo == "centre" && seg.adaptiveZoom && seg.deadzonePct >= 18 -> "action"
                        seg.horizonLevel && !seg.lockPos && seg.lockRot -> "horizon"
                        seg.motionModel == "perspective" && seg.targetCount == 4 -> "corner"
                        else -> ""
                    }
                    LightChipRow(
                        options = listOf(
                            "tripod" to "Tripod Lock",
                            "follow" to "Smooth Follow",
                            "action" to "Action Pan",
                            "horizon" to "Horizon Lock",
                            "corner" to "Corner Pin",
                        ),
                        selectedKey = activePreset,
                        onSelect = { preset ->
                            fun buildPreset(s: ReframeSegmentConfig): ReframeSegmentConfig = when (preset) {
                                "tripod" -> s.copy(
                                    trackerType = "frame", motionModel = "similarity", maskMode = "none",
                                    lockTo = "pin", lockPos = true, lockScale = true, lockRot = true, lockPersp = false,
                                    horizonLevel = false, smoothness = 0, deadzonePct = 0, frameOffsetX = 0f, frameOffsetY = 0f,
                                    edgesMode = "autoZoom", adaptiveZoom = false,
                                )
                                "follow" -> s.copy(
                                    trackerType = "object", motionModel = "translation", maskMode = "none",
                                    lockTo = "centre", lockPos = true, lockScale = false, lockRot = false, lockPersp = false,
                                    horizonLevel = true, smoothness = 35, deadzonePct = 14, edgesMode = "autoZoom", adaptiveZoom = false,
                                )
                                "action" -> s.copy(
                                    trackerType = "object", motionModel = "similarity", maskMode = "none",
                                    lockTo = "centre", lockPos = true, lockScale = true, lockRot = false, lockPersp = false,
                                    horizonLevel = true, smoothness = 55, deadzonePct = 20, edgesMode = "autoZoom", adaptiveZoom = true,
                                )
                                "horizon" -> s.copy(
                                    trackerType = "frame", motionModel = "similarity", maskMode = "none",
                                    lockTo = "pin", lockPos = false, lockScale = false, lockRot = true, lockPersp = false,
                                    horizonLevel = true, smoothness = 15, deadzonePct = 0, edgesMode = "autoZoom", adaptiveZoom = false,
                                )
                                else -> {
                                    val expandedTargets = s.targets.toMutableList()
                                    while (expandedTargets.size < 4) {
                                        expandedTargets.add(DEFAULT_TARGET_LAYOUTS.getOrElse(expandedTargets.size) { ReframeTarget() })
                                    }
                                    s.copy(
                                        trackerType = "object", motionModel = "perspective", maskMode = "none",
                                        targetCount = 4, targets = expandedTargets,
                                        lockTo = "pin", lockPos = true, lockScale = true, lockRot = true, lockPersp = true,
                                        horizonLevel = false, smoothness = 5, deadzonePct = 0, edgesMode = "fit", adaptiveZoom = false,
                                    )
                                }
                            }
                            val next = buildPreset(seg)
                            val analysisChanged = next.trackerType != seg.trackerType ||
                                next.motionModel != seg.motionModel ||
                                next.targetCount != seg.targetCount ||
                                next.maskMode != seg.maskMode
                            onUpdateSeg(analysisChanged, null) { buildPreset(it) }
                        },
                    )
                }

                // 1. Set reference here
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingLabel(
                        title = "Reference frame",
                        infoTitle = "Set Reference Here",
                        infoBody = "Locks the camera so every frame lines up with this reference frame (${clock(seg.refUs)}). Move the playhead and tap 'Set reference here' to re-anchor.",
                        onShowInfo = onShowInfo,
                        modifier = Modifier.weight(1f),
                    )
                    val atRef = abs(curSrcUs - seg.refUs) < 40_000L
                    Box(
                        Modifier
                            .height(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (atRef) Color(0xFFEFEFEF) else Color(0xFF2B2B2B))
                            .clickable(onClick = onSetRefHere)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (atRef) "Ref @ ${clock(seg.refUs)}" else "Set reference here",
                            style = Type.Small.copy(
                                color = if (atRef) Color(0xFF141414) else Color.White,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }

                // 2. Tracking Mask
                SettingChipGroup(
                    title = "Tracking Mask",
                    infoTitle = "Tracking Mask",
                    infoBody = "None: track all features.\nSubject: only use features inside your target circles.\nBackground: ignore features inside your target circles to lock onto the scenery instead of a moving subject.",
                    options = listOf("none" to "None", "subject" to "Subject", "background" to "Background"),
                    selectedKey = seg.maskMode,
                    onShowInfo = onShowInfo,
                    onSelect = { k -> onUpdateSeg(true, null) { it.copy(maskMode = k) } },
                )

                // 3. Tracking mode
                SettingChipGroup(
                    title = "Tracking mode",
                    infoTitle = "Tracking Mode",
                    infoBody = "Fast: 3-level pyramid with fewer corners (~2x faster).\nAdvanced: 5-level pyramid + forward-backward verification for tighter subpixel locks.",
                    options = listOf("fast" to "Fast", "advanced" to "Advanced"),
                    selectedKey = seg.trackMode,
                    onShowInfo = onShowInfo,
                    onSelect = { k -> onUpdateSeg(true, null) { it.copy(trackMode = k) } },
                )

                // 4. Motion model + target-count warning
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingChipGroup(
                        title = "Motion model",
                        infoTitle = "Motion Model",
                        infoBody = "Translation (2 DOF): X/Y pan.\nSimilarity (4 DOF): Pan, Zoom & Roll.\nAffine (6 DOF): adds aspect shear.\nPerspective (8 DOF): full planar homography.",
                        options = listOf(
                            "translation" to "Translation",
                            "similarity" to "Similarity",
                            "affine" to "Affine",
                            "perspective" to "Perspective",
                        ),
                        selectedKey = seg.motionModel,
                        onShowInfo = onShowInfo,
                        onSelect = { k -> onUpdateSeg(true, null) { it.copy(motionModel = k) } },
                    )
                    val needed = ReframeEngine.minTargetsForModel(seg.motionModel)
                    val showModelWarn = seg.targetCount < needed && seg.maskMode != "background" && seg.trackerType != "frame"
                    if (showModelWarn) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x28FFB800))
                                .border(1.dp, Color(0x66FFB800), RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Glyph(LucideIcons.TriangleAlert, Palette.Accent, size = 15.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "${seg.motionModel.replaceFirstChar { it.uppercase() }} needs $needed targets for ${seg.trackerType} tracking — increase targets or switch to Frame/Background.",
                                style = Type.Tiny.copy(color = Palette.Accent, fontSize = 11.sp, lineHeight = 14.sp),
                            )
                        }
                    }
                }

                // 5. Tracking targets (1..4)
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingLabel(
                        title = "Tracking targets",
                        infoTitle = "Tracking Targets",
                        infoBody = "Use 1 target for Translation lock, 2+ for Similarity (Zoom & Rotation), 3+ for Affine, or 4 targets for full Perspective corner pinning.",
                        onShowInfo = onShowInfo,
                        modifier = Modifier.weight(1f),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StepperButton(icon = LucideIcons.Minus, enabled = seg.targetCount > 1) {
                            val next = (seg.targetCount - 1).coerceIn(1, 4)
                            onUpdateSeg(true, null) { it.copy(targetCount = next) }
                        }
                        Text(
                            "${seg.targetCount}",
                            style = Type.BodyStrong.copy(fontSize = 15.sp),
                            modifier = Modifier.width(24.dp),
                            textAlign = TextAlign.Center,
                        )
                        StepperButton(icon = LucideIcons.Plus, enabled = seg.targetCount < 4) {
                            val next = (seg.targetCount + 1).coerceIn(1, 4)
                            val updatedTargets = seg.targets.toMutableList()
                            while (updatedTargets.size < next) {
                                updatedTargets.add(DEFAULT_TARGET_LAYOUTS.getOrElse(updatedTargets.size) { ReframeTarget() })
                            }
                            onUpdateSeg(true, null) { it.copy(targetCount = next, targets = updatedTargets) }
                        }
                    }
                }

                // 6. Tracker type
                SettingChipGroup(
                    title = "Tracker type",
                    infoTitle = "Tracker Type",
                    infoBody = "Flow: sparse optical flow on features.\nObject: locks your 1..4 circular patches with multi-scale template matching & Kalman prediction.\nFrame: dense global scene motion across the whole frame.",
                    options = listOf("flow" to "Flow", "object" to "Object", "frame" to "Frame"),
                    selectedKey = seg.trackerType,
                    onShowInfo = onShowInfo,
                    onSelect = { k -> onUpdateSeg(true, null) { it.copy(trackerType = k) } },
                )

                // 7. Tracking resolution + est time
                val estSec = remember(clipDurSec, seg) { ReframeEngine.estimateTrackingSeconds(clipDurSec, seg) }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SettingLabel(
                            title = "Tracking resolution",
                            infoTitle = "Tracking Resolution",
                            infoBody = "Higher resolution tracks finer detail with subpixel accuracy at the cost of analysis speed.",
                            onShowInfo = onShowInfo,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "Est. ~${estSec}s",
                            style = Type.Tiny.copy(color = Palette.TextSecondary, fontSize = 11.sp),
                        )
                    }
                    LightChipRow(
                        options = listOf("480p" to "480p", "720p" to "720p", "1080p" to "1080p", "2k4k" to "2K/4K"),
                        selectedKey = seg.resolution,
                        onSelect = { k -> onUpdateSeg(true, null) { it.copy(resolution = k) } },
                    )
                }

                Divider()

                // 8. Lock to: Pin vs Centre
                SettingChipGroup(
                    title = "Lock to",
                    infoTitle = "Lock To",
                    infoBody = "Pin: holds the target fixed at its original position in the frame.\nCentre: recenters the tracked target(s) right into the middle of the screen.",
                    options = listOf("pin" to "Pin", "centre" to "Centre"),
                    selectedKey = seg.lockTo,
                    onShowInfo = onShowInfo,
                    onSelect = { k -> onUpdateSeg(false, null) { it.copy(lockTo = k) } },
                )

                // 9. Lock components
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingLabel(
                        title = "Lock components",
                        infoTitle = "Lock Components",
                        infoBody = "Choose which axes the camera lock corrects: Position (X/Y), Scale (zoom), Rotation (roll), and Perspective (tilt).",
                        onShowInfo = onShowInfo,
                    )
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LightChip("Position", seg.lockPos) {
                            onUpdateSeg(false, null) { it.copy(lockPos = !it.lockPos) }
                        }
                        LightChip("Scale", seg.lockScale) {
                            onUpdateSeg(false, null) { it.copy(lockScale = !it.lockScale) }
                        }
                        LightChip("Rotation", seg.lockRot) {
                            onUpdateSeg(false, null) { it.copy(lockRot = !it.lockRot) }
                        }
                        LightChip("Perspective", seg.lockPersp) {
                            onUpdateSeg(false, null) { it.copy(lockPersp = !it.lockPersp) }
                        }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF222222))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Horizon level", style = Type.Small.copy(color = Color.White, fontWeight = FontWeight.Medium))
                            Text(
                                "Removes camera roll tremor even when Rotation lock is off",
                                style = Type.Tiny.copy(color = Palette.TextSecondary),
                            )
                        }
                        Switch(
                            checked = seg.horizonLevel,
                            onCheckedChange = { checked ->
                                onUpdateSeg(false, null) { it.copy(horizonLevel = checked) }
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = Palette.Accent,
                                uncheckedThumbColor = Color.White,
                                uncheckedTrackColor = Color(0xFF3A3A3A),
                                uncheckedBorderColor = Color.Transparent,
                            ),
                        )
                    }
                }

                // 9b. Composition framing offset (Center or Rule-of-Thirds)
                val compKey = when {
                    seg.frameOffsetX < -0.10f -> "left"
                    seg.frameOffsetX > 0.10f -> "right"
                    seg.frameOffsetY < -0.10f -> "upper"
                    seg.frameOffsetY > 0.10f -> "lower"
                    else -> "center"
                }
                SettingChipGroup(
                    title = "Composition framing",
                    infoTitle = "Composition Framing",
                    infoBody = "Places your locked target on the center or a Rule-of-Thirds intersection so subjects have natural lead room.",
                    options = listOf(
                        "center" to "Center",
                        "left" to "Left 1/3",
                        "right" to "Right 1/3",
                        "upper" to "Upper 1/3",
                        "lower" to "Lower 1/3",
                    ),
                    selectedKey = compKey,
                    onShowInfo = onShowInfo,
                    onSelect = { k ->
                        val (fx, fy) = when (k) {
                            "left" -> -0.167f to 0f
                            "right" -> 0.167f to 0f
                            "upper" -> 0f to -0.167f
                            "lower" -> 0f to 0.167f
                            else -> 0f to 0f
                        }
                        onUpdateSeg(false, null) { it.copy(frameOffsetX = fx, frameOffsetY = fy) }
                    },
                )

                // 9c. Follow deadzone slider (0..40%)
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SettingLabel(
                            title = "Follow deadzone",
                            infoTitle = "Follow Deadzone",
                            infoBody = "Leaves a comfortable inner window where small motion is absorbed softly before camera pan responds.",
                            onShowInfo = onShowInfo,
                            modifier = Modifier.weight(1f),
                        )
                        Text("${seg.deadzonePct}%", style = Type.Small.copy(color = Color.White, fontWeight = FontWeight.SemiBold))
                    }
                    CapSlider(
                        value = seg.deadzonePct.toFloat(),
                        range = 0f..40f,
                        label = null,
                        onChange = { v -> onUpdateSeg(false, "reframe-deadzone") { it.copy(deadzonePct = v.roundToInt()) } },
                        onDone = onEndGesture,
                    )
                }

                // 10. Smoothness slider (0..100)
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SettingLabel(
                            title = "Smoothness",
                            infoTitle = "Smoothness",
                            infoBody = "0 = rock-solid tripod lock. Higher values let gentle slow camera drift through while still removing jitter.",
                            onShowInfo = onShowInfo,
                            modifier = Modifier.weight(1f),
                        )
                        Text("${seg.smoothness}", style = Type.Small.copy(color = Color.White, fontWeight = FontWeight.SemiBold))
                    }
                    CapSlider(
                        value = seg.smoothness.toFloat(),
                        range = 0f..100f,
                        label = null,
                        onChange = { v -> onUpdateSeg(false, "reframe-smooth") { it.copy(smoothness = v.roundToInt()) } },
                        onDone = onEndGesture,
                    )
                }

                // 11. Max shift slider (10%..100%)
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SettingLabel(
                            title = "Max shift",
                            infoTitle = "Max Shift",
                            infoBody = "Limits how far the frame can pan from center to follow a target, preventing extreme corner crops.",
                            onShowInfo = onShowInfo,
                            modifier = Modifier.weight(1f),
                        )
                        Text("${seg.maxShiftPct}%", style = Type.Small.copy(color = Color.White, fontWeight = FontWeight.SemiBold))
                    }
                    CapSlider(
                        value = seg.maxShiftPct.toFloat(),
                        range = 10f..100f,
                        label = null,
                        onChange = { v -> onUpdateSeg(false, "reframe-shift") { it.copy(maxShiftPct = v.roundToInt()) } },
                        onDone = onEndGesture,
                    )
                }

                // 12. Edges (Auto zoom + Adaptive, Keep borders -> Mirror/Blur, Fit)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val isAutoZoom = seg.edgesMode == "autoZoom"
                    val isKeepBorders = seg.edgesMode == "mirror" || seg.edgesMode == "blur"
                    SettingLabel(
                        title = "Edges",
                        infoTitle = "Edge Handling",
                        infoBody = "Auto zoom: scales the shot just enough to hide black edges.\nKeep borders: fills exposed edges with Mirror reflection or blurred frame edges.\nFit: shows the full stabilized frame without zooming.",
                        onShowInfo = onShowInfo,
                    )
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val zoomTxt = if (seg.sidecar.isNotEmpty()) "Auto zoom · ${seg.autoZoomPct.roundToInt()}%" else "Auto zoom"
                        LightChip(zoomTxt, isAutoZoom) {
                            onUpdateSeg(false, null) { it.copy(edgesMode = "autoZoom") }
                        }
                        LightChip("Keep borders", isKeepBorders) {
                            onUpdateSeg(false, null) {
                                it.copy(edgesMode = if (it.edgesMode == "blur") "blur" else "mirror")
                            }
                        }
                        LightChip("Fit", seg.edgesMode == "fit") {
                            onUpdateSeg(false, null) { it.copy(edgesMode = "fit") }
                        }
                    }
                    if (isAutoZoom) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF222222))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Adaptive zoom", style = Type.Small.copy(color = Color.White, fontWeight = FontWeight.Medium))
                                Text(
                                    "Adjusts zoom per-frame instead of one constant crop",
                                    style = Type.Tiny.copy(color = Palette.TextSecondary),
                                )
                            }
                            Switch(
                                checked = seg.adaptiveZoom,
                                onCheckedChange = { checked ->
                                    onUpdateSeg(false, null) { it.copy(adaptiveZoom = checked) }
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = Palette.Accent,
                                    uncheckedThumbColor = Color.White,
                                    uncheckedTrackColor = Color(0xFF3A3A3A),
                                    uncheckedBorderColor = Color.Transparent,
                                ),
                            )
                        }
                    } else if (isKeepBorders) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            LightChip("Mirror", seg.edgesMode == "mirror") {
                                onUpdateSeg(false, null) { it.copy(edgesMode = "mirror") }
                            }
                            LightChip("Blur", seg.edgesMode == "blur") {
                                onUpdateSeg(false, null) { it.copy(edgesMode = "blur") }
                            }
                        }
                    }
                }

                // 13. When lost
                SettingChipGroup(
                    title = "When lost",
                    infoTitle = "When Target Lost",
                    infoBody = "Hold last: freezes the last valid camera lock pose if occluded.\nFade out: smoothly eases back to the un-locked original shot.",
                    options = listOf("hold" to "Hold last", "fade" to "Fade out"),
                    selectedKey = seg.lostBehavior,
                    onShowInfo = onShowInfo,
                    onSelect = { k -> onUpdateSeg(false, null) { it.copy(lostBehavior = k) } },
                )

                // 14. Bake track to keyframes
                if (seg.sidecar.isNotEmpty()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF262626))
                            .border(1.dp, Palette.Accent.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                            .testTag("reframe_bake_keyframes_button")
                            .clickable(onClick = onBakeKeyframes)
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Glyph(LucideIcons.DiamondPlus, Palette.Accent, size = 16.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Bake track to keyframes",
                            style = Type.BodyStrong.copy(color = Palette.Accent, fontSize = 13.5.sp),
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
            }
            }
        }
    }
}

@Composable
private fun SettingLabel(
    title: String,
    infoTitle: String,
    infoBody: String,
    onShowInfo: (String, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = Type.Body.copy(color = Palette.Text, fontSize = 13.sp, fontWeight = FontWeight.Medium))
        Spacer(Modifier.width(6.dp))
        Box(
            Modifier
                .size(22.dp)
                .clip(CircleShape)
                .clickable { onShowInfo(infoTitle, infoBody) },
            contentAlignment = Alignment.Center,
        ) {
            Glyph(LucideIcons.Info, Palette.TextSecondary, size = 14.dp, description = "$title info")
        }
    }
}

@Composable
private fun SettingChipGroup(
    title: String,
    infoTitle: String,
    infoBody: String,
    options: List<Pair<String, String>>,
    selectedKey: String,
    onShowInfo: (String, String) -> Unit,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingLabel(title = title, infoTitle = infoTitle, infoBody = infoBody, onShowInfo = onShowInfo)
        LightChipRow(options = options, selectedKey = selectedKey, onSelect = onSelect)
    }
}

@Composable
private fun LightChipRow(
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { (key, label) ->
            LightChip(label = label, selected = key == selectedKey) { onSelect(key) }
        }
    }
}

@Composable
private fun LightChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0xFFEFEFEF) else Color(0xFF2B2B2B))
            .border(
                width = 1.dp,
                color = if (selected) Color(0xFFEFEFEF) else Color(0xFF3E3E3E),
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = Type.Small.copy(
                color = if (selected) Color(0xFF141414) else Color(0xFFD4D4D4),
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun StepperButton(
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (enabled) Color(0xFF2B2B2B) else Color(0xFF1F1F1F))
            .border(1.dp, if (enabled) Color(0xFF424242) else Color(0xFF2B2B2B), RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Glyph(icon, if (enabled) Color.White else Palette.Disabled, size = 15.dp)
    }
}
