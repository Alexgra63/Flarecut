package io.github.artcraftandroid.capcraft.ui.editor.panels

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.core.ClipView
import io.github.artcraftandroid.capcraft.core.EvaluatedMask
import io.github.artcraftandroid.capcraft.core.MaskEngine
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults
import io.github.artcraftandroid.capcraft.ui.glass.GlassSurface
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val MASK = "concat.mask"

private class MaskShape(val name: String, val id: Int)

private val SHAPES = listOf(
    MaskShape("Horizontal", 0),
    MaskShape("Mirror", 1),
    MaskShape("Circle", 2),
    MaskShape("Rectangle", 3),
    MaskShape("Heart", 4),
    MaskShape("Stars", 5),
    MaskShape("Custom", 6),
)

internal fun maskParams(vm: EditorViewModel, clipId: String): JSONObject? {
    val chain = vm.clipJson(clipId)?.optJSONArray("videoEffects") ?: return null
    for (i in 0 until chain.length()) {
        val link = chain.getJSONObject(i)
        if (MaskEngine.isMaskEffectId(link.optString("id"))) return link.optJSONObject("params") ?: JSONObject()
    }
    return null
}

internal fun setMask(vm: EditorViewModel, clipId: String, gesture: String?, change: (JSONObject.() -> Unit)?) {
    val chain = vm.clipJson(clipId)?.optJSONArray("videoEffects") ?: JSONArray()
    val next = JSONArray()
    var placed = false
    fun link(from: JSONObject?): JSONObject {
        val l = from ?: JSONObject().put("id", MASK)
        val p = l.optJSONObject("params") ?: JSONObject()
        change?.invoke(p)
        return l.put("params", p)
    }
    for (i in 0 until chain.length()) {
        val l = chain.getJSONObject(i)
        if (!MaskEngine.isMaskEffectId(l.optString("id"))) {
            next.put(l)
        } else if (change != null) {
            next.put(link(l))
            placed = true
        }
    }
    if (change != null && !placed) next.put(link(null))
    vm.patch(clipId, JSONObject().put("videoEffects", next), gesture)
}

/** Updates mask values directly or via `mask.*` keyframes when the clip already has mask keyframes. */
internal fun applyMaskValues(vm: EditorViewModel, clip: ClipView, gesture: String?, values: Map<String, Double>) {
    if (values.isEmpty()) return
    val clipJson = vm.clipJson(clip.id)
    if (MaskEngine.hasMaskKeyframes(clipJson)) {
        val at = ((vm.playhead - clip.startUs).toDouble() / clip.durationUs.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        val batch = JSONArray()
        for ((k, v) in values) {
            batch.put(
                JSONObject()
                    .put("op", "setClipKey")
                    .put("clipId", clip.id)
                    .put("property", "mask.$k")
                    .put("at", at)
                    .put("value", v),
            )
        }
        vm.command(JSONObject().put("op", "batch").put("commands", batch), gesture = gesture)
    } else {
        setMask(vm, clip.id, gesture) {
            for ((k, v) in values) put(k, v)
        }
    }
}

private fun pictureAspect(vm: EditorViewModel): Double {
    val t = vm.timeline ?: return 1.0
    val frame = t.width.toDouble() / t.height.toDouble().coerceAtLeast(1.0)
    val b = MaskView.box ?: return frame
    return b.width / b.height.coerceAtLeast(1e-6) * frame
}

private fun JSONObject.centred(aspect: Double) {
    put("x", 50.0)
    put("y", 50.0)
    put("width", 50.0)
    put("height", (50.0 * aspect).coerceIn(1.0, 200.0))
    put("rotation", 0.0)
    put("feather", 0.0)
    put("expansion", 0.0)
    put("opacity", 100.0)
    put("round", 0.0)
}

/**
 * Mask panel: shapes 0..6 (including Custom Bezier pen), Invert, keyframing, Adjust sheet
 * (Position, Size, Rotate, Feather, Expand, Opacity, Round, Track, Path).
 */
@Composable
fun MaskPanel(vm: EditorViewModel) {
    val clip = vm.selectedClip ?: run { vm.panel = null; return }
    val clipJson = remember(clip.json) { vm.clipJson(clip.id) }
    val params = remember(clipJson) { maskParams(vm, clip.id) }
    val shape = params?.optDouble("shape", 2.0)?.roundToInt() ?: -1
    var adjusting by remember(clip.id) { mutableStateOf(false) }

    val atFrac = ((vm.playhead - clip.startUs).toDouble() / clip.durationUs.coerceAtLeast(1)).coerceIn(0.0, 1.0)
    val hasKeyHere = remember(clipJson, vm.playhead) { MaskEngine.hasMaskKeyframeAt(clipJson, atFrac) }
    val insideClip = vm.playhead >= clip.startUs && vm.playhead <= clip.startUs + clip.durationUs

    if (adjusting && params != null) {
        MaskAdjust(vm, clip, shape, params, onClose = { adjusting = false })
        return
    }
    val inverted = (params?.optDouble("invert", 0.0) ?: 0.0) > 0.5
    fun pick(id: Int) = setMask(vm, clip.id, null) {
        if (!has("x")) centred(pictureAspect(vm))
        if (id == 6 && !has("points")) {
            put("points", JSONArray())
            put("closed", false)
            MaskView.selectedPenPoint = 0
        }
        put("shape", id)
    }

    val panelH = if (shape == 6) 214.dp else 168.dp
    PanelFrame(
        title = "Mask",
        vm = vm,
        height = panelH,
        left = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val tint = if (inverted) Palette.Accent else Palette.DockText
                Row(
                    Modifier
                        .clickable {
                            if (params == null) {
                                vm.message = "Choose a shape first"
                            } else {
                                setMask(vm, clip.id, null) { put("invert", if (inverted) 0 else 1) }
                            }
                        }
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph(LucideIcons.FlipHorizontal2, tint, size = 18.dp)
                    Spacer(Modifier.width(5.dp))
                    Text("Invert", style = Type.Body.copy(color = tint, fontSize = 14.sp))
                }
                if (params != null) {
                    Spacer(Modifier.width(6.dp))
                    Box(
                        Modifier
                            .size(34.dp)
                            .clickable(enabled = insideClip) {
                                vm.stop()
                                vm.edit { toggleMaskKeyframe(clip.id, vm.playhead) }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(
                            if (hasKeyHere) LucideIcons.DiamondMinus else LucideIcons.DiamondPlus,
                            if (!insideClip) Palette.Disabled else if (hasKeyHere) Palette.Accent else Palette.DockText,
                            size = 20.dp,
                            description = if (hasKeyHere) "Remove mask keyframe" else "Add mask keyframe",
                        )
                    }
                }
            }
        },
    ) {
        Row(
            Modifier.fillMaxWidth().weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MaskTile("None", shape < 0, adjust = false, onClick = { setMask(vm, clip.id, null, null) }) {
                Glyph(LucideIcons.Ban, Palette.DockText, size = 24.dp)
            }
            SHAPES.forEach { s ->
                val chosen = shape == s.id
                MaskTile(s.name, chosen, adjust = chosen, onClick = { if (chosen) adjusting = true else pick(s.id) }) {
                    MaskGlyph(s.id)
                }
            }
        }
        if (shape == 6 && params != null) {
            CustomPenBar(vm, clip.id, params)
        }
    }
}

@Composable
private fun CustomPenBar(vm: EditorViewModel, clipId: String, params: JSONObject) {
    val pts = params.optJSONArray("points") ?: JSONArray()
    val closed = params.optBoolean("closed", false)
    val count = pts.length()
    val sel = MaskView.selectedPenPoint.coerceIn(0, (count - 1).coerceAtLeast(0))

    fun mutatePoints(action: (JSONArray) -> Unit) {
        val next = JSONArray(pts.toString())
        action(next)
        setMask(vm, clipId, null) { put("points", next) }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PenActionPill(if (closed) "Open" else "Close path", enabled = count >= 3) {
            setMask(vm, clipId, null) { put("closed", !closed) }
        }
        PenActionPill("Curve", enabled = count >= 1) {
            mutatePoints { arr ->
                val o = arr.optJSONObject(sel) ?: return@mutatePoints
                val x = o.optDouble("x")
                val y = o.optDouble("y")
                val c1x = o.optDouble("c1x", x)
                val c1y = o.optDouble("c1y", y)
                val hasCurve = hypot(c1x - x, c1y - y) > 0.015
                if (hasCurve) {
                    o.put("c1x", x).put("c1y", y).put("c2x", x).put("c2y", y)
                } else {
                    val prev = arr.optJSONObject((sel - 1 + arr.length()) % arr.length()) ?: o
                    val next = arr.optJSONObject((sel + 1) % arr.length()) ?: o
                    var tx = next.optDouble("x") - prev.optDouble("x")
                    var ty = next.optDouble("y") - prev.optDouble("y")
                    val len = hypot(tx, ty).coerceAtLeast(1e-4)
                    tx /= len; ty /= len
                    val arm = 0.08
                    o.put("c1x", (x - tx * arm).coerceIn(0.0, 1.0))
                    o.put("c1y", (y - ty * arm).coerceIn(0.0, 1.0))
                    o.put("c2x", (x + tx * arm).coerceIn(0.0, 1.0))
                    o.put("c2y", (y + ty * arm).coerceIn(0.0, 1.0))
                }
            }
        }
        PenActionPill("Undo pt", enabled = count > 0) {
            mutatePoints { arr ->
                if (arr.length() > 0) arr.remove(arr.length() - 1)
                MaskView.selectedPenPoint = (arr.length() - 1).coerceAtLeast(0)
            }
            if (count <= 3 && closed) setMask(vm, clipId, null) { put("closed", false) }
        }
        PenActionPill("Clear", enabled = count > 0) {
            setMask(vm, clipId, null) {
                put("points", JSONArray())
                put("closed", false)
            }
            MaskView.selectedPenPoint = 0
        }
    }
}

@Composable
private fun PenActionPill(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (enabled) Color(0xFF2B2B2B) else Color(0xFF1F1F1F))
            .border(1.dp, if (enabled) Color(0xFF474747) else Color(0xFF2C2C2C), RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = Type.Small.copy(color = if (enabled) Palette.Text else Palette.Disabled, fontSize = 11.sp),
            maxLines = 1,
        )
    }
}

@Composable
private fun MaskTile(label: String, selected: Boolean, adjust: Boolean, onClick: () -> Unit, glyph: @Composable () -> Unit) {
    Column(Modifier.width(74.dp).clickable(onClick = onClick).padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(58.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF3A3A3A))
                .then(if (selected) Modifier.border(2.dp, Color.White, RoundedCornerShape(10.dp)) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (adjust) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Glyph(LucideIcons.SlidersHorizontal, Color.White, size = 20.dp)
                    Spacer(Modifier.height(2.dp))
                    Text("Adjust", style = Type.Tiny.copy(color = Color.White, fontWeight = FontWeight.SemiBold))
                }
            } else {
                glyph()
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(label, style = Type.Tiny.copy(color = if (selected) Palette.Text else Palette.TextSecondary), maxLines = 1)
    }
}

@Composable
private fun MaskGlyph(shape: Int) {
    Canvas(Modifier.size(30.dp)) {
        val w = size.width
        val h = size.height
        val line = 1.5.dp.toPx()
        val c = Color(0xFFE6E6E6)
        val shade = Color(0x55FFFFFF)
        val corner = CornerRadius(3.dp.toPx())
        drawRoundRect(c, Offset(line / 2, line / 2), Size(w - line, h - line), corner, style = Stroke(line))
        when (shape) {
            0 -> {
                drawRect(shade, Offset(line, line), Size(w - 2 * line, h / 2 - line))
                drawLine(c, Offset(0f, h / 2), Offset(w, h / 2), line)
            }
            1 -> {
                drawRect(shade, Offset(line, h * 0.3f), Size(w - 2 * line, h * 0.4f))
                drawLine(c, Offset(0f, h * 0.3f), Offset(w, h * 0.3f), line)
                drawLine(c, Offset(0f, h * 0.7f), Offset(w, h * 0.7f), line)
            }
            2 -> drawCircle(c, w * 0.24f, style = Stroke(line))
            3 -> drawRect(c, Offset(w * 0.27f, h * 0.27f), Size(w * 0.46f, h * 0.46f), style = Stroke(line))
            4 -> {
                val p = Path()
                val s = w * 0.52f
                val r = (kotlin.math.sqrt(2.0) / 4.0).toFloat()
                fun pt(ux: Float, uy: Float) = Offset(w / 2f + ux * s, h / 2f + (0.5f - uy) * s)
                p.moveTo(pt(0f, 0f).x, pt(0f, 0f).y)
                for (k in 0..24) {
                    val a = Math.toRadians(-45.0 + k * 7.5).toFloat()
                    val q = pt(0.25f + r * cos(a), 0.75f + r * sin(a))
                    p.lineTo(q.x, q.y)
                }
                for (k in 0..24) {
                    val a = Math.toRadians(45.0 + k * 7.5).toFloat()
                    val q = pt(-0.25f + r * cos(a), 0.75f + r * sin(a))
                    p.lineTo(q.x, q.y)
                }
                p.close()
                drawPath(p, c, style = Stroke(line))
            }
            5 -> {
                val outer = w * 0.27f
                val inner = outer * 0.44f
                val p = Path()
                for (i in 0 until 10) {
                    val rad = if (i % 2 == 0) outer else inner
                    val a = -Math.PI / 2.0 + i * Math.PI / 5.0
                    val px = w / 2f + (cos(a) * rad).toFloat()
                    val py = h / 2f + (sin(a) * rad).toFloat()
                    if (i == 0) p.moveTo(px, py) else p.lineTo(px, py)
                }
                p.close()
                drawPath(p, c, style = Stroke(line))
            }
            6 -> {
                val p = Path().apply {
                    moveTo(w * 0.25f, h * 0.68f)
                    cubicTo(w * 0.2f, h * 0.25f, w * 0.65f, h * 0.2f, w * 0.76f, h * 0.48f)
                    lineTo(w * 0.58f, h * 0.76f)
                    close()
                }
                drawPath(p, c, style = Stroke(line))
                drawCircle(Palette.Accent, 2.dp.toPx(), Offset(w * 0.25f, h * 0.68f))
                drawCircle(Palette.Accent, 2.dp.toPx(), Offset(w * 0.76f, h * 0.48f))
                drawCircle(Palette.Accent, 2.dp.toPx(), Offset(w * 0.58f, h * 0.76f))
            }
        }
    }
}

// ── Adjust ──

@Composable
private fun MaskAdjust(
    vm: EditorViewModel,
    clip: ClipView,
    shape: Int,
    params: JSONObject,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val tabs = when (shape) {
        0 -> listOf("Position", "Rotate", "Feather", "Expand", "Opacity", "Track")
        3 -> listOf("Position", "Size", "Rotate", "Feather", "Expand", "Opacity", "Round", "Track")
        6 -> listOf("Path", "Position", "Rotate", "Feather", "Expand", "Opacity", "Track")
        else -> listOf("Position", "Size", "Rotate", "Feather", "Expand", "Opacity", "Track")
    }
    var tab by remember { mutableIntStateOf(0) }
    val name = tabs[tab.coerceAtMost(tabs.size - 1)]

    val clipJson = remember(clip.json) { vm.clipJson(clip.id) }
    val revision = vm.timeline?.revision ?: 0UL
    val playhead = vm.playhead
    val evaluated by produceState<EvaluatedMask?>(null, vm.session, revision, playhead, clip.json) {
        val s = vm.session
        val b = MaskView.box
        value = if (s != null) {
            withContext(Threads.commands) {
                runCatching {
                    s.evaluateMaskForClip(clip.id, playhead, b?.width ?: 1.0, b?.height ?: 1.0, b?.rotation ?: 0.0)
                }.getOrNull()
            }
        } else null
    }

    val atFrac = ((playhead - clip.startUs).toDouble() / clip.durationUs.coerceAtLeast(1)).coerceIn(0.0, 1.0)
    val hasKeyHere = remember(clipJson, playhead) { MaskEngine.hasMaskKeyframeAt(clipJson, atFrac) }
    val insideClip = playhead >= clip.startUs && playhead <= clip.startUs + clip.durationUs

    fun send(gesture: String, key: String, value: Double) {
        applyMaskValues(vm, clip, gesture, mapOf(key to value))
    }

    fun num(key: String, default: Double): Float {
        val ev = evaluated
        if (ev != null) {
            return when (key) {
                "x" -> ev.xPct
                "y" -> ev.yPct
                "width" -> ev.widthPct
                "height" -> ev.heightPct
                "rotation" -> ev.rotDeg
                "feather" -> ev.feather
                "expansion" -> ev.expansion
                "opacity" -> ev.opacity
                "round" -> ev.round
                else -> params.optDouble(key, default)
            }.toFloat()
        }
        return params.optDouble(key, default).toFloat()
    }

    GlassSurface(
        shape = GlassDefaults.DockShape,
        modifier = Modifier.fillMaxWidth(),
        darkTheme = true,
        blurRadius = 28.dp,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
        Row(
            Modifier.fillMaxWidth().height(50.dp).padding(start = 6.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                tabs.forEachIndexed { i, t ->
                    Text(
                        t,
                        style = Type.Body.copy(
                            color = if (t == name) Palette.Text else Palette.TextSecondary,
                            fontWeight = if (t == name) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = 14.sp,
                        ),
                        modifier = Modifier.clickable { tab = i }.padding(horizontal = 10.dp, vertical = 12.dp),
                    )
                }
            }
            Box(
                Modifier
                    .size(36.dp)
                    .clickable(enabled = insideClip) {
                        vm.stop()
                        vm.edit { toggleMaskKeyframe(clip.id, vm.playhead) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Glyph(
                    if (hasKeyHere) LucideIcons.DiamondMinus else LucideIcons.DiamondPlus,
                    if (!insideClip) Palette.Disabled else if (hasKeyHere) Palette.Accent else Palette.DockText,
                    size = 20.dp,
                    description = "Mask keyframe",
                )
            }
            Box(Modifier.size(44.dp).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                Glyph(LucideIcons.CircleChevronDown, Palette.DockText, size = 22.dp, description = "Close")
            }
        }
        Column(Modifier.fillMaxWidth().height(114.dp), verticalArrangement = Arrangement.Center) {
            when (name) {
                "Path" -> CustomPenBar(vm, clip.id, params)
                "Position" -> {
                    RulerRow("X axis", num("x", 50.0) - 50f, -50f..50f, { send("mask-x", "x", it + 50.0) }, vm::endGesture)
                    RulerRow("Y axis", 50f - num("y", 50.0), -50f..50f, { send("mask-y", "y", 50.0 - it) }, vm::endGesture)
                }
                "Size" -> {
                    if (shape != 1) RulerRow("X axis", num("width", 60.0), 1f..200f, { send("mask-width", "width", it.toDouble()) }, vm::endGesture)
                    RulerRow("Y axis", num("height", 60.0), 1f..200f, { send("mask-height", "height", it.toDouble()) }, vm::endGesture)
                }
                "Rotate" -> RulerRow(null, num("rotation", 0.0), -180f..180f, { send("mask-rotation", "rotation", it.toDouble()) }, vm::endGesture, unit = "°")
                "Expand" -> {
                    var held by remember(name) { mutableStateOf<Float?>(null) }
                    val v = held ?: num("expansion", 0.0)
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        CapSlider(
                            v,
                            -100f..100f,
                            null,
                            {
                                held = it
                                send("mask-expansion", "expansion", it.toDouble())
                            },
                            {
                                held = null
                                vm.endGesture()
                            },
                            Modifier.weight(1f),
                        )
                        Text(
                            "${if (v.roundToInt() > 0) "+" else ""}${v.roundToInt()}",
                            style = Type.Small.copy(color = Palette.Text),
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(44.dp),
                        )
                    }
                }
                "Opacity" -> {
                    var held by remember(name) { mutableStateOf<Float?>(null) }
                    val v = held ?: num("opacity", 100.0)
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        CapSlider(
                            v,
                            0f..100f,
                            null,
                            {
                                held = it
                                send("mask-opacity", "opacity", it.toDouble())
                            },
                            {
                                held = null
                                vm.endGesture()
                            },
                            Modifier.weight(1f),
                        )
                        Text(
                            "${v.roundToInt()}%",
                            style = Type.Small.copy(color = Palette.Text),
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(44.dp),
                        )
                    }
                }
                "Track" -> {
                    val activeTrackId = params.optString("trackId")
                    val tracksJson = remember(revision) {
                        runCatching { vm.session?.extra("capcraftTracks")?.takeIf { it.isNotBlank() }?.let(::JSONObject) }.getOrNull()
                    }
                    val trackEntries = remember(tracksJson) {
                        buildList {
                            tracksJson?.keys()?.forEach { id ->
                                val o = tracksJson.optJSONObject(id)
                                add(id to (o?.optString("label")?.ifEmpty { id } ?: id))
                            }
                        }
                    }
                    if (trackEntries.isEmpty()) {
                        Text(
                            "No motion tracks yet. Track an object first, then attach this mask to follow it.",
                            style = Type.Small.copy(color = Palette.TextSecondary, textAlign = TextAlign.Center),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                        )
                    } else {
                        Column(
                            Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TrackAttachChip("None", activeTrackId.isEmpty()) {
                                    setMask(vm, clip.id, null) {
                                        remove("trackId")
                                        remove("trackOriginX")
                                        remove("trackOriginY")
                                        remove("trackOriginScale")
                                        remove("trackOriginRot")
                                    }
                                }
                                trackEntries.forEach { (id, label) ->
                                    TrackAttachChip(label, activeTrackId == id) {
                                        val s = vm.session ?: return@TrackAttachChip
                                        val ph = vm.playhead
                                        scope.launch(Threads.commands) {
                                            val ev = s.trackStateAt(id, ph)
                                            launch(Dispatchers.Main) {
                                                setMask(vm, clip.id, null) {
                                                    put("trackId", id)
                                                    if (ev != null) {
                                                        put("trackOriginX", ev.cx.toDouble())
                                                        put("trackOriginY", ev.cy.toDouble())
                                                        put("trackOriginScale", ev.scale.toDouble())
                                                        put("trackOriginRot", ev.rotDeg.toDouble())
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (activeTrackId.isNotEmpty()) {
                                val leg = params.optBoolean("trackFollowScaleRot", false)
                                val fScale = params.optBoolean("trackFollowScale", leg)
                                val fRot = params.optBoolean("trackFollowRot", leg)
                                val axis = params.optString("trackAxisLock", "none")
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TrackAttachChip("Scale", fScale) {
                                        setMask(vm, clip.id, null) { put("trackFollowScale", !fScale) }
                                    }
                                    TrackAttachChip("Rot", fRot) {
                                        setMask(vm, clip.id, null) { put("trackFollowRot", !fRot) }
                                    }
                                    TrackAttachChip("Both", axis == "none") {
                                        setMask(vm, clip.id, null) { put("trackAxisLock", "none") }
                                    }
                                    TrackAttachChip("X", axis == "x") {
                                        setMask(vm, clip.id, null) { put("trackAxisLock", "x") }
                                    }
                                    TrackAttachChip("Y", axis == "y") {
                                        setMask(vm, clip.id, null) { put("trackAxisLock", "y") }
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {
                    val key = if (name == "Round") "round" else "feather"
                    var held by remember(key) { mutableStateOf<Float?>(null) }
                    val v = held ?: num(key, 0.0)
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        CapSlider(v, 0f..100f, null, {
                            held = it
                            send("mask-$key", key, it.toDouble())
                        }, {
                            held = null
                            vm.endGesture()
                        }, Modifier.weight(1f))
                        Text(
                            "${v.roundToInt()}",
                            style = Type.Small.copy(color = Palette.Text),
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(40.dp),
                        )
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.clickable {
                    setMask(vm, clip.id, null) {
                        centred(pictureAspect(vm))
                        remove("trackId")
                        remove("trackOriginX")
                        remove("trackOriginY")
                    }
                }.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Glyph(LucideIcons.RotateCcw, Palette.DockText, size = 18.dp)
                Spacer(Modifier.width(8.dp))
                Text("Reset", style = Type.Body.copy(color = Palette.DockText))
            }
        }
        }
    }
}

@Composable
private fun TrackAttachChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Palette.Accent else Color(0xFF2B2B2B))
            .border(1.dp, if (selected) Palette.Accent else Color(0xFF444444), RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = Type.Small.copy(
                color = if (selected) Palette.OnAccent else Palette.Text,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
        )
    }
}

/** A labelled ruler with its number at the right; the number follows the finger while it moves. */
@Composable
internal fun RulerRow(
    label: String?,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
    unit: String = "",
) {
    var held by remember { mutableStateOf<Float?>(null) }
    val shown = held ?: value
    Row(Modifier.fillMaxWidth().height(46.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (label != null) Text(label, style = Type.Small.copy(color = Palette.Text, fontSize = 13.sp), modifier = Modifier.width(56.dp))
        TickRuler(shown, range, {
            held = it
            onChange(it)
        }, {
            held = null
            onDone()
        }, Modifier.weight(1f))
        Text(
            "${shown.roundToInt()}$unit",
            style = Type.Small.copy(color = Palette.Text, fontSize = 13.sp),
            textAlign = TextAlign.End,
            modifier = Modifier.width(44.dp),
        )
    }
}

@Composable
fun TickRuler(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latest by rememberUpdatedState(value)
    Canvas(
        modifier
            .height(36.dp)
            .pointerInput(range) {
                val gap = 7.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val start = latest
                    var sent = start
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        val v = (start - (c.position.x - down.position.x) / gap).roundToInt().toFloat().coerceIn(range)
                        if (v != sent) {
                            sent = v
                            onChange(v)
                        }
                        c.consume()
                    }
                    onDone()
                }
            },
    ) {
        val gap = 7.dp.toPx()
        val mid = size.width / 2
        val cy = size.height / 2
        drawRect(
            Brush.horizontalGradient(
                0f to Color.Transparent,
                0.12f to Color(0x14FFFFFF),
                0.88f to Color(0x14FFFFFF),
                1f to Color.Transparent,
            ),
        )
        val reach = (mid / gap).toInt() + 1
        val lo = max(ceil(range.start).toInt(), floor(value).toInt() - reach)
        val hi = min(floor(range.endInclusive).toInt(), ceil(value).toInt() + reach)
        for (k in lo..hi) {
            val x = mid + (k - value) * gap
            if (x < 0f || x > size.width) continue
            val fade = 1f - abs(x - mid) / mid * 0.7f
            val major = k % 5 == 0
            val h = if (major) 13.dp.toPx() else 8.dp.toPx()
            drawLine(
                Color.White.copy(alpha = (if (major) 0.85f else 0.4f) * fade),
                Offset(x, cy - h / 2),
                Offset(x, cy + h / 2),
                1.dp.toPx(),
            )
        }
        drawLine(Palette.Accent, Offset(mid, cy - 12.dp.toPx()), Offset(mid, cy + 12.dp.toPx()), 2.dp.toPx(), cap = StrokeCap.Round)
    }
}
