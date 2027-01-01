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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
        assertEquals(ReplayExclusions(0, 0, 0), index.metadata.exclusions)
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
    fun wrongPoseLinkAndVaryingAnchorUpFailEvenWithRehashedSource() {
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
    fun tiltedCaptureUsesOneExplicitLevelFrameAndFloorMetadata() {
        val (root, source) = fixture()
        val poses = File(root, "poses.csv")
        val rows = poses.readLines().toMutableList()
        for (i in 1 until rows.size) {
            val fields = rows[i].split(',').toMutableList()
            // 90-degree phone roll.
            fields[17] = "0.70710678"
            fields[18] = "0.70710678"
            fields[19] = if (i == 1) "0.2" else "0.0"
            rows[i] = fields.joinToString(",")
        }
        poses.writeText(rows.joinToString("\n", postfix = "\n"))
        val index =
            readMeasuredReplayIndex(
                root,
                rehash(root, source, "poses.csv"),
                CaptureDepthKind.RAW,
                budget,
            )
        val input = index.engineInput(-2f) {}
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 0f, .1f, 0f), input.route, 1e-5f)
        assertEquals(-2.0, index.metadata.floorObservations!!.lastY, 1e-9)
        assertEquals(-1.8, index.metadata.floorObservations.lateMaxY, 1e-9)
        assertEquals(9, index.metadata.basis.matrix().size)
        assertArrayEquals(
            floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1.5f, 0f, 0f, -1f, 0f),
            input.frames().single().anchorToCamera,
            1e-5f,
        )
        index.verify {}
    }

    @Test
    fun deterministicViewSelectionKeepsMovementTurnsAndNewStretch() {
        val origin = ReplayPose(doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0))
        val initial = KeptView(0, doubleArrayOf(0.0, 0.0, 0.0), origin.anchorToPinhole(origin))
        val policy = ReplaySampling(.32, 20.0)
        assertFalse(initial.differs(initial, policy))
        assertFalse(initial.differs(initial.copy(position = doubleArrayOf(.31, 0.0, 0.0)), policy))
        assertTrue(initial.differs(initial.copy(position = doubleArrayOf(.33, 0.0, 0.0)), policy))
        val turned = ReplayPose(doubleArrayOf(0.0, 0.0, 0.0, 0.0, .3, 0.0, .954))
        assertTrue(initial.differs(initial.copy(matrix = turned.anchorToPinhole(origin)), policy))
        assertFalse(
            initial.differs(
                initial.copy(matrix = turned.anchorToPinhole(origin)),
                ReplaySampling(.32),
            )
        )
        assertTrue(
            initial.differs(
                initial.copy(position = doubleArrayOf(.33, 0.0, 0.0)),
                ReplaySampling(.32),
            )
        )
        assertTrue(initial.differs(initial.copy(stretch = 1), policy))
    }

    @Test
    fun selectedFramesReplayIdenticallyAndOriginalCaptureRemainsIntact() {
        val (root, source) = fixture()
        val poses = File(root, "poses.csv")
        val depth = File(root, "depth.csv")
        val payload = File(root, "depth.bin")
        val initialBytes = payload.readBytes()
        // The golden pose 1 is 0.1m from pose 0; following frames move 0.35m,
        // then turn in place, then revisit the same view after a tracking gap.
        poses.appendText(
            "2,150,52,0,TRACKING,1.35,3.5,3.0,0,0,0,1,1,2,3,0,0,0,1,,,,,\n" +
                "3,170,53,0,TRACKING,1.35,3.5,3.0,0,0.3,0,0.954,1,2,3,0,0,0,1,,,,,\n" +
                "4,400000000,400000000,0,TRACKING,1.35,3.5,3.0,0,0.3,0,0.954,1,2,3,0,0,0,1,,,,,\n"
        )
        for (i in 1..4) {
            val (elapsed, frame) =
                if (i == 4) 400000000L to 400000000L else (110L + 20L * i) to (50L + i)
            val bytes = initialBytes.copyOf()
            bytes[0] = i.toByte()
            payload.appendBytes(bytes)
            depth.appendText(
                "$i,$elapsed,$frame,$frame,$i,0,RAW,32,32,16,16,15.5,15.5,${3072*i},2048,1024\n"
            )
        }
        val complete = File(root, "complete.json")
        complete.writeText(
            complete
                .readText()
                .replace("\"end_elapsed_ns\": 150", "\"end_elapsed_ns\": 400000001")
                .replace("\"pose_count\": 2", "\"pose_count\": 5")
                .replace("\"depth_count\": 1", "\"depth_count\": 5")
        )
        val selected =
            rehash(root, source, "poses.csv", "depth.csv", "depth.bin", "complete.json")
                .copy(observations = source.observations + mapOf("poses" to 5L, "raw_depth" to 5L))
        val index =
            readMeasuredReplayIndex(
                root,
                selected,
                CaptureDepthKind.RAW,
                budget,
                ReplaySampling(.32, 20.0),
            )
        assertEquals(4, index.frameCount)
        assertEquals(1L, index.metadata.exclusions.thinned)
        val input = index.engineInput(-2f) {}
        val firstPass = input.frames().map { it.millimetres.first() }.toList()
        assertEquals(listOf<Short>(2000, 1794, 1795, 1796), firstPass)
        assertEquals(firstPass, input.frames().map { it.millimetres.first() }.toList())
        assertEquals(3072L * 5, payload.length())
        index.verify {}
        // Same-sized mutation cannot pass the runner's required full verification.
        java.io.RandomAccessFile(payload, "rw").use { it.writeByte(0) }
        assertThrows(IllegalArgumentException::class.java) { index.verify {} }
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
        assertEquals(1L, raw.metadata.exclusions.nonfresh)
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
