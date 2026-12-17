package io.github.artcraftandroid.capcraft.ui.editor.panels

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.core.ReframeEngine
import io.github.artcraftandroid.capcraft.core.SpeechListener
import io.github.artcraftandroid.capcraft.core.TimelineView
import io.github.artcraftandroid.capcraft.core.cancelStabilize
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.userMessage
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

private val LEVELS = listOf("None", "Minimal", "Medium", "Strong")

/**
 * Optical-flow stabilization panel: Low/Medium/Strong smoothing, Crop vs Keep-borders edge mode,
 * Before/After comparison toggle, Reset, and live progress/cancel.
 */
@Composable
fun StabilizePanel(vm: EditorViewModel) {
    val clip = vm.selectedClip ?: run { vm.panel = null; return }
    val scope = rememberCoroutineScope()
    var progress by remember { mutableStateOf<Float?>(null) }
    val clipJson = remember(clip.json) { vm.clipJson(clip.id) }
    val stab = remember(clipJson) { clipJson?.optJSONObject("stabilize") }
    val level = stab?.optInt("level", 0) ?: 0
    val bypass = stab?.optBoolean("bypass", false) ?: false
    var pendingMode by remember(clip.id) { mutableStateOf(stab?.optString("mode")?.ifEmpty { "crop" } ?: "crop") }
    val mode = if (level > 0) (stab?.optString("mode")?.ifEmpty { "crop" } ?: pendingMode) else pendingMode

    DisposableEffect(Unit) {
        onDispose { if (progress != null) runCatching { cancelStabilize() } }
    }

    val listener = remember {
        object : SpeechListener {
            override fun onProgress(fraction: Float, stage: String) {
                scope.launch(Dispatchers.Main) { progress = fraction }
            }

            override fun onDone(result: TimelineView?) {
                scope.launch(Dispatchers.Main) {
                    progress = null
                    result?.let { vm.applyView(it) }
                }
            }

            override fun onFailed(message: String) {
                scope.launch(Dispatchers.Main) {
                    progress = null
                    vm.message = message
                    vm.maybeOfferCompatibleCopy(clip.id, message)
                }
            }
        }
    }

    fun choose(next: Int) {
        val s = vm.session ?: return
        if (progress != null || next == level) return
        if (next > 0) progress = 0f
        vm.stop()
        scope.launch(Threads.commands) {
            runCatching { s.stabilizeWithMode(clip.id, next, mode, listener) }
                .onFailure { e -> launch(Dispatchers.Main) { progress = null; vm.message = e.userMessage } }
        }
    }

    fun setMode(newMode: String) {
        if (progress != null) return
        pendingMode = newMode
        if (level > 0 && stab != null) {
            val updated = JSONObject(stab.toString()).put("mode", newMode)
            vm.patch(clip.id, JSONObject().put("stabilize", updated))
        }
    }

    fun toggleBypass() {
        if (progress != null || level <= 0 || stab == null) return
        val updated = JSONObject(stab.toString()).put("bypass", !bypass)
        vm.patch(clip.id, JSONObject().put("stabilize", updated))
    }

    val reframeActive = remember(clipJson) { clipJson != null && ReframeEngine.hasActiveLock(clipJson) }

    PanelFrame("Stabilize", vm, height = (if (progress != null) 252.dp else 214.dp) + (if (reframeActive) 34.dp else 0.dp)) {
        if (reframeActive) {
            Text(
                "Reframe lock is active — Stabilize is bypassed for this clip.",
                style = Type.Small.copy(color = Palette.Accent, fontSize = 11.5.sp),
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        StopSlider(level, LEVELS.size, enabled = progress == null, onChoose = ::choose)
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(20.dp)) {
            LEVELS.forEachIndexed { i, label ->
                val align = when (i) {
                    0 -> Alignment.CenterStart
                    LEVELS.size - 1 -> Alignment.CenterEnd
                    else -> BiasAlignment(-1f + 2f * i / (LEVELS.size - 1), 0f)
                }
                Text(
                    label,
                    style = Type.Small.copy(color = if (i == level) Palette.Text else Palette.TextSecondary, fontSize = 13.sp),
                    modifier = Modifier.align(align),
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StabPill("Crop", mode == "crop", enabled = progress == null) { setMode("crop") }
            StabPill("Keep borders", mode == "keepBorders", enabled = progress == null) { setMode("keepBorders") }
            Spacer(Modifier.weight(1f))
            if (level > 0) {
                StabPill(
                    label = if (bypass) "Before" else "After",
                    selected = bypass,
                    enabled = progress == null,
                    onClick = ::toggleBypass,
                )
                StabPill("Reset", selected = false, enabled = progress == null) { choose(0) }
            }
        }
        val p = progress
        if (p != null) {
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Analyzing… ${(p * 100).roundToInt()}%", style = Type.Small.copy(color = Palette.Text), modifier = Modifier.weight(1f))
                Text(
                    "Cancel",
                    style = Type.Small.copy(color = Palette.Accent, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.clickable { runCatching { cancelStabilize() } }.padding(8.dp),
                )
            }
        }
    }
}

@Composable
private fun StabPill(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val bg = if (selected) Palette.Accent else Color(0xFF2B2B2B)
    val fg = if (selected) Palette.OnAccent else Palette.Text
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, if (selected) Palette.Accent else Color(0xFF424242), RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = Type.Small.copy(color = fg, fontSize = 12.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal))
    }
}

/**
 * A line with [count] stops and a bar on the chosen one; a tap or a drag moves the bar, which
 * settles on the nearest stop when the finger lifts.
 */
@Composable
private fun StopSlider(chosen: Int, count: Int, enabled: Boolean, onChoose: (Int) -> Unit) {
    var held by remember { mutableStateOf<Float?>(null) }
    val latest by rememberUpdatedState(onChoose)
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(28.dp)
            .padding(horizontal = 20.dp)
            .pointerInput(enabled, count) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun at(x: Float) = (x / size.width).coerceIn(0f, 1f)
                    held = at(down.position.x)
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        held = at(c.position.x)
                        c.consume()
                    }
                    val stop = ((held ?: 0f) * (count - 1)).roundToInt()
                    held = null
                    latest(stop)
                }
            },
    ) {
        val cy = size.height / 2
        val trackH = 6.dp.toPx()
        val r = CornerRadius(trackH / 2, trackH / 2)
        val f = held ?: (chosen.toFloat() / (count - 1))
        val x = (size.width * f).coerceIn(0f, size.width)
        drawRoundRect(
            color = Color(0xFF454545),
            topLeft = Offset(0f, cy - trackH / 2),
            size = Size(size.width, trackH),
            cornerRadius = r,
        )
        if (x > 0.5f) {
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Palette.AccentStart, Palette.AccentEnd),
                    startX = 0f,
                    endX = x.coerceAtLeast(1f),
                ),
                topLeft = Offset(0f, cy - trackH / 2),
                size = Size(x, trackH),
                cornerRadius = r,
            )
        }
        for (i in 1 until count - 1) {
            val sx = size.width * i / (count - 1)
            drawLine(
                if (sx <= x) Color(0x66000000) else Color(0x55FFFFFF),
                Offset(sx, cy - 2.dp.toPx()),
                Offset(sx, cy + 2.dp.toPx()),
                1.5.dp.toPx(),
            )
        }
        val thumbW = 4.5.dp.toPx()
        val thumbH = 20.dp.toPx()
        val cx = x.coerceIn(thumbW / 2, (size.width - thumbW / 2).coerceAtLeast(thumbW / 2))
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(cx - thumbW / 2, cy - thumbH / 2),
            size = Size(thumbW, thumbH),
            cornerRadius = CornerRadius(thumbW / 2, thumbW / 2),
        )
    }
}
