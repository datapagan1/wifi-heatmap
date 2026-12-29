package dev.datapagan.heatmap

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SaveStatusTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun ordinaryPendingWritesNeverResizePlanAndFailedRetryRemainsVisible() {
        val writes = mutableStateOf<List<FloorWrite>>(emptyList())
        val floor = Floor("Home", "Ground")
        ui.setContent {
            HeatTheme(Prefs(theme = "Light", dynamic = false)) {
                Scaffold(bottomBar = { FailedSaveBar(writes.value, true) {} }) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding).testTag("plan"))
                }
            }
        }
        val plan = ui.onNodeWithTag("plan")
        val initial = plan.fetchSemanticsNode().boundsInRoot
        ui.runOnIdle { writes.value = listOf(FloorWrite(floor)) }
        assertEquals(initial, plan.fetchSemanticsNode().boundsInRoot)
        ui.onNodeWithText("Retry save").assertDoesNotExist()

        ui.runOnIdle { writes.value = listOf(FloorWrite(floor, failed = true)) }
        ui.onNodeWithText("Unsaved changes:", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Retry save").assertIsEnabled()
        ui.runOnIdle { writes.value = listOf(FloorWrite(floor, retrying = true)) }
        ui.onNodeWithText("Retrying save:", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Retry save").assertIsNotEnabled()

        ui.runOnIdle { writes.value = emptyList() }
        ui.onNodeWithText("Retry save").assertDoesNotExist()
        assertEquals(initial, plan.fetchSemanticsNode().boundsInRoot)
    }
}
