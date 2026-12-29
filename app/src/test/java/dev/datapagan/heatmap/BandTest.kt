package dev.datapagan.heatmap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BandTest {
    private fun label(vararg mhz: Int?) =
        bandLabel(Layer.Signal, mhz.map { Sample(Pt(0f, 0f), rssi = -60, frequency = it) })

    @Test
    fun everyCombination() {
        assertEquals("2.4 GHz", label(2412, 2462))
        assertEquals("5 GHz", label(5180))
        assertEquals("6 GHz", label(5955))
        assertEquals("Mixed bands: 2.4 and 5 GHz", label(5180, 2412))
        assertEquals("Mixed bands: 2.4, 5 and 6 GHz", label(5955, 5180, 2412))
        assertEquals("5 GHz and unknown band", label(5180, null))
        assertEquals("Mixed bands: 5 and 6 GHz, and unknown band", label(null, 5955, 5180))
        assertEquals("Band unknown", label(null, 900, 60480))
        assertNull(label())
    }

    @Test
    fun bandEdges() {
        for ((band, edges) in
            mapOf("2.4" to (2400 to 2500), "5" to (5150 to 5895), "6" to (5925 to 7125))) {
            assertEquals("$band GHz", label(edges.first))
            assertEquals("$band GHz", label(edges.second))
            assertEquals("Band unknown", label(edges.first - 1, edges.second + 1))
        }
    }

    @Test
    fun onlyReadingsWithAValueOnTheLayerCount() {
        val samples =
            listOf(
                Sample(Pt(0f, 0f), rssi = -60, frequency = 2412),
                Sample(Pt(1f, 1f), ping = 20f, frequency = 5180),
            )
        assertEquals("2.4 GHz", bandLabel(Layer.Signal, samples))
        assertEquals("5 GHz", bandLabel(Layer.Ping, samples))
        assertNull(bandLabel(Layer.Upload, samples))
    }
}
