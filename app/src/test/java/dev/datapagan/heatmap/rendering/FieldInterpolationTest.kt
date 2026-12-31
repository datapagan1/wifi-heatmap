package dev.datapagan.heatmap.rendering

import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Wall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldInterpolationTest {
    private val first = Sample(Pt(0f, 0f), rssi = -40)
    private val second = Sample(Pt(2.1f, 0f), rssi = -80)

    @Test
    fun gapBetweenReadingsHasContinuousValueAndFadingSupport() {
        val field = Field(Layer.Signal, listOf(first, second), emptyList(), 1f)
        assertEquals(-60f, field.at(Pt(1.05f, 0f))!!, .0001f)
        var previous = -40f
        for (i in 0..2100) {
            val estimate = requireNotNull(field.estimate(Pt(i / 1000f, 0f)))
            assertTrue(estimate.support > .5f)
            assertTrue(kotlin.math.abs(estimate.value - previous) < .5f)
            previous = estimate.value
        }
        assertEquals(-80f, previous, .0001f)
    }

    @Test
    fun loneReadingFadesToTransparentWithoutChangingItsValue() {
        val field = Field(Layer.Signal, listOf(first), emptyList(), 1f)
        assertEquals(1f, field.estimate(Pt(1f, 0f))!!.support, 0f)
        val middle = field.estimate(Pt(1.075f, 0f))!!
        assertEquals(-40f, middle.value, 0f)
        assertTrue(middle.support in 0.4f..0.6f)
        val edge = field.estimate(Pt(1.149f, 0f))!!
        assertTrue(edge.support < .001f)
        assertEquals(0, edge.argb(Layer.Signal.rgb(edge.value)))
        assertNull(field.at(Pt(1.16f, 0f)))
    }

    @Test
    fun estimatedBarrierWeakensWithoutErasingAndConfirmedBarrierWins() {
        val wall = Wall(Pt(1f, -2f), Pt(1f, 2f), estimated = true)
        val p = Pt(1.5f, 0f)
        val only = Field(Layer.Signal, listOf(first), listOf(wall), 2f).estimate(p)!!
        assertEquals(-40f, only.value, 0f)
        assertEquals(.25f, only.support, 0f)
        assertEquals(only, Field(Layer.Signal, listOf(first), listOf(wall, wall), 2f).estimate(p))
        val mixed = Field(Layer.Signal, listOf(first, second), listOf(wall), 2f).estimate(p)!!
        val open = Field(Layer.Signal, listOf(first, second), emptyList(), 2f).estimate(p)!!
        assertTrue(mixed.value < open.value)
        assertEquals(1f, mixed.support, 0f)
        for (walls in
            listOf(
                listOf(wall, wall.copy(estimated = false)),
                listOf(wall.copy(estimated = false), wall),
            )) {
            assertNull(Field(Layer.Signal, listOf(first), walls, 2f).estimate(p))
        }
        assertEquals(
            1f,
            Field(Layer.Signal, listOf(first), listOf(wall.copy(door = true)), 2f)
                .estimate(p)!!
                .support,
            0f,
        )
    }
}
