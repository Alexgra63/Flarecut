package io.github.artcraftandroid.capcraft.ui.editor.panels

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import io.github.artcraftandroid.capcraft.core.TimelineView
import io.github.artcraftandroid.capcraft.core.TrackListener
import io.github.artcraftandroid.capcraft.core.TrackModes
import io.github.artcraftandroid.capcraft.core.TrackingLiveState
import io.github.artcraftandroid.capcraft.core.cancelTracking
import io.github.artcraftandroid.capcraft.core.pauseTracking
import io.github.artcraftandroid.capcraft.core.resumeTracking
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.userMessage
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Where the tracking target sits, as fractions of the frame, while the Tracking sheet is open. */
object TrackTarget {
    var at by mutableStateOf(Offset(0.5f, 0.5f))
    var halfSize by mutableStateOf(Offset(0.11f, 0.08f))
    var mode by mutableStateOf(TrackModes.POS_SCALE_ROT)
    var quad by mutableStateOf(
        arrayOf(
            Offset(0.39f, 0.42f),
            Offset(0.61f, 0.42f),
            Offset(0.61f, 0.58f),
            Offset(0.39f, 0.58f),
        ),
    )

    fun syncQuadToBox() {
        val cx = at.x
        val cy = at.y
        val hw = halfSize.x
        val hh = halfSize.y
        quad = arrayOf(
            Offset((cx - hw).coerceIn(0.02f, 0.98f), (cy - hh).coerceIn(0.02f, 0.98f)),
            Offset((cx + hw).coerceIn(0.02f, 0.98f), (cy - hh).coerceIn(0.02f, 0.98f)),
            Offset((cx + hw).coerceIn(0.02f, 0.98f), (cy + hh).coerceIn(0.02f, 0.98f)),
            Offset((cx - hw).coerceIn(0.02f, 0.98f), (cy + hh).coerceIn(0.02f, 0.98f)),
        )
    }

    fun syncBoxToQuad() {
        val q = quad
        var minX = 1f; var maxX = 0f; var minY = 1f; var maxY = 0f
        var sx = 0f; var sy = 0f
        for (p in q) {
            minX = min(minX, p.x); maxX = max(maxX, p.x)
            minY = min(minY, p.y); maxY = max(maxY, p.y)
            sx += p.x; sy += p.y
        }
        at = Offset((sx / 4f).coerceIn(0.04f, 0.96f), (sy / 4f).coerceIn(0.04f, 0.96f))
        halfSize = Offset(((maxX - minX) * 0.5f).coerceIn(0.04f, 0.45f), ((maxY - minY) * 0.5f).coerceIn(0.04f, 0.45f))
    }

    fun quadFloatArrayOrNull(): FloatArray? {
        if (mode != TrackModes.PLANE) return null
        val q = quad
        return floatArrayOf(q[0].x, q[0].y, q[1].x, q[1].y, q[2].x, q[2].y, q[3].x, q[3].y)
    }
}

private fun pointInQuad(p: Offset, q: Array<Offset>): Boolean {
    var inside = false
    var j = 3
    for (i in 0 until 4) {
        val xi = q[i].x; val yi = q[i].y
        val xj = q[j].x; val yj = q[j].y
        val intersect = ((yi > p.y) != (yj > p.y)) &&
            (p.x < (xj - xi) * (p.y - yi) / ((yj - yi).let { if (abs(it) < 1e-6f) 1e-6f else it }) + xi)
        if (intersect) inside = !inside
        j = i
    }
    return inside
}

/**
 * Resizable target box (or 4-corner skewable Plane quad), outer dashed search region indicator,
 * and live confidence-colored tracking overlay while analyzing.
 */
@Composable
fun TrackSurface(modifier: Modifier) {
    val active = TrackingLiveState.active.value
    val live = TrackingLiveState.liveBox.value
    var activeHandle by remember { mutableIntStateOf(-1) }
    val measurer = rememberTextMeasurer()

    Canvas(
        modifier.pointerInput(active) {
            if (active) return@pointerInput
            val handleReach = 28.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown()
                val w = size.width.toFloat().coerceAtLeast(1f)
                val h = size.height.toFloat().coerceAtLeast(1f)
                val isPlane = TrackTarget.mode == TrackModes.PLANE

                if (isPlane) {
                    val cornersPx = TrackTarget.quad.map { Offset(it.x * w, it.y * h) }.toTypedArray()
                    var hitCorner = -1
                    var bestD = handleReach
                    for (k in 0 until 4) {
                        val d = (cornersPx[k] - down.position).getDistance()
                        if (d <= bestD) { bestD = d; hitCorner = k }
                    }
                    activeHandle = hitCorner
                    val inQuad = hitCorner < 0 && pointInQuad(down.position, cornersPx)
                    var prevPos = down.position
                    if (hitCorner < 0 && !inQuad) {
                        val dx = (down.position.x / w).coerceIn(0.08f, 0.92f) - TrackTarget.at.x
                        val dy = (down.position.y / h).coerceIn(0.08f, 0.92f) - TrackTarget.at.y
                        TrackTarget.quad = Array(4) { k ->
                            Offset((TrackTarget.quad[k].x + dx).coerceIn(0.02f, 0.98f), (TrackTarget.quad[k].y + dy).coerceIn(0.02f, 0.98f))
                        }
                        TrackTarget.syncBoxToQuad()
                    }
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        if (hitCorner >= 0) {
                            val next = TrackTarget.quad.copyOf()
                            next[hitCorner] = Offset((c.position.x / w).coerceIn(0.02f, 0.98f), (c.position.y / h).coerceIn(0.02f, 0.98f))
                            TrackTarget.quad = next
                            TrackTarget.syncBoxToQuad()
                        } else {
                            val delta = c.position - prevPos
                            val dx = delta.x / w
                            val dy = delta.y / h
                            val q = TrackTarget.quad
                            val minX = q.minOf { it.x }; val maxX = q.maxOf { it.x }
                            val minY = q.minOf { it.y }; val maxY = q.maxOf { it.y }
                            val clampedDx = dx.coerceIn(0.02f - minX, 0.98f - maxX)
                            val clampedDy = dy.coerceIn(0.02f - minY, 0.98f - maxY)
                            TrackTarget.quad = Array(4) { k ->
                                Offset(q[k].x + clampedDx, q[k].y + clampedDy)
                            }
                            TrackTarget.syncBoxToQuad()
                        }
                        prevPos = c.position
                        c.consume()
                    }
                    activeHandle = -1
                } else {
                    val c0 = Offset(TrackTarget.at.x * w, TrackTarget.at.y * h)
                    val hw0 = TrackTarget.halfSize.x * w
                    val hh0 = TrackTarget.halfSize.y * h
                    val corners = listOf(
                        Offset(c0.x - hw0, c0.y - hh0),
                        Offset(c0.x + hw0, c0.y - hh0),
                        Offset(c0.x + hw0, c0.y + hh0),
                        Offset(c0.x - hw0, c0.y + hh0),
                    )
                    var hitIdx = -1
                    var bestD = handleReach
                    corners.forEachIndexed { idx, pt ->
                        val d = (pt - down.position).getDistance()
                        if (d <= bestD) { bestD = d; hitIdx = idx }
                    }
                    val resizing = hitIdx >= 0
                    activeHandle = hitIdx
                    val insideBox = abs(down.position.x - c0.x) <= hw0 + handleReach * 0.5f &&
                        abs(down.position.y - c0.y) <= hh0 + handleReach * 0.5f
                    if (!resizing && !insideBox) {
                        TrackTarget.at = Offset((down.position.x / w).coerceIn(0.05f, 0.95f), (down.position.y / h).coerceIn(0.05f, 0.95f))
                        TrackTarget.syncQuadToBox()
                    }
                    val dragOffset = if (!resizing && insideBox) c0 - down.position else Offset.Zero
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        if (resizing) {
                            val centerPx = Offset(TrackTarget.at.x * w, TrackTarget.at.y * h)
                            val nhw = (abs(c.position.x - centerPx.x) / w).coerceIn(0.04f, 0.42f)
                            val nhh = (abs(c.position.y - centerPx.y) / h).coerceIn(0.04f, 0.42f)
                            TrackTarget.halfSize = Offset(nhw, nhh)
                        } else {
                            val p = c.position + dragOffset
                            TrackTarget.at = Offset((p.x / w).coerceIn(0.05f, 0.95f), (p.y / h).coerceIn(0.05f, 0.95f))
                        }
                        TrackTarget.syncQuadToBox()
                        c.consume()
                    }
                    activeHandle = -1
                }
            }
        },
    ) {
        if (active && live != null) {
            val statusColor = when {
                live.lost || live.confidence < 0.3f -> Color(0xFFFF453A)
                live.confidence < 0.7f -> Color(0xFFFFB800)
                else -> Color(0xFF34C759)
            }
            val lq = live.quad
            if (lq != null && lq.size >= 8) {
                val poly = Path().apply {
                    moveTo(lq[0] * size.width, lq[1] * size.height)
                    lineTo(lq[2] * size.width, lq[3] * size.height)
                    lineTo(lq[4] * size.width, lq[5] * size.height)
                    lineTo(lq[6] * size.width, lq[7] * size.height)
                    close()
                }
                drawPath(poly, statusColor.copy(alpha = 0.14f))
                drawPath(poly, statusColor, style = Stroke(2.5.dp.toPx()))
                for (k in 0 until 4) {
                    drawCircle(statusColor, 5.dp.toPx(), Offset(lq[k * 2] * size.width, lq[k * 2 + 1] * size.height))
                }
            } else {
                val cx = live.cx * size.width
                val cy = live.cy * size.height
                val hw = live.bw * size.width * 0.5f
                val hh = live.bh * size.height * 0.5f
                val rad = Math.toRadians(live.rotDeg.toDouble())
                val cs = cos(rad).toFloat()
                val sn = sin(rad).toFloat()
                val corners = listOf(-hw to -hh, hw to -hh, hw to hh, -hw to hh).map { (x, y) ->
                    Offset(cx + x * cs - y * sn, cy + x * sn + y * cs)
                }
                val poly = Path().apply {
                    moveTo(corners[0].x, corners[0].y)
                    lineTo(corners[1].x, corners[1].y)
                    lineTo(corners[2].x, corners[2].y)
                    lineTo(corners[3].x, corners[3].y)
                    close()
                }
                drawPath(poly, statusColor.copy(alpha = 0.14f))
                drawPath(poly, statusColor, style = Stroke(2.5.dp.toPx()))
                drawCircle(statusColor, 4.dp.toPx(), Offset(cx, cy))
            }
            if (live.lost) {
                val badge = measurer.measure(
                    "LOST",
                    TextStyle(color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold),
                )
                val bx = (live.cx * size.width - badge.size.width / 2f).coerceIn(8f, size.width - badge.size.width - 8f)
                val by = (live.cy * size.height - badge.size.height / 2f).coerceIn(8f, size.height - badge.size.height - 8f)
                drawRoundRect(
                    Color(0xDDFF453A),
                    Offset(bx - 6.dp.toPx(), by - 2.dp.toPx()),
                    Size(badge.size.width + 12.dp.toPx(), badge.size.height + 4.dp.toPx()),
                    androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()),
                )
                drawText(badge, topLeft = Offset(bx, by))
            }
            return@Canvas
        }

        val dashEffect = PathEffect.dashPathEffect(floatArrayOf(10.dp.toPx(), 7.dp.toPx()))
        if (TrackTarget.mode == TrackModes.PLANE) {
            val pts = TrackTarget.quad.map { Offset(it.x * size.width, it.y * size.height) }
            val center = Offset(pts.sumOf { it.x.toDouble() }.toFloat() / 4f, pts.sumOf { it.y.toDouble() }.toFloat() / 4f)
            // Outer search halo around quad
            val searchPoly = Path().apply {
                pts.forEachIndexed { idx, pt ->
                    val expanded = Offset(center.x + (pt.x - center.x) * 1.28f, center.y + (pt.y - center.y) * 1.28f)
                    if (idx == 0) moveTo(expanded.x, expanded.y) else lineTo(expanded.x, expanded.y)
                }
                close()
            }
            drawPath(searchPoly, Color.White.copy(alpha = 0.45f), style = Stroke(1.2.dp.toPx(), pathEffect = dashEffect))

            val poly = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                lineTo(pts[1].x, pts[1].y)
                lineTo(pts[2].x, pts[2].y)
                lineTo(pts[3].x, pts[3].y)
                close()
            }
            drawPath(poly, Color(0x22000000))
            drawPath(poly, Color(0x88000000), style = Stroke(4.dp.toPx()))
            drawPath(poly, Palette.Accent, style = Stroke(2.dp.toPx()))

            val cross = 8.dp.toPx()
            drawLine(Color.White, Offset(center.x - cross, center.y), Offset(center.x + cross, center.y), 2.dp.toPx())
            drawLine(Color.White, Offset(center.x, center.y - cross), Offset(center.x, center.y + cross), 2.dp.toPx())

            pts.forEachIndexed { idx, corner ->
                val hr = if (idx == activeHandle) 9.dp.toPx() else 7.dp.toPx()
                drawCircle(Palette.Accent, hr, corner)
                drawCircle(Color.White, hr - 2.dp.toPx(), corner)
            }
        } else {
            val c = Offset(TrackTarget.at.x * size.width, TrackTarget.at.y * size.height)
            val hw = TrackTarget.halfSize.x * size.width
            val hh = TrackTarget.halfSize.y * size.height
            val pad = max(14.dp.toPx(), min(hw, hh) * 0.35f)
            drawRect(
                Color.White.copy(alpha = 0.42f),
                Offset(c.x - hw - pad, c.y - hh - pad),
                Size((hw + pad) * 2f, (hh + pad) * 2f),
                style = Stroke(1.2.dp.toPx(), pathEffect = dashEffect),
            )
            val tl = Offset(c.x - hw, c.y - hh)
            val boxSize = Size(hw * 2f, hh * 2f)

            drawRect(Color(0x22000000), tl, boxSize)
            drawRect(Color(0x88000000), tl, boxSize, style = Stroke(4.dp.toPx()))
            drawRect(Palette.Accent, tl, boxSize, style = Stroke(2.dp.toPx()))

            val cross = 9.dp.toPx()
            drawLine(Color.White, Offset(c.x - cross, c.y), Offset(c.x + cross, c.y), 2.dp.toPx())
            drawLine(Color.White, Offset(c.x, c.y - cross), Offset(c.x, c.y + cross), 2.dp.toPx())

            listOf(
                Offset(c.x - hw, c.y - hh),
                Offset(c.x + hw, c.y - hh),
                Offset(c.x + hw, c.y + hh),
                Offset(c.x - hw, c.y + hh),
            ).forEachIndexed { idx, corner ->
                val hr = if (idx == activeHandle) 8.dp.toPx() else 6.dp.toPx()
                drawCircle(Palette.Accent, hr, corner)
                drawCircle(Color.White, hr - 2.dp.toPx(), corner)
            }
        }
    }
}

/**
 * Motion tracking panel: 4 tracking modes (Position, Pos+Scale, Pos+Scale+Rot, Plane),
 * separate Scale/Rotation toggles, Lock object, Axis lock (Both/X/Y), Hold/Hide on lost,
 * Pause/Resume while analyzing, Re-track from here, and Clear.
 */
@Composable
fun TrackingPanel(vm: EditorViewModel) {
    val clip = vm.selectedClip ?: run { vm.panel = null; return }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var progress by remember { mutableStateOf<Float?>(null) }
    val paused = TrackingLiveState.paused.value

    val clipJson = remember(clip.json) { vm.clipJson(clip.id) }
    val tf = remember(clipJson) { clipJson?.optJSONObject("trackFollow") }

    val legacyFollow = tf?.optBoolean("followTransform", true) ?: true
    var trackMode by remember(clip.id) { mutableStateOf(tf?.optString("mode")?.ifEmpty { TrackModes.POS_SCALE_ROT } ?: TrackModes.POS_SCALE_ROT) }
    var followScale by remember(clip.id) { mutableStateOf(tf?.optBoolean("followScale", legacyFollow) ?: true) }
    var followRot by remember(clip.id) { mutableStateOf(tf?.optBoolean("followRot", legacyFollow) ?: true) }
    var axisLock by remember(clip.id) { mutableStateOf(tf?.optString("axisLock")?.ifEmpty { "none" } ?: "none") }
    var lockObject by remember(clip.id) { mutableStateOf(tf?.optBoolean("lockObject", false) ?: false) }
    var smoothness by remember(clip.id) { mutableFloatStateOf(tf?.optDouble("smoothness", 0.35)?.toFloat() ?: 0.35f) }
    var lostBehavior by remember(clip.id) { mutableStateOf(tf?.optString("lostBehavior")?.ifEmpty { "hold" } ?: "hold") }

    LaunchedEffect(clip.id) {
        TrackTarget.mode = trackMode
        if (tf != null) {
            TrackTarget.at = Offset(
                tf.optDouble("anchorCx", 0.5).toFloat().coerceIn(0.05f, 0.95f),
                tf.optDouble("anchorCy", 0.5).toFloat().coerceIn(0.05f, 0.95f),
            )
            TrackTarget.halfSize = Offset(
                (tf.optDouble("boxW", 0.22) / 2.0).toFloat().coerceIn(0.04f, 0.42f),
                (tf.optDouble("boxH", 0.16) / 2.0).toFloat().coerceIn(0.04f, 0.42f),
            )
            val aq = tf.optJSONArray("anchorQuad")
            if (aq != null && aq.length() >= 8) {
                TrackTarget.quad = Array(4) { k ->
                    Offset(aq.optDouble(k * 2, 0.5).toFloat().coerceIn(0.02f, 0.98f), aq.optDouble(k * 2 + 1, 0.5).toFloat().coerceIn(0.02f, 0.98f))
                }
            } else {
                TrackTarget.syncQuadToBox()
            }
        } else {
            TrackTarget.syncQuadToBox()
        }
    }

    DisposableEffect(Unit) { onDispose { if (progress != null) runCatching { cancelTracking() } } }

    val listener = remember(clip.id) {
        object : TrackListener {
            override fun onProgress(fraction: Float) {
                scope.launch(Dispatchers.Main) { progress = fraction }
            }

            override fun onDone(result: TimelineView) {
                scope.launch(Dispatchers.Main) {
                    progress = null
                    vm.applyView(result)
                    vm.message = "Tracking applied"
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

    fun patchTrackFollow(gesture: String? = null, edit: JSONObject.() -> Unit) {
        val base = tf ?: return
        val next = JSONObject(base.toString()).apply(edit)
        vm.patch(clip.id, JSONObject().put("trackFollow", next), gesture = gesture)
    }

    fun clearTrack() {
        val trackId = tf?.optString("trackId").orEmpty()
        val batch = JSONArray()
            .put(JSONObject().put("op", "updateClip").put("clipId", clip.id).put("patch", JSONObject().put("trackFollow", JSONObject.NULL)))
        if (trackId.isNotEmpty()) {
            val extra = runCatching {
                vm.session?.extra("capcraftTracks")?.takeIf { it.isNotBlank() }?.let(::JSONObject)
            }.getOrNull()
            if (extra != null && extra.has(trackId)) {
                extra.remove(trackId)
                batch.put(
                    JSONObject().put("op", "setTimelineExtra").put("key", "capcraftTracks")
                        .put("value", if (extra.length() == 0) JSONObject.NULL else extra),
                )
            }
        }
        vm.command(JSONObject().put("op", "batch").put("commands", batch))
        vm.message = "Tracking cleared"
    }

    var pendingRetrackFrac by remember { mutableStateOf<Float?>(null) }

    fun launchTrack(retrackFrac: Float?) {
        val s = vm.session ?: return
        val target = TrackTarget.at
        val hs = TrackTarget.halfSize
        val anchorQuad = TrackTarget.quadFloatArrayOrNull()
        val anchorUs = vm.playhead
        progress = 0f
        vm.stop()
        scope.launch(Threads.commands) {
            runCatching {
                s.trackObjectAdvanced(
                    followerId = clip.id,
                    boxCx = target.x.toDouble(),
                    boxCy = target.y.toDouble(),
                    boxW = (hs.x * 2f).toDouble(),
                    boxH = (hs.y * 2f).toDouble(),
                    anchorUs = anchorUs,
                    mode = trackMode,
                    anchorQuad = anchorQuad,
                    followScale = followScale,
                    followRot = followRot,
                    axisLock = axisLock,
                    lockObject = lockObject,
                    smoothness = smoothness.toDouble(),
                    lostBehavior = lostBehavior,
                    retrackFromFrac = retrackFrac,
                    listener = listener,
                )
            }.onFailure { e -> launch(Dispatchers.Main) { progress = null; vm.message = e.userMessage } }
        }
    }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        launchTrack(pendingRetrackFrac)
    }

    fun startWithPermissionCheck(retrackFrac: Float?) {
        pendingRetrackFrac = retrackFrac
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchTrack(retrackFrac)
        }
    }

    val lostFrac = tf?.optDouble("lostAtFrac", -1.0) ?: -1.0
    PanelFrame("Tracking", vm, height = if (lostFrac >= 0.0) 348.dp else 324.dp, titleOnTop = true) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val running = progress
            Text(
                when {
                    running != null && paused -> "Paused at ${(running * 100).toInt()}% — tap Resume to continue."
                    running != null -> "Tracking subject… ${(running * 100).toInt()}%"
                    trackMode == TrackModes.PLANE -> "Drag the 4 corner handles onto a flat surface, then tap Start."
                    tf == null -> "Drag and resize the target box over the subject, then tap Start."
                    else -> "Adjust box corners to re-track from playhead, or drag clip on preview to nudge."
                },
                style = Type.Small.copy(color = Palette.TextSecondary, textAlign = TextAlign.Center),
            )
            if (lostFrac >= 0.0 && running == null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Target lost around ${(lostFrac * 100).roundToInt()}% — pick Hold or Hide, or adjust box",
                    style = Type.Small.copy(color = Palette.Accent, fontSize = 11.sp, textAlign = TextAlign.Center),
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    TrackModes.POS to "Pos",
                    TrackModes.POS_SCALE to "Scale",
                    TrackModes.POS_SCALE_ROT to "Scale+Rot",
                    TrackModes.PLANE to "Plane",
                ).forEach { (id, label) ->
                    TrackChoiceChip(label = label, selected = trackMode == id, enabled = running == null) {
                        trackMode = id
                        TrackTarget.mode = id
                        if (id == TrackModes.POS) {
                            followScale = false; followRot = false
                        } else if (id == TrackModes.POS_SCALE) {
                            followScale = true; followRot = false
                        } else {
                            followScale = true; followRot = true
                        }
                        if (id == TrackModes.PLANE) TrackTarget.syncQuadToBox()
                        patchTrackFollow {
                            put("mode", id)
                            put("followScale", followScale)
                            put("followRot", followRot)
                            put("followTransform", followScale || followRot)
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrackChoiceChip("Scale", followScale) {
                    followScale = !followScale
                    patchTrackFollow {
                        put("followScale", followScale)
                        put("followTransform", followScale || followRot)
                    }
                }
                TrackChoiceChip("Rot", followRot) {
                    followRot = !followRot
                    patchTrackFollow {
                        put("followRot", followRot)
                        put("followTransform", followScale || followRot)
                    }
                }
                TrackChoiceChip("Lock object", lockObject) {
                    lockObject = !lockObject
                    patchTrackFollow { put("lockObject", lockObject) }
                }
            }

            Spacer(Modifier.height(6.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Axis:", style = Type.Small.copy(color = Palette.TextSecondary, fontSize = 11.sp))
                listOf("none" to "Both", "x" to "X", "y" to "Y").forEach { (id, label) ->
                    TrackChoiceChip(label, axisLock == id) {
                        axisLock = id
                        patchTrackFollow { put("axisLock", id) }
                    }
                }
                Spacer(Modifier.width(6.dp))
                Text("Lost:", style = Type.Small.copy(color = Palette.TextSecondary, fontSize = 11.sp))
                TrackChoiceChip("Hold", lostBehavior == "hold") {
                    lostBehavior = "hold"
                    patchTrackFollow { put("lostBehavior", "hold") }
                }
                TrackChoiceChip("Hide", lostBehavior == "hide") {
                    lostBehavior = "hide"
                    patchTrackFollow { put("lostBehavior", "hide") }
                }
            }

            Spacer(Modifier.height(2.dp))
            ValueSlider(
                smoothness,
                0f..1f,
                { "${(it * 100).roundToInt()}%" },
                { v ->
                    smoothness = v
                    patchTrackFollow("track-smooth") { put("smoothness", v.toDouble()) }
                },
                { if (tf != null) vm.endGesture() },
                title = "Smoothness",
            )

            Spacer(Modifier.height(6.dp))
            val curFrac = ((vm.playhead - clip.startUs).toFloat() / clip.durationUs.coerceAtLeast(1L)).coerceIn(0f, 1f)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (running == null) Palette.AccentGradient else SolidColor(Color(0xFF3A3A3A)))
                        .testTag("track_start_button")
                        .clickable {
                            if (running != null) {
                                runCatching { cancelTracking() }
                                progress = null
                            } else {
                                startWithPermissionCheck(if (tf != null) curFrac else null)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (running != null) {
                        Box(Modifier.align(Alignment.CenterStart).fillMaxWidth(running.coerceIn(0f, 1f)).height(44.dp).background(Palette.Accent.copy(alpha = 0.5f)))
                    }
                    Text(
                        when {
                            running != null -> "Stop"
                            tf != null -> "Re-track from here"
                            else -> "Start"
                        },
                        style = Type.BodyStrong.copy(fontSize = 15.sp, color = if (running == null) Palette.OnAccent else Palette.Text),
                    )
                }
                if (running != null) {
                    Box(
                        Modifier
                            .width(92.dp)
                            .height(44.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF2B2B2B))
                            .border(1.dp, Color(0xFF454545), RoundedCornerShape(8.dp))
                            .testTag("track_pause_button")
                            .clickable { if (paused) resumeTracking() else pauseTracking() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(if (paused) "Resume" else "Pause", style = Type.Body.copy(color = Palette.Text, fontSize = 14.sp))
                    }
                } else if (tf != null) {
                    Box(
                        Modifier
                            .width(82.dp)
                            .height(44.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF2B2B2B))
                            .border(1.dp, Color(0xFF454545), RoundedCornerShape(8.dp))
                            .testTag("track_clear_button")
                            .clickable(onClick = ::clearTrack),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Clear", style = Type.Body.copy(color = Palette.Text, fontSize = 14.sp))
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackChoiceChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Palette.Accent else Color(0xFF2B2B2B))
            .border(1.dp, if (selected) Palette.Accent else Color(0xFF424242), RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = Type.Small.copy(
                color = if (!enabled) Palette.Disabled else if (selected) Palette.OnAccent else Palette.Text,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 1,
        )
    }
}

