package dev.datapagan.heatmap

import android.app.Activity
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import dev.datapagan.heatmap.backup.generated
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "w412dp-h892dp",
    shadows = [FakeArgon2::class],
    instrumentedPackages = ["dev.datapagan.heatmap.Argon2"],
)
class InterfaceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun oledBackgroundIsBlack() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("OLED Black").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodes(hasText("OLED Black") and isSelected()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Back").performClick()
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        org.junit.Assert.assertEquals(
            android.graphics.Color.BLACK,
            image.getPixel(image.width / 2, image.height - 4),
        )
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp")
    fun uprightTabletKeepsThePlanWide() {
        openEmptyFloor()
        ui.onNodeWithContentDescription("Floor plan", substring = true).assertWidthIsAtLeast(700.dp)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w440dp-h400dp-mdpi")
    fun smallWideWindowSharesTheWidth() {
        openEmptyFloor()
        ui.onNodeWithContentDescription("Floor plan", substring = true).assertWidthIsAtLeast(180.dp)
        ui.onNodeWithText("Walk & Scan").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Details").performScrollTo().performClick()
        ui.onNodeWithText("Back up floor").performScrollTo().assertIsDisplayed()
    }

    private fun openEmptyFloor() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ViewModelProvider(ui.activity)[Maps::class.java].save(Floor("Test home", "Ground"))
        ui.waitUntil(5000) { ui.onAllNodesWithText("Ground").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Ground").performScrollTo().performClick()
    }

    private fun seedDraft(vm: Maps, db: MapsDb, floor: Floor) {
        ui.runOnIdle { vm.checkpoint(floor) }
        ui.waitUntil(5000) {
            runBlocking {
                val parts = db.plans().all().filter { it.floorId == floor.id }
                parts.isNotEmpty() && decodeFloor(parts).walkDraft == floor.walkDraft
            }
        }
        // Configuration recreation retains Maps. Do not inject a freshly loaded floor.
        ui.activityRule.scenario.recreate()
        assertSame(vm, ViewModelProvider(ui.activity)[Maps::class.java])
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Recover interrupted walk?").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Recover interrupted walk?").assertIsDisplayed()
    }

    private fun assertNoRecoveryAfterRecreation(vm: Maps) {
        ui.activityRule.scenario.recreate()
        assertSame(vm, ViewModelProvider(ui.activity)[Maps::class.java])
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Recover interrupted walk?").assertDoesNotExist()
    }

    @Test
    fun keepsInterruptedWalkAndPersistsRecoveredSurvey() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val previous = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -70)))
        val draft = Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -60)))
        val floor =
            Floor(
                "Test home",
                "Ground",
                surveys = listOf(previous, Survey()),
                walkDraft = WalkDraft(draft),
            )
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        try {
            seedDraft(vm, db, floor)
            ui.onNodeWithText("Keep survey").performClick()
            ui.waitUntil(5000) { vm.floors.value?.singleOrNull()?.walkDraft == null }
            val saved = runBlocking {
                decodeFloor(db.plans().all().filter { it.floorId == floor.id })
            }
            assertEquals(listOf(previous, draft), saved.surveys)
            assertNull(saved.walkDraft)
            assertNoRecoveryAfterRecreation(vm)
        } finally {
            db.close()
        }
    }

    @Test
    fun discardsInterruptedWalkAndPersistsExistingSurveysOnly() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val previous = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -70)))
        val floor =
            Floor(
                "Test home",
                "Ground",
                surveys = listOf(previous),
                walkDraft = WalkDraft(Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -60)))),
            )
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        try {
            seedDraft(vm, db, floor)
            ui.onNodeWithText("Discard").performClick()
            ui.waitUntil(5000) { vm.floors.value?.singleOrNull()?.walkDraft == null }
            val saved = runBlocking {
                decodeFloor(db.plans().all().filter { it.floorId == floor.id })
            }
            assertEquals(listOf(previous), saved.surveys)
            assertNull(saved.walkDraft)
            assertNoRecoveryAfterRecreation(vm)
        } finally {
            db.close()
        }
    }

    @Test
    fun queuedResolutionSurvivesCancellationOfItsActivityCaller() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val previous = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -70)))
        val draft = Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -60)))
        val floor =
            Floor("Test home", "Ground", surveys = listOf(previous), walkDraft = WalkDraft(draft))
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        try {
            seedDraft(vm, db, floor)
            val finished = floor.walkDraft!!.recover(floor)
            runBlocking {
                val caller = launch(start = CoroutineStart.UNDISPATCHED) { vm.saveWalk(finished) }
                caller.cancelAndJoin()
            }
            ui.waitUntil(5000) {
                !vm.walkSaving.value && vm.floors.value?.singleOrNull() == finished
            }
            assertNoRecoveryAfterRecreation(vm)
            val saved = runBlocking {
                decodeFloor(db.plans().all().filter { it.floorId == floor.id })
            }
            assertEquals(listOf(previous, draft), saved.surveys)
            assertNull(saved.walkDraft)
        } finally {
            db.close()
        }
    }

    @Test
    fun backsUpFromDetailsAndRestoresFromHomeAcrossRecreation() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        // A fresh install offers restore before there is any floor.
        ui.onNodeWithText("Restore floor from backup").assertIsDisplayed().assertIsEnabled()
        ui.runOnIdle { vm.save(Floor("Test home", "Ground")) }
        val uri = Uri.fromFile(java.io.File(ui.activity.cacheDir, "floor.whbackup"))
        // The picker answers an activity that was recreated behind it.
        fun picked() {
            val request = shadowOf(ui.activity).nextStartedActivityForResult.intent
            ui.activityRule.scenario.recreate()
            ui.waitForIdle()
            ui.runOnIdle {
                shadowOf(ui.activity)
                    .receiveResult(request, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        ui.onNodeWithText("Ground").performScrollTo().performClick()
        ui.onNodeWithText("Details").performClick()
        ui.onNodeWithText("Back up floor").performScrollTo().performClick()
        ui.onNodeWithText("I have saved this passphrase").performScrollTo().performClick()
        val first = ui.generated()
        ui.onNodeWithText("Choose location").performScrollTo().performClick()
        // The recreated screen has forgotten the passphrase, so it asks again.
        picked()
        ui.onNodeWithText("cleared the passphrase", substring = true).assertExists()
        val passphrase = ui.generated()
        assertNotEquals(first, passphrase)
        ui.onNodeWithText("Save backup").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("I have saved this passphrase").performScrollTo().performClick()
        ui.onNodeWithText("Save backup").performScrollTo().performClick()
        shown("Backup saved.")
        ui.onNodeWithContentDescription("Back").performClick()
        // The message covers the bottom of the screen until it goes.
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("Backup saved.").fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithText("Restore floor from backup").performClick()
        picked()
        shown("This backup is encrypted. Enter its passphrase.")
        val field = ui.onNode(hasSetTextAction())
        field.performTextInput("not the passphrase")
        ui.onNodeWithText("Restore").performScrollTo().performClick()
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("Wrong passphrase", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertEquals(1, vm.floors.value!!.size)
        field.performTextClearance()
        field.performTextInput(passphrase.lowercase().replace("-", ""))
        ui.onNodeWithText("Restore").performScrollTo().performClick()
        shown("Restored Ground (restored).")
        ui.onNodeWithText("Ground (restored)").performScrollTo().assertIsDisplayed()
    }

    @Test fun exportFailureIsReportedAfterRecreation() = exportAcrossRecreation(fail = true)

    @Test fun exportSuccessIsReportedAfterRecreation() = exportAcrossRecreation(fail = false)

    private fun exportAcrossRecreation(fail: Boolean) {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val survey = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -70)))
        ui.runOnIdle { vm.save(Floor("Test home", "Ground", surveys = listOf(survey))) }
        ui.onNodeWithText("Ground").performScrollTo().performClick()
        ui.onNodeWithText("Details").performClick()
        ui.onNodeWithText("CSV").performScrollTo().performClick()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val uri = Uri.parse("content://test/export")
        val stream =
            object : OutputStream() {
                override fun write(b: Int) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    if (fail) throw IOException("disk full")
                }
            }
        shadowOf(ui.activity.contentResolver).registerOutputStream(uri, stream)
        ui.runOnIdle {
            val activity = shadowOf(ui.activity)
            activity.receiveResult(
                activity.nextStartedActivityForResult.intent,
                Activity.RESULT_OK,
                Intent().setData(uri),
            )
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            ui.activityRule.scenario.recreate()
            if (fail) {
                // A second export succeeds first, so the failure has to queue behind it.
                val second = Uri.parse("content://test/second")
                shadowOf(ui.activity.contentResolver)
                    .registerOutputStream(second, ByteArrayOutputStream())
                ui.runOnIdle {
                    val floor = vm.floors.value!!.single()
                    vm.export(
                        second,
                        ExportRequest("Wi-Fi", floor, survey, null, Layer.Signal, Prefs(), 1f),
                    )
                }
                shown("Wi-Fi PLY export saved.")
            }
        } finally {
            release.countDown()
        }
        shown(
            if (fail) "Could not save the CSV export. The file may be incomplete."
            else "CSV export saved."
        )
    }

    private fun shown(text: String) =
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Suppress("DEPRECATION")
    @Test
    fun dismissingSpeedTestConsentDoesNotStartMeasurement() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val floor = Floor("Test home", "Ground")
        ui.runOnIdle {
            vm.save(floor)
            shadowOf(ui.activity.application.getSystemService(ConnectivityManager::class.java))
                .setActiveNetworkInfo(null)
        }
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            click(center)
        }
        ui.onNodeWithText("Speed test").performScrollTo().performClick()
        ui.onNodeWithText("Run internet speed test?").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithText("Run internet speed test?").assertDoesNotExist()
        ui.onNodeWithText("Point selected · stay still while measuring.").assertIsDisplayed()
        ui.onNodeWithText("Measuring · stay at the selected point").assertDoesNotExist()
        ui.onNodeWithText("Connect to Wi-Fi before measuring.").assertDoesNotExist()
        assertTrue(vm.floors.value!!.single().surveys.single().samples.isEmpty())

        ui.onNodeWithText("Speed test").performScrollTo().performClick()
        ui.onNodeWithText("Agree & test").performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Connect to Wi-Fi before measuring.")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertTrue(vm.floors.value!!.single().surveys.single().samples.isEmpty())
    }

    @Test
    fun drawAndReopen() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        disableTestArCoreService(ui.activity.application)
        ui.onNodeWithText("New survey").performClick()
        ui.onNodeWithText("Draw").performScrollTo().performClick()
        ui.onNodeWithText("Continue").performScrollTo().performClick()
        ui.onNodeWithText("Room").assertIsSelected()
        val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
        canvas.performTouchInput { click(percentOffset(.25f, .35f)) }
        canvas.performTouchInput { click(percentOffset(.75f, .65f)) }
        ui.onNodeWithText("Undo").assertIsEnabled().performClick()
        ui.onNodeWithText("Redo").assertIsEnabled().performClick()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Floor 1").performScrollTo().performClick()
        ui.onNodeWithText("Survey").assertIsSelected()
    }
}
