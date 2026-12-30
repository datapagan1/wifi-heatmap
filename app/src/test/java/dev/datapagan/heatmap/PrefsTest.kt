package dev.datapagan.heatmap

import org.junit.Assert.assertEquals
import org.junit.Test

class PrefsTest {
    @Test
    fun retiringImuExperimentPreservesOtherSettings() {
        val old =
            """
            {"theme":"Dark","feet":true,"imuExperiment":true,"probe":false,
             "recordingOff":["camera_video"]}
            """
                .trimIndent()
        val expected =
            Prefs(theme = "Dark", feet = true, probe = false, recordingOff = setOf("camera_video"))
        assertEquals(expected, prefsJson.decodeFromString<Prefs>(old))
        assertEquals(
            expected,
            prefsJson.decodeFromString<Prefs>(prefsJson.encodeToString(expected)),
        )
    }
}
