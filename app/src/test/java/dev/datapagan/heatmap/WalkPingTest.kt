package dev.datapagan.heatmap

import dev.datapagan.heatmap.network.observedApChanges
import dev.datapagan.heatmap.network.walkPing
import dev.datapagan.heatmap.network.withIdentifiers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class WalkPingTest {
    private val raw = Sample(Pt(1f, 2f), rssi = -67, apIdentityAvailable = false)

    @Test
    fun disabledProbeDoesNotRunOrSetOutcome() = runBlocking {
        val result = raw.walkPing(false) { error("Disabled probe must not run") }
        assertSame(raw, result)
        assertNull(result.pingOutcome)
    }

    @Test
    fun unexpectedFailurePreservesSignalAndMarksUnavailable() = runBlocking {
        val result = raw.walkPing(true) { throw IllegalStateException("test failure") }
        assertEquals(raw.copy(pingOutcome = PingOutcome.Unavailable), result)
        assertNull(result.bssid)
        assertNull(result.target)
    }

    @Test
    fun successAndDiscardArePreservedAndCancellationPropagates() = runBlocking {
        val discarded = raw.copy(pingOutcome = PingOutcome.ConnectionChanged)
        assertSame(discarded, raw.walkPing(true) { discarded })
        val measured = raw.copy(pingOutcome = PingOutcome.Measured, ping = 3f, loss = 0f)
        assertSame(measured, raw.walkPing(true) { measured })
        val cancellation = CancellationException("walk ended")
        try {
            raw.walkPing(true) { throw cancellation }
            fail("Cancellation must propagate")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
    }

    @Test
    fun unknownIdsDoNotBridgeAnObservedTransition() {
        val a = raw.copy(bssid = "ap-a")
        val b = raw.copy(bssid = "ap-b")
        assertEquals(0, listOf(a, raw, b).observedApChanges())
        assertEquals(0, listOf(a, raw.copy(bssid = "02:00:00:00:00:00"), b).observedApChanges())
        assertEquals(1, listOf(a, raw, b, a).observedApChanges())
        assertEquals(0, listOf(a, b).map { it.withIdentifiers(false) }.observedApChanges())
    }
}
