package io.github.artcraftandroid.capcraft.ui.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * A continuous-curvature squircle [Shape] using the iOS / Figma corner-smoothing construction:
 * each corner extends along its adjacent edges by `(1 + smoothing) * radius` and connects the
 * straight edge to a central circular arc via two curvature-continuous cubic Beziers.
 *
 * Works with `clip`, `background`, `border`, and `shadow`, and mirrors start/end corners in RTL.
 */
@Immutable
class SquircleShape(
    val topStart: Dp = 0.dp,
    val topEnd: Dp = 0.dp,
    val bottomEnd: Dp = 0.dp,
    val bottomStart: Dp = 0.dp,
    val smoothing: Float = 0.6f,
) : Shape {

    constructor(radius: Dp, smoothing: Float = 0.6f) : this(
        topStart = radius,
        topEnd = radius,
        bottomEnd = radius,
        bottomStart = radius,
        smoothing = smoothing,
    )

    companion object {
        /** Full capsule squircle (ends smoothly collapse into semicircular capsule ends). */
        val Capsule = SquircleShape(radius = 999.dp, smoothing = 0.6f)
    }

    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return Outline.Rectangle(Rect.Zero)

        val corners = resolveSquircleCorners(w, h, layoutDirection, density)
            ?: return Outline.Rectangle(Rect(0f, 0f, w, h))

        val tl = corners.tl
        val tr = corners.tr
        val br = corners.br
        val bl = corners.bl

        val path = Path().apply {
            // Start on the top edge after the top-left corner, trace clockwise.
            moveTo(tl.p, 0f)
            lineTo(w - tr.p, 0f)

            // Top-Right
            if (tr.r > 0f) {
                if (tr.s > 0.001f) {
                    cubicTo(
                        w - tr.x1, 0f,
                        w - tr.x2, 0f,
                        w - tr.x3, tr.y3,
                    )
                }
                if (tr.arcSweep > 0.05f) {
                    arcTo(
                        rect = Rect(w - 2f * tr.r, 0f, w, 2f * tr.r),
                        startAngleDegrees = 270f + tr.alphaDeg,
                        sweepAngleDegrees = tr.arcSweep,
                        forceMoveTo = false,
                    )
                }
                if (tr.s > 0.001f) {
                    cubicTo(
                        w, tr.x2,
                        w, tr.x1,
                        w, tr.p,
                    )
                }
            }

            // Right edge
            lineTo(w, h - br.p)

            // Bottom-Right
            if (br.r > 0f) {
                if (br.s > 0.001f) {
                    cubicTo(
                        w, h - br.x1,
                        w, h - br.x2,
                        w - br.y3, h - br.x3,
                    )
                }
                if (br.arcSweep > 0.05f) {
                    arcTo(
                        rect = Rect(w - 2f * br.r, h - 2f * br.r, w, h),
                        startAngleDegrees = br.alphaDeg,
                        sweepAngleDegrees = br.arcSweep,
                        forceMoveTo = false,
                    )
                }
                if (br.s > 0.001f) {
                    cubicTo(
                        w - br.x2, h,
                        w - br.x1, h,
                        w - br.p, h,
                    )
                }
            }

            // Bottom edge
            lineTo(bl.p, h)

            // Bottom-Left
            if (bl.r > 0f) {
                if (bl.s > 0.001f) {
                    cubicTo(
                        bl.x1, h,
                        bl.x2, h,
                        bl.x3, h - bl.y3,
                    )
                }
                if (bl.arcSweep > 0.05f) {
                    arcTo(
                        rect = Rect(0f, h - 2f * bl.r, 2f * bl.r, h),
                        startAngleDegrees = 90f + bl.alphaDeg,
                        sweepAngleDegrees = bl.arcSweep,
                        forceMoveTo = false,
                    )
                }
                if (bl.s > 0.001f) {
                    cubicTo(
                        0f, h - bl.x2,
                        0f, h - bl.x1,
                        0f, h - bl.p,
                    )
                }
            }

            // Left edge
            lineTo(0f, tl.p)

            // Top-Left
            if (tl.r > 0f) {
                if (tl.s > 0.001f) {
                    cubicTo(
                        0f, tl.x1,
                        0f, tl.x2,
                        tl.y3, tl.x3,
                    )
                }
                if (tl.arcSweep > 0.05f) {
                    arcTo(
                        rect = Rect(0f, 0f, 2f * tl.r, 2f * tl.r),
                        startAngleDegrees = 180f + tl.alphaDeg,
                        sweepAngleDegrees = tl.arcSweep,
                        forceMoveTo = false,
                    )
                }
                if (tl.s > 0.001f) {
                    cubicTo(
                        tl.x2, 0f,
                        tl.x1, 0f,
                        tl.p, 0f,
                    )
                }
            }

            close()
        }
        return Outline.Generic(path)
    }

    internal fun resolveSquircleCorners(
        w: Float,
        h: Float,
        layoutDirection: LayoutDirection,
        density: Density,
    ): SquircleCorners? {
        val s = smoothing.coerceIn(0f, 1f)
        val ltr = layoutDirection == LayoutDirection.Ltr
        val tlRaw = with(density) { (if (ltr) topStart else topEnd).toPx() }.coerceAtLeast(0f)
        val trRaw = with(density) { (if (ltr) topEnd else topStart).toPx() }.coerceAtLeast(0f)
        val brRaw = with(density) { (if (ltr) bottomEnd else bottomStart).toPx() }.coerceAtLeast(0f)
        val blRaw = with(density) { (if (ltr) bottomStart else bottomEnd).toPx() }.coerceAtLeast(0f)

        if (tlRaw == 0f && trRaw == 0f && brRaw == 0f && blRaw == 0f) return null

        val topScale = if (tlRaw + trRaw > w) w / (tlRaw + trRaw) else 1f
        val bottomScale = if (blRaw + brRaw > w) w / (blRaw + brRaw) else 1f
        val leftScale = if (tlRaw + blRaw > h) h / (tlRaw + blRaw) else 1f
        val rightScale = if (trRaw + brRaw > h) h / (trRaw + brRaw) else 1f

        val rTL = tlRaw * min(topScale, leftScale)
        val rTR = trRaw * min(topScale, rightScale)
        val rBR = brRaw * min(bottomScale, rightScale)
        val rBL = blRaw * min(bottomScale, leftScale)

        fun budget(edgeLen: Float, rSelf: Float, rOther: Float): Float = when {
            rSelf <= 0f -> 0f
            rOther <= 0f -> edgeLen
            else -> edgeLen * (rSelf / (rSelf + rOther))
        }

        return SquircleCorners(
            tl = cornerSpec(rTL, min(budget(w, rTL, rTR), budget(h, rTL, rBL)), s),
            tr = cornerSpec(rTR, min(budget(w, rTR, rTL), budget(h, rTR, rBR)), s),
            br = cornerSpec(rBR, min(budget(w, rBR, rBL), budget(h, rBR, rTR)), s),
            bl = cornerSpec(rBL, min(budget(w, rBL, rBR), budget(h, rBL, rTL)), s),
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SquircleShape) return false
        return topStart == other.topStart &&
            topEnd == other.topEnd &&
            bottomEnd == other.bottomEnd &&
            bottomStart == other.bottomStart &&
            smoothing == other.smoothing
    }

    override fun hashCode(): Int {
        var result = topStart.hashCode()
        result = 31 * result + topEnd.hashCode()
        result = 31 * result + bottomEnd.hashCode()
        result = 31 * result + bottomStart.hashCode()
        result = 31 * result + smoothing.hashCode()
        return result
    }

    override fun toString(): String =
        "SquircleShape(topStart=$topStart, topEnd=$topEnd, bottomEnd=$bottomEnd, bottomStart=$bottomStart, smoothing=$smoothing)"
}

internal data class SquircleCorners(
    val tl: CornerSpec,
    val tr: CornerSpec,
    val br: CornerSpec,
    val bl: CornerSpec,
)

internal data class CornerSpec(
    val r: Float,
    val s: Float,
    val p: Float,
    val x1: Float,
    val x2: Float,
    val x3: Float,
    val y3: Float,
    val alphaDeg: Float,
    val arcSweep: Float,
)

private fun cornerSpec(radius: Float, maxEdgeBudget: Float, desiredSmoothing: Float): CornerSpec {
    if (radius <= 0.01f) {
        return CornerSpec(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
    }
    val effS = ((maxEdgeBudget / radius) - 1f).coerceIn(0f, desiredSmoothing)
    val p = min(maxEdgeBudget, (1f + effS) * radius)
    if (effS <= 0.001f) {
        return CornerSpec(
            r = radius,
            s = 0f,
            p = radius,
            x1 = radius,
            x2 = radius,
            x3 = radius,
            y3 = 0f,
            alphaDeg = 0f,
            arcSweep = 90f,
        )
    }
    val alpha = (PI / 4.0) * effS
    val sinA = sin(alpha).toFloat()
    val cosA = cos(alpha).toFloat()
    val tanHalfA = tan(alpha * 0.5).toFloat()
    val cosHalfA = cos(alpha * 0.5).toFloat()

    val x3 = radius * (1f - sinA)
    val y3 = radius * (1f - cosA)
    val x2 = x3 + radius * tanHalfA * cosA
    val x1 = min(p, x2 + 0.75f * radius * tanHalfA / (cosHalfA * cosHalfA))
    val alphaDeg = 45f * effS
    val arcSweep = (90f - 2f * alphaDeg).coerceAtLeast(0f)

    return CornerSpec(
        r = radius,
        s = effS,
        p = p,
        x1 = x1,
        x2 = x2,
        x3 = x3,
        y3 = y3,
        alphaDeg = alphaDeg,
        arcSweep = arcSweep,
    )
}

/** Clips this composable to a continuous-curvature [SquircleShape]. */
fun Modifier.squircle(
    radius: Dp,
    smoothing: Float = 0.6f,
): Modifier = clip(SquircleShape(radius = radius, smoothing = smoothing))

/** Clips this composable to a continuous-curvature [SquircleShape] with per-corner radii. */
fun Modifier.squircle(
    topStart: Dp = 0.dp,
    topEnd: Dp = 0.dp,
    bottomEnd: Dp = 0.dp,
    bottomStart: Dp = 0.dp,
    smoothing: Float = 0.6f,
): Modifier = clip(SquircleShape(topStart, topEnd, bottomEnd, bottomStart, smoothing))

/** Visual showcase composable for [SquircleShape] variants (top bar, popup, capsule, dock). */
@Composable
fun SquircleShapePreview() {
    val borderBrush = Brush.linearGradient(
        listOf(Color.White.copy(alpha = 0.28f), Color.White.copy(alpha = 0.06f)),
    )
    Column(
        modifier = Modifier
            .background(Color(0xFF0D0D12))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        val topShape = SquircleShape(bottomEnd = 32.dp, bottomStart = 32.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .shadow(8.dp, topShape)
                .clip(topShape)
                .background(Color(0xA6141522))
                .border(1.dp, borderBrush, topShape),
            contentAlignment = Alignment.Center,
        ) {
            Text("Top Bar (bottom = 32.dp)", color = Color.White, fontSize = 13.sp)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val cardShape = SquircleShape(16.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(72.dp)
                    .squircle(16.dp)
                    .background(Color(0xFF1F2130))
                    .border(1.dp, borderBrush, cardShape),
                contentAlignment = Alignment.Center,
            ) {
                Text("Popup 16.dp", color = Color.White, fontSize = 12.sp)
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(72.dp)
                    .clip(SquircleShape.Capsule)
                    .background(Color(0xFF1F2130))
                    .border(1.dp, borderBrush, SquircleShape.Capsule),
                contentAlignment = Alignment.Center,
            ) {
                Text("Capsule", color = Color.White, fontSize = 12.sp)
            }
        }

        val dockShape = SquircleShape(topStart = 28.dp, topEnd = 28.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(dockShape)
                .background(Color(0xA6141522))
                .border(1.dp, borderBrush, dockShape),
            contentAlignment = Alignment.Center,
        ) {
            Text("Dock (top = 28.dp)", color = Color.White, fontSize = 13.sp)
        }
    }
}
