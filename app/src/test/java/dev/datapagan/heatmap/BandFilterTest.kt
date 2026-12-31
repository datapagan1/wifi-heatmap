package dev.datapagan.heatmap

import dev.datapagan.heatmap.rendering.Field
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BandFilterTest {
    @Test
    fun availableBandsArePresentOrderedAndIncludeUnknownOnce() {
        val survey =
            Survey(
                samples =
                    listOf(
                        Sample(Pt(0f, 0f), frequency = 6100),
                        Sample(Pt(1f, 0f), frequency = 5500),
                        Sample(Pt(2f, 0f), frequency = 2412),
                        Sample(Pt(3f, 0f)),
                        Sample(Pt(4f, 0f), frequency = 5900),
                        Sample(Pt(5f, 0f), frequency = 0),
                    )
            )

        assertEquals(
            listOf("2.4 GHz", "5 GHz", "6 GHz", "Band unknown"),
            survey.availableBands(),
        )
    }

    @Test
    fun explicitBandFiltersUnknownAndKnownSamplesWithoutChangingSurveyMetadata() {
        val samples =
            listOf(
                Sample(Pt(0f, 0f), rssi = -60, frequency = 2412),
                Sample(Pt(1f, 0f), rssi = -70, frequency = 5500),
                Sample(Pt(2f, 0f), rssi = -80),
                Sample(Pt(3f, 0f), rssi = -85, frequency = 5900),
            )
        val survey =
            Survey(samples = samples, geometry = true, ssid = "Home", hasUnverifiedReadings = true)

        assertSame(survey, survey.filteredByBand(null))
        val unknown = survey.filteredByBand("Band unknown")

        assertEquals(listOf(samples[2], samples[3]), unknown.samples)
        assertEquals(survey.id, unknown.id)
        assertEquals(survey.started, unknown.started)
        assertEquals(survey.geometry, unknown.geometry)
        assertEquals(survey.ssid, unknown.ssid)
        assertEquals(survey.hasUnverifiedReadings, unknown.hasUnverifiedReadings)
        assertEquals(samples, survey.samples)
    }

    @Test
    fun emptySurveyAndEmptyLayerStayEmpty() {
        val survey = Survey()

        assertEquals(emptyList<String>(), survey.availableBands())
        assertEquals(emptyList<Sample>(), survey.filteredByBand("5 GHz").samples)
        assertNull(bandLabel(Layer.Download, listOf(Sample(Pt(0f, 0f), frequency = 5500))))
    }

    @Test
    fun filteredAndCombinedFieldsKeepRedactedReadingsSeparateByBand() {
        val point = Pt(1f, 1f)
        val survey =
            Survey(
                samples =
                    listOf(
                        Sample(point, rssi = -50, frequency = 2412),
                        Sample(point, rssi = -60, frequency = 5500),
                        Sample(point, rssi = -70, frequency = 6100),
                        Sample(point, rssi = -80, frequency = null),
                    )
            )

        fun value(band: String?) =
            Field(Layer.Signal, survey.filteredByBand(band).samples, emptyList(), 3f).at(point)!!

        assertTrue(survey.samples.all { it.bssid == null })
        assertEquals(-65f, value(null), 0f)
        assertEquals(-50f, value("2.4 GHz"), 0f)
        assertEquals(-60f, value("5 GHz"), 0f)
        assertEquals(-70f, value("6 GHz"), 0f)
        assertEquals(-80f, value("Band unknown"), 0f)
    }
}
