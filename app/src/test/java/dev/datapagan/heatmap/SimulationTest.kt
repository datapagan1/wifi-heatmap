package dev.datapagan.heatmap

import dev.datapagan.heatmap.network.parsePing
import dev.datapagan.heatmap.rendering.Field
import java.io.StringWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SimulationTest {
    @Test
    fun walkThroughDoorWithRoamingAndPacketLoss() {
        val divider = Wall(Pt(4f, 0f), Pt(4f, 5f))
        val walls = listOf(divider).insertDoor(Pt(4f, 2f))
        val samples =
            listOf(-45, -70, -84, -50).mapIndexed { i, dbm ->
                val raw =
                    Sample(
                        Pt(i * 2f + 1, 2f),
                        time = i * 1000L,
                        rssi = dbm,
                        bssid = if (i < 3) "east" else "west",
                        automatic = true,
                    )
                val replies =
                    if (i == 2) "0 received, 100% packet loss"
                    else "3 received, 0% packet loss\ntime=5.0 ms"
                parsePing("3 packets transmitted, $replies", raw, null)
            }
        val signal = Field(Layer.Signal, samples, walls, 2f)
        assertEquals(-77f, signal.at(Pt(4f, 2f))!!)
        assertEquals(-84f, signal.at(Pt(5f, 2f))!!)
        assertNull(signal.at(Pt(5f, 5f)))
        assertEquals(100f, Field(Layer.Loss, samples, walls, 2f).at(Pt(5f, 2f))!!)
        assertNull(Field(Layer.Ping, samples, walls, 1f).at(Pt(5f, 2f)))
        val out = StringWriter()
        csv(Survey(samples = samples), true, out)
        val nodes = out.toString().trim().lines().drop(1).map { it.split(',')[12] }
        assertEquals(listOf("east", "east", "east", "west"), nodes)
    }
}
