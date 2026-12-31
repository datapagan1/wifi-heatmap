package dev.datapagan.heatmap.rendering

import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.insertDoor
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeatmapValidationTest {
    private val divider = Wall(Pt(5f, 0f), Pt(5f, 6f))

    // Deterministic reference, not a radio propagation model. Each metric has a spatial gradient
    // and a different offset on the far side of the wall.
    private fun reference(p: Pt): Sample {
        val x = p.x
        val y = p.y
        val far = if (x > 5f) 1f else 0f
        return Sample(
            p,
            rssi = (-42f - 3f * x - 2f * y - 8f * far).roundToInt(),
            ping = 8f + 2f * x + y + 8f * far,
            loss = .25f * x + .5f * y + 3f * far,
            down = 145f - 7f * x - 4f * y - 14f * far,
            up = 65f - 3f * x - 2f * y - 8f * far,
        )
    }

    private val training =
        listOf(1f, 3f, 7f, 9f).flatMap { x ->
            listOf(1f, 3f, 5f).map { y -> reference(Pt(x, y)) }
        }
    private val heldOut =
        listOf(1.5f, 4.5f, 5.5f, 8.5f).flatMap { x ->
            listOf(1.5f, 3.5f).map { y -> reference(Pt(x, y)) }
        }

    @Test
    fun reportHeldOutErrorAndCoveragePerLayer() {
        // Independently calculated reference MAEs. Loose ceilings would miss equal weighting
        // or interpolation through the solid wall, even when those mutations lower the error.
        val expectedMae =
            mapOf(
                Layer.Signal to 2.369,
                Layer.Ping to 1.616,
                Layer.Loss to .234,
                Layer.Download to 5.691,
                Layer.Upload to 2.460,
            )
        assertTrue(training.none { known -> heldOut.any { it.p == known.p } })
        for (layer in Layer.entries) {
            val field = Field(layer, training, listOf(divider), 3f)
            val errors = heldOut.mapNotNull { target ->
                field.at(target.p)?.let { it - layer.read(target)!! }
            }
            val mae = errors.map(::abs).average()
            val rmse = sqrt(errors.map { it.toDouble() * it }.average())
            println(
                "${layer.name}: coverage=${errors.size}/${heldOut.size}, MAE=$mae, RMSE=$rmse ${layer.unit}"
            )
            assertEquals("${layer.title} coverage", heldOut.size, errors.size)
            assertEquals("${layer.title} MAE", expectedMae.getValue(layer), mae, .01)
        }
    }

    @Test
    fun wallsDoorsAndRadiusBoundariesApplyToEveryMetric() {
        val measured = reference(Pt(3f, 3f))
        val far = Pt(7f, 3f)
        val closed = listOf(divider)
        val open = closed.insertDoor(Pt(5f, 3f))
        for (layer in Layer.entries) {
            val expected = layer.read(measured)!!
            assertNull(Field(layer, listOf(measured), closed, 5f).at(far))
            val throughDoor = Field(layer, listOf(measured), open, 5f)
            assertEquals(expected, throughDoor.at(far)!!, .0001f)
            assertNull(throughDoor.at(Pt(7f, 1f)))

            val negative = measured.copy(p = Pt(-1f, -1f))
            val field = Field(layer, listOf(negative), emptyList(), 3f)
            assertEquals(expected, field.at(Pt(2f, -1f))!!, .0001f)
            assertEquals(expected, field.at(Pt(2.1f, -1f))!!, .0001f)
            assertTrue(field.estimate(Pt(2.1f, -1f))!!.support < 1f)
            assertNull(field.at(Pt(2.46f, -1f)))
        }
    }

    @Test
    fun scalingAndCoincidentReadingsPreserveEachLayer() {
        val floor =
            Floor(
                "Fixture",
                "Grid",
                walls = listOf(divider),
                surveys = listOf(Survey(samples = training)),
            )
        val scaled = floor.scaled(2f)
        val first = reference(Pt(1f, 1f))
        val second = reference(Pt(3f, 3f)).copy(p = first.p)
        for (layer in Layer.entries) {
            val before = Field(layer, floor.surveys.single().samples, floor.walls, 3f)
            val after = Field(layer, scaled.surveys.single().samples, scaled.walls, 6f)
            heldOut.forEach { target ->
                assertEquals(before.at(target.p)!!, after.at(target.p * 2f)!!, .0001f)
            }
            val coincident = Field(layer, listOf(first, second), emptyList(), 3f)
            val mean = (layer.read(first)!! + layer.read(second)!!) / 2
            assertEquals(mean, coincident.at(first.p)!!, .0001f)
        }
    }

    @Test
    fun missingMetricsDoNotBecomeZeroOrInventCoverage() {
        val signalOnly = Sample(Pt(1f, 1f), rssi = -60)
        val all = reference(Pt(3f, 3f))
        for (layer in Layer.entries) {
            val field = Field(layer, listOf(signalOnly, all), emptyList(), 1f)
            if (layer == Layer.Signal) assertEquals(-60f, field.at(signalOnly.p)!!, .0001f)
            else assertNull(field.at(signalOnly.p))
            assertNotNull(field.at(all.p))
            assertNull(field.at(Pt(2f, 2f)))
        }
    }
}
