package dev.datapagan.heatmap

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FieldBoundsTest {
    // Deliberately use the original Wall.blocks without any broad-phase culling.
    private fun unindexed(p: Pt, samples: List<Sample>, walls: List<Wall>, radius: Float): Float? {
        val entries = samples.mapNotNull { s -> s.rssi?.let { s.p to it } }
        val exact = entries.filter { (q, _) -> (p - q).dot(p - q) < 1e-8f }
        if (exact.isNotEmpty()) return exact.map { it.second }.average().toFloat()
        val nearby = entries.filter { (q, _) ->
            (p - q).dot(p - q) <= radius * radius && walls.none { it.blocks(p, q) }
        }
        return if (nearby.isEmpty()) null
        else {
            val weights = nearby.map { (q, _) -> 1.0 / (p - q).dot(p - q) }
            (nearby.zip(weights).sumOf { (entry, weight) -> entry.second * weight } / weights.sum())
                .toFloat()
        }
    }

    @Test
    fun broadPhaseMatchesUnindexedCrossingPredicate() {
        val random = Random(42)
        fun point() = Pt(random.nextFloat() * 12 - 6, random.nextFloat() * 12 - 6)
        val samples = List(120) { Sample(point(), rssi = -40 - random.nextInt(50)) }
        val walls = List(60) { Wall(point(), point(), door = it % 9 == 0) }
        val queries = List(250) { point() } + samples.map { it.p }
        for (radius in listOf(.25f, 1f, 3f, 10f)) {
            val field = Field(Layer.Signal, samples, walls, radius)
            for (p in queries) {
                val expected = unindexed(p, samples, walls, radius)
                val actual = field.at(p)
                if (expected == null) assertNull(actual)
                else assertEquals(expected, requireNotNull(actual), 1e-4f)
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
    fun radiusBoundaryAndExactReadingsPreserveOriginalSemantics() {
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
