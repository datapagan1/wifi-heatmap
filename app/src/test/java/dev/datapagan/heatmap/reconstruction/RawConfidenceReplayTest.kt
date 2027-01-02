package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.candidateFixture
import dev.datapagan.heatmap.capture.deriveCompleteCandidateSource
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RawConfidenceReplayTest {
    @get:Rule val folder = TemporaryFolder()

    private fun threeRows(root: File) {
        val csv = File(root, "depth.csv")
        // Original stamp 49. One reprojected row and then a distinct, unlinked raw frame.
        csv.appendText("1,120,51,49,,0,RAW,32,32,16,16,15.5,15.5,3072,2048,1024\n")
        csv.appendText("2,130,52,50,,0,RAW,32,32,16,16,15.5,15.5,6144,2048,1024\n")
        val payload = File(root, "depth.bin")
        val original = payload.readBytes()
        payload.appendBytes(original)
        payload.appendBytes(ByteArray(original.size) { if (it >= 2048) -1 else 0 })
        val marker = File(root, "complete.json")
        val completion = Json.parseToJsonElement(marker.readText()).jsonObject.toMutableMap()
        completion["depth_count"] = JsonPrimitive(3)
        marker.writeText(JsonObject(completion).toString())
    }

    @Test
    fun streamsFreshRawIncludingNoPoseAndChargesPreviousConfidence() {
        val (root, _) = candidateFixture(folder)
        threeRows(root)
        val source = deriveCompleteCandidateSource(root, 0, listOf("poses", "raw_depth"))
        var seen = 0
        val counts =
            streamRawConfidence(root, source, 6144, {}) { w, h, depth, confidence ->
                assertEquals(32, w)
                assertEquals(32, h)
                assertEquals(1024, depth.size)
                assertEquals(1024, confidence.size)
                if (seen++ == 1) {
                    assertEquals(1024, depth.count { it == 0.toShort() })
                    assertEquals(1024, confidence.count { it == (-1).toByte() })
                }
            }
        assertEquals(2, seen)
        assertEquals(RawConfidenceReplayCounts(2, 1), counts)
        // 5120 B is enough for the current raw sample alone, not with previous confidence.
        assertThrows(IllegalArgumentException::class.java) {
            streamRawConfidence(root, source, 6143, {}) { _, _, _, _ -> }
        }
        assertEquals(source, deriveCompleteCandidateSource(root, 0, listOf("poses", "raw_depth")))
    }

    @Test
    fun refusesTruncatedOrChangedSourceAndStopsOnCancellation() {
        val (root, _) = candidateFixture(folder)
        val source = deriveCompleteCandidateSource(root, 0, listOf("poses", "raw_depth"))
        assertThrows(InterruptedException::class.java) {
            streamRawConfidence(root, source, 5120, {}) { _, _, _, _ ->
                throw InterruptedException()
            }
        }
        assertEquals(source, deriveCompleteCandidateSource(root, 0, listOf("poses", "raw_depth")))
        val payload = File(root, "depth.bin")
        val original = payload.readBytes()
        payload.writeBytes(original.copyOf(original.size - 1))
        val truncated = deriveCompleteCandidateSource(root, 0, listOf("poses", "raw_depth"))
        assertThrows(IllegalArgumentException::class.java) {
            streamRawConfidence(root, truncated, 5120, {}) { _, _, _, _ -> }
        }
        payload.writeBytes(original + byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) {
            streamRawConfidence(root, source, 5120, {}) { _, _, _, _ -> }
        }
        val rehashed = deriveCompleteCandidateSource(root, 0, listOf("poses", "raw_depth"))
        assertThrows(IllegalArgumentException::class.java) {
            streamRawConfidence(root, rehashed, 5120, {}) { _, _, _, _ -> }
        }
    }
}
