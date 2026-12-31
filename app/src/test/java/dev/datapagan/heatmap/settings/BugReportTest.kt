package dev.datapagan.heatmap.settings

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.MainActivity
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.walk.WalkSupport
import dev.datapagan.heatmap.walk.knownDepthSupport
import dev.datapagan.heatmap.walk.knownWalkSupport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBuild

private const val TYPED = "Line one\nA & B #3 1+1=2 %20 ? Ελληνικά 日本語"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BugReportTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Before
    @After
    fun forgetSupport() {
        knownWalkSupport = null
        knownDepthSupport = null
    }

    private fun open() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Report a bug").performScrollTo().performClick()
    }

    private fun field() = ui.onNode(hasSetTextAction())

    private fun press(label: String) = ui.onNodeWithText(label).performScrollTo().performClick()

    private fun template(ar: String, depth: String): String {
        val app = ui.activity.packageManager.getPackageInfo(ui.activity.packageName, 0)
        return "What happened:\n\n\nWhat I expected:\n\n\nSteps to reproduce:\n\n\n" +
            "App version: ${app.versionName}\n" +
            "Android: 15 (API 35)\n" +
            "Phone: Example Phone 1\n" +
            "AR support: $ar\n" +
            "Depth support: $depth"
    }

    private fun phone() {
        ShadowBuild.setManufacturer("Example")
        ShadowBuild.setModel("Phone 1")
        ShadowBuild.setVersionRelease("15")
    }

    @Test
    fun reportHoldsOnlyTheListedFactsAndOpeningItContactsNobody() {
        phone()
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val survey =
            Survey(
                ssid = "Private network",
                samples =
                    listOf(
                        Sample(
                            Pt(1f, 2f),
                            rssi = -65,
                            bssid = "aa:bb:cc:dd:ee:ff",
                            target = "private.example",
                        )
                    ),
            )
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle {
            vm.save(Floor("Secret house", "Secret floor", surveys = listOf(survey)))
        }
        open()
        ui.runOnIdle {
            val text = template("unknown", "unknown")
            assertEquals(text, bugReportTemplate(ui.activity))
        }
        field().assertTextContains(template("unknown", "unknown"))
        ui.runOnIdle { assertNull(shadowOf(ui.activity).nextStartedActivity) }
        assertNull(knownWalkSupport)
    }

    @Test
    fun reportUsesSupportTheAppAlreadyKnows() {
        phone()
        knownWalkSupport = WalkSupport.Supported
        knownDepthSupport = false
        assertEquals(template("supported", "not supported"), bugReportTemplate(ui.activity))
    }

    @Test
    fun linkRoundTripsTypedText() {
        val uri = Uri.parse(issueUrl(TYPED))
        assertEquals("/datapagan1/wifi-heatmap/issues/new", uri.path)
        assertEquals(setOf("title", "body"), uri.queryParameterNames)
        assertEquals("Bug report", uri.getQueryParameter("title"))
        assertEquals(TYPED, uri.getQueryParameter("body"))
        assertNull(uri.fragment)

        open()
        field().performTextReplacement(TYPED)
        press("Open on GitHub")
        ui.runOnIdle {
            val sent = shadowOf(ui.activity).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, sent.action)
            assertEquals(TYPED, sent.data!!.getQueryParameter("body"))
        }
    }

    @Test
    fun missingBrowserKeepsTheTextAndSharingStillWorks() {
        open()
        field().performTextReplacement(TYPED)
        shadowOf(ui.activity.application).checkActivities(true)
        press("Open on GitHub")
        ui.onNodeWithText("No browser found.", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        field().assertTextContains(TYPED)
        press("Share or copy")
        ui.onNodeWithText("No app to share with was found.", substring = true).assertExists()
        ui.onNodeWithText("No browser found.", substring = true).assertDoesNotExist()
        field().assertTextContains(TYPED)
        shadowOf(ui.activity.application).checkActivities(false)
        press("Share or copy")
        ui.runOnIdle {
            val chooser = shadowOf(ui.activity).nextStartedActivity
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals(TYPED, send.getStringExtra(Intent.EXTRA_TEXT))
        }
    }

    @Test
    fun typedTextSurvivesRecreationAndLeavingThePage() {
        open()
        field().performTextReplacement(TYPED)
        ui.activityRule.scenario.recreate()
        field().assertTextContains(TYPED)
        ui.onNodeWithContentDescription("Back").performClick()
        press("Report a bug")
        field().assertTextContains(TYPED)
        field().performTextReplacement("")
        field().assertTextContains("")
        ui.onNodeWithText("What happened:", substring = true).assertDoesNotExist()
    }

    @Test
    fun discardedTextIsGoneAndTheReportStartsAfresh() {
        phone()
        open()
        ui.onNodeWithText("Discard my text").performScrollTo().assertIsNotEnabled()
        field().performTextReplacement(TYPED)
        press("Discard my text")
        field().assertTextContains(template("unknown", "unknown"))
        ui.activityRule.scenario.recreate()
        field().assertTextContains(template("unknown", "unknown"))
    }

    @Test
    fun textOverTheLimitIsRefusedWithAMessageAndNeverCut() {
        open()
        val full = "a".repeat(MAX_REPORT_CHARS)
        field().performTextReplacement(full)
        ui.onNodeWithText("That change was not made", substring = true).assertDoesNotExist()
        field().performTextReplacement("$TYPED$full")
        ui.onNodeWithText("That change was not made", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        field().assertTextContains(full)
        field().performTextReplacement(TYPED)
        ui.onNodeWithText("That change was not made", substring = true).assertDoesNotExist()
        field().assertTextContains(TYPED)
    }

    @Test
    fun longTextIsNotCutIntoALink() {
        open()
        val fits = "a".repeat(MAX_ISSUE_URL_CHARS - issueUrl("").length)
        field().performTextReplacement(fits)
        ui.onNodeWithText("Open on GitHub").performScrollTo().assertIsEnabled()
        ui.onNodeWithText("Too long for a GitHub link.", substring = true).assertDoesNotExist()
        // The same length on screen, but longer in the link.
        val long = fits.dropLast(1) + "é"
        field().performTextReplacement(long)
        ui.onNodeWithText("Open on GitHub").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("Too long for a GitHub link.", substring = true).assertExists()
        field().assertTextContains(long)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-mdpi", fontScale = 2f)
    fun usableAtDoubleTextSizeOnASmallPhone() {
        open()
        ui.onNodeWithContentDescription("Back").assertHasClickAction()
        field().performScrollTo().assertTextContains("Report text")
        for (label in listOf("Open on GitHub", "Share or copy", "Discard my text")) {
            ui.onNodeWithText(label).performScrollTo().assertIsDisplayed().assertHasClickAction()
        }
        ui.onNodeWithText("GitHub issues are public.", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        assertFalse(ui.activity.isFinishing)
    }
}
