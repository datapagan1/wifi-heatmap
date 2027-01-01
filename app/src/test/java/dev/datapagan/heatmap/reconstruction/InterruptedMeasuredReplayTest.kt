package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.candidateFixture
import dev.datapagan.heatmap.capture.deriveCompleteCandidateSource
import java.io.File
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InterruptedMeasuredReplayTest {
    @get:Rule val folder = TemporaryFolder()

    private val budget = ReplayBudget(20, 1_000_000)

    private fun source(root: File) =
        deriveCompleteCandidateSource(root, 0, listOf("poses", "raw_depth"))

    private fun snapshot(root: File) =
        root.listFiles()!!.associate { it.name to it.readBytes().toList() }

    @Test
    fun incompleteAndInterruptedCapturesAreRefusedAndCompletedCaptureCanReplay() {
        val root = candidateFixture(folder).first
        val original = snapshot(root)
        val completion = File(root, "complete.json")
        val stopped = completion.readText()
        assertTrue(completion.delete())
        val incomplete = snapshot(root)
        assertThrows(IllegalArgumentException::class.java) {
            source(root)
        }
        assertEquals(incomplete, snapshot(root))

        completion.writeText(stopped.replace("STOPPED", "STORAGE_FULL"))
        val interruptedFiles = snapshot(root)
        val interrupted = source(root)
        assertThrows(IllegalArgumentException::class.java) {
            readMeasuredReplayIndex(root, interrupted, CaptureDepthKind.RAW, budget)
        }
        assertEquals(interruptedFiles, snapshot(root))

        completion.writeText(stopped)
        val recovered = source(root)
        val index = readMeasuredReplayIndex(root, recovered, CaptureDepthKind.RAW, budget)
        assertEquals(2000, index.engineInput(-2f) {}.frames().single().millimetres.first().toInt())
        assertEquals(original, snapshot(root))
    }

    @Test
    fun interruptedPayloadIsRefusedEvenWithFreshFingerprints() {
        val root = candidateFixture(folder).first
        val payload = File(root, "depth.bin")
        val bytes = payload.readBytes()
        payload.writeBytes(bytes.copyOf(bytes.size - 1))
        val partial = snapshot(root)
        assertThrows(IllegalArgumentException::class.java) {
            readMeasuredReplayIndex(root, source(root), CaptureDepthKind.RAW, budget)
        }
        assertEquals(partial, snapshot(root))
    }

    @Test
    fun cancelledReplayCanRetryWithoutChangingSource() {
        val root = candidateFixture(folder).first
        val before = snapshot(root)
        val index = readMeasuredReplayIndex(root, source(root), CaptureDepthKind.RAW, budget)
        val input =
            index.engineInput(-2f) {
                throw CancellationException("cancel replay")
            }
        assertThrows(CancellationException::class.java) {
            input.frames().toList()
        }
        assertEquals(before, snapshot(root))

        assertEquals(1, index.engineInput(-2f) {}.frames().count())
        index.verify {}
        assertEquals(before, snapshot(root))
    }
}
