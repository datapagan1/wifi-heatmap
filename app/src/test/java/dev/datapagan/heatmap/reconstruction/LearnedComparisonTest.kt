package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateModel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val MIB = 1024L * 1024
private const val GB = 1024L * MIB

class LearnedComparisonTest {
    @get:Rule val folder = TemporaryFolder()

    /** Camera at [x] metres. Every picture has its own grey. */
    private fun frame(id: Int, x: Float, clip: Long = 0, degrees: Int = 90) =
        ColourFrame(
            id.toLong(),
            id + 1L,
            clip,
            0,
            52,
            36,
            ByteArray(3 * 52 * 36) { id.toByte() },
            floatArrayOf(40f, 40f, 26f, 18f),
            floatArrayOf(1f, 0f, 0f, -x, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f),
            degrees,
            ReplayColourEncoding(ReplayColourMatrix.BT601, true, assumedRange = id == 0),
        )

    private fun input(frames: List<ColourFrame>) =
        PictureInput({ accept -> frames.forEach(accept) }, 0f, FloatArray(0))

    private fun files(upright: Boolean) =
        NetworkFiles(File("a") to File("b"), listOf(CandidateModel("upright $upright", "")))

    /** Depth of 3 m and the true path, both twice too large. */
    private fun network(pictures: List<ColourPicture>) =
        NetworkDepth(
            pictures.map { p -> FloatArray(p.width * p.height) { 6f } },
            pictures.map { p -> p.anchorToCamera.centre().map { 2 * it }.toDoubleArray() },
        )

    @Test
    fun picturesAreSortedGroupedAndGetRealDepth() {
        val seen = mutableListOf<List<Int>>()
        val needed = mutableListOf<Long>()
        val steps = mutableListOf<Pair<LearnedStage, Int>>()
        // Out of order, as video can be stored. The second clip is held sideways.
        val frames = List(20) { frame(it, it * .3f) } + List(3) { frame(20 + it, it * .6f, 1, 0) }
        learnedFrames(
            input(frames.reversed()),
            ::files,
            16,
            folder.root,
            { needed += it },
            { stage, n -> steps += stage to n },
            { used, pictures ->
                val upright = pictures[0].height > pictures[0].width
                assertEquals("upright $upright", used.models.single().name)
                seen += pictures.map { it.rgb[0].toInt() }
                network(pictures)
            },
        ) { result ->
            assertEquals(listOf((0..15).toList(), (4..19).toList(), (20..22).toList()), seen)
            assertEquals(23, result.frames.size)
            assertTrue(result.frames.all { f -> f.millimetres.all { it.toInt() == 3000 } })
            assertEquals(252 to 364, result.frames[0].width to result.frames[0].height)
            assertEquals(364 to 252, result.frames[22].width to result.frames[22].height)
            for ((i, frame) in result.frames.withIndex()) {
                val x = if (i < 20) i * .3 else (i - 20) * .6
                assertArrayEquals(doubleArrayOf(x, 0.0, 0.0), frame.anchorToCamera.centre(), 1e-5)
            }
            assertEquals(
                setOf("upright true", "upright false"),
                result.models.map { it.name }.toSet(),
            )
            assertEquals(
                listOf(23, 0, 1),
                listOf(result.selected, result.assumedMatrix, result.assumedRange),
            )
            assertEquals("0-15 4-19 20-22", result.settings["groups"])
            assertEquals(LearnedStage.PICTURES to 23, steps[22])
            assertEquals(LearnedStage.NETWORK to 3, steps.last())
            assertEquals(List(2) { sizingBytes(3, 364 * 252) }, needed)
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test
    fun missingNetworkOrMovementEndsTheRunAndLeavesNothing() {
        var asked = 0
        val run = { frames: List<ColourFrame>, networks: (Boolean) -> NetworkFiles ->
            learnedFrames(
                input(frames),
                networks,
                16,
                folder.root,
                {},
                { _, _ -> },
                { _, pictures ->
                    asked++
                    network(pictures)
                },
            ) {
                error("Not reached")
            }
        }
        assertThrows(IllegalStateException::class.java) {
            run(List(3) { frame(it, it * .3f) }) { error("Not imported") }
        }
        assertEquals(0, asked)
        assertThrows(IllegalStateException::class.java) { run(List(3) { frame(it, 0f) }, ::files) }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test
    fun groupSizeFollowsTheMemoryThereIs() {
        fun size(system: Long, java: Long = GB, low: Boolean = false) =
            learnedGroupSize(MeasuredMemoryAvailable(system, java, low))
        assertEquals(25, size(4 * GB, GB))
        // 25 fits system memory, but only 16 fits Java headroom.
        assertEquals(16, size(4 * GB, 80 * MIB))
        assertThrows(IllegalStateException::class.java) { size(4 * GB, 32 * MIB) }
        assertEquals(16, size(3 * GB, GB))
        assertThrows(IllegalStateException::class.java) { size(2 * GB, GB) }
        assertThrows(IllegalStateException::class.java) { size(4 * GB, GB, low = true) }
    }

    @Test
    fun aRunStopsWhenTheMemoryForItsGroupsIsGone() {
        fun go(system: Long, java: Long) =
            requireGroupMemory(25, MeasuredMemoryAvailable(system, java, false))
        go(4 * GB, GB)
        // Enough for 16 pictures, but this run compares 25.
        assertThrows(IllegalStateException::class.java) { go(3 * GB, GB) }
        assertThrows(IllegalStateException::class.java) { go(4 * GB, GB / 16) }
        assertThrows(IllegalArgumentException::class.java) {
            requireGroupMemory(0, MeasuredMemoryAvailable(4 * GB, GB, false))
        }
    }

    @Test
    fun tooLittleMemoryToJoinTheGroupsIsRefusedBeforeTheNetwork() {
        // Thousands of pictures fit, but not endlessly many in a small heap.
        val small = MeasuredMemoryAvailable(4 * GB, GB / 16, false)
        requireSizingMemory(sizingBytes(300, 364 * 252), small)
        assertThrows(IllegalStateException::class.java) {
            requireSizingMemory(sizingBytes(3000, 364 * 252), small)
        }
        assertThrows(IllegalStateException::class.java) {
            learnedFrames(
                input(List(3) { frame(it, it * .3f) }),
                ::files,
                16,
                folder.root,
                { requireSizingMemory(it, small.copy(javaHeadroomBytes = 0)) },
                { _, _ -> },
                { _, _ -> throw AssertionError("The network ran") },
            ) {}
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test
    fun sizingArithmeticCannotWrapNegative() {
        val plenty = MeasuredMemoryAvailable(4 * GB, GB, false)
        assertThrows(ArithmeticException::class.java) { sizingBytes(Int.MAX_VALUE, 364 * 252) }
        assertThrows(ArithmeticException::class.java) {
            requireSizingMemory(Long.MAX_VALUE, plenty)
        }
        assertThrows(IllegalArgumentException::class.java) { sizingBytes(-1, 364 * 252) }
        assertThrows(IllegalArgumentException::class.java) { sizingBytes(1, -1) }
        assertThrows(IllegalArgumentException::class.java) { requireSizingMemory(-1, plenty) }
    }

    @Test
    fun runningHandleIsClearedBeforeCloseOnReturnAndFailure() {
        class RecordingHandle(val events: MutableList<String>) : AutoCloseable {
            override fun close() {
                events += "close"
            }
        }

        val okEvents = mutableListOf<String>()
        val result =
            withRunningHandle(
                RecordingHandle(okEvents),
                { okEvents += if (it != null) "publish" else "clear" },
            ) {
                okEvents += "work"
                42
            }
        assertEquals(42, result)
        assertEquals(listOf("publish", "work", "clear", "close"), okEvents)

        val blockFailureEvents = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            withRunningHandle(
                RecordingHandle(blockFailureEvents),
                { blockFailureEvents += if (it != null) "publish" else "clear" },
            ) {
                throw IllegalStateException("boom")
            }
        }
        assertEquals(listOf("publish", "clear", "close"), blockFailureEvents)

        val publishFailureEvents = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            withRunningHandle(
                RecordingHandle(publishFailureEvents),
                {
                    if (it != null) {
                        publishFailureEvents += "publish"
                        throw IllegalStateException("publish boom")
                    }
                    publishFailureEvents += "clear"
                },
            ) {
                error("Not reached")
            }
        }
        assertEquals(listOf("publish", "clear", "close"), publishFailureEvents)
    }

    @Test
    fun concurrentCancelNeverTouchesClosedHandle() {
        class FakeHandle : AutoCloseable {
            private val closed = AtomicBoolean(false)

            fun terminate() {
                if (closed.get()) throw AssertionError("use after close")
            }

            override fun close() {
                closed.set(true)
            }
        }

        class Holder {
            private var handle: FakeHandle? = null

            @Synchronized
            fun set(value: FakeHandle?) {
                handle = value
            }

            @Synchronized
            fun cancel() {
                handle?.terminate()
            }
        }

        val failure = AtomicReference<Throwable?>(null)
        repeat(250) {
            val holder = Holder()
            val published = CountDownLatch(1)
            val canceller = Thread {
                published.await()
                repeat(50) { holder.cancel() }
            }
            canceller.setUncaughtExceptionHandler { _, error -> failure.compareAndSet(null, error) }
            canceller.start()
            withRunningHandle(
                FakeHandle(),
                { value ->
                    holder.set(value)
                    if (value != null) published.countDown()
                },
            ) {
                Thread.yield()
            }
            canceller.join()
            assertEquals(null, failure.get())
        }
    }
}
