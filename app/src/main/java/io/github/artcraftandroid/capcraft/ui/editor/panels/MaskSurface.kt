package io.github.artcraftandroid.capcraft.ui.editor.panels

import android.graphics.Matrix
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import io.github.artcraftandroid.capcraft.core.ClipBox
import io.github.artcraftandroid.capcraft.core.EvaluatedMask
import io.github.artcraftandroid.capcraft.core.MaskEngine
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val FEATHER_REACH = 110.dp
private val MASK_OUTLINE = Color(0xFFF8C630)

internal object MaskView {
    var box by mutableStateOf<ClipBox?>(null)
    var selectedPenPoint by mutableStateOf(0)
}

internal fun rotVec(v: Offset, a: Float) =
    Offset(v.x * cos(a) - v.y * sin(a), v.x * sin(a) + v.y * cos(a))

internal fun normaliseDeg(d: Double): Double {
    var r = d % 360.0
    if (r > 180) r -= 360
    if (r <= -180) r += 360
    return r
}

private class MaskPlace(box: ClipBox, w: Float, h: Float, ev: EvaluatedMask) {
    val bw = (box.width * w).toFloat().coerceAtLeast(1f)
    val bh = (box.height * h).toFloat().coerceAtLeast(1f)
    val centre = Offset((box.cx * w).toFloat(), (box.cy * h).toFloat())
    val turn = Math.toRadians(box.rotation).toFloat()
    val m = Offset(((ev.xPct / 100.0 - 0.5) * bw).toFloat(), ((ev.yPct / 100.0 - 0.5) * bh).toFloat())
    val degrees = ev.rotDeg.toFloat()
    val a = Math.toRadians(degrees.toDouble()).toFloat()
    val expPx = (ev.expansion / 100.0 * min(bw, bh) * 0.18).toFloat()
    val hw0 = (ev.widthPct / 200.0 * bw).toFloat().coerceAtLeast(2f)
    val hh0 = (ev.heightPct / 200.0 * bh).toFloat().coerceAtLeast(2f)
    val hw = (hw0 + expPx).coerceAtLeast(2f)
    val hh = (hh0 + expPx).coerceAtLeast(2f)
    val shape = ev.shape
    val roundPct = ev.round.toFloat()
    val feather = ev.feather.toFloat()

    val right: Float
    val top: Float
    val bottom: Float

    init {
        val big = max(hw, hh)
        when (shape) {
            0 -> { right = 0f; top = 0f; bottom = expPx }
            4 -> { right = 1.208f * big; top = 1.208f * big; bottom = big }
            5 -> { right = 0.951f * big; top = big; bottom = 0.809f * big }
            else -> { right = hw; top = hh; bottom = hh }
        }
    }

    fun screen(q: Offset): Offset = rotVec(rotVec(q, a) + m, turn) + centre
    fun local(o: Offset): Offset = rotVec(rotVec(o - centre, -turn) - m, -a)
}

private class MaskHandle(val kind: String, val at: Offset)

private fun buildHandles(place: MaskPlace, gap: Float, featherReach: Float, roundReach: Float): List<MaskHandle> = buildList {
    val s = place.shape
    if (s == 6) return@buildList
    if (s in 1..5) add(MaskHandle("height", Offset(0f, -(place.top + gap))))
    if (s in 2..5) add(MaskHandle("width", Offset(place.right + gap, 0f)))
    add(MaskHandle("feather", Offset(0f, place.bottom + gap + place.feather / 100f * featherReach)))
    if (s in 1..5) {
        add(MaskHandle("turnScale", Offset(place.right + gap * 0.65f, place.bottom + gap * 0.65f)))
    } else if (s == 0) {
        add(MaskHandle("turnScale", Offset(min(place.bw * 0.32f, 96f), place.bottom)))
    }
    if (s == 3) {
        val k = gap * 0.7f + place.roundPct / 100f * roundReach
        add(MaskHandle("round", Offset(-place.hw - k, -place.hh - k)))
    }
}

private fun deleteButtonCenter(place: MaskPlace, w: Float, h: Float, pad: Float, ev: EvaluatedMask): Offset {
    val raw = if (place.shape == 6) {
        val pts = ev.points
        if (pts != null && pts.length() > 0) {
            var maxX = -place.bw * 0.3f
            var minY = place.bh * 0.3f
            for (i in 0 until pts.length()) {
                val o = pts.optJSONObject(i) ?: continue
                val lx = ((o.optDouble("x", 0.5) - 0.5) * place.bw).toFloat()
                val ly = ((o.optDouble("y", 0.5) - 0.5) * place.bh).toFloat()
                if (lx > maxX) maxX = lx
                if (ly < minY) minY = ly
            }
            place.screen(Offset(maxX + pad * 0.7f, minY - pad * 0.7f))
        } else {
            Offset(w - pad, pad)
        }
    } else if (place.shape == 0) {
        place.screen(Offset(min(place.bw * 0.34f, 110f), place.bottom - pad))
    } else {
        place.screen(Offset(place.right + pad * 0.7f, -(place.top + pad * 0.7f)))
    }
    return Offset(
        raw.x.coerceIn(pad, (w - pad).coerceAtLeast(pad)),
        raw.y.coerceIn(pad, (h - pad).coerceAtLeast(pad)),
    )
}

/**
 * Interactive mask canvas overlay: supports shapes 0..5 (drag, pinch/turn, edge resize, feather,
 * corner roundness, turn-scale handle, delete X) and shape 6 (custom cubic Bezier pen path).
 */
@Composable
fun MaskSurface(vm: EditorViewModel, modifier: Modifier) {
    val clip = vm.selectedClip ?: return
    val session = vm.session
    val revision = vm.timeline?.revision ?: 0UL
    val playhead = vm.playhead
    val playing = vm.playing
    val isLayerClip = vm.selectedRow == RowKind.FILTER || vm.selectedRow == RowKind.EFFECT
    val touchSlop = LocalViewConfiguration.current.touchSlop

    val box by produceState<ClipBox?>(null, session, revision, playhead, playing, clip.id, isLayerClip) {
        val s = session
        if (s == null || playing) {
            value = null
            return@produceState
        }
        value = if (isLayerClip) {
            ClipBox(clip.id, 0.5, 0.5, 1.0, 1.0, 0.0, 1.0, 0.0, 0.0)
        } else {
            withContext(Threads.commands) { runCatching { s.clipBoxes(playhead) }.getOrDefault(emptyList()) }
                .firstOrNull { it.clipId == clip.id }
        }
    }
    SideEffect { box?.let { MaskView.box = it } }

    val saved = remember(clip.json) { maskParams(vm, clip.id) }
    val evaluatedSaved by produceState<EvaluatedMask?>(null, session, revision, playhead, clip.json, box) {
        val s = session
        val b = box
        if (s == null || b == null || saved == null) {
            value = null
            return@produceState
        }
        value = withContext(Threads.commands) {
            runCatching { s.evaluateMaskForClip(clip.id, playhead, b.width, b.height, b.rotation) }.getOrNull()
        }
    }

    var liveEv by remember { mutableStateOf<EvaluatedMask?>(null) }
    val latestBox by rememberUpdatedState(box)
    val latestSaved by rememberUpdatedState(saved)
    val latestEval by rememberUpdatedState(evaluatedSaved)

    val upDown = rememberVectorPainter(LucideIcons.MoveVertical)
    val across = rememberVectorPainter(LucideIcons.MoveHorizontal)
    val soften = rememberVectorPainter(LucideIcons.ChevronsDown)
    val turnIcon = rememberVectorPainter(LucideIcons.RotateCwSquare)
    val deleteIcon = rememberVectorPainter(LucideIcons.X)

    Canvas(
        modifier.pointerInput(clip.id, session) {
            val gap = 22.dp.toPx()
            val featherReach = FEATHER_REACH.toPx()
            val roundReach = 36.dp.toPx()
            val delPad = 24.dp.toPx()
            val ptHit = 22.dp.toPx()

            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val b = latestBox ?: return@awaitEachGesture
                val startRaw = latestSaved ?: return@awaitEachGesture
                val startEv = latestEval ?: MaskEngine.evaluateMask(startRaw, vm.clipJson(clip.id), 0.0, null, 0.0)
                val w = size.width.toFloat().coerceAtLeast(1f)
                val h = size.height.toFloat().coerceAtLeast(1f)
                val first = MaskPlace(b, w, h, startEv)

                // Circular X delete button check
                val delCenter = deleteButtonCenter(first, w, h, delPad, startEv)
                if ((delCenter - down.position).getDistance() <= 22.dp.toPx()) {
                    down.consume()
                    var stayed = true
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.first()
                        if ((c.position - down.position).getDistance() > touchSlop * 2) stayed = false
                        if (!c.pressed) break
                    }
                    if (stayed) {
                        setMask(vm, clip.id, null, null)
                    }
                    return@awaitEachGesture
                }

                // Custom Bezier pen mode (shape == 6)
                if (startEv.shape == 6) {
                    down.consume()
                    val pts = JSONArray(startRaw.optJSONArray("points")?.toString() ?: "[]")
                    val closed = startRaw.optBoolean("closed", false)
                    val selIdx = MaskView.selectedPenPoint.coerceIn(0, (pts.length() - 1).coerceAtLeast(0))

                    fun ptScreen(nx: Double, ny: Double): Offset =
                        first.screen(Offset(((nx - 0.5) * first.bw).toFloat(), ((ny - 0.5) * first.bh).toFloat()))

                    fun screenToNorm(pos: Offset): Pair<Double, Double> {
                        val l = first.local(pos)
                        val nx = (l.x / first.bw + 0.5).toDouble().coerceIn(0.02, 0.98)
                        val ny = (l.y / first.bh + 0.5).toDouble().coerceIn(0.02, 0.98)
                        return nx to ny
                    }

                    // 1. Check tangent handles of currently selected point
                    var grabTangent: String? = null
                    if (selIdx in 0 until pts.length()) {
                        val o = pts.getJSONObject(selIdx)
                        val c1p = ptScreen(o.optDouble("c1x", o.optDouble("x")), o.optDouble("c1y", o.optDouble("y")))
                        val c2p = ptScreen(o.optDouble("c2x", o.optDouble("x")), o.optDouble("c2y", o.optDouble("y")))
                        val c1d = (c1p - down.position).getDistance()
                        val c2d = (c2p - down.position).getDistance()
                        val px = ptScreen(o.optDouble("x"), o.optDouble("y"))
                        if (c1d <= ptHit && (c1p - px).getDistance() > 4f) grabTangent = "c1"
                        else if (c2d <= ptHit && (c2p - px).getDistance() > 4f) grabTangent = "c2"
                    }

                    // 2. Check vertices
                    var grabVert = -1
                    if (grabTangent == null) {
                        var bestDist = ptHit
                        for (i in 0 until pts.length()) {
                            val o = pts.optJSONObject(i) ?: continue
                            val d = (ptScreen(o.optDouble("x"), o.optDouble("y")) - down.position).getDistance()
                            if (d < bestDist) {
                                bestDist = d
                                grabVert = i
                            }
                        }
                    }

                    if (grabTangent != null || grabVert >= 0) {
                        if (grabVert >= 0) MaskView.selectedPenPoint = grabVert
                        var movedPt = false
                        val vertIdx = if (grabVert >= 0) grabVert else selIdx
                        val origObj = JSONObject(pts.getJSONObject(vertIdx).toString())
                        while (true) {
                            val e = awaitPointerEvent()
                            val c = e.changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
                            if ((c.position - down.position).getDistance() > touchSlop * 0.5f) movedPt = true
                            val (nx, ny) = screenToNorm(c.position)
                            val obj = pts.getJSONObject(vertIdx)
                            if (grabTangent != null) {
                                obj.put("${grabTangent}x", nx).put("${grabTangent}y", ny)
                            } else {
                                val dx = nx - origObj.optDouble("x")
                                val dy = ny - origObj.optDouble("y")
                                obj.put("x", nx).put("y", ny)
                                obj.put("c1x", origObj.optDouble("c1x", origObj.optDouble("x")) + dx)
                                obj.put("c1y", origObj.optDouble("c1y", origObj.optDouble("y")) + dy)
                                obj.put("c2x", origObj.optDouble("c2x", origObj.optDouble("x")) + dx)
                                obj.put("c2y", origObj.optDouble("c2y", origObj.optDouble("y")) + dy)
                            }
                            liveEv = startEv.copy(points = JSONArray(pts.toString()))
                            setMask(vm, clip.id, "mask-pen") {
                                put("points", JSONArray(pts.toString()))
                            }
                            c.consume()
                        }
                        if (!movedPt && grabVert == 0 && !closed && pts.length() >= 3) {
                            setMask(vm, clip.id, null) { put("closed", true) }
                        }
                        liveEv = null
                        vm.endGesture()
                        return@awaitEachGesture
                    }

                    // 3. Multi-touch pan/rotate or tap to add vertex
                    var multi = false
                    var movedPan = false
                    val baseEv = startEv
                    var curX = baseEv.xPct
                    var curY = baseEv.yPct
                    var curRot = baseEv.rotDeg
                    while (true) {
                        val e = awaitPointerEvent()
                        val pressed = e.changes.count { it.pressed }
                        if (pressed == 0) break
                        if (pressed >= 2) {
                            multi = true
                            val pan = rotVec(e.calculatePan(), -first.turn)
                            curX = (curX + pan.x / first.bw * 100.0).coerceIn(-50.0, 150.0)
                            curY = (curY + pan.y / first.bh * 100.0).coerceIn(-50.0, 150.0)
                            val turn = e.calculateRotation()
                            if (turn != 0f) curRot = normaliseDeg(curRot + turn)
                            val nextMap = mapOf("x" to curX, "y" to curY, "rotation" to curRot)
                            liveEv = baseEv.copy(xPct = curX, yPct = curY, rotDeg = curRot)
                            applyMaskValues(vm, clip, "mask-pen-move", nextMap)
                            movedPan = true
                        } else if ((e.changes.first().position - down.position).getDistance() > touchSlop * 2) {
                            movedPan = true
                        }
                        e.changes.forEach { it.consume() }
                    }
                    if (!multi && !movedPan && !closed) {
                        val (nx, ny) = screenToNorm(down.position)
                        val ptObj = JSONObject()
                            .put("x", nx).put("y", ny)
                            .put("c1x", nx).put("c1y", ny)
                            .put("c2x", nx).put("c2y", ny)
                        pts.put(ptObj)
                        MaskView.selectedPenPoint = pts.length() - 1
                        setMask(vm, clip.id, null) {
                            put("points", pts)
                        }
                    } else if (multi || movedPan) {
                        liveEv = null
                        vm.endGesture()
                    }
                    return@awaitEachGesture
                }

                // Standard shapes 0..5 handles
                val grab = buildHandles(first, gap, featherReach, roundReach)
                    .map { it to (first.screen(it.at) - down.position).getDistance() }
                    .filter { it.second < 28.dp.toPx() }
                    .minByOrNull { it.second }?.first?.kind
                down.consume()

                var curEv = startEv
                val baseW = startEv.widthPct
                val baseH = startEv.heightPct
                val baseRot = startEv.rotDeg
                val turnStartLocal = if (grab == "turnScale") first.local(down.position) else Offset.Zero
                val turnReach0 = turnStartLocal.getDistance().coerceAtLeast(10f)
                val turnAngle0 = atan2(turnStartLocal.y, turnStartLocal.x)

                while (true) {
                    val e = awaitPointerEvent()
                    if (e.changes.none { it.pressed }) break
                    val place = MaskPlace(b, w, h, curEv)
                    val updates = linkedMapOf<String, Double>()
                    if (grab == null) {
                        val pan = rotVec(e.calculatePan(), -place.turn)
                        val nx = (curEv.xPct + pan.x / place.bw * 100.0).coerceIn(-50.0, 150.0)
                        val ny = (curEv.yPct + pan.y / place.bh * 100.0).coerceIn(-50.0, 150.0)
                        updates["x"] = nx
                        updates["y"] = ny
                        val zoom = e.calculateZoom()
                        if (zoom != 1f && place.shape != 0) {
                            val nw = (curEv.widthPct * zoom).coerceIn(1.0, 250.0)
                            val nh = (curEv.heightPct * zoom).coerceIn(1.0, 250.0)
                            updates["width"] = nw
                            updates["height"] = nh
                        }
                        val turned = e.calculateRotation()
                        if (turned != 0f) {
                            updates["rotation"] = normaliseDeg(curEv.rotDeg + turned)
                        }
                    } else {
                        val finger = e.changes.firstOrNull { it.id == down.id } ?: break
                        when (grab) {
                            "turnScale" -> {
                                val vec = first.local(finger.position)
                                val dAngle = Math.toDegrees((atan2(vec.y, vec.x) - turnAngle0).toDouble())
                                updates["rotation"] = normaliseDeg(baseRot + dAngle)
                                if (place.shape != 0) {
                                    val k = (vec.getDistance() / turnReach0).toDouble().coerceIn(0.15, 6.0)
                                    updates["width"] = (baseW * k).coerceIn(1.0, 250.0)
                                    updates["height"] = (baseH * k).coerceIn(1.0, 250.0)
                                }
                            }
                            else -> {
                                val q = place.local(finger.position)
                                val uniform = place.shape == 4 || place.shape == 5
                                fun stretch(key: String, extent: Float, wanted: Float, whole: Float) {
                                    val want = wanted.coerceAtLeast(2f)
                                    if (uniform) {
                                        val f = (want / extent.coerceAtLeast(1f)).toDouble()
                                        updates["width"] = (curEv.widthPct * f).coerceIn(1.0, 250.0)
                                        updates["height"] = (curEv.heightPct * f).coerceIn(1.0, 250.0)
                                    } else {
                                        updates[key] = (want / whole * 200.0).coerceIn(1.0, 250.0)
                                    }
                                }
                                when (grab) {
                                    "height" -> stretch("height", place.top, -q.y - gap, place.bh)
                                    "width" -> stretch("width", place.right, q.x - gap, place.bw)
                                    "feather" -> updates["feather"] =
                                        ((q.y - place.bottom - gap) / featherReach * 100.0).coerceIn(0.0, 100.0)
                                    "round" -> {
                                        val k = ((-q.x - place.hw) + (-q.y - place.hh)) / 2f
                                        updates["round"] = ((k - gap * 0.7f) / roundReach * 100.0).coerceIn(0.0, 100.0)
                                    }
                                }
                            }
                        }
                    }

                    curEv = curEv.copy(
                        xPct = updates["x"] ?: curEv.xPct,
                        yPct = updates["y"] ?: curEv.yPct,
                        widthPct = updates["width"] ?: curEv.widthPct,
                        heightPct = updates["height"] ?: curEv.heightPct,
                        rotDeg = updates["rotation"] ?: curEv.rotDeg,
                        feather = updates["feather"] ?: curEv.feather,
                        round = updates["round"] ?: curEv.round,
                    )
                    liveEv = curEv
                    applyMaskValues(vm, clip, "mask-" + (grab ?: "move"), updates)
                    e.changes.forEach { it.consume() }
                }
                liveEv = null
                vm.endGesture()
            }
        },
    ) {
        val b = box ?: return@Canvas
        val ev = liveEv ?: evaluatedSaved ?: saved?.let { MaskEngine.evaluateMask(it, null, 0.0, null, 0.0) } ?: return@Canvas
        val place = MaskPlace(b, size.width, size.height, ev)
        val stroke = 1.6.dp.toPx()

        clipRect {
            when (place.shape) {
                0 -> {
                    val reach = hypot(size.width.toDouble(), size.height.toDouble()).toFloat()
                    drawLine(
                        MASK_OUTLINE,
                        place.screen(Offset(-reach, place.expPx)),
                        place.screen(Offset(reach, place.expPx)),
                        stroke,
                    )
                }
                1 -> {
                    val reach = hypot(size.width.toDouble(), size.height.toDouble()).toFloat()
                    drawLine(MASK_OUTLINE, place.screen(Offset(-reach, -place.hh)), place.screen(Offset(reach, -place.hh)), stroke)
                    drawLine(MASK_OUTLINE, place.screen(Offset(-reach, place.hh)), place.screen(Offset(reach, place.hh)), stroke)
                }
                6 -> {
                    val rawPath = MaskEngine.buildLocalMaskPath(ev, place.bw, place.bh, applyExpansion = false)
                    val mat = Matrix().apply {
                        postRotate(place.degrees)
                        postTranslate(place.m.x, place.m.y)
                        postRotate(b.rotation.toFloat())
                        postTranslate(place.centre.x, place.centre.y)
                    }
                    rawPath.transform(mat)
                    val composePath = rawPath.asComposePath()
                    val eff = if (!ev.closed) PathEffect.dashPathEffect(floatArrayOf(12f, 8f)) else null
                    drawPath(composePath, MASK_OUTLINE, style = Stroke(stroke, pathEffect = eff))

                    val pts = ev.points
                    val count = pts?.length() ?: 0
                    val selIdx = MaskView.selectedPenPoint.coerceIn(0, (count - 1).coerceAtLeast(0))
                    for (i in 0 until count) {
                        val o = pts?.optJSONObject(i) ?: continue
                        val pScr = place.screen(Offset(((o.optDouble("x") - 0.5) * place.bw).toFloat(), ((o.optDouble("y") - 0.5) * place.bh).toFloat()))
                        if (i == selIdx) {
                            val c1x = o.optDouble("c1x", o.optDouble("x"))
                            val c1y = o.optDouble("c1y", o.optDouble("y"))
                            val c2x = o.optDouble("c2x", o.optDouble("x"))
                            val c2y = o.optDouble("c2y", o.optDouble("y"))
                            val c1Scr = place.screen(Offset(((c1x - 0.5) * place.bw).toFloat(), ((c1y - 0.5) * place.bh).toFloat()))
                            val c2Scr = place.screen(Offset(((c2x - 0.5) * place.bw).toFloat(), ((c2y - 0.5) * place.bh).toFloat()))
                            if ((c1Scr - pScr).getDistance() > 3f) {
                                drawLine(Palette.Accent.copy(alpha = 0.7f), pScr, c1Scr, 1.3.dp.toPx())
                                drawCircle(Palette.Accent, 5.dp.toPx(), c1Scr)
                            }
                            if ((c2Scr - pScr).getDistance() > 3f) {
                                drawLine(Palette.Accent.copy(alpha = 0.7f), pScr, c2Scr, 1.3.dp.toPx())
                                drawCircle(Palette.Accent, 5.dp.toPx(), c2Scr)
                            }
                        }
                        val rad = if (i == selIdx) 7.dp.toPx() else 5.5.dp.toPx()
                        drawCircle(if (i == selIdx) Palette.Accent else Color.White, rad, pScr)
                        drawCircle(Color(0xFF161616), rad - 2.dp.toPx(), pScr)
                    }
                }
                else -> {
                    val rawPath = MaskEngine.buildLocalMaskPath(ev, place.bw, place.bh, applyExpansion = true)
                    val mat = Matrix().apply {
                        postRotate(place.degrees)
                        postTranslate(place.m.x, place.m.y)
                        postRotate(b.rotation.toFloat())
                        postTranslate(place.centre.x, place.centre.y)
                    }
                    rawPath.transform(mat)
                    drawPath(rawPath.asComposePath(), MASK_OUTLINE, style = Stroke(stroke))
                }
            }
        }

        val gap = 22.dp.toPx()
        val turnDegrees = place.degrees + b.rotation.toFloat()
        for (hd in buildHandles(place, gap, FEATHER_REACH.toPx(), 36.dp.toPx())) {
            val at = place.screen(hd.at)
            drawCircle(Color.White, 12.dp.toPx(), at)
            when (hd.kind) {
                "round" -> rotate(turnDegrees, at) { cornerMark(at) }
                else -> {
                    val painter = when (hd.kind) {
                        "height" -> upDown
                        "width" -> across
                        "turnScale" -> turnIcon
                        else -> soften
                    }
                    val icon = 14.dp.toPx()
                    rotate(turnDegrees, at) {
                        translate(at.x - icon / 2, at.y - icon / 2) {
                            with(painter) { draw(Size(icon, icon), colorFilter = ColorFilter.tint(Color(0xFF161616))) }
                        }
                    }
                }
            }
        }

        // Floating circular X delete button
        val delPos = deleteButtonCenter(place, size.width, size.height, 24.dp.toPx(), ev)
        val delR = 12.5.dp.toPx()
        val delIcon = 14.dp.toPx()
        drawCircle(Color(0xFF161616), delR, delPos)
        drawCircle(Color(0x66FFFFFF), delR, delPos, style = Stroke(1.dp.toPx()))
        translate(delPos.x - delIcon / 2, delPos.y - delIcon / 2) {
            with(deleteIcon) { draw(Size(delIcon, delIcon), colorFilter = ColorFilter.tint(Color.White)) }
        }
    }
}

private fun DrawScope.cornerMark(at: Offset) {
    val r = 5.dp.toPx()
    val p = Path().apply {
        moveTo(at.x - r, at.y + r)
        lineTo(at.x - r, at.y)
        quadraticTo(at.x - r, at.y - r, at.x, at.y - r)
        lineTo(at.x + r, at.y - r)
    }
    drawPath(p, Color(0xFF161616), style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round))
}
