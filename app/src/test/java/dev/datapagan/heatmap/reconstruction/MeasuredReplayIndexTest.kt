package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateDigest
import dev.datapagan.heatmap.capture.CandidateSource
import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.candidateFixture
import dev.datapagan.heatmap.capture.deriveCompleteCandidateSource
import dev.datapagan.heatmap.capture.readFingerprintCheckedCandidate
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeasuredReplayIndexTest {
    @get:Rule val folder = TemporaryFolder()
    private val budget = ReplayBudget(20, 1_000_000)

    private fun fixture(): Pair<File, CandidateSource> {
        val (root, result) = candidateFixture(folder)
        return root to readFingerprintCheckedCandidate(root, result, 0).source
    }

    private fun rehash(root: File, source: CandidateSource, vararg names: String): CandidateSource {
        val files = source.files.toMutableMap()
        for (name in names) {
            val file = File(root, name)
            val hash =
                MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") {
                    "%02x".format(it.toInt() and 255)
                }
            files[name] = CandidateDigest(file.length(), hash)
        }
        return source.copy(files = files)
    }

    @Test
    fun verifiedGoldenCaptureReplayAndRouteAreMetric() {
        val (root, source) = fixture()
        val index = readMeasuredReplayIndex(root, source, CaptureDepthKind.RAW, budget)
        assertEquals(1, index.frameCount)
        assertThrows(IllegalArgumentException::class.java) { index.engineInput(Float.NaN) {} }
        val input = index.engineInput(-2f) {}
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 0f, .1f, 0f), input.route, 1e-5f)
        val first = input.frames().single()
        assertEquals(2000, first.millimetres.first().toInt())
        assertEquals(255, first.confidence!!.first().toInt() and 255)
        assertArrayEquals(
            floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1.5f, 0f, 0f, -1f, 0f),
            first.anchorToCamera,
            1e-5f,
        )
        assertArrayEquals(first.millimetres, input.frames().single().millimetres)
        assertEquals(ReplayExclusions(0, 0, 0), index.exclusions)
        File(root, "depth.bin").appendBytes(byteArrayOf(0))
        assertThrows(IllegalArgumentException::class.java) { input.frames().single() }
    }

    @Test
    fun derivesIdentityOfLocalCaptureWithoutExistingResultManifest() {
        val (root, source) = fixture()
        val actual = deriveCompleteCandidateSource(root, 0, listOf("poses", "raw_depth"))
        assertEquals(source, actual)
        assertThrows(IllegalArgumentException::class.java) {
            deriveCompleteCandidateSource(root, 0, listOf("poses", "smoothed_depth"))
        }
        File(root, "unknown.bin").writeText("not a declared stream")
        assertThrows(IllegalArgumentException::class.java) {
            deriveCompleteCandidateSource(root, 0, listOf("poses", "raw_depth"))
        }
    }

    @Test
    fun wrongPoseLinkAndTiltFailEvenWithRehashedSource() {
        val (root, source) = fixture()
        val depth = File(root, "depth.csv")
        depth.writeText(depth.readText().replace(",110,50,49,0,0,RAW", ",110,51,49,0,0,RAW"))
        assertThrows(IllegalArgumentException::class.java) {
            readMeasuredReplayIndex(
                root,
                rehash(root, source, "depth.csv"),
                CaptureDepthKind.RAW,
                budget,
            )
        }
        val (other, second) = fixture()
        val poses = File(other, "poses.csv")
        val rows = poses.readLines().toMutableList()
        val fields = rows[1].split(',').toMutableList()
        fields[15] = "0.70710678"
        fields[18] = "0.70710678"
        rows[1] = fields.joinToString(",")
        poses.writeText(rows.joinToString("\n", postfix = "\n"))
        assertThrows(IllegalArgumentException::class.java) {
            readMeasuredReplayIndex(
                other,
                rehash(other, second, "poses.csv"),
                CaptureDepthKind.RAW,
                budget,
            )
        }
    }

    @Test
    fun oneCaptureTwoSourcesNeverMixAndRepeatedRawIsExcluded() {
        val (root, source) = fixture()
        val payload = File(root, "depth.bin")
        val bytes = payload.readBytes()
        // 1800 mm little-endian smooth depth; no confidence.
        payload.appendBytes(ByteArray(2048) { if (it % 2 == 0) 8 else 7 })
        payload.appendBytes(bytes)
        File(root, "depth.csv")
            .appendText(
                "1,130,51,50,1,0,SMOOTHED,32,32,16,16,15.5,15.5,3072,2048,0\n" +
                    "2,130,51,49,1,0,RAW,32,32,16,16,15.5,15.5,5120,2048,1024\n"
            )
        val complete = File(root, "complete.json")
        complete.writeText(complete.readText().replace("\"depth_count\": 1", "\"depth_count\": 3"))
        val selected =
            rehash(root, source, "depth.bin", "depth.csv", "complete.json")
                .copy(
                    observations =
                        source.observations + mapOf("raw_depth" to 2L, "smoothed_depth" to 1L)
                )
        val raw = readMeasuredReplayIndex(root, selected, CaptureDepthKind.RAW, budget)
        val smooth =
            readMeasuredReplayIndex(
                root,
                selected.copy(inputs = listOf("poses", "smoothed_depth")),
                CaptureDepthKind.SMOOTHED,
                budget,
            )
        assertEquals(1, raw.frameCount)
        assertEquals(1L, raw.exclusions.nonfresh)
        assertEquals(2000, raw.engineInput(-2f) {}.frames().single().millimetres.first().toInt())
        val frame = smooth.engineInput(-2f) {}.frames().single()
        assertEquals(1800, frame.millimetres.first().toInt())
        assertNull(frame.confidence)
        assertThrows(IllegalArgumentException::class.java) {
            readMeasuredReplayIndex(
                root,
                selected,
                CaptureDepthKind.RAW,
                ReplayBudget(2, 1_000_000),
            )
        }
    }
}
