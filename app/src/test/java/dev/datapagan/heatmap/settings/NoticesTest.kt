package dev.datapagan.heatmap.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import dev.datapagan.heatmap.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoticesTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun offlineNoticePageOpensFromSettingsAndReturns() = noticePage()

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp-mdpi", fontScale = 2f)
    fun noticePageAtDoubleTextSize() = noticePage()

    private fun noticePage() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Settings").performClick()
        val app = ui.activity.packageManager.getPackageInfo(ui.activity.packageName, 0)
        val version = app.versionName!!
        assertTrue(version.matches(Regex("""\d+\.\d+\.\d+(-debug)?""")))
        ui.onNodeWithText("Version $version").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Open-source notices").performScrollTo().performClick()
        ui.onNodeWithText("Open-source notices").assertIsDisplayed()
        ui.onNodeWithText("WiFi Heatmap source").performScrollTo().assertIsDisplayed()
        val inventory = ui.activity.assets.noticeInventory()
        assertTrue(inventory.contains("com.google.ar:core:"))
        assertTrue(inventory.contains("BSD-3-Clause"))
        assertTrue(inventory.contains("Apache-2.0"))
        assertTrue(inventory.contains("onnxruntime-android:1.32.0 · MIT"))
        ui.onNodeWithText("Mozilla Public License 2.0").performScrollTo().performClick()
        ui.onNodeWithText("Mozilla Public License 2.0").assertIsDisplayed()
        ui.onNodeWithText("Mozilla Public License Version 2.0", substring = true)
            .assertIsDisplayed()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Open-source notices").assertIsDisplayed()
        // The longest text there is.
        ui.onNodeWithText("ONNX Runtime third-party notices").performScrollTo().performClick()
        ui.onNodeWithText("THIRD PARTY SOFTWARE NOTICES", substring = true).assertIsDisplayed()
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(1000)
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Settings").assertIsDisplayed()
    }
}
