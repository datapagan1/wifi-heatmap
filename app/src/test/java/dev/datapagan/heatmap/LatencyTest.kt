package dev.datapagan.heatmap

import dev.datapagan.heatmap.network.parsePing
import dev.datapagan.heatmap.rendering.Field
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LatencyTest {
    @Test
    fun knownLatencyAndLossReferencesReachTheirSpatialFields() {
        val first =
            parsePing(
                """
                64 bytes from router: icmp_seq=1 ttl=64 time=5 ms
                1 packets transmitted, 1 received, 0% packet loss
                """
                    .trimIndent(),
                Sample(Pt(0f, 0f)),
                null,
            )
        val second =
            parsePing(
                """
                64 bytes from router: icmp_seq=1 ttl=64 time=4 ms
                64 bytes from router: icmp_seq=2 ttl=64 time=8 ms
                4 packets transmitted, 2 received, 50% packet loss
                """
                    .trimIndent(),
                Sample(Pt(1f, 0f)),
                null,
            )

        assertEquals(5f, first.ping!!, 0f)
        assertEquals(0f, first.loss!!, 0f)
        assertEquals(6f, second.ping!!, 0f)
        assertEquals(50f, second.loss!!, 0f)
        assertEquals(
            5.5f,
            Field(Layer.Ping, listOf(first, second), emptyList(), 2f).at(Pt(.5f, 0f))!!,
            .001f,
        )
        assertEquals(
            25f,
            Field(Layer.Loss, listOf(first, second), emptyList(), 2f).at(Pt(.5f, 0f))!!,
            .001f,
        )
    }

    @Test
    fun refusedProbeAndTotalPacketLossDoNotInventLatency() {
        val point = Pt(2f, 3f)
        val refused = parsePing("Permission denied", Sample(point), null)
        val lost =
            parsePing(
                "3 packets transmitted, 0 received, 100% packet loss",
                Sample(point),
                null,
            )

        assertEquals(PingOutcome.Unavailable, refused.pingOutcome)
        assertNull(refused.ping)
        assertNull(refused.loss)
        assertNull(Field(Layer.Ping, listOf(refused), emptyList(), 2f).at(point))
        assertSame(PingOutcome.Measured, lost.pingOutcome)
        assertNull(lost.ping)
        assertEquals(100f, lost.loss!!, 0f)
        assertNull(Field(Layer.Ping, listOf(lost), emptyList(), 2f).at(point))
        assertEquals(100f, Field(Layer.Loss, listOf(lost), emptyList(), 2f).at(point)!!, 0f)
    }
}
