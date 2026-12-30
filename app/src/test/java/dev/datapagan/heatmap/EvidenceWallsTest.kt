package dev.datapagan.heatmap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidenceWallsTest {
    @Test
    fun crossingEndsAndCollinearPathAreRejectedButGapsAreUnknown() {
        val wall = Wall(Pt(0f, 0f), Pt(0f, 4f), estimated = true)
        val walls = listOf(wall)
        assertTrue(walls.clearOfPath(floatArrayOf(0f, .2f, .4f, 0f, -2f, 3.5f)).isEmpty())
        assertTrue(walls.clearOfPath(floatArrayOf(0f, 0f, 2f)).isEmpty())
        assertTrue(walls.clearOfPath(floatArrayOf(0f, 0f, 1f, 0f, 0f, 3f)).isEmpty())
        assertTrue(walls.clearOfPath(floatArrayOf(0f, -1f, 0f, 0f, 1f, 0f)).isEmpty())
        assertEquals(walls, walls.clearOfPath(floatArrayOf(0f, -1f, 2f, 1f, 1f, 2f)))
        assertEquals(walls, walls.clearOfPath(floatArrayOf(0f, 1f, 0f, 0f, 1f, 4f)))
    }
}
