package dev.datapagan.heatmap

import org.junit.Assert.assertEquals
import org.junit.Test

class WalkSupportTest {
    @Test
    fun cameraIsDefaultOnlyWhenSupportIsConfirmed() {
        assertEquals("Walk & Scan", surveyStartMode(WalkSupport.Supported, null))
        for (support in
            listOf(WalkSupport.Checking, WalkSupport.Unknown, WalkSupport.Unsupported)) {
            assertEquals("Draw", surveyStartMode(support, null))
        }
    }

    @Test
    fun lateCapabilityResultNeverOverwritesUserChoice() {
        for (choice in listOf("Draw", "Import", "Walk & Scan")) {
            for (support in WalkSupport.entries) {
                assertEquals(choice, surveyStartMode(support, choice))
            }
        }
    }
}
