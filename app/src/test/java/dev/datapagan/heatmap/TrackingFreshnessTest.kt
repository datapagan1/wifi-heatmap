package dev.datapagan.heatmap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingFreshnessTest {
    private val pose = Point3(Pt(1f, 2f), 1.5f)

    @Test
    fun lossAndFrozenPoseCannotSupplyMeasurementPosition() {
        val tracked = Tracking("Tracking", pose, observedAtMs = 1000L)
        assertEquals(pose, tracked.freshPosition(1000L))
        assertEquals(pose, tracked.freshPosition(1000L + MAX_TRACKING_AGE_MS))
        assertNull(tracked.freshPosition(1001L + MAX_TRACKING_AGE_MS))
        assertNull(tracked.freshPosition(999L))
        assertNull(Tracking("Tracking paused").freshPosition(1100L))
        assertNull(Tracking("Unknown timestamp", pose).freshPosition(1100L))
        val recovered = Tracking("Tracking", pose.copy(p = Pt(2f, 3f)), observedAtMs = 2000L)
        assertEquals(recovered.position, recovered.freshPosition(2010L))
    }

    @Test
    fun repeatedOrObsoleteFramesDoNotRefreshThePose() {
        assertFalse(isNewPoseFrame(0L, 0L))
        assertTrue(isNewPoseFrame(10L, 0L))
        assertFalse(isNewPoseFrame(10L, 10L))
        assertFalse(isNewPoseFrame(9L, 10L))
        assertTrue(isNewPoseFrame(11L, 10L))
    }

    @Test
    fun interruptedTrackingRequiresNewLandmarkAlignment() {
        val tracked = Tracking("Tracking", pose, observedAtMs = 1000L)
        assertTrue(tracked.continuesAlignment(null))
        assertTrue(tracked.continuesAlignment(900L))
        assertFalse(tracked.continuesAlignment(200L))
        assertFalse(tracked.continuesAlignment(1100L))
        assertFalse(Tracking("Tracking paused").continuesAlignment(900L))
    }

    @Test
    fun callbacksFromStoppedOrPreviousResumeCycleAreIgnored() {
        assertFalse(canDeliverTracking(1L, 1L, false))
        assertFalse(canDeliverTracking(1L, 2L, false))
        assertFalse(canDeliverTracking(1L, 3L, true))
        assertTrue(canDeliverTracking(3L, 3L, true))
    }

    @Test
    fun remarkNoticePersistsThroughRecoveryUntilLandmarkAIsMarkedAgain() {
        val empty = LandmarkProgress()
        assertFalse(empty.interrupted().needsRemark)
        val marked = empty.markFirst(Pt(1f, 2f))
        val interrupted = marked.interrupted()
        assertNull(interrupted.first)
        assertTrue(interrupted.needsRemark)
        assertEquals(interrupted, interrupted.interrupted())
        val remarked = interrupted.markFirst(Pt(3f, 4f))
        assertEquals(Pt(3f, 4f), remarked.first)
        assertFalse(remarked.needsRemark)
    }
}
