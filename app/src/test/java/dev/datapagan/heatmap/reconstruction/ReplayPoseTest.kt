package dev.datapagan.heatmap.reconstruction

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ReplayPoseTest {
    private fun pose(
        x: Double,
        y: Double,
        z: Double,
        q: DoubleArray = doubleArrayOf(0.0, 0.0, 0.0, 1.0),
    ) = ReplayPose(doubleArrayOf(x, y, z) + q)

    @Test
    fun opticalAxesAndMetricTranslationMatchHost() {
        val anchor = pose(10.0, 2.0, -3.0)
        val camera = pose(11.0, 3.2, -4.0)
        assertArrayEquals(doubleArrayOf(1.0, 1.2, -1.0), camera.positionIn(anchor), 1e-9)
        assertArrayEquals(
            floatArrayOf(1f, 0f, 0f, -1f, 0f, -1f, 0f, 1.2f, 0f, 0f, -1f, -1f),
            camera.anchorToPinhole(anchor),
            1e-6f,
        )
        assertEquals(-2.0, anchor.floorOffset(0.0), 1e-9)
    }

    @Test
    fun yawAndQuaternionSignPreserveMetricGeometry() {
        val q = doubleArrayOf(0.0, sqrt(.5), 0.0, sqrt(.5))
        val anchor = pose(10.0, 2.0, -3.0, q)
        val camera = pose(10.0, 3.0, -4.0, q.map { -it }.toDoubleArray())
        assertArrayEquals(doubleArrayOf(1.0, 1.0, 0.0), camera.positionIn(anchor), 1e-9)
        assertArrayEquals(
            floatArrayOf(1f, 0f, 0f, -1f, 0f, -1f, 0f, 1f, 0f, 0f, -1f, 0f),
            camera.anchorToPinhole(anchor),
            1e-6f,
        )
        assertEquals(-2.0, anchor.floorOffset(0.0), 1e-9)
    }

    @Test
    fun generalRotationMatchesHostReference() {
        // Generated with tools.capture.depth_replay.pinhole_transforms from the same two tuples.
        val camera = ReplayPose(doubleArrayOf(3.1, -.8, 2.4, .15, -.31, .27, .87))
        val anchor = ReplayPose(doubleArrayOf(-2.0, 1.5, -4.0, -.12, .53, .23, .74))
        assertArrayEquals(
            doubleArrayOf(-5.246684527796385, -4.143603482920295, 5.250033489618218),
            camera.positionIn(anchor),
            1e-9,
        )
        assertArrayEquals(
            floatArrayOf(
                -.35460105f,
                .049986775f,
                .93368057f,
                -6.55520877f,
                .053552786f,
                -.99584499f,
                .073653619f,
                -4.23209616f,
                .93348283f,
                .076118847f,
                .35045075f,
                3.37321805f,
            ),
            camera.anchorToPinhole(anchor),
            1e-5f,
        )
        val basis = ReplayBasis.fromAnchors(listOf(anchor))
        assertEquals(-2.3, basis.level(camera.positionIn(anchor))[1], 1e-9)
    }

    @Test
    fun explicitLevelFrameAndMalformedInputRefuses() {
        val angle = 20 * PI / 180
        // Upright phone (90-degree roll) combined with 20-degree pitch.
        val q =
            doubleArrayOf(
                sin(angle / 2) * sqrt(.5),
                -sin(angle / 2) * sqrt(.5),
                cos(angle / 2) * sqrt(.5),
                cos(angle / 2) * sqrt(.5),
            )
        val anchor = pose(10.0, 2.0, 3.0, q)
        val camera = pose(11.0, 3.5, 5.0, q)
        val basis = ReplayBasis.fromAnchors(listOf(anchor))
        val level = basis.level(camera.positionIn(anchor))
        assertEquals(1.5, level[1], 1e-9)
        assertEquals(7.25, level.sumOf { it * it }, 1e-9)
        assertEquals(-2.0, anchor.floorOffset(0.0), 1e-9)
        assertArrayEquals(doubleArrayOf(0.0, 1.0, 0.0), basis.level(anchor.upInAnchor()), 1e-9)
        val optical = camera.anchorToPinhole(anchor, basis)
        for (row in 0..2) assertEquals(
            0.0,
            (0..2).sumOf { optical[row * 4 + it] * level[it] } + optical[row * 4 + 3],
            1e-5,
        )
        val upsideDown = pose(0.0, 0.0, 0.0, doubleArrayOf(1.0, 0.0, 0.0, 0.0))
        assertArrayEquals(
            doubleArrayOf(0.0, 1.0, 0.0),
            ReplayBasis.fromAnchors(listOf(upsideDown)).level(upsideDown.upInAnchor()),
            1e-9,
        )
        assertThrows(IllegalArgumentException::class.java) {
            ReplayBasis.fromAnchors(listOf(anchor, pose(0.0, 0.0, 0.0)))
        }
        assertThrows(IllegalArgumentException::class.java) { pose(0.0, 0.0, 0.0, DoubleArray(4)) }
        assertThrows(IllegalArgumentException::class.java) {
            pose(120_000_000.0, 0.0, 0.0).positionIn(pose(0.0, 0.0, 0.0))
        }
    }
}
