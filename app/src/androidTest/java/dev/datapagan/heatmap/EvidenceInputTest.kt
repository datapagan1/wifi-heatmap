package dev.datapagan.heatmap

import dev.datapagan.heatmap.evidence.DepthEvidence
import dev.datapagan.heatmap.evidence.EvidencePath
import dev.datapagan.heatmap.evidence.EvidencePoint
import dev.datapagan.heatmap.evidence.clearOfPath
import dev.datapagan.heatmap.walk.tidyWalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidenceInputTest {
    @Test
    fun kotlinRayGridFitsWallThroughNativeContract() {
        val grid = DepthEvidence()
        repeat(3) { grid.updateFloor(0f) }
        val route = EvidencePath()
        repeat(60) { index ->
            val z = (index + .5f) * .05f
            val origin = EvidencePoint(.5f, 1.4f, z)
            repeat(8) { band ->
                grid.add(origin, EvidencePoint(-.975f, (band + .5f) * .25f, z), 255)
            }
            grid.finishFrame()
            route.add(origin.x, origin.z, index * 150L)
        }
        val native = DepthWalls.extract(grid.snapshot(), route.snapshot())
        val fitted = tidyWalls(native).clearOfPath(route.snapshot())
        assertFalse(fitted.isEmpty())
        assertTrue(
            fitted.any { wall ->
                kotlin.math.abs(wall.a.x + .975f) < .15f &&
                    kotlin.math.abs(wall.b.x + .975f) < .15f &&
                    (wall.b - wall.a).length() > 2.7f
            }
        )
        assertEquals(fitted, fitted.clearOfPath(route.snapshot()))
    }
}
