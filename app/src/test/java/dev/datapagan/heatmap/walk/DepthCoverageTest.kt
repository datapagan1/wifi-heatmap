package dev.datapagan.heatmap.walk

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.evidence.square
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DepthCoverageTest {
    @Test
    fun hintOnlyAfterThreeSecondsWithoutDepth() {
        assertNull("paused, lost or no depth", depthHint(null))
        assertNull(depthHint(0))
        assertNull(depthHint(2999))
        assertEquals("No new depth used for 3 s. Step sideways, facing a wall.", depthHint(3000))
        assertEquals("No new depth used for 12 s. Step sideways, facing a wall.", depthHint(12_999))
    }

    @Test
    fun marksLieAroundThePersonAndExactDepthWins() {
        val image = ImageBitmap(200, 100)
        val exact = setOf(square(-3, 1))
        val smoothed = setOf(square(-3, 1), square(-2, 1))
        // 100 pixels per metre with (-0.5, 0.25) in the middle, so a square is 25 pixels wide.
        CanvasDrawScope().draw(
            Density(1f),
            LayoutDirection.Ltr,
            Canvas(image),
            Size(200f, 100f),
        ) {
            drawSeen(Pt(-.5f, .25f), 100f, exact to smoothed, Color.Black)
        }
        val pixels = image.toPixelMap()
        fun alpha(x: Int, y: Int) = pixels[x, y].alpha
        assertTrue(alpha(87, 62) > alpha(112, 62)) // left of the middle: exact, right: smoothed
        assertTrue(alpha(112, 62) > 0f)
        for ((x, y) in listOf(87 to 37, 62 to 62, 137 to 62, 87 to 87)) assertEquals(
            "$x $y",
            0f,
            alpha(x, y),
            0f,
        )
    }
}
