package io.github.artcraftandroid.capcraft.ui.editor.panels

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.lucide
import io.github.artcraftandroid.capcraft.ui.editor.EditorMetrics
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults
import io.github.artcraftandroid.capcraft.ui.glass.GlassSurface
import io.github.artcraftandroid.capcraft.ui.glass.SquircleShape
import kotlin.math.abs
import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONObject

/** A key's approach curve preset: CSS cubic-bezier control points `[x1, y1, x2, y2]`. */
internal data class GraphPreset(val id: String, val name: String, val points: DoubleArray) {
    override fun equals(other: Any?): Boolean =
        other is GraphPreset && id == other.id && points.contentEquals(other.points)

    override fun hashCode(): Int = 31 * id.hashCode() + points.contentHashCode()
}

internal val GRAPH_PRESETS = listOf(
    GraphPreset("linear", "Linear", doubleArrayOf(0.25, 0.25, 0.75, 0.75)),
    GraphPreset("ease_in", "Ease in", doubleArrayOf(0.42, 0.0, 1.0, 1.0)),
    GraphPreset("ease_out", "Ease out", doubleArrayOf(0.0, 0.0, 0.58, 1.0)),
    GraphPreset("ease_in_out", "Ease in-out", doubleArrayOf(0.42, 0.0, 0.58, 1.0)),
    GraphPreset("fast_in", "Fast in", doubleArrayOf(0.12, 0.8, 0.32, 1.0)),
    GraphPreset("fast_out", "Fast out", doubleArrayOf(0.68, 0.0, 0.88, 0.2)),
    GraphPreset("rush", "Rush", doubleArrayOf(0.8, 0.0, 0.2, 1.0)),
    GraphPreset("glide", "Glide", doubleArrayOf(0.1, 0.6, 0.3, 1.0)),
    GraphPreset("slow_mo", "Slow-mo", doubleArrayOf(0.2, 0.5, 0.8, 0.5)),
    GraphPreset("overshoot", "Overshoot", doubleArrayOf(0.34, 1.56, 0.64, 1.0)),
    GraphPreset("wind_up", "Wind-up", doubleArrayOf(0.36, -0.4, 0.64, 1.0)),
    GraphPreset("elastic", "Elastic", doubleArrayOf(0.5, -0.6, 0.5, 1.6)),
)

/** Two keys this close (as fractions of the clip) belong to one keyframe moment. */
private const val NEAR = 0.002

/** Flips a cubic-bezier easing curve in both time and value (`in <-> out`, etc.). */
internal fun flipGraphPoints(p: DoubleArray): DoubleArray {
    if (p.size < 4) return GRAPH_PRESETS[0].points.copyOf()
    return doubleArrayOf(
        (1.0 - p[2]).coerceIn(0.0, 1.0),
        (1.0 - p[3]).coerceIn(-0.6, 1.6),
        (1.0 - p[0]).coerceIn(0.0, 1.0),
        (1.0 - p[1]).coerceIn(-0.6, 1.6),
    )
}

internal fun matchesGraphPreset(a: DoubleArray, b: DoubleArray): Boolean {
    if (a.size < 4 || b.size < 4) return false
    // Legacy [0,0,1,1] and [0.25,0.25,0.75,0.75] are both Linear.
    val isALinear = a.indices.all { abs(a[it] - GRAPH_PRESETS[0].points[it]) < 0.008 } ||
        (abs(a[0]) < 0.008 && abs(a[1]) < 0.008 && abs(a[2] - 1.0) < 0.008 && abs(a[3] - 1.0) < 0.008)
    val isBLinear = b.indices.all { abs(b[it] - GRAPH_PRESETS[0].points[it]) < 0.008 }
    if (isALinear && isBLinear) return true
    return a.indices.all { abs(a[it] - b[it]) < 0.008 }
}

/**
 * Graph Editor sheet: left action rail (`<-` close, `<` previous keyframe, flip curve, `>` next keyframe),
 * center interactive cubic-bezier canvas with playhead marker, and right scrollable pre-made graphs column.
 */
@Composable
fun GraphsPanel(vm: EditorViewModel) {
    val clip = vm.selectedClip ?: run { vm.panel = null; return }
    val keys: JSONArray = remember(clip.json) { vm.clipJson(clip.id)?.optJSONArray("keys") ?: JSONArray() }
    val durUs = clip.durationUs.coerceAtLeast(1L)
    val at = ((vm.playhead - clip.startUs).toDouble() / durUs).coerceIn(0.0, 1.0)

    val times = remember(keys.toString()) {
        (0 until keys.length()).map { keys.getJSONObject(it).optDouble("at") }.sorted()
            .fold(mutableListOf<Double>()) { acc, t ->
                if (acc.isEmpty() || t - acc.last() > NEAR) acc.add(t)
                acc
            }
    }
    val keyTimesUs = remember(times, clip.startUs, durUs) {
        times.map { clip.startUs + (it * durUs).roundToLong() }
    }

    // Active stretch [segStart, target]: first keyframe after playhead, or stretch ending at keyframe under playhead.
    val targetIdx = remember(times, at) {
        if (times.size < 2) {
            -1
        } else {
            val afterIdx = times.indices.drop(1).firstOrNull { times[it] > at + NEAR }
            afterIdx ?: times.indices.drop(1).lastOrNull { abs(times[it] - at) <= NEAR } ?: 1
        }
    }
    val target: Double? = if (targetIdx >= 1) times[targetIdx] else null
    val segStart: Double = if (targetIdx >= 1) times[targetIdx - 1] else 0.0
    val segProgress = if (target != null && target > segStart + 1e-6) {
        ((at - segStart) / (target - segStart)).coerceIn(0.0, 1.0).toFloat()
    } else {
        0.5f
    }

    val storedPoints: DoubleArray = remember(keys.toString(), target) {
        val raw = target?.let { t ->
            (0 until keys.length()).map { keys.getJSONObject(it) }
                .firstOrNull { abs(it.optDouble("at") - t) <= NEAR }
                ?.let(::easeOf)
        } ?: GRAPH_PRESETS[0].points
        normalizeLinearDisplay(raw)
    }

    var localPoints by remember(clip.id, target) { mutableStateOf(storedPoints.copyOf()) }
    // Sync local points when stored points change externally (e.g. Undo / Redo / preset tap).
    val storedSignature = storedPoints.joinToString(",")
    var lastSyncedSig by remember(clip.id, target) { mutableStateOf(storedSignature) }
    if (storedSignature != lastSyncedSig) {
        localPoints = storedPoints.copyOf()
        lastSyncedSig = storedSignature
    }

    fun applyPoints(pts: DoubleArray, gesture: String? = null) {
        val t = target ?: return
        val clamped = doubleArrayOf(
            pts[0].coerceIn(0.0, 1.0),
            pts[1].coerceIn(-0.6, 1.6),
            pts[2].coerceIn(0.0, 1.0),
            pts[3].coerceIn(-0.6, 1.6),
        )
        localPoints = clamped
        val batch = JSONArray()
        for (i in 0 until keys.length()) {
            val k = keys.getJSONObject(i)
            if (abs(k.optDouble("at") - t) > NEAR) continue
            batch.put(
                JSONObject()
                    .put("op", "setClipKey")
                    .put("clipId", clip.id)
                    .put("property", k.optString("property"))
                    .put("at", k.optDouble("at"))
                    .put("value", k.optDouble("value"))
                    .put("ease", JSONArray().apply { clamped.forEach { put(it) } }),
            )
        }
        if (batch.length() > 0) {
            vm.edit { applyBatch(batch.toString()) }
        }
    }

    val prevKeyUs = keyTimesUs.lastOrNull { it < vm.playhead - 15_000L }
    val nextKeyUs = keyTimesUs.firstOrNull { it > vm.playhead + 15_000L }

    // Keep timeline clip row + diamond keyframes visible above the Graph Editor.
    val sheetHeight = minOf(
        268.dp,
        (vm.timelineHeight + EditorMetrics.CollapsedDockTotalHeight - 54.dp).coerceAtLeast(220.dp),
    )

    GlassSurface(
        shape = GlassDefaults.DockShape,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        tint = Color(0xD80A0A0A),
        darkTheme = true,
        blurRadius = 28.dp,
        shadowElevation = 16.dp,
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .height(sheetHeight)
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Left vertical control column: Back, Prev Keyframe, Flip Curve, Next Keyframe.
            Column(
                Modifier
                    .width(48.dp)
                    .fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(SquircleShape(12.dp))
                        .clickable {
                            vm.endGesture()
                            vm.panel = null
                        }
                        .testTag("graphs_back_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    val arrowLeft = remember { lucide("arrow-left", "m12 19-7-7 7-7", "M19 12H5") }
                    Glyph(arrowLeft, Color.White, size = 24.dp, description = "Close graphs")
                }

                Box(
                    Modifier
                        .size(48.dp)
                        .clickable(enabled = prevKeyUs != null) { prevKeyUs?.let { vm.jumpTo(it) } }
                        .testTag("graphs_prev_keyframe_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(38.dp)
                            .clip(SquircleShape(10.dp))
                            .background(Color(0xFF242424).copy(alpha = if (prevKeyUs != null) 1f else 0.45f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(
                            LucideIcons.ChevronLeft,
                            if (prevKeyUs != null) Color.White else Palette.Disabled,
                            size = 20.dp,
                            description = "Previous keyframe",
                        )
                    }
                }

                Box(
                    Modifier
                        .size(48.dp)
                        .clip(SquircleShape(12.dp))
                        .clickable(enabled = target != null) {
                            applyPoints(flipGraphPoints(localPoints), gesture = null)
                            vm.endGesture()
                        }
                        .testTag("graphs_flip_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(
                        LucideIcons.Shuffle,
                        if (target != null) Color.White.copy(alpha = 0.88f) else Palette.Disabled,
                        size = 22.dp,
                        description = "Flip curve",
                    )
                }

                Box(
                    Modifier
                        .size(48.dp)
                        .clickable(enabled = nextKeyUs != null) { nextKeyUs?.let { vm.jumpTo(it) } }
                        .testTag("graphs_next_keyframe_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(38.dp)
                            .clip(SquircleShape(10.dp))
                            .background(Color(0xFF242424).copy(alpha = if (nextKeyUs != null) 1f else 0.45f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(
                            LucideIcons.ChevronRight,
                            if (nextKeyUs != null) Color.White else Palette.Disabled,
                            size = 20.dp,
                            description = "Next keyframe",
                        )
                    }
                }
            }

            if (target == null) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "Add at least two keyframes on this clip to edit the curve between them.",
                        style = Type.Small.copy(color = Palette.TextSecondary, textAlign = TextAlign.Center),
                    )
                }
            } else {
                // Center interactive cubic-bezier graph canvas.
                GraphCurveCanvas(
                    points = localPoints,
                    settledPoints = storedPoints,
                    playheadFraction = segProgress,
                    onDragPoints = { pts ->
                        localPoints = pts
                    },
                    onCommitPoints = { pts ->
                        applyPoints(pts, gesture = null)
                        vm.endGesture()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(horizontal = 6.dp)
                        .testTag("graphs_curve_canvas"),
                )

                // Right scrollable column of pre-made graph presets.
                val listState = rememberLazyListState()
                val showMoreHint by remember {
                    derivedStateOf { listState.canScrollForward }
                }
                Box(
                    Modifier
                        .width(82.dp)
                        .fillMaxHeight(),
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("graphs_presets_list"),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        contentPadding = PaddingValues(top = 2.dp, bottom = 14.dp),
                    ) {
                        items(GRAPH_PRESETS, key = { it.id }) { preset ->
                            val selected = matchesGraphPreset(localPoints, preset.points)
                            GraphPresetCard(
                                name = preset.name,
                                points = preset.points,
                                selected = selected,
                                onClick = {
                                    applyPoints(preset.points, gesture = null)
                                    vm.endGesture()
                                },
                                modifier = Modifier.testTag("graph_preset_${preset.id}"),
                            )
                        }
                        val isCustom = GRAPH_PRESETS.none { matchesGraphPreset(localPoints, it.points) }
                        if (isCustom) {
                            item(key = "custom_active") {
                                GraphPresetCard(
                                    name = "Custom",
                                    points = localPoints,
                                    selected = true,
                                    onClick = {},
                                    modifier = Modifier.testTag("graph_preset_custom"),
                                )
                            }
                        }
                    }

                    if (showMoreHint) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(26.dp)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Transparent, Color(0xCC0A0A0A)),
                                    ),
                                ),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            Glyph(LucideIcons.ChevronDown, Color.White.copy(alpha = 0.85f), size = 16.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GraphCurveCanvas(
    points: DoubleArray,
    settledPoints: DoubleArray,
    playheadFraction: Float,
    onDragPoints: (DoubleArray) -> Unit,
    onCommitPoints: (DoubleArray) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestPoints by rememberUpdatedState(points)
    val onDrag by rememberUpdatedState(onDragPoints)
    val onCommit by rememberUpdatedState(onCommitPoints)
    var activeHandle by remember { mutableIntStateOf(-1) }

    // Keep 0..1 spanning ~78% height for clean square look, expanding automatically only when
    // the settled curve contains overshoot values outside [-0.15, 1.15].
    val minV = remember(settledPoints.toList()) {
        minOf(-0.15, settledPoints[1] - 0.1, settledPoints[3] - 0.1).coerceAtLeast(-0.7)
    }
    val maxV = remember(settledPoints.toList()) {
        maxOf(1.15, settledPoints[1] + 0.1, settledPoints[3] + 0.1).coerceAtMost(1.7)
    }
    val vSpan = (maxV - minV).coerceAtLeast(0.5)

    Canvas(
        modifier
            .semantics { contentDescription = "Graph curve editor" }
            .pointerInput(minV, maxV) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val padH = 12.dp.toPx()
                    val plotW = (size.width - 2f * padH).coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)
                    fun yOf(v: Double): Float = (h * (maxV - v) / vSpan).toFloat()
                    fun vOf(y: Float): Double = (maxV - (y / h) * vSpan).coerceIn(-0.6, 1.6)

                    val cur = latestPoints.copyOf()
                    val c1 = Offset(padH + cur[0].toFloat() * plotW, yOf(cur[1]))
                    val c2 = Offset(padH + cur[2].toFloat() * plotW, yOf(cur[3]))
                    val which = if ((down.position - c1).getDistance() <= (down.position - c2).getDistance()) 0 else 2
                    activeHandle = which
                    var working = cur

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        val nx = ((change.position.x - padH) / plotW).toDouble().coerceIn(0.0, 1.0)
                        val ny = vOf(change.position.y)
                        val next = working.copyOf()
                        next[which] = nx
                        next[which + 1] = ny
                        working = next
                        onDrag(next)
                        change.consume()
                    }
                    activeHandle = -1
                    onCommit(working)
                }
            },
    ) {
        val padH = 12.dp.toPx()
        val plotLeft = padH
        val plotRight = size.width - padH
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val h = size.height

        fun yOf(v: Double): Float = (h * (maxV - v) / vSpan).toFloat()
        val yZero = yOf(0.0)
        val yOne = yOf(1.0)

        // Subtle fine graph-paper grid covering the canvas.
        val gridCols = 22
        val gridRows = 18
        val gridColor = Color.White.copy(alpha = 0.06f)
        val gridStroke = 0.8.dp.toPx()
        for (i in 0..gridCols) {
            val gx = plotLeft + plotW * (i / gridCols.toFloat())
            drawLine(gridColor, Offset(gx, 0f), Offset(gx, h), gridStroke)
        }
        for (j in 0..gridRows) {
            val gy = h * (j / gridRows.toFloat())
            drawLine(gridColor, Offset(plotLeft, gy), Offset(plotRight, gy), gridStroke)
        }

        // Dashed top (1.0) and bottom (0.0) reference lines.
        val refDash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()), 0f)
        val refColor = Color.White.copy(alpha = 0.35f)
        drawLine(refColor, Offset(plotLeft, yZero), Offset(plotRight, yZero), 1.dp.toPx(), pathEffect = refDash)
        drawLine(refColor, Offset(plotLeft, yOne), Offset(plotRight, yOne), 1.dp.toPx(), pathEffect = refDash)

        // Vertical white dashed playhead line within the active keyframe stretch.
        val px = plotLeft + plotW * playheadFraction.coerceIn(0f, 1f)
        drawLine(
            color = Color.White.copy(alpha = 0.85f),
            start = Offset(px, yOne.coerceAtMost(0f + 4.dp.toPx())),
            end = Offset(px, yZero.coerceAtLeast(h - 4.dp.toPx())),
            strokeWidth = 1.6.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx()), 0f),
        )

        val a = Offset(plotLeft, yZero)
        val b = Offset(plotRight, yOne)
        val c1 = Offset(plotLeft + points[0].toFloat() * plotW, yOf(points[1]))
        val c2 = Offset(plotLeft + points[2].toFloat() * plotW, yOf(points[3]))

        // Orange cubic-bezier curve.
        val curvePath = Path().apply {
            moveTo(a.x, a.y)
            cubicTo(c1.x, c1.y, c2.x, c2.y, b.x, b.y)
        }
        drawPath(curvePath, Palette.Accent, style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round))

        // White handle tangent lines from anchors to control handles.
        drawLine(Color.White, a, c1, strokeWidth = 2.6.dp.toPx(), cap = StrokeCap.Round)
        drawLine(Color.White, b, c2, strokeWidth = 2.6.dp.toPx(), cap = StrokeCap.Round)

        // Small orange dots at start (0,0) and end (1,1).
        val anchorR = 3.6.dp.toPx()
        drawCircle(Palette.Accent, radius = anchorR, center = a)
        drawCircle(Palette.Accent, radius = anchorR, center = b)

        // Large draggable solid white circular handles.
        val r1 = if (activeHandle == 0) 13.dp.toPx() else 11.dp.toPx()
        val r2 = if (activeHandle == 2) 13.dp.toPx() else 11.dp.toPx()
        drawCircle(Color.White, radius = r1, center = c1)
        drawCircle(Color.White, radius = r2, center = c2)
    }
}

@Composable
private fun GraphPresetCard(
    name: String,
    points: DoubleArray,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(SquircleShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(58.dp)
                .clip(SquircleShape(10.dp))
                .background(if (selected) Color(0xFF262626) else Color(0xFF181818))
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) Color.White else Color.White.copy(alpha = 0.09f),
                    shape = SquircleShape(10.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            PresetCurveGlyph(points, Modifier.size(38.dp))
        }
        Spacer(Modifier.height(4.dp))
        Text(
            name,
            style = Type.Tiny.copy(
                color = if (selected) Color.White else Palette.TextSecondary,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                fontSize = 11.sp,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Miniature dotted-box + white cubic curve + tangent handles + handle dots matching the screenshot presets. */
@Composable
private fun PresetCurveGlyph(p: DoubleArray, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val pad = size.minDimension * 0.14f
        val left = pad
        val top = pad
        val right = size.width - pad
        val bottom = size.height - pad
        val w = right - left
        val h = bottom - top

        // Accommodate overshoot curves cleanly inside the thumbnail box.
        val minY = minOf(0.0, p[1], p[3])
        val maxY = maxOf(1.0, p[1], p[3])
        val spanY = (maxY - minY).coerceAtLeast(1.0)
        fun xOf(u: Double) = left + u.toFloat().coerceIn(0f, 1f) * w
        fun yOf(v: Double) = bottom - ((v - minY) / spanY).toFloat() * h

        drawRoundRect(
            color = Color.White.copy(alpha = 0.45f),
            topLeft = Offset(left, top),
            size = Size(w, h),
            cornerRadius = CornerRadius(1.5.dp.toPx()),
            style = Stroke(
                width = 1.2.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.2.dp.toPx()), 0f),
            ),
        )

        val a = Offset(xOf(0.0), yOf(0.0))
        val b = Offset(xOf(1.0), yOf(1.0))
        val c1 = Offset(xOf(p[0]), yOf(p[1]))
        val c2 = Offset(xOf(p[2]), yOf(p[3]))

        val strokeW = 1.8.dp.toPx()
        drawLine(Color.White, a, c1, strokeW, cap = StrokeCap.Round)
        drawLine(Color.White, b, c2, strokeW, cap = StrokeCap.Round)

        val curve = Path().apply {
            moveTo(a.x, a.y)
            cubicTo(c1.x, c1.y, c2.x, c2.y, b.x, b.y)
        }
        drawPath(curve, Color.White, style = Stroke(width = strokeW, cap = StrokeCap.Round))

        val dotR = 2.3.dp.toPx()
        if (matchesGraphPreset(p, GRAPH_PRESETS[0].points)) {
            drawCircle(Color.White, radius = dotR, center = a)
            drawCircle(Color.White, radius = dotR, center = b)
        } else {
            drawCircle(Color.White, radius = dotR, center = c1)
            drawCircle(Color.White, radius = dotR, center = c2)
        }
    }
}

private fun normalizeLinearDisplay(p: DoubleArray): DoubleArray {
    if (p.size >= 4 && abs(p[0]) < 0.005 && abs(p[1]) < 0.005 && abs(p[2] - 1.0) < 0.005 && abs(p[3] - 1.0) < 0.005) {
        return GRAPH_PRESETS[0].points.copyOf()
    }
    return p
}

/** A key's curve as stored: four numbers, or one of the older names. */
private fun easeOf(key: JSONObject): DoubleArray {
    key.optJSONArray("ease")?.let { a -> if (a.length() == 4) return DoubleArray(4) { a.optDouble(it) } }
    return when (key.optString("ease")) {
        "in" -> GRAPH_PRESETS[1].points
        "out" -> GRAPH_PRESETS[2].points
        "inOut" -> GRAPH_PRESETS[3].points
        else -> GRAPH_PRESETS[0].points
    }
}
