package io.github.artcraftandroid.capcraft.ui.glass

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SquircleShapeTest {

    private val density = Density(density = 1f, fontScale = 1f)

    @Test
    fun zeroRadiusReturnsNullCornersForRectangleFallback() {
        val shape = SquircleShape(0.dp)
        assertNull(shape.resolveSquircleCorners(200f, 100f, LayoutDirection.Ltr, density))
    }

    @Test
    fun cornerSmoothingFollowsOnePlusSmoothingExtensionAndContinuousArc() {
        val shape = SquircleShape(radius = 20.dp, smoothing = 0.6f)
        val corners = shape.resolveSquircleCorners(400f, 200f, LayoutDirection.Ltr, density)!!

        // Unclamped: each corner extends (1 + 0.6) * 20 = 32 px along the edge.
        assertEquals(20f, corners.tl.r, 0.01f)
        assertEquals(0.6f, corners.tl.s, 0.001f)
        assertEquals(32f, corners.tl.p, 0.01f)

        // Two cubic transitions plus central circular arc: 90 - 2*(45 * 0.6) = 36 deg
        assertEquals(27f, corners.tl.alphaDeg, 0.01f)
        assertEquals(36f, corners.tl.arcSweep, 0.01f)
        assertTrue(corners.tl.p >= corners.tl.x1)
        assertTrue(corners.tl.x1 >= corners.tl.x2)
        assertTrue(corners.tl.x2 >= corners.tl.x3)
    }

    @Test
    fun rtlMirrorsStartAndEndCorners() {
        val shape = SquircleShape(topStart = 28.dp, topEnd = 0.dp, bottomEnd = 16.dp, bottomStart = 4.dp)
        val ltr = shape.resolveSquircleCorners(400f, 200f, LayoutDirection.Ltr, density)!!
        val rtl = shape.resolveSquircleCorners(400f, 200f, LayoutDirection.Rtl, density)!!

        assertEquals(ltr.tl.r, rtl.tr.r, 0.01f)
        assertEquals(ltr.tr.r, rtl.tl.r, 0.01f)
        assertEquals(ltr.bl.r, rtl.br.r, 0.01f)
        assertEquals(ltr.br.r, rtl.bl.r, 0.01f)
    }

    @Test
    fun capsuleClampsLargeRadiiCleanlyWithoutOverflow() {
        val corners = SquircleShape.Capsule.resolveSquircleCorners(300f, 62f, LayoutDirection.Ltr, density)!!
        assertEquals(31f, corners.tl.r, 0.01f)
        assertEquals(31f, corners.tr.r, 0.01f)
        assertEquals(31f, corners.bl.r, 0.01f)
        assertEquals(31f, corners.br.r, 0.01f)
        assertTrue(corners.tl.p + corners.tr.p <= 300.01f)
        assertTrue(corners.tl.p + corners.bl.p <= 62.01f)
    }

    @Test
    fun shapeEqualityMatchesParameters() {
        assertEquals(
            SquircleShape(topStart = 28.dp, topEnd = 28.dp),
            SquircleShape(topStart = 28.dp, topEnd = 28.dp, smoothing = 0.6f),
        )
        assertNotEquals(SquircleShape(16.dp, smoothing = 0.6f), SquircleShape(16.dp, smoothing = 0.3f))
    }
}
