package io.github.artcraftandroid.capcraft.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import io.github.artcraftandroid.capcraft.core.ClipBox
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.ui.Palette
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A box's four corners in the preview's pixels, rotated about its centre (or warped Plane quad). */
private fun corners(b: ClipBox, w: Float, h: Float): List<Offset> {
    val q = b.quad
    if (q != null && q.size >= 8) {
        return listOf(
            Offset(q[0] * w, q[1] * h),
            Offset(q[2] * w, q[3] * h),
            Offset(q[4] * w, q[5] * h),
            Offset(q[6] * w, q[7] * h),
        )
    }
    val cx = (b.cx * w).toFloat()
    val cy = (b.cy * h).toFloat()
    val hw = (b.width * w / 2).toFloat()
    val hh = (b.height * h / 2).toFloat()
    val r = Math.toRadians(b.rotation)
    val c = cos(r).toFloat()
    val s = sin(r).toFloat()
    return listOf(-hw to -hh, hw to -hh, hw to hh, -hw to hh).map { (x, y) -> Offset(cx + x * c - y * s, cy + x * s + y * c) }
}

/** Whether [p] lies inside box [b] (on a preview [w] by [h]). */
private fun inside(b: ClipBox, p: Offset, w: Float, h: Float): Boolean {
    val q = b.quad
    if (q != null && q.size >= 8) {
        val pts = corners(b, w, h)
        var inside = false
        var j = 3
        for (i in 0 until 4) {
            val xi = pts[i].x; val yi = pts[i].y
            val xj = pts[j].x; val yj = pts[j].y
            val inter = ((yi > p.y) != (yj > p.y)) &&
                (p.x < (xj - xi) * (p.y - yi) / ((yj - yi).let { if (abs(it) < 1e-4f) 1e-4f else it }) + xi)
            if (inter) inside = !inside
            j = i
        }
        return inside
    }
    val cx = (b.cx * w).toFloat()
    val cy = (b.cy * h).toFloat()
    val r = -Math.toRadians(b.rotation)
    val dx = p.x - cx
    val dy = p.y - cy
    val x = dx * cos(r) - dy * sin(r)
    val y = dx * sin(r) + dy * cos(r)
    return abs(x) <= b.width * w / 2 + 12 && abs(y) <= b.height * h / 2 + 12
}

/** Which corner button a press is on: 0 delete, 1 edit, 2 turn and scale, 3 duplicate; -1 none. */
private fun cornerAt(pts: List<Offset>, p: Offset, reach: Float): Int =
    pts.withIndex()
        .filter { (_, pt) -> (pt - p).getDistance() <= reach }
        .minByOrNull { (_, pt) -> (pt - p).getDistance() }
        ?.index ?: -1

/**
 * Over the preview: the selected picture's or title's frame, a tap to select what is under the
 * finger, and dragging, pinching and twisting to move, scale and turn it. A title, sticker or
 * overlay also gets the reference's corner buttons: delete at the top left, edit (a title) at the
 * top right, duplicate at the bottom left, and a handle at the bottom right that turns and scales
 * it about its middle. One gesture is one undo step.
 */
@Composable
fun PreviewOverlay(vm: EditorViewModel, modifier: Modifier) {
    val session = vm.session
    val touchSlop = LocalViewConfiguration.current.touchSlop
    /** A transform being dragged, held across release until clipBoxes finishes refreshing so it never snaps back. */
    var live by remember { mutableStateOf<ClipBox?>(null) }
    var boxesVersion by remember { mutableLongStateOf(0L) }
    var liveClearAfterVersion by remember { mutableStateOf<Long?>(null) }
    /** Snap guide coordinates (normalized 0f..1f) for vertical (x) and horizontal (y) guides. */
    var guides by remember { mutableStateOf<Pair<Float?, Float?>>(null to null) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    var boxes by remember { mutableStateOf<List<ClipBox>>(emptyList()) }
    LaunchedEffect(session) {
        if (session == null) {
            boxes = emptyList()
            boxesVersion++
            return@LaunchedEffect
        }
        snapshotFlow {
            val rev = vm.timeline?.revision ?: 0UL
            val playing = vm.playing
            val sel = vm.selected
            val selClip = sel?.let { vm.clip(it) }
            val needsLiveTrack = playing && sel != null && vm.selectedRow != io.github.artcraftandroid.capcraft.core.RowKind.MAIN &&
                (selClip?.keysUs?.isNotEmpty() == true || selClip?.json?.contains("\"trackFollow\"") == true)
            val quantizedPh = when {
                !playing -> vm.playhead
                needsLiveTrack -> (vm.playhead / 120_000L) * 120_000L
                else -> -1L
            }
            Pair(Triple(rev, playing, sel), quantizedPh)
        }
            .conflate()
            .collect { (meta, ph) ->
                val (_, playing, sel) = meta
                if (playing && (sel == null || vm.selectedRow == io.github.artcraftandroid.capcraft.core.RowKind.MAIN || ph < 0L)) {
                    if (boxes.isNotEmpty()) boxes = emptyList()
                    return@collect
                }
                boxes = withContext(Threads.commands) { runCatching { session.clipBoxes(ph) }.getOrDefault(emptyList()) }
                boxesVersion++
                if (playing) kotlinx.coroutines.delay(120)
            }
    }
    LaunchedEffect(boxesVersion, liveClearAfterVersion) {
        val targetVersion = liveClearAfterVersion ?: return@LaunchedEffect
        if (boxesVersion >= targetVersion) {
            live = null
            liveClearAfterVersion = null
        } else {
            kotlinx.coroutines.delay(300)
            live = null
            liveClearAfterVersion = null
        }
    }
    val selected = vm.selected
    // read inside the gesture, which must not restart when an edit brings new boxes
    val currentBoxes by androidx.compose.runtime.rememberUpdatedState(boxes)
    val deleteIcon = androidx.compose.ui.graphics.vector.rememberVectorPainter(io.github.artcraftandroid.capcraft.ui.LucideIcons.X)
    val editIcon = androidx.compose.ui.graphics.vector.rememberVectorPainter(io.github.artcraftandroid.capcraft.ui.LucideIcons.Pencil)
    val animateIcon = androidx.compose.ui.graphics.vector.rememberVectorPainter(io.github.artcraftandroid.capcraft.ui.LucideIcons.SquarePlay)
    val turnIcon = androidx.compose.ui.graphics.vector.rememberVectorPainter(io.github.artcraftandroid.capcraft.ui.LucideIcons.RotateCwSquare)
    val copyIcon = androidx.compose.ui.graphics.vector.rememberVectorPainter(io.github.artcraftandroid.capcraft.ui.LucideIcons.Copy)

    fun evalCorrection(arr: org.json.JSONArray?, frac: Double): Pair<Double, Double> {
        if (arr == null || arr.length() == 0) return 0.0 to 0.0
        val pts = ArrayList<Triple<Double, Double, Double>>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            pts.add(Triple(o.optDouble("at", 0.0), o.optDouble("dx", 0.0), o.optDouble("dy", 0.0)))
        }
        if (pts.isEmpty()) return 0.0 to 0.0
        pts.sortBy { it.first }
        if (frac <= pts.first().first) return pts.first().second to pts.first().third
        if (frac >= pts.last().first) return pts.last().second to pts.last().third
        for (i in 1 until pts.size) {
            val (t0, dx0, dy0) = pts[i - 1]
            val (t1, dx1, dy1) = pts[i]
            if (frac <= t1) {
                val u = ((frac - t0) / (t1 - t0).coerceAtLeast(1e-5)).coerceIn(0.0, 1.0)
                return (dx0 + (dx1 - dx0) * u) to (dy0 + (dy1 - dy0) * u)
            }
        }
        return pts.last().second to pts.last().third
    }

    /** Sends a transform to the engine: tracked correction, keyed clip at playhead, or static clip transform. */
    fun push(
        next: ClipBox,
        baseBox: ClipBox? = null,
        baseTf: JSONObject? = null,
    ) {
        val clip = vm.clip(next.clipId)
        if (clip != null && baseTf != null && baseBox != null) {
            val at = ((vm.playhead - clip.startUs).toDouble() / clip.durationUs.coerceAtLeast(1)).coerceIn(0.0, 1.0)
            val (baseDx, baseDy) = evalCorrection(baseTf.optJSONArray("corrections"), at)
            val newDx = baseDx + (next.offsetX - baseBox.offsetX)
            val newDy = baseDy + (next.offsetY - baseBox.offsetY)

            val updatedTf = JSONObject(baseTf.toString())
            val oldCorr = baseTf.optJSONArray("corrections")
            val entries = ArrayList<Triple<Double, Double, Double>>()
            if (oldCorr != null) {
                for (i in 0 until oldCorr.length()) {
                    val o = oldCorr.optJSONObject(i) ?: continue
                    val t = o.optDouble("at", -1.0)
                    if (abs(t - at) >= 0.02) {
                        entries.add(Triple(t, o.optDouble("dx", 0.0), o.optDouble("dy", 0.0)))
                    }
                }
            }
            entries.add(Triple(at, newDx, newDy))
            entries.sortBy { it.first }
            val nextCorr = org.json.JSONArray()
            for ((t, dx, dy) in entries) {
                nextCorr.put(JSONObject().put("at", t).put("dx", dx).put("dy", dy))
            }
            updatedTf.put("corrections", nextCorr)

            val scaleRatio = next.scale / baseBox.scale.coerceAtLeast(1e-6)
            val baseAnchorScale = baseTf.optDouble("anchorScale", 1.0)
            updatedTf.put("anchorScale", (baseAnchorScale * scaleRatio).coerceIn(0.1, 10.0))
            val baseAnchorRot = baseTf.optDouble("anchorRot", 0.0)
            updatedTf.put("anchorRot", normalise(baseAnchorRot + (next.rotation - baseBox.rotation)))

            vm.patch(next.clipId, JSONObject().put("trackFollow", updatedTf), gesture = "preview-transform")
            return
        }
        if (clip != null && clip.keysUs.isNotEmpty()) {
            val at = ((vm.playhead - clip.startUs).toDouble() / clip.durationUs.coerceAtLeast(1)).coerceIn(0.0, 1.0)
            val batch = org.json.JSONArray()
            for ((property, value) in listOf(
                "offsetX" to next.offsetX, "offsetY" to next.offsetY,
                "scale" to next.scale, "rotation" to normalise(next.rotation),
            )) {
                batch.put(
                    JSONObject().put("op", "setClipKey").put("clipId", next.clipId).put("property", property)
                        .put("at", at).put("value", value),
                )
            }
            vm.command(JSONObject().put("op", "batch").put("commands", batch), gesture = "preview-transform")
        } else {
            vm.command(
                JSONObject().put("op", "setClipTransform").put("clipId", next.clipId)
                    .put("offsetX", next.offsetX).put("offsetY", next.offsetY)
                    .put("scale", next.scale).put("rotation", normalise(next.rotation)),
                gesture = "preview-transform",
            )
        }
    }

    var lastTapAt = remember { 0L }
    var lastTapClip = remember<String?> { null }
    var lastTapPos = remember { Offset.Zero }
    val scratchPath = remember { Path() }

    Canvas(
        modifier
            .fillMaxSize()
            .pointerInput(session) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val boxesNow = currentBoxes
                    val selectedNow = vm.selected
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)
                    // the corner buttons of a framed selection come first
                    val framedBox = boxesNow.firstOrNull { it.clipId == selectedNow }
                        ?.takeIf { vm.selectedRow != io.github.artcraftandroid.capcraft.core.RowKind.MAIN }
                    val button = framedBox?.let { cornerAt(corners(it, w, h), down.position, 24.dp.toPx()) } ?: -1
                    if (framedBox != null && button == 2) {
                        // turn and scale about the middle, by where the finger goes
                        val middle = Offset((framedBox.cx * w).toFloat(), (framedBox.cy * h).toFloat())
                        val from = down.position - middle
                        val reach0 = from.getDistance().coerceAtLeast(1f)
                        val angle0 = kotlin.math.atan2(from.y, from.x)
                        val baseTf = vm.clipJson(framedBox.clipId)?.optJSONObject("trackFollow")
                        var turned = false
                        liveClearAfterVersion = null
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.pressed } ?: break
                            val now = change.position - middle
                            val newScale = (framedBox.scale * (now.getDistance() / reach0)).coerceIn(0.1, 10.0)
                            val k = newScale / framedBox.scale.coerceAtLeast(1e-6)
                            val turn = Math.toDegrees((kotlin.math.atan2(now.y, now.x) - angle0).toDouble())
                            val next = framedBox.copy(
                                scale = newScale,
                                width = framedBox.width * k,
                                height = framedBox.height * k,
                                rotation = squared(framedBox.rotation + turn),
                            )
                            if (next.rotation != (live ?: framedBox).rotation && next.rotation % 90.0 == 0.0) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            if (!turned && vm.playing) vm.stop()
                            turned = true
                            live = next
                            push(next, framedBox, baseTf)
                            change.consume()
                        }
                        if (turned) {
                            liveClearAfterVersion = boxesVersion + 1
                            vm.endGesture()
                        } else {
                            live = null
                        }
                        return@awaitEachGesture
                    }
                    if (framedBox != null && button >= 0) {
                        // a tap on a button, if the finger stays on it
                        var stayed = true
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.first()
                            if ((change.position - down.position).getDistance() > touchSlop * 2) stayed = false
                            if (!change.pressed) break
                        }
                        if (stayed) {
                            val id = framedBox.clipId
                            val text = vm.clip(id)?.kind == "text"
                            when (button) {
                                0 -> {
                                    vm.edit { delete(listOf(id)) }
                                    vm.select(null)
                                }
                                1 -> if (text) vm.panel = Panel.Text(id) else if (sticker(vm, id)) vm.panel = Panel.Animation
                                3 -> vm.edit(select = { it.createdId.ifEmpty { null } }) { duplicate(id) }
                            }
                        }
                        return@awaitEachGesture
                    }
                    val start = boxesNow.firstOrNull { it.clipId == selectedNow && inside(it, down.position, w, h) }
                        ?: boxesNow.firstOrNull { inside(it, down.position, w, h) }
                    // where the fingers have taken it, before the guides catch it
                    var raw = start
                    var gestureStartBox: ClipBox? = start
                    var gestureBaseTf: JSONObject? = start?.let { vm.clipJson(it.clipId)?.optJSONObject("trackFollow") }
                    var moved = false
                    var twisted = false
                    var multiTouchUsed = false
                    var total = Offset.Zero
                    liveClearAfterVersion = null
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        if (pressedCount == 0) break
                        if (pressedCount >= 2) multiTouchUsed = true
                        // Allow two-finger pinch/rotate/pan anywhere on the preview when a layer/clip is selected
                        if (raw == null && pressedCount >= 2 && selectedNow != null) {
                            raw = boxesNow.firstOrNull { it.clipId == selectedNow }
                            if (raw != null && gestureStartBox == null) {
                                gestureStartBox = raw
                                gestureBaseTf = vm.clipJson(raw.clipId)?.optJSONObject("trackFollow")
                            }
                        }
                        val box = raw ?: continue
                        val pan = event.calculatePan()
                        val zoom = event.calculateZoom()
                        val turn = event.calculateRotation()
                        total += event.changes.first().positionChange()
                        if (!moved && (abs(total.x) > touchSlop || abs(total.y) > touchSlop || abs(zoom - 1f) > 0.005f || abs(turn) > 0.1f)) {
                            moved = true
                            if (vm.selected != box.clipId) vm.select(box.clipId)
                            if (vm.playing) vm.stop()
                        }
                        if (!moved) continue
                        val newScale = (box.scale * zoom).coerceIn(0.1, 10.0)
                        val k = newScale / box.scale.coerceAtLeast(1e-6)
                        val next = box.copy(
                            cx = box.cx + pan.x / w,
                            cy = box.cy + pan.y / h,
                            offsetX = box.offsetX + pan.x / w,
                            offsetY = box.offsetY + pan.y / h,
                            scale = newScale,
                            width = box.width * k,
                            height = box.height * k,
                            rotation = box.rotation + turn,
                        )
                        raw = next
                        if (abs(turn) > 0.01f) twisted = true
                        val reach = 6.dp.toPx()
                        var snapX: Double? = null
                        var guideX: Float? = null
                        var snapY: Double? = null
                        var guideY: Float? = null
                        if (!multiTouchUsed) {
                            val rad = Math.toRadians(next.rotation)
                            val cosR = abs(cos(rad))
                            val sinR = abs(sin(rad))
                            val halfW = (next.width * cosR + next.height * sinR) / 2.0
                            val halfH = (next.width * sinR + next.height * cosR) / 2.0
                            val xCands = listOf(
                                Triple(abs((next.cx - 0.5) * w), 0.5, 0.5f),
                                Triple(abs((next.cx - halfW) * w), halfW, 0f),
                                Triple(abs(((next.cx + halfW) - 1.0) * w), 1.0 - halfW, 1f),
                            )
                            xCands.filter { it.first < reach }.minByOrNull { it.first }?.let {
                                snapX = it.second; guideX = it.third
                            }
                            val yCands = listOf(
                                Triple(abs((next.cy - 0.5) * h), 0.5, 0.5f),
                                Triple(abs((next.cy - halfH) * h), halfH, 0f),
                                Triple(abs(((next.cy + halfH) - 1.0) * h), 1.0 - halfH, 1f),
                            )
                            yCands.filter { it.first < reach }.minByOrNull { it.first }?.let {
                                snapY = it.second; guideY = it.third
                            }
                        }
                        val finalCx = snapX ?: next.cx
                        val finalCy = snapY ?: next.cy
                        val shown = next.copy(
                            cx = finalCx,
                            offsetX = next.offsetX + (finalCx - next.cx),
                            cy = finalCy,
                            offsetY = next.offsetY + (finalCy - next.cy),
                            rotation = if (twisted) squared(next.rotation) else next.rotation,
                        )
                        val caught = (guideX != null && guides.first != guideX) ||
                            (guideY != null && guides.second != guideY) ||
                            (twisted && shown.rotation != next.rotation && shown.rotation != live?.rotation)
                        if (caught) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        guides = guideX to guideY
                        live = shown
                        push(shown, gestureStartBox, gestureBaseTf)
                        event.changes.forEach { it.consume() }
                    }
                    val picker = vm.pickColor
                    if (!moved && picker != null) {
                        // the colour under the finger, from the frame on screen
                        vm.lastFrame?.let { frame ->
                            val px = (down.position.x / w * frame.width).toInt().coerceIn(0, frame.width - 1)
                            val py = (down.position.y / h * frame.height).toInt().coerceIn(0, frame.height - 1)
                            picker(frame.getPixel(px, py) and 0xFFFFFF)
                        }
                        vm.pickColor = null
                        live = null
                    } else if (moved) {
                        liveClearAfterVersion = boxesVersion + 1
                        vm.endGesture()
                    } else {
                        live = null
                        // a tap: what is under the finger, or nothing; double-tap on text opens Text editor
                        val hit = boxesNow.firstOrNull { it.clipId == selectedNow && inside(it, down.position, w, h) }
                            ?: boxesNow.firstOrNull { inside(it, down.position, w, h) }
                        if (hit == null) {
                            vm.select(null)
                            lastTapClip = null
                        } else {
                            val nowMs = android.os.SystemClock.uptimeMillis()
                            val isText = vm.clip(hit.clipId)?.kind == "text"
                            if (isText && lastTapClip == hit.clipId && nowMs - lastTapAt <= 320L &&
                                (down.position - lastTapPos).getDistance() <= touchSlop * 4
                            ) {
                                vm.select(hit.clipId)
                                vm.panel = Panel.Text(hit.clipId)
                                lastTapClip = null
                            } else {
                                if (hit.clipId != vm.selected) vm.select(hit.clipId)
                                lastTapAt = nowMs
                                lastTapClip = hit.clipId
                                lastTapPos = down.position
                            }
                        }
                    }
                    guides = null to null
                }
            },
    ) {
        val strokePx = 1.2f.dp.toPx()
        val (gx, gy) = guides
        if (gx != null) {
            val x = (gx * size.width).coerceIn(strokePx / 2f, size.width - strokePx / 2f)
            drawLine(Palette.Accent, Offset(x, 0f), Offset(x, size.height), strokePx)
        }
        if (gy != null) {
            val y = (gy * size.height).coerceIn(strokePx / 2f, size.height - strokePx / 2f)
            drawLine(Palette.Accent, Offset(0f, y), Offset(size.width, y), strokePx)
        }
        val shown = live ?: boxes.firstOrNull { it.clipId == selected } ?: return@Canvas
        if (shown.clipId != selected) return@Canvas
        val pts = corners(shown, size.width, size.height)
        val path = scratchPath.apply {
            reset()
            moveTo(pts[0].x, pts[0].y)
            for (pi in 1 until pts.size) lineTo(pts[pi].x, pts[pi].y)
            close()
        }
        // a main-track clip is marked by a quiet border; anything above it gets the white frame and corners
        if (vm.selectedRow == io.github.artcraftandroid.capcraft.core.RowKind.MAIN) {
            drawPath(path, Color(0xCC7A8082), style = Stroke(2.dp.toPx()))
        } else {
            drawPath(path, Color.White, style = Stroke(1.5.dp.toPx()))
            val text = vm.clip(shown.clipId)?.kind == "text"
            val r = 12.5f.dp.toPx()
            val icon = 14.dp.toPx()
            // a title's top right edits it; a sticker's animates it
            val second = if (text) editIcon else if (sticker(vm, shown.clipId)) animateIcon else null
            listOf(deleteIcon, second, turnIcon, copyIcon).forEachIndexed { i, painter ->
                if (painter == null) return@forEachIndexed
                val at = pts[i]
                drawCircle(Color(0xFF161616), r, at)
                translate(at.x - icon / 2, at.y - icon / 2) {
                    with(painter) {
                        draw(androidx.compose.ui.geometry.Size(icon, icon), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Color.White))
                    }
                }
            }
        }
    }
}

/** Whether [clipId] is a sticker: a picture on a text row. */
private fun sticker(vm: EditorViewModel, clipId: String) =
    vm.clip(clipId)?.kind == "image" && vm.rowOf(clipId)?.kind == io.github.artcraftandroid.capcraft.core.RowKind.TEXT

/** A turn within three degrees of a square one (0, 90, 180, -90) set on it, as the reference's twist catches. */
private fun squared(d: Double): Double {
    val square = Math.round(normalise(d) / 90.0) * 90.0
    return if (abs(normalise(d) - square) < 3.0) square else d
}

/** Degrees kept in (-180, 180]. */
private fun normalise(d: Double): Double {
    var r = d % 360.0
    if (r > 180) r -= 360
    if (r <= -180) r += 360
    return r
}
