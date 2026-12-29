package dev.datapagan.heatmap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloorWriteTest {
    @Test
    fun staleCompletionCannotReplaceNewerSnapshot() {
        val first = FloorWrite(Floor("House", "Ground"))
        val second = FloorWrite(first.floor.copy(name = "Updated"))
        val other = FloorWrite(Floor("House", "Upper"))
        val latest = mapOf(second.floor.id to second, other.floor.id to other)
        assertEquals(latest, completeFloorWrite(latest, first, false))
        assertEquals(latest, completeFloorWrite(latest, first, true))
        val failed = completeFloorWrite(latest, second, false)
        assertTrue(failed.getValue(second.floor.id).failed)
        assertEquals(second.floor, failed.getValue(second.floor.id).floor)
        assertFalse(failed.getValue(other.floor.id).failed)
        // A later durable walk resolution may acknowledge a failed checkpoint by its token.
        assertEquals(mapOf(other.floor.id to other), completeFloorWrite(failed, second, true))
    }

    @Test
    fun retryHasNewIdentityEvenForIdenticalData() {
        val original = FloorWrite(Floor("House", "Ground"))
        val retry = FloorWrite(original.floor, retrying = true)
        val state = mapOf(retry.floor.id to retry)
        assertEquals(state, completeFloorWrite(state, original, false))
        val failedAgain = completeFloorWrite(state, retry, false).getValue(retry.floor.id)
        assertTrue(failedAgain.failed)
        assertFalse(failedAgain.retrying)
        assertTrue(completeFloorWrite(state, retry, true).isEmpty())
    }
}
