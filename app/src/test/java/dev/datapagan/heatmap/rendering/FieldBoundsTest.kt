package dev.datapagan.heatmap.rendering

import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Wall
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FieldBoundsTest {
    // Independent full scan, with no spatial index or broad-phase culling.
    private fun unindexed(
        p: Pt,
        samples: List<Sample>,
        walls: List<Wall>,
        radius: Float,
    ): FieldEstimate? {
        val entries = samples.mapNotNull { s -> s.rssi?.let { s.p to it.toFloat() } }
        val exact = entries.filter { (q, _) -> (p - q).dot(p - q) < 1e-8f }
        return if (exact.isNotEmpty())
            FieldEstimate(exact.map { it.second }.average().toFloat(), 1f)
        else unindexedEstimate(p, entries, walls, radius)
    }

    private fun unindexedEstimate(
        p: Pt,
        entries: List<Pair<Pt, Float>>,
        walls: List<Wall>,
        radius: Float,
    ): FieldEstimate? {
        val outer = radius * 1.15f
        val weighted = entries.mapNotNull { (q, v) ->
            val d2 = (p - q).dot(p - q)
            if (d2 >= outer * outer || walls.any { !it.estimated && it.blocks(p, q) })
                return@mapNotNull null
            val t = ((outer * outer - d2) / (outer * outer - radius * radius)).coerceAtMost(1f)
            val support =
                t *
                    t *
                    (3f - 2f * t) *
                    if (walls.any { it.estimated && it.blocks(p, q) }) .25f else 1f
            Triple(v, support.toDouble() / d2, support)
        }
        if (weighted.isEmpty()) return null
        return FieldEstimate(
            (weighted.sumOf { it.first * it.second } / weighted.sumOf { it.second }).toFloat(),
            weighted.maxOf { it.third },
        )
    }

    @Test
    fun broadPhaseMatchesUnindexedCrossingPredicate() {
        val random = Random(42)
        fun point() = Pt(random.nextFloat() * 12 - 6, random.nextFloat() * 12 - 6)
        val samples = List(120) { Sample(point(), rssi = -40 - random.nextInt(50)) }
        val walls = List(60) { Wall(point(), point(), door = it % 9 == 0, estimated = it % 3 == 0) }
        val queries = List(250) { point() } + samples.map { it.p }
        for (radius in listOf(.25f, 1f, 3f, 10f)) {
            val field = Field(Layer.Signal, samples, walls, radius)
            for (p in queries) {
                val expected = unindexed(p, samples, walls, radius)
                val actual = field.estimate(p)
                if (expected == null) assertNull(actual)
                else {
                    requireNotNull(actual)
                    assertEquals(expected.value, actual.value, 1e-4f)
                    assertEquals(expected.support, actual.support, 1e-4f)
                }
            }
        }
    }

    @Test
    fun narrowGapIsNotMergedAndDuplicateWallsDoNotChangeCoverage() {
        val samples = listOf(Sample(Pt(-1f, 0f), rssi = -60))
        val a = Wall(Pt(0f, -2f), Pt(0f, -.05f))
        val b = Wall(Pt(0f, .05f), Pt(0f, 2f))
        val walls = listOf(a, b, a.copy(a = a.b, b = a.a))
        val field = Field(Layer.Signal, samples, walls, 3f)
        assertEquals(-60f, requireNotNull(field.at(Pt(1f, 0f))), 0f)
        assertNull(field.at(Pt(1f, 1f)))
        assertNull(field.at(Pt(1f, -1f)))
    }

    @Test
    fun nominalRadiusAndExactReadingsPreserveOriginalSemantics() {
        val p = Pt(-1f, 0f)
        val samples = listOf(Sample(p, rssi = -50), Sample(p, rssi = -70))
        val wall = Wall(Pt(0f, -1f), Pt(0f, 1f))
        assertEquals(-60f, requireNotNull(Field(Layer.Signal, samples, listOf(wall), 2f).at(p)), 0f)
        assertNull(Field(Layer.Signal, samples, listOf(wall), 2f).at(Pt(1f, 0f)))
        assertEquals(
            -60f,
            requireNotNull(
                Field(Layer.Signal, samples, listOf(wall.copy(door = true)), 2f).at(Pt(1f, 0f))
            ),
            0f,
        )
    }
}
