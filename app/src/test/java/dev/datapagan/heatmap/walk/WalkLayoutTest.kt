package dev.datapagan.heatmap.walk

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.MainActivity
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.Point3
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.disableTestArCoreService
import dev.datapagan.heatmap.network.Diagnostics
import dev.datapagan.heatmap.tracking.Tracking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WalkLayoutTest {
    @get:Rule(order = 0)
    val camera =
        object : ExternalResource() {
            override fun before() {
                val app = RuntimeEnvironment.getApplication()
                disableTestArCoreService(app)
                shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA)
            }
        }

    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    @Test
    @Config(qualifiers = "w732dp-h360dp-land-mdpi")
    fun panelsStayApartInLandscape() = panelsStayApart()

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 2f)
    fun panelsStayApartOnSmallPhoneWithLargeType() = panelsStayApart()

    @Test
    fun lightWalkOffersNothingThatAddsLoad() {
        ui.runOnUiThread {
            val vm = ViewModelProvider(ui.activity)[Maps::class.java]
            val diag = Diagnostics(ui.activity.application)
            ui.activity.setContent {
                WalkScreen(vm, Floor("Home", "Attic"), Prefs(lightWalk = true), diag, null, {}, {})
            }
        }
        await("Light walk · signal only")
        for (heavy in
            listOf("Record data", "Dots on", "Dots off", "Field on", "Field off", "How to scan")) {
            ui.onNodeWithText(heavy).assertDoesNotExist()
        }
        ui.onNodeWithText("Tracking report").performScrollTo().performClick()
        ui.onNodeWithText("Light camera walk", substring = true).assertIsDisplayed()
    }

    private fun await(text: String) =
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun panelsStayApart() {
        await("New survey")
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.save(Floor("Home", "Attic")) }
        await("Attic")
        ui.onNodeWithText("Attic").performScrollTo().performClick()
        await("Walk & Scan")
        ui.onNodeWithText("Walk & Scan").performScrollTo().performClick()
        await("Continue to camera")
        ui.onNodeWithText("Continue to camera").performClick()
        await("Start mapping")
        ui.onNodeWithText("Start mapping").performClick()
        ui.onNodeWithText("How to scan walls").assertDoesNotExist()
        ui.onNodeWithText("How to scan").performScrollTo().performClick()
        ui.onNodeWithText("How to scan walls").assertIsDisplayed()
        ui.onNodeWithText("Start mapping").performClick()
        await("Manual")

        val status = ui.onNodeWithTag("walkStatus").fetchSemanticsNode().boundsInRoot
        val controls = ui.onNodeWithTag("walkControls").fetchSemanticsNode().boundsInRoot
        assertFalse("$status is covered by $controls", status.overlaps(controls))
        for (button in listOf("Manual", "Pause", "Finish")) {
            ui.onNodeWithText(button).assertIsDisplayed()
        }
    }

    private fun View.walk(): Walk? =
        this as? Walk
            ?: (this as? ViewGroup)?.let { group ->
                (0 until group.childCount).firstNotNullOfOrNull { group.getChildAt(it).walk() }
            }

    private fun openWalk(landmarks: Wall?): Walk {
        ui.runOnUiThread {
            val vm = ViewModelProvider(ui.activity)[Maps::class.java]
            val diag = Diagnostics(ui.activity.application)
            ui.activity.setContent {
                WalkScreen(vm, Floor("Home", "Attic"), Prefs(), diag, landmarks, {}, {})
            }
        }
        return ui.runOnIdle { requireNotNull(ui.activity.window.decorView.walk()) }
    }

    /** What only the camera may set, and there is none here. */
    private fun Walk.track(depthAgeMs: Long? = null) = ui.runOnIdle {
        fun Any.set(name: String, value: Any?) =
            javaClass.getDeclaredField(name).run {
                isAccessible = true
                set(this@set, value)
            }
        val now = SystemClock.elapsedRealtime()
        val tracked = Tracking("Tracking", Point3(Pt(0f, 0f), 1.5f), observedAtMs = now)
        set("latestTracking", tracked)
        rawDepthInput.set("depthAgeMs", depthAgeMs)
        notify(tracked)
    }

    @Test
    fun depthHintOnlyWhileMapping() {
        fun hints() =
            ui.onAllNodesWithText("No new depth used", substring = true).fetchSemanticsNodes().size
        val walk = openWalk(landmarks = null)
        await("Start mapping")
        walk.track(depthAgeMs = 6000)
        assertEquals("guide open", 0, hints())
        ui.onNodeWithText("Start mapping").performClick()
        // Starting ends the depth segment on the camera's thread, which may come later.
        ui.waitUntil {
            walk.track(depthAgeMs = 6000)
            hints() == 1
        }
        walk.track(depthAgeMs = null)
        assertEquals("tracking lost", 0, hints())
        ui.onNodeWithText("Pause").performScrollTo().performClick()
        walk.track(depthAgeMs = 6000)
        assertEquals("paused", 0, hints())
    }

    @Test
    fun noDepthHintBeforeAlignment() {
        openWalk(landmarks = Wall(Pt(0f, 0f), Pt(2f, 0f))).track(depthAgeMs = 6000)
        ui.onNodeWithText("No new depth used", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Mark position").assertExists()
    }

    @Test
    fun guideInterruptsTheWalk() {
        val walk = openWalk(landmarks = null)
        await("Start mapping")
        ui.runOnIdle { assertFalse(walk.collecting) }
        ui.onNodeWithText("Start mapping").performClick()
        ui.runOnIdle { assertTrue(walk.collecting) }
        walk.track()
        ui.onNodeWithText("Mark loop start").performScrollTo().performClick()
        ui.onNodeWithText("Mark loop return").assertExists()

        ui.onNodeWithText("How to scan").performScrollTo().performClick()
        ui.runOnIdle { assertFalse(walk.collecting) }
        ui.onNodeWithText("Done").performClick()
        ui.runOnIdle { assertTrue(walk.collecting) }
        ui.onNodeWithText("Loop check canceled: scan guide opened.").assertExists()
        ui.onNodeWithText("Mark loop start").assertExists()

        ui.onNodeWithText("Pause").performScrollTo().performClick()
        ui.onNodeWithText("How to scan").performScrollTo().performClick()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("Resume").assertExists()
        ui.runOnIdle { assertFalse(walk.collecting) }
    }
}
