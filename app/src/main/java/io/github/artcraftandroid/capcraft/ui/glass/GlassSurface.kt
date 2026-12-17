package io.github.artcraftandroid.capcraft.ui.glass

import android.graphics.BlurMaskFilter
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.artcraftandroid.capcraft.ui.LocalGlassDarkTheme

/** Standard squircle shapes and clean solid surface colors shared across CapCraft. */
object GlassDefaults {
    val TopBarShape = SquircleShape(bottomStart = 32.dp, bottomEnd = 32.dp, smoothing = 0.6f)
    val DockShape = SquircleShape(topStart = 28.dp, topEnd = 28.dp, smoothing = 0.6f)
    val PopupShape = SquircleShape(radius = 16.dp, smoothing = 0.6f)
    val PillShape = SquircleShape.Capsule
    val TileHighlightShape = SquircleShape(radius = 14.dp, smoothing = 0.6f)

    val DarkSurface = Color(0xFF0E0E0E)
    val DarkBorder = Color(0xFF242424)

    val LightSurface = Color(0xFFFFFFFF)
    val LightBorder = Color(0xFFE2E5EC)

    val TopBarContentHeight = 52.dp

    fun inkColor(darkTheme: Boolean): Color = if (darkTheme) Color.White else Color(0xFF141519)
    fun secondaryInkColor(darkTheme: Boolean): Color = if (darkTheme) Color(0xFFD4D4D8) else Color(0xFF474C5C)
}

private fun Outline.toPath(): Path = when (this) {
    is Outline.Generic -> path
    is Outline.Rounded -> Path().apply { addRoundRect(roundRect) }
    is Outline.Rectangle -> Path().apply { addRect(rect) }
}

/**
 * Shared squircle surface container used by bars, docks, popups, and tool panels.
 * Renders a crisp opaque surface (or scroll-faded surface via [tintAlphaMultiplier])
 * with an elevation shadow and a clean 1 dp hairline border, without frosted glass effects.
 */
@Composable
fun GlassSurface(
    shape: Shape,
    modifier: Modifier = Modifier,
    tint: Color? = null,
    @Suppress("UNUSED_PARAMETER") blurRadius: Dp = 0.dp,
    @Suppress("UNUSED_PARAMETER") tintOnly: Boolean = false,
    darkTheme: Boolean = LocalGlassDarkTheme.current,
    tintAlphaMultiplier: Float = 1f,
    shadowElevation: Dp = 12.dp,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable BoxScope.() -> Unit,
) {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val alphaMult = tintAlphaMultiplier.coerceIn(0f, 1f)
    val baseFill = (tint ?: if (darkTheme) GlassDefaults.DarkSurface else GlassDefaults.LightSurface)
        .let { c -> if (tint != null) c else c.copy(alpha = 1f) }
    val borderColor = if (darkTheme) GlassDefaults.DarkBorder else GlassDefaults.LightBorder

    Box(
        modifier = modifier
            .drawBehind {
                if (shadowElevation > 0.dp && alphaMult > 0.02f) {
                    val path = shape.createOutline(size, layoutDirection, density).toPath()
                    drawOuterSurfaceShadow(
                        path = path,
                        elevationPx = shadowElevation.toPx(),
                        alphaScale = alphaMult * if (darkTheme) 1f else 0.40f,
                    )
                }
            }
            .drawWithContent {
                val path = shape.createOutline(size, layoutDirection, density).toPath()
                clipPath(path) {
                    if (alphaMult > 0.005f) {
                        drawRect(color = baseFill.copy(alpha = baseFill.alpha * alphaMult))
                    }
                    this@drawWithContent.drawContent()
                }
                if (alphaMult > 0.02f) {
                    drawPath(
                        path = path,
                        color = borderColor.copy(alpha = borderColor.alpha * alphaMult),
                        style = Stroke(width = 1.dp.toPx()),
                    )
                }
            },
        contentAlignment = contentAlignment,
        content = content,
    )
}

private fun DrawScope.drawOuterSurfaceShadow(
    path: Path,
    elevationPx: Float,
    alphaScale: Float,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        drawIntoCanvas { canvas ->
            val paint = Paint().apply {
                isAntiAlias = true
                color = Color.Black.copy(alpha = 0.34f * alphaScale)
            }
            paint.asFrameworkPaint().apply {
                maskFilter = BlurMaskFilter(elevationPx, BlurMaskFilter.Blur.NORMAL)
            }
            canvas.save()
            canvas.translate(0f, elevationPx * 0.28f)
            canvas.drawPath(path, paint)
            canvas.restore()
        }
    } else {
        drawPath(
            path = path,
            color = Color.Black.copy(alpha = 0.18f * alphaScale),
            style = Stroke(width = (elevationPx * 0.6f).coerceAtLeast(2f)),
        )
    }
}

/**
 * Shared edge-to-edge top bar with 32 dp squircle bottom corners,
 * drawing behind the system status bar and enforcing >= 48 dp touch-target alignment.
 */
@Composable
fun GlassTopBar(
    modifier: Modifier = Modifier,
    darkTheme: Boolean = LocalGlassDarkTheme.current,
    tint: Color? = null,
    tintOnly: Boolean = false,
    tintAlphaMultiplier: Float = 1f,
    expanded: Boolean = false,
    navigationContent: @Composable RowScope.() -> Unit = {},
    titleContent: @Composable RowScope.() -> Unit = {},
    actionsContent: @Composable RowScope.() -> Unit = {},
    expandedContent: @Composable ColumnScope.() -> Unit = {},
) {
    GlassSurface(
        shape = GlassDefaults.TopBarShape,
        modifier = modifier.fillMaxWidth(),
        tint = tint,
        darkTheme = darkTheme,
        tintOnly = tintOnly,
        tintAlphaMultiplier = tintAlphaMultiplier,
        shadowElevation = if (expanded) 16.dp else 10.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .height(GlassDefaults.TopBarContentHeight)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                navigationContent()
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    titleContent()
                }
                actionsContent()
                Spacer(Modifier.width(4.dp))
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(
                    animationSpec = spring(dampingRatio = 0.84f, stiffness = Spring.StiffnessMediumLow),
                    expandFrom = Alignment.Top,
                ) + fadeIn(tween(180)),
                exit = shrinkVertically(
                    animationSpec = spring(dampingRatio = 0.88f, stiffness = Spring.StiffnessMediumLow),
                    shrinkTowards = Alignment.Top,
                ) + fadeOut(tween(140)),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    content = expandedContent,
                )
            }
        }
    }
}
