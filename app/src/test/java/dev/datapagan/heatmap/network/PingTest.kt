package dev.datapagan.heatmap.network

import dev.datapagan.heatmap.PingOutcome
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import org.junit.Assert.*
import org.junit.Test

class PingTest {
    private val sample = Sample(Pt(1f, 2f), rssi = -68)

    @Test
    fun packetLossAndReplyMean() {
        val result =
            parsePing(
                """
            64 bytes from router: icmp_seq=1 ttl=64 time=1.5 ms
            64 bytes from router: icmp_seq=3 ttl=64 time=4.5 ms
            3 packets transmitted, 2 received, 33.3333% packet loss, time 504ms
        """,
                sample,
                "router",
            )
        assertEquals(3f, result.ping!!)
        assertEquals(33.3333f, result.loss!!)
        assertEquals("router", result.target)
        assertEquals(PingOutcome.Measured, result.pingOutcome)
    }

    @Test
    fun blockedAndUnavailableDiffer() {
        val lost = parsePing("3 packets transmitted, 0 received, 100% packet loss", sample, null)
        assertNull(lost.ping)
        assertEquals(100f, lost.loss!!)
        assertEquals(PingOutcome.Measured, lost.pingOutcome)
        val unavailable = parsePing("Permission denied", sample, null)
        assertNull(unavailable.loss)
        assertEquals(PingOutcome.Unavailable, unavailable.pingOutcome)
    }
}
