package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateDigest
import dev.datapagan.heatmap.capture.CandidateSource
import dev.datapagan.heatmap.capture.candidateFixture
import dev.datapagan.heatmap.capture.parseCandidateManifest
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReplayVideoIndexTest {
    @get:Rule val folder = TemporaryFolder()

    private fun fixture(): Pair<File, CandidateSource> {
        val (root, result) = candidateFixture(folder)
        return root to
            parseCandidateManifest(File(result, "reconstruction.json").readText())
                .source
                .copy(inputs = listOf("poses", "video"))
    }

    private fun CandidateSource.rehash(root: File, videoCount: Long = 1): CandidateSource =
        copy(
            files =
                root.listFiles()!!.associate { file ->
                    file.name to
                        CandidateDigest(
                            file.length(),
                            MessageDigest.getInstance("SHA-256")
                                .digest(file.readBytes())
                                .joinToString("") { "%02x".format(it.toInt() and 255) },
                        )
                },
            observations = observations + ("video" to videoCount),
        )

    private fun addPacket(root: File, pts: Long) {
        val csv = File(root, "video.csv")
        val line = csv.readLines().last().split(',').toMutableList()
        line[0] = "1"
        line[6] = pts.toString()
        line[12] = "4"
        csv.appendText(line.joinToString(",") + "\n")
        val payload = File(root, "video.bin")
        payload.appendBytes(payload.readBytes())
        val marker = File(root, "complete.json")
        val meta = Json.parseToJsonElement(marker.readText()).jsonObject.toMutableMap()
        meta["video_count"] = JsonPrimitive(2)
        marker.writeText(JsonObject(meta).toString())
    }

    @Test
    fun keepsExactDecodeOrderAndRecordedTimestampsNotGuessedFrameIndex() {
        val (root, source) = fixture()
        addPacket(root, 12)
        val index = readReplayVideoIndex(root, source.rehash(root, 2), 0, 20, 100)
        assertEquals(90, index.clip.rotationDegrees)
        assertEquals(VideoRange(0, 5), index.clip.configuration)
        assertEquals(listOf(45L, 12L), index.units.map { it.ptsUs })
        assertEquals(listOf(0L, 0L), index.units.map { it.poseId })
        assertEquals(listOf(50L, 50L), index.units.map { it.frameNs })
        assertEquals(listOf(VideoRange(0, 4), VideoRange(4, 4)), index.units.map { it.payload })
        assertArrayEquals(floatArrayOf(2f, 2f, 1f, .5f), index.units.first().intrinsics, 0f)
    }

    @Test
    fun refusesDuplicatePtsAndMalformedExtentsEvenWhenSourceIsRehashed() {
        val (root, source) = fixture()
        addPacket(root, 45)
        assertThrows(IllegalArgumentException::class.java) {
            readReplayVideoIndex(root, source.rehash(root, 2), 0, 20, 100)
        }
        val (other, second) = fixture()
        File(other, "video.bin").appendBytes(byteArrayOf(0))
        assertThrows(IllegalArgumentException::class.java) {
            readReplayVideoIndex(other, second.rehash(other), 0, 20, 100)
        }
        val (third, thirdSource) = fixture()
        File(third, "video.bin").writeBytes(byteArrayOf(1, 2, 3, 4))
        assertThrows(IllegalArgumentException::class.java) {
            readReplayVideoIndex(third, thirdSource.rehash(third), 0, 20, 100)
        }
    }

    @Test
    fun boundedUnitAndIndexRefusalsAndCancellationDoNotAlterCapture() {
        val (root, source) = fixture()
        assertThrows(IllegalArgumentException::class.java) {
            readReplayVideoIndex(root, source, 0, 1, 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            readReplayVideoIndex(root, source, 0, 20, 4)
        }
        assertThrows(InterruptedException::class.java) {
            readReplayVideoIndex(root, source, 0, 20, 100) { throw InterruptedException() }
        }
        assertEquals(source, source.rehash(root))
    }

    @Test
    fun colourSelectionUsesExactPoseAndDistinctVideoClipBoundaries() {
        val (root, source) = fixture()
        // A second clip uses the next recorded pose only 10cm away. It must keep its own first
        // view.
        val clips = File(root, "video_clips.csv")
        clips.appendText("1,145,0,H264,640,480,90,5,5\n")
        val config = File(root, "video_config.bin")
        config.appendBytes(config.readBytes())
        val video = File(root, "video.csv")
        video.appendText("1,1,150,51,0,1,45,true,2.0,2.0,1.0,0.5,4,4\n")
        val bytes = File(root, "video.bin")
        bytes.appendBytes(bytes.readBytes())
        val marker = File(root, "complete.json")
        val meta = Json.parseToJsonElement(marker.readText()).jsonObject.toMutableMap()
        meta["video_count"] = JsonPrimitive(2)
        meta["video_clip_count"] = JsonPrimitive(2)
        marker.writeText(JsonObject(meta).toString())
        val replay = readColourReplay(root, source.rehash(root, 2), 20, 100)
        assertEquals(ReplaySampling(.20, 15.0), replay.sampling)
        assertEquals(listOf(0L, 1L), replay.selected.values.map { it.clipId })
        assertEquals(listOf(0L, 1L), replay.selected.values.map { it.unit.poseId })
        assertEquals(listOf(0, 0), replay.selected.values.map { it.stretch })
        assertArrayEquals(
            floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1.5f, 0f, 0f, -1f, 0f),
            replay.selected.getValue(0).anchorToCamera,
            1e-6f,
        )
        replay.verify {}
        // Same identifier with a different camera timestamp is not an allowed join.
        video.writeText(video.readText().replace("150,51,0,1,45", "150,52,0,1,45"))
        assertThrows(IllegalArgumentException::class.java) {
            readColourReplay(root, source.rehash(root, 2), 20, 100)
        }
        assertThrows(IllegalArgumentException::class.java) { replay.verify {} }
    }

    @Test
    fun colourSelectionChargesRetainedViewsInExactRecordBudget() {
        val (root, source) = fixture()
        val enough = readColourReplay(root, source, 20, 100)
        val poses = File(root, "poses.csv").readLines().size - 1
        val budget = enough.clips.sumOf { it.units.size + 1 } + poses + enough.selected.size
        assertEquals(
            enough.selected.keys,
            readColourReplay(root, source, budget, 100).selected.keys,
        )
        assertThrows(IllegalArgumentException::class.java) {
            readColourReplay(root, source, budget - 1, 100)
        }
    }

    @Test
    fun colourSelectionDoesNotPromoteRepeatedFrameTimestamps() {
        val (root, source) = fixture()
        addPacket(root, 12)
        val replay = readColourReplay(root, source.rehash(root, 2), 20, 100)
        assertEquals(listOf(1L), replay.selected.keys.toList())
        assertEquals(1, replay.exclusions.nonIncreasingFrame)
        assertEquals(0, replay.exclusions.thinned)
    }

    @Test
    fun decoderOutputMustMatchSubmittedOriginalPtsInDisplayOrder() {
        val (root, source) = fixture()
        addPacket(root, 12)
        val index = readReplayVideoIndex(root, source.rehash(root, 2), 0, 20, 100)
        val clock = ReplayVideoClock(index)
        clock.submit(index.units[0])
        assertThrows(IllegalArgumentException::class.java) { clock.resolve(12) }
        clock.submit(index.units[1])
        assertEquals(1L, clock.resolve(12).id)
        assertThrows(IllegalArgumentException::class.java) { clock.resolve(12) }
        assertThrows(IllegalArgumentException::class.java) { clock.finish() }
        assertEquals(0L, clock.resolve(45).id)
        clock.finish()
    }
}
