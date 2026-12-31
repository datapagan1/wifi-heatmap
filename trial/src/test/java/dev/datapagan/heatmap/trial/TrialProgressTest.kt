package dev.datapagan.heatmap.trial

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.os.Process
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrialProgressTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun stageKeepsRunIdentityAndSupportsOldMarker() {
        val file = File(folder.root, "progress.txt")
        val progress = TrialProgress(file)
        val run = TrialRun(4321, System.currentTimeMillis() - 10)
        progress.record(run, "Loading")
        progress.record(run, "Comparing all 25 pictures")
        val marker = checkNotNull(progress.previous())
        assertEquals(run, marker.run)
        assertEquals("Comparing all 25 pictures", marker.stage)
        // If a process ends while writing the next marker, the earlier one remains readable.
        File(folder.root, "progress.txt.new").writeText("unfinished")
        assertEquals(marker, progress.previous())
        progress.clear()
        assertNull(progress.previous())
        file.writeText("Comparing all 25 pictures")
        val legacy = checkNotNull(progress.previous())
        assertNull(legacy.run)
        assertEquals("Comparing all 25 pictures", legacy.stage)
    }

    @Test
    fun exactExitRecordDistinguishesNativeCrashFromLowMemory() {
        val context = RuntimeEnvironment.getApplication()
        val manager = shadowOf(context.getSystemService(ActivityManager::class.java))
        val now = System.currentTimeMillis()
        val oldPid = Process.myPid() + 1
        val stage = TrialStage(TrialRun(oldPid, now - 1000), now - 500, "Comparing")
        fun add(process: String, timestamp: Long, reason: Int, status: Int) {
            manager.addApplicationExitInfo(
                ApplicationExitInfoBuilder.newBuilder()
                    .setProcessName(process)
                    .setPid(oldPid)
                    .setTimestamp(timestamp)
                    .setReason(reason)
                    .setStatus(status)
                    .setPss(300)
                    .setRss(500)
                    .build()
            )
        }
        add(context.packageName, now - 900, ApplicationExitInfo.REASON_LOW_MEMORY, 0)
        add("other.process", now - 100, ApplicationExitInfo.REASON_LOW_MEMORY, 0)
        assertTrue("No unique matching Android exit record" in previousTrialReport(context, stage))
        add(context.packageName, now - 200, ApplicationExitInfo.REASON_CRASH_NATIVE, 11)
        val report = previousTrialReport(context, stage)
        assertTrue("Native crash" in report)
        assertTrue("status 11" in report)
        assertTrue("PSS 300 KiB, RSS 500 KiB (not peak)" in report)
        add(context.packageName, now - 100, ApplicationExitInfo.REASON_LOW_MEMORY, 0)
        assertTrue("No unique matching Android exit record" in previousTrialReport(context, stage))
    }

    @Test
    fun lowMemoryAndUnreportedSamplesAreExplicit() {
        val context = RuntimeEnvironment.getApplication()
        val manager = shadowOf(context.getSystemService(ActivityManager::class.java))
        val now = System.currentTimeMillis()
        val pid = Process.myPid() + 2
        val stage = TrialStage(TrialRun(pid, now - 1000), now - 500, "Comparing")
        manager.addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(context.packageName)
                .setPid(pid)
                .setTimestamp(now - 200)
                .setReason(ApplicationExitInfo.REASON_LOW_MEMORY)
                .setStatus(0)
                .build()
        )
        val report = previousTrialReport(context, stage)
        assertTrue("Android exit: Low memory" in report)
        assertTrue("PSS unavailable, RSS unavailable (not peak)" in report)
    }

    @Test
    @Config(sdk = [29])
    fun olderAndroidDoesNotInventExitReason() {
        val context = RuntimeEnvironment.getApplication()
        val now = System.currentTimeMillis()
        val previous = TrialStage(TrialRun(Process.myPid() + 1, now), now, "Comparing")
        assertTrue("Android 11 or later" in previousTrialReport(context, previous))
    }

    @Test
    fun sameProcessAndLegacyMarkerAreNotAttributedToDeath() {
        val context = RuntimeEnvironment.getApplication()
        val now = System.currentTimeMillis()
        val current = TrialStage(TrialRun(Process.myPid(), now), now, "Comparing")
        assertTrue("Same process" in previousTrialReport(context, current))
        val legacy = TrialStage.decode("Comparing")
        assertTrue("No matching process ID/time" in previousTrialReport(context, legacy))
    }
}
