package io.github.artcraftandroid.capcraft.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.core.exportSize
import io.github.artcraftandroid.capcraft.core.suggestedBitrateKbps
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.panels.Tabs
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val RESOLUTIONS = listOf(480, 720, 1080, 1440, 2160)
private val RESOLUTION_LABELS = listOf("480p", "720p", "1080p", "2k", "4k")
private val FRAME_RATES = listOf(24, 25, 30, 50, 60)
/** The bitrate stops, megabits a second. */
private val MBPS = listOf(5, 10, 20, 50, 100)
private val GIF_SIZES = listOf(240, 320, 480)
private val GIF_RATES = listOf(8, 10, 15)

/** The resolution an export uses: the one chosen, or the canvas's own up to 4K. */
fun exportResolutionOf(vm: EditorViewModel): Int {
    val t = vm.timeline
    val short = t?.let { min(it.width.toInt(), it.height.toInt()) } ?: 1080
    return vm.exportResolution ?: RESOLUTIONS.lastOrNull { it <= max(short, 480) } ?: 1080
}

/** The bitrate an export uses, kilobits a second: the one chosen, or the one suggested for its size. */
fun exportKbps(vm: EditorViewModel, width: Int, height: Int): Int =
    vm.exportMbps?.let { it * 1000 } ?: suggestedBitrateKbps(width.toUInt(), height.toUInt(), vm.exportFps.toUInt()).toInt()

/**
 * Quality options shown directly inside the expanded [GlassTopBar] when Export is clicked once.
 * Tapping Export again in the top bar exports immediately with these settings.
 */
@Composable
fun ExportQualityOptions(vm: EditorViewModel) {
    val t = vm.timeline ?: return
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 18.dp)
            .testTag("export_quality_popup"),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .height(1.dp)
                .background(Color.White.copy(alpha = 0.12f)),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp),
        ) {
            Tabs(
                if (vm.photoTab) listOf("Video", "GIF", "Photo") else listOf("Video", "GIF"),
                if (vm.exportPhoto) 2 else if (vm.exportGif) 1 else 0,
            ) {
                vm.exportGif = it == 1
                vm.exportPhoto = it == 2
            }
        }
        if (vm.exportGif) {
            val size = GIF_SIZES.indexOf(vm.gifSize).coerceAtLeast(0)
            SettingSlider("Resolution", "Smaller files load faster", GIF_SIZES.map { "${it}p" }, size.toFloat()) {
                vm.gifSize = GIF_SIZES[it.roundToInt().coerceIn(0, GIF_SIZES.size - 1)]
            }
            val rate = GIF_RATES.indexOf(vm.gifFps).coerceAtLeast(0)
            SettingSlider("Frame rate", "More pictures, smoother motion", GIF_RATES.map { "$it" }, rate.toFloat()) {
                vm.gifFps = GIF_RATES[it.roundToInt().coerceIn(0, GIF_RATES.size - 1)]
            }
            Divider()
            Text(
                "A looping picture without sound",
                style = Type.Small.copy(fontSize = 13.sp, color = Color(0xFFD4D4D4)),
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        } else {
            val res = exportResolutionOf(vm)
            val r = RESOLUTIONS.indexOf(res).coerceAtLeast(0)
            SettingSlider("Resolution", RESOLUTION_HINTS[r], RESOLUTION_LABELS, r.toFloat()) {
                vm.exportResolution = RESOLUTIONS[it.roundToInt().coerceIn(0, RESOLUTIONS.size - 1)]
            }
            if (vm.exportPhoto) {
                Divider()
                Text(
                    "The picture under the playhead, saved as a photo",
                    style = Type.Small.copy(fontSize = 13.sp, color = Color(0xFFD4D4D4)),
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            } else {
                val f = FRAME_RATES.indexOf(vm.exportFps).coerceAtLeast(2)
                SettingSlider("Frame rate", if (vm.exportFps >= 50) "Very smooth motion" else "Steady, everyday motion", FRAME_RATES.map { "$it" }, f.toFloat()) {
                    vm.exportFps = FRAME_RATES[it.roundToInt().coerceIn(0, FRAME_RATES.size - 1)]
                }
                val dims = exportSize(t.width, t.height, res.toUInt())
                val suggested = (suggestedBitrateKbps(dims[0], dims[1], vm.exportFps.toUInt()).toInt() / 1000.0).roundToInt().coerceAtLeast(1)
                val mbps = vm.exportMbps ?: suggested
                SettingSlider("Bitrate (Mbps)", "Suggested for this video: $suggested", MBPS.map { "$it" }, mbpsToPosition(mbps), continuous = true) {
                    val chosen = positionToMbps(it)
                    // the suggestion is sticky, so it can be found again
                    vm.exportMbps = if (abs(chosen - suggested) <= max(1, suggested / 10)) null else chosen
                }
                Divider()
                val kbps = exportKbps(vm, dims[0].toInt(), dims[1].toInt())
                val mb = (kbps + 128) / 8.0 / 1000.0 * (t.durationUs / 1e6)
                Text(
                    "Estimated file size: %s MB".format(if (mb < 10) "%.1f".format(mb) else "${mb.roundToInt()}"),
                    style = Type.Small.copy(fontSize = 13.sp, color = Color(0xFFD4D4D4)),
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}

private val RESOLUTION_HINTS = listOf(
    "Small file for quick sharing",
    "Good for most sharing",
    "Sharp on any phone",
    "Extra sharp on big screens",
    "The finest detail, the biggest file",
)

@Composable
private fun Divider() {
    Box(Modifier.padding(horizontal = 16.dp, vertical = 14.dp).fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.12f)))
}

/** Where [mbps] sits on the bitrate slider: between its stops, on a log scale. */
private fun mbpsToPosition(mbps: Int): Float {
    val v = mbps.coerceIn(MBPS.first(), MBPS.last()).toDouble()
    val i = MBPS.indexOfLast { it <= v }.coerceIn(0, MBPS.size - 2)
    val a = MBPS[i].toDouble()
    val b = MBPS[i + 1].toDouble()
    return (i + (ln(v) - ln(a)) / (ln(b) - ln(a))).toFloat()
}

private fun positionToMbps(position: Float): Int {
    val p = position.coerceIn(0f, (MBPS.size - 1).toFloat())
    val i = p.toInt().coerceIn(0, MBPS.size - 2)
    val f = p - i
    return exp(ln(MBPS[i].toDouble()) + f * (ln(MBPS[i + 1].toDouble()) - ln(MBPS[i].toDouble()))).roundToInt()
}

/**
 * A setting's row: its name with a hint at the right, a track with a tick at each stop and a white
 * thumb, and the stops' names under it. Stepped unless [continuous].
 */
@Composable
private fun SettingSlider(title: String, hint: String, labels: List<String>, position: Float, continuous: Boolean = false, onChange: (Float) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = Type.Body.copy(fontSize = 16.sp, color = Color.White), modifier = Modifier.weight(1f))
            Text(hint, style = Type.Small.copy(fontSize = 13.sp, color = Color(0xFFD4D4D4)))
        }
        Spacer(Modifier.height(12.dp))
        val last = (labels.size - 1).toFloat()
        BoxWithConstraints(Modifier.fillMaxWidth().height(28.dp)) {
            val widthPx = constraints.maxWidth.toFloat()
            fun at(x: Float): Float {
                val p = (x / widthPx * last).coerceIn(0f, last)
                return if (continuous) p else p.roundToInt().toFloat()
            }
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(labels, continuous) { detectTapGestures { onChange(at(it.x)) } }
                    .pointerInput(labels, continuous) { detectDragGestures { change, _ -> onChange(at(change.position.x)) } },
            ) {
                val cy = size.height / 2
                val trackH = 6.dp.toPx()
                val r = CornerRadius(trackH / 2, trackH / 2)
                val x = (size.width * (position / last)).coerceIn(0f, size.width)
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
                for (i in 1 until labels.size - 1) {
                    val tx = size.width * i / last
                    drawLine(
                        if (tx <= x) Color(0x66000000) else Color(0x55FFFFFF),
                        Offset(tx, cy - 2.dp.toPx()),
                        Offset(tx, cy + 2.dp.toPx()),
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
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth()) {
            labels.forEachIndexed { i, l ->
                Text(
                    l,
                    style = Type.Small.copy(fontSize = 13.sp, color = Color.White),
                    textAlign = when (i) {
                        0 -> TextAlign.Start
                        labels.size - 1 -> TextAlign.End
                        else -> TextAlign.Center
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
