package dev.datapagan.heatmap

import dev.datapagan.heatmap.tracking.CameraStates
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

    @Test
    fun leavingTheAppIsNotADrop() {
        val states = CameraStates()
        states.add(true)
        states.resume()
        states.add(false)
        assertEquals("Frames tracked: 1 · not tracked: 1 · drops: 0", states.summary())
        states.add(true)
        states.add(false)
        assertEquals("Frames tracked: 2 · not tracked: 2 · drops: 1", states.summary())
    }
}
