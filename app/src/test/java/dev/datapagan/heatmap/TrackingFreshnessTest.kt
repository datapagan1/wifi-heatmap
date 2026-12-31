package dev.datapagan.heatmap

import dev.datapagan.heatmap.tracking.LandmarkProgress
import dev.datapagan.heatmap.tracking.MAX_TRACKING_AGE_MS
import dev.datapagan.heatmap.tracking.Tracking
import dev.datapagan.heatmap.tracking.TrackingEvidence
import dev.datapagan.heatmap.tracking.TrackingHealth
import dev.datapagan.heatmap.tracking.canDeliverTracking
import dev.datapagan.heatmap.tracking.continuesAlignment
import dev.datapagan.heatmap.tracking.freshPosition
import dev.datapagan.heatmap.tracking.isNewPoseFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingFreshnessTest {
    private val pose = Point3(Pt(1f, 2f), 1.5f)

    @Test
    fun trackingReasonsDistinguishStartupAndCountTransitions() {
        val health = TrackingHealth()
        assertTrue(health.observe("PAUSED", "NONE"))
        assertTrue(health.message("PAUSED", "NONE").startsWith("Initializing"))
        assertFalse(health.observe("PAUSED", "NONE"))
        assertEquals(TrackingEvidence(), health.evidence)
        assertTrue(health.observe("PAUSED", "INSUFFICIENT_LIGHT"))
        assertTrue(health.message("PAUSED", "INSUFFICIENT_LIGHT").startsWith("Too dark"))
        assertEquals(0, health.evidence.losses)
        health.observe("TRACKING", "NONE")
        health.observe("PAUSED", "EXCESSIVE_MOTION")
        assertFalse(health.observe("PAUSED", "EXCESSIVE_MOTION"))
        health.observe("PAUSED", "INSUFFICIENT_FEATURES")
        assertEquals(1, health.evidence.losses)
        health.observe("TRACKING", "NONE")
        health.observe("PAUSED", "EXCESSIVE_MOTION")
        assertEquals(2, health.evidence.losses)
        assertEquals(2, health.evidence.reasons["EXCESSIVE_MOTION"])
        health.resume()
        health.observe("PAUSED", "NONE")
        assertEquals(2, health.evidence.losses)
    }

    @Test
    fun persistentProcessingFailureCountsOnceUntilFreshPoseSucceeds() {
        val health = TrackingHealth()
        health.observe("TRACKING", "NONE")
        assertTrue(health.observe("INTERRUPTED", "POSE_OR_GEOMETRY"))
        repeat(120) {
            // No successful pose after the first error, even if ARCore reports TRACKING.
            assertFalse(health.observe("INTERRUPTED", "POSE_OR_GEOMETRY"))
        }
        assertEquals(1, health.evidence.losses)
        assertEquals(1, health.evidence.reasons["POSE_OR_GEOMETRY"])
        health.observe("TRACKING", "NONE")
        assertTrue(health.observe("INTERRUPTED", "POSE_OR_GEOMETRY"))
        assertEquals(2, health.evidence.losses)
    }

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
