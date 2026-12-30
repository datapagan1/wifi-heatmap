package dev.datapagan.heatmap

import com.google.ar.core.Pose
import dev.datapagan.heatmap.overlay.MAX_SIGNAL_MARKS
import dev.datapagan.heatmap.overlay.SignalMark
import dev.datapagan.heatmap.overlay.SignalPosition
import dev.datapagan.heatmap.overlay.SignalRenderGuard
import dev.datapagan.heatmap.overlay.SignalRenderStatus
import dev.datapagan.heatmap.overlay.anchorLocalPosition
import dev.datapagan.heatmap.overlay.appendSignalMark
import dev.datapagan.heatmap.overlay.signalBatches
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Test

class SignalOverlayTest {
    @Test
    fun renderFailureIsContainedAndCannotReenableOverlayThisWalk() {
        var reported = 0
        var drew = 0
        val guard = SignalRenderGuard { reported++ }
        guard.render { drew++ }
        assertEquals(0, drew)
        guard.initialize {}
        guard.render { drew++ }
        guard.render { error("gl failure") }
        guard.render { drew++ }
        guard.initialize { error("must not retry") }
        assertEquals(SignalRenderStatus.Failed, guard.status)
        assertEquals(1, reported)
        assertEquals(1, drew)
    }

    @Test
    fun initializationFailureIsContained() {
        val guard = SignalRenderGuard()
        guard.initialize { error("shader failure") }
        assertEquals(SignalRenderStatus.Failed, guard.status)
    }

    @Test
    fun onlyValidAnchoredMeasurementsBecomeMarks() {
        val p = SignalPosition(0, 1f, 2f, 3f)
        assertEquals(emptyList<SignalMark>(), appendSignalMark(emptyList(), null, -65, false))
        assertEquals(emptyList<SignalMark>(), appendSignalMark(emptyList(), p, null, false))
        assertEquals(
            emptyList<SignalMark>(),
            appendSignalMark(emptyList(), p.copy(x = Float.NaN), -65, false),
        )
        assertEquals(
            listOf(SignalMark(p, -65, true)),
            appendSignalMark(emptyList(), p, -65, true),
        )
    }

    @Test
    fun sampleIsRelativeToRotatedAnchorAndMovesWithAnchorCorrection() {
        val half = sqrt(.5f)
        val anchor = Pose(floatArrayOf(10f, 2f, 3f), floatArrayOf(0f, half, 0f, half))
        val camera = Pose.makeTranslation(10f, 2f, 1f)
        val local = anchorLocalPosition(7, anchor, camera)
        assertEquals(7, local.anchor)
        assertEquals(2f, local.x, .0001f)
        assertEquals(0f, local.y, .0001f)
        assertEquals(0f, local.z, .0001f)
        val corrected = Pose(floatArrayOf(20f, 2f, 1f), floatArrayOf(0f, half, 0f, half))
        val world = corrected.transformPoint(floatArrayOf(local.x, local.y, local.z))
        assertEquals(20f, world[0], .0001f)
        assertEquals(2f, world[1], .0001f)
        assertEquals(-1f, world[2], .0001f)
    }

    @Test
    fun overlayRetainsOnlyTheLatestMarksAndGroupsAnchorFrames() {
        val samples =
            (0..MAX_SIGNAL_MARKS).fold(emptyList<SignalMark>()) { previous, i ->
                appendSignalMark(previous, SignalPosition(i % 2, i.toFloat(), 0f, 0f), -60, false)
            }
        assertEquals(MAX_SIGNAL_MARKS, samples.size)
        assertEquals(1f, samples.first().position.x)
        assertEquals(MAX_SIGNAL_MARKS.toFloat(), samples.last().position.x)
        val batches = signalBatches(samples)
        assertEquals(setOf(0, 1), batches.keys)
        assertEquals(samples.size, batches.values.sumOf { it.size })
        assertEquals(
            true,
            batches.all { (anchor, points) -> points.all { it.position.anchor == anchor } },
        )
    }
}
