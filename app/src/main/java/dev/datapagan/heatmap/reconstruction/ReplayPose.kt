package dev.datapagan.heatmap.reconstruction

import kotlin.math.abs
import kotlin.math.sqrt

private const val AXES = 3
private const val TRANSFORM_VALUES = 7
private const val QUATERNION_SIZE = 4
private const val MAX_COORDINATE_M = 999.0
// Numerical tolerance, not permission to flatten a tilted observed anchor.
private const val UPRIGHT_EPSILON = 1e-4

/** Exact ARCore capture transform (world metres, xyzw), normalized for calculations only. */
internal class ReplayPose(values: DoubleArray) {
    private val translation: DoubleArray
    private val quaternion: DoubleArray

    init {
        require(values.size == TRANSFORM_VALUES && values.all { it.isFinite() }) {
            "Invalid recorded transform"
        }
        translation = values.copyOfRange(0, AXES)
        val q = values.copyOfRange(AXES, AXES + QUATERNION_SIZE)
        val length = sqrt(q.sumOf { it * it })
        require(length.isFinite() && length > 0) { "Invalid recorded quaternion" }
        quaternion = q.map { it / length }.toDoubleArray()
    }

    private fun rotate(point: DoubleArray, inverse: Boolean = false): DoubleArray {
        val sign = if (inverse) -1 else 1
        val (x, y, z) = quaternion
        val w = quaternion.last()
        val (px, py, pz) = point
        val tx = sign * 2 * (y * pz - z * py)
        val ty = sign * 2 * (z * px - x * pz)
        val tz = sign * 2 * (x * py - y * px)
        return doubleArrayOf(
            px + w * tx + sign * (y * tz - z * ty),
            py + w * ty + sign * (z * tx - x * tz),
            pz + w * tz + sign * (x * ty - y * tx),
        )
    }

    /** World position expressed in this exact observed anchor, not a gravity-aligned substitute. */
    fun positionIn(anchor: ReplayPose): DoubleArray =
        anchor
            .rotate(DoubleArray(AXES) { translation[it] - anchor.translation[it] }, inverse = true)
            .also { p ->
                require(p.all { abs(it) < MAX_COORDINATE_M }) { "Relative pose out of range" }
            }

    /**
     * Equivalent to the existing host pinhole_transforms: full anchor rotation and a proper
     * 180-degree camera-X rotation (AR right/up/back to optical right/down/forward).
     */
    fun anchorToPinhole(anchor: ReplayPose): FloatArray {
        val position = positionIn(anchor)
        val axes =
            listOf(
                doubleArrayOf(1.0, 0.0, 0.0),
                doubleArrayOf(0.0, -1.0, 0.0),
                doubleArrayOf(0.0, 0.0, -1.0),
            )
        return axes
            .flatMap { axis ->
                val column = anchor.rotate(rotate(axis), inverse = true)
                // Column of camera->anchor is a row of its inverse; -R^T t is the inverse
                // translation.
                column.toList() + -column.indices.sumOf { column[it] * position[it] }
            }
            .map { it.toFloat() }
            .toFloatArray()
    }

    /**
     * World horizontal plane can be represented as a constant anchor Y only if upright. Caller
     * still has to establish a trustworthy floor datum; this does not estimate it.
     */
    fun requireUpright(): DoubleArray {
        val normal = rotate(doubleArrayOf(0.0, 1.0, 0.0), inverse = true)
        require(
            abs(normal[0]) <= UPRIGHT_EPSILON && abs(normal[2]) <= UPRIGHT_EPSILON && normal[1] > 0
        ) {
            "Tilted anchor: explicit gravity-aligned reconstruction basis required"
        }
        return normal
    }

    fun horizontalPlaneY(worldY: Double): Double {
        require(worldY.isFinite()) { "No recorded floor datum" }
        val normal = requireUpright()
        return ((worldY - translation[1]) / normal[1]).also {
            require(abs(it) < MAX_COORDINATE_M) { "Floor out of range" }
        }
    }
}
