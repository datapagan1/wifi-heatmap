package dev.datapagan.heatmap.backup

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.datapagan.heatmap.FakeArgon2
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.MainActivity
import dev.datapagan.heatmap.Maps
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// The generated passphrase on screen, read from what a screen reader is told.
internal fun ComposeTestRule.generated() =
    onAllNodes(hasContentDescription("Group ", substring = true))
        .fetchSemanticsNodes()
        .also { assertEquals(7, it.size) }
        .joinToString("-") {
            it.config[SemanticsProperties.ContentDescription]
                .single()
                .substringAfter(": ")
                .replace(" ", "")
        }

// A small phone with the largest text.
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "w320dp-h568dp",
    fontScale = 2f,
    shadows = [FakeArgon2::class],
    instrumentedPackages = ["dev.datapagan.heatmap.Argon2"],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupPageTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun press(text: String) = ui.onNodeWithText(text).performScrollTo().performClick()

    private fun seen(text: String) =
        ui.onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()

    private fun openBackup(): Maps {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.save(Floor("Test home", "Ground")) }
        press("Ground")
        press("Details")
        press("Back up floor")
        return vm
    }

    private fun secure() = ui.runOnIdle { ui.activity.window.attributes.flags and FLAG_SECURE != 0 }

    // Saved instance state as Android would write it out, read back as text.
    private fun savedState(): String {
        val parcel = Parcel.obtain()
        ui.runOnIdle {
            val state = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(ui.activity, state)
            parcel.writeBundle(state)
        }
        // Saving stops the activity's lifecycle owner. Resume it for what comes next.
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val bytes = parcel.marshall().also { parcel.recycle() }
        // Strings are written in one or two bytes a character.
        return bytes.toString(Charsets.ISO_8859_1) + bytes.toString(Charsets.UTF_16LE)
    }

    private fun answer(uri: Uri) = ui.runOnIdle {
        val activity = shadowOf(ui.activity)
        activity.receiveResult(
            activity.nextStartedActivityForResult.intent,
            Activity.RESULT_OK,
            Intent().setData(uri),
        )
    }

    @Test
    fun aGeneratedPassphraseSealsTheBackupAndIsNeverSaved() {
        openBackup()
        assertTrue(secure())
        seen("nobody can open the backup")
        val passphrase = ui.generated()
        ui.onNodeWithText("Choose location").performScrollTo().assertIsNotEnabled()
        press("I have saved this passphrase")
        val state = savedState()
        assertTrue("Backup" in state) // The search does see what is saved.
        passphrase.split('-').forEach { assertFalse(it, it in state) }
        press("Choose location")
        val file = File(ui.activity.cacheDir, "floor.whbackup")
        answer(Uri.fromFile(file))
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("Backup saved.").fetchSemanticsNodes().isNotEmpty()
        }
        unlock(file.readBytes(), passphrase)
        assertFalse(secure())
    }

    @Test
    fun anOwnPassphraseIsAskedTwiceAndStaysHidden() {
        openBackup()
        press("My own")
        seen("Length alone does not make a passphrase strong")
        val fields = ui.onAllNodes(hasSetTextAction())
        fun enter(i: Int, text: String) {
            fields[i].performScrollTo().performTextClearance()
            fields[i].performTextInput(text)
        }
        enter(0, "short")
        seen("At least 12 characters")
        // 1,026 bytes, in both fields: longer than the format allows.
        for (i in 0..1) enter(i, "\u20ac".repeat(342))
        seen("This passphrase is too long")
        press("I have saved this passphrase")
        ui.onNodeWithText("Choose location").performScrollTo().assertIsNotEnabled()
        enter(0, "a private phrase")
        enter(1, "a private phrasf")
        seen("The passphrases differ")
        press("I have saved this passphrase")
        ui.onNodeWithText("Choose location").performScrollTo().assertIsNotEnabled()
        enter(1, "a private phrase")
        // The tick was for this passphrase, which is now entered twice.
        ui.onNodeWithText("Choose location").performScrollTo().assertIsEnabled()
        ui.waitForIdle()
        // What a screen reader is handed, not only what Compose keeps.
        for (node in fields.fetchSemanticsNodes()) {
            val info = ui.runOnIdle {
                (node.root as ViewRootForTest)
                    .view
                    .accessibilityNodeProvider
                    .createAccessibilityNodeInfo(node.id)!!
            }
            assertTrue(info.isPassword)
            assertFalse(info.text.toString(), "private" in info.text.toString())
        }
        assertFalse("private phrase" in savedState())
    }
}
