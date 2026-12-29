package dev.datapagan.heatmap

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExportDisclosureTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun disclosureTracksIdentifierPreferenceWithoutWritingDataStore() {
        val identifiers = mutableStateOf(false)
        val redacted = "CSV files omit access point IDs and test destinations."
        val included = "CSV files will include access point IDs and test destinations."
        ui.setContent { MaterialTheme { ExportDisclosure(identifiers.value) } }
        ui.onNodeWithText(redacted, substring = true).assertIsDisplayed()
        ui.onNodeWithText(included, substring = true).assertDoesNotExist()
        ui.runOnIdle { identifiers.value = true }
        ui.onNodeWithText(included, substring = true).assertIsDisplayed()
        ui.onNodeWithText(redacted, substring = true).assertDoesNotExist()
    }
}
