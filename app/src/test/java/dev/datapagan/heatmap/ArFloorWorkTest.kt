package dev.datapagan.heatmap

import com.google.ar.core.Pose
import dev.datapagan.heatmap.overlay.ArFloorWork
import dev.datapagan.heatmap.overlay.FloorInput
import dev.datapagan.heatmap.overlay.FloorSignalTile
import dev.datapagan.heatmap.overlay.TilePosition
import dev.datapagan.heatmap.overlay.floorPoint
import dev.datapagan.heatmap.overlay.floorQuadVertices
import dev.datapagan.heatmap.overlay.floorReadingPosition
import dev.datapagan.heatmap.overlay.floorTextureBytes
import dev.datapagan.heatmap.overlay.horizontal
import dev.datapagan.heatmap.overlay.projectedFloorPose
import dev.datapagan.heatmap.overlay.sameFloor
import dev.datapagan.heatmap.overlay.tilePosition
import kotlin.math.sqrt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArFloorWorkTest {
    private fun input(radius: Float) = FloorInput(emptyList(), emptyList(), emptyList(), radius)

    @Test
    fun onlyNewestPendingSnapshotIsComputedAndOldGenerationCannotPublish() = runBlocking {
        val started = Channel<Float>(Channel.UNLIMITED)
        val unblock = Channel<Unit>(Channel.UNLIMITED)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val work =
            ArFloorWork(scope) {
                started.send(it.radius)
                unblock.receive()
                FloorSignalTile(intArrayOf(it.radius.toInt()))
            }
        try {
            withTimeout(5_000) {
                val previous = work.generation
                work.submit(previous, 100, input(1f))
                assertEquals(1f, started.receive())
                work.submit(previous, 200, input(2f))
                work.submit(previous, 300, input(3f))
                work.invalidate() // pause, anchor change, or toggle while the old tile is running
                val next = work.generation
                work.submit(previous, 350, input(5f))
                work.submit(next, 400, input(4f))
                unblock.send(Unit)
                assertEquals(4f, started.receive())
                assertNull(work.current(400))
                unblock.send(Unit)
                while (work.current(400) == null) yield()
                assertEquals(next, work.current(400)!!.generation)
                assertEquals(4, work.current(400)!!.tile!!.pixels.single())
                assertNull(work.current(3401)) // expired even if no new result arrived
            }
        } finally {
            work.close()
        }
    }

    @Test
    fun pendingSnapshotCoalescesWithoutInvalidation() = runBlocking {
        val started = Channel<Float>(Channel.UNLIMITED)
        val unblock = Channel<Unit>(Channel.UNLIMITED)
        val work =
            ArFloorWork(CoroutineScope(coroutineContext + SupervisorJob())) {
                started.send(it.radius)
                unblock.receive()
                null
            }
        try {
            withTimeout(5_000) {
                val epoch = work.generation
                work.submit(epoch, 100, input(1f))
                assertEquals(1f, started.receive())
                work.submit(epoch, 200, input(2f))
                work.submit(epoch, 300, input(3f))
                unblock.send(Unit)
                assertEquals(3f, started.receive())
                unblock.send(Unit)
                while (work.current(300)?.atMs != 300L) yield()
                assertNull(work.current(300)!!.tile)
            }
        } finally {
            work.close()
        }
    }

    @Test
    fun failedComputationDoesNotEscapeWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val work =
            ArFloorWork(CoroutineScope(coroutineContext + SupervisorJob())) {
                entered.complete(Unit)
                error("optional raster failed")
            }
        try {
            withTimeout(5_000) {
                work.submit(work.generation, 1, input(1f))
                entered.await()
                while (!work.failed) yield()
                assertNull(work.current(1))
            }
        } finally {
            work.close()
        }
    }

    @Test
    fun floorRelativeTransformUsesCurrentRotatedAnchorAndFloorAltitude() {
        val half = sqrt(.5f)
        val floor = Pose(floatArrayOf(10f, 0f, 3f), floatArrayOf(0f, half, 0f, half))
        val sample = Pose.makeTranslation(10f, 2f, 1f)
        val p = floorPoint(floor.inverse().compose(sample), 0f, 0f, 0f)
        assertEquals(2f, p.x, .0001f)
        assertEquals(0f, p.y, .0001f)
        assertTrue(floor.horizontal())
    }

    @Test
    fun tileMarginAndOutsideFollowRotatedAnchorCoordinates() {
        val half = sqrt(.5f)
        val floor = Pose(floatArrayOf(10f, 0f, 3f), floatArrayOf(0f, half, 0f, half))
        fun camera(x: Float, z: Float) = floor.compose(Pose.makeTranslation(x, 1.4f, z))
        assertEquals(TilePosition.Center, floor.tilePosition(camera(4.4f, -4.4f)))
        assertEquals(TilePosition.Margin, floor.tilePosition(camera(4.6f, 0f)))
        assertEquals(TilePosition.Margin, floor.tilePosition(camera(0f, -5.9f)))
        assertEquals(TilePosition.Outside, floor.tilePosition(camera(-6.1f, 0f)))
        assertEquals(TilePosition.Outside, floor.tilePosition(camera(0f, 6.1f)))
    }

    @Test
    fun projectedAnchorIsUnderPhoneAndKeepsFloorOrientation() {
        val half = sqrt(.5f)
        val floor = Pose(floatArrayOf(10f, 0f, 3f), floatArrayOf(0f, half, 0f, half))
        val camera = floor.compose(Pose.makeTranslation(5f, 1.4f, -2f))
        val relocated = floor.projectedFloorPose(camera)
        val local = floor.inverse().compose(relocated)
        assertEquals(5f, local.tx(), .0001f)
        assertEquals(0f, local.ty(), .0001f)
        assertEquals(-2f, local.tz(), .0001f)
        assertEquals(TilePosition.Center, relocated.tilePosition(camera))
        assertTrue(relocated.horizontal())
        assertTrue(relocated.sameFloor(floor))
        assertTrue(relocated.sameFloor(Pose.makeTranslation(12f, .19f, 4f)))
        assertFalse(relocated.sameFloor(Pose.makeTranslation(12f, .21f, 4f)))
        assertFalse(relocated.sameFloor(Pose.makeTranslation(12f, 3f, 4f)))
    }

    @Test
    fun samplesAboveOrBelowThisFloorDoNotSupportItsTile() {
        val floor = Pose.makeTranslation(10f, 0f, 3f)
        val sameFloor = floor.inverse().compose(Pose.makeTranslation(10f, 1.4f, 2f))
        val upstairs = floor.inverse().compose(Pose.makeTranslation(10f, 4.4f, 2f))
        val downstairs = floor.inverse().compose(Pose.makeTranslation(10f, -1.6f, 2f))
        assertEquals(Pt(0f, -1f), floorReadingPosition(sameFloor, 0f, 0f, 0f))
        assertNull(floorReadingPosition(upstairs, 0f, 0f, 0f))
        assertNull(floorReadingPosition(downstairs, 0f, 0f, 0f))
    }

    @Test
    fun rgbaAndQuadOrientationDoNotFlipTheMask() {
        val pixels = intArrayOf(0x78123456, 0, 0x78abcdef, 0x78010203)
        val bytes = floorTextureBytes(pixels)
        val values = IntArray(bytes.remaining()) { bytes.get().toInt() and 255 }
        assertArrayEquals(
            intArrayOf(0x12, 0x34, 0x56, 0x78, 0, 0, 0, 0, 0xab, 0xcd, 0xef, 0x78, 1, 2, 3, 0x78),
            values,
        )
        val vertices = floorQuadVertices()
        assertArrayEquals(floatArrayOf(-6f, -6f, 0f, 0f), vertices.copyOfRange(0, 4), 0f)
        assertArrayEquals(floatArrayOf(6f, 6f, 1f, 1f), vertices.copyOfRange(12, 16), 0f)
    }
}
