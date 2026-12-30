package dev.datapagan.heatmap

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraStatesTest {
    @Test
    fun countsDropsButNotStartup() {
        val states = CameraStates()
        for (tracking in listOf(false, false, true, true, false, true, false, false)) {
            states.add(tracking)
        }
        assertEquals("Frames tracked: 3 · not tracked: 5 · drops: 2", states.summary())
    }
}
