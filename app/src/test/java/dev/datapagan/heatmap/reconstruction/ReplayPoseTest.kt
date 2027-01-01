package dev.datapagan.heatmap.reconstruction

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
        assertEquals(-2.0, anchor.horizontalPlaneY(0.0), 1e-9)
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
        assertEquals(-2.0, anchor.horizontalPlaneY(0.0), 1e-9)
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
        assertThrows(IllegalArgumentException::class.java) { anchor.horizontalPlaneY(0.0) }
    }

    @Test
    fun tiltedAnchorIsNotSilentlyFlattenedAndMalformedInputRefuses() {
        val pitch = pose(0.0, 1.0, 0.0, doubleArrayOf(sqrt(.5), 0.0, 0.0, sqrt(.5)))
        assertThrows(IllegalArgumentException::class.java) { pitch.horizontalPlaneY(0.0) }
        assertThrows(IllegalArgumentException::class.java) { pose(0.0, 0.0, 0.0, DoubleArray(4)) }
        assertThrows(IllegalArgumentException::class.java) {
            pose(120_000_000.0, 0.0, 0.0).positionIn(pose(0.0, 0.0, 0.0))
        }
    }
}
