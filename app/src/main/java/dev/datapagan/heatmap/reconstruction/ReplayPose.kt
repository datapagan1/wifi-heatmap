package dev.datapagan.heatmap.reconstruction

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private const val AXES = 3
private const val TRANSFORM_VALUES = 7
private const val QUATERNION_SIZE = 4
private const val MAX_COORDINATE_M = 999.0
private const val MAX_UP_DEVIATION_DEG = 1.0
private const val MEAN_UP_EPSILON = 1e-9
private const val ROTATION_AXIS_EPSILON = 1e-12
private const val DEGREES = 180.0 / PI
private val WorldUp = doubleArrayOf(0.0, 1.0, 0.0)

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

    internal fun rotate(point: DoubleArray, inverse: Boolean = false): DoubleArray {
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
    fun anchorToPinhole(anchor: ReplayPose, basis: ReplayBasis? = null): FloatArray {
        val observedPosition = positionIn(anchor)
        val position = basis?.level(observedPosition) ?: observedPosition
        val axes =
            listOf(
                doubleArrayOf(1.0, 0.0, 0.0),
                doubleArrayOf(0.0, -1.0, 0.0),
                doubleArrayOf(0.0, 0.0, -1.0),
            )
        return axes
            .flatMap { axis ->
                val observedColumn = anchor.rotate(rotate(axis), inverse = true)
                val column = basis?.level(observedColumn) ?: observedColumn
                // Column of camera->anchor is a row of its inverse; -R^T t is the inverse
                // translation.
                column.toList() + -column.indices.sumOf { column[it] * position[it] }
            }
            .map { it.toFloat() }
            .toFloatArray()
    }

    fun upInAnchor(): DoubleArray = rotate(WorldUp, inverse = true)

    fun floorOffset(worldY: Double): Double =
        (worldY - translation[1]).also {
            require(it.isFinite() && abs(it) < MAX_COORDINATE_M) { "Floor out of range" }
        }
}

/**
 * One fixed proper rotation per segment, preserving the recorded anchor origin and relative
 * geometry. This is a new coordinate frame, not corrected poses or observed anchor coordinates.
 */
internal class ReplayBasis
private constructor(
    private val rotation: ReplayPose,
    val maximumUpDeviationDegrees: Double,
) {
    fun level(point: DoubleArray): DoubleArray = rotation.rotate(point)

    /** Row-major 3x3 level_from_anchor rotation; origin remains the observed anchor origin. */
    fun matrix(): List<Double> =
        List(AXES) { axis -> level(DoubleArray(AXES) { if (it == axis) 1.0 else 0.0 }) }
            .let { columns -> List(AXES * AXES) { columns[it % AXES][it / AXES] } }

    companion object {
        fun fromAnchors(anchors: Iterable<ReplayPose>): ReplayBasis = fromAnchors { consume ->
            anchors.forEach(consume)
        }

        /** Two streaming passes permit exact mean/max without retaining an unbounded index. */
        fun fromAnchors(forEach: ((ReplayPose) -> Unit) -> Unit): ReplayBasis {
            val sum = DoubleArray(AXES)
            var seen = 0L
            forEach { anchor ->
                val up = anchor.upInAnchor()
                for (axis in sum.indices) sum[axis] += up[axis]
                seen++
            }
            require(seen > 0) { "No tracked anchor gravity" }
            val norm = sqrt(sum.sumOf { it * it })
            require(norm > MEAN_UP_EPSILON) { "Inconsistent anchor gravity" }
            val up = sum.map { it / norm }.toDoubleArray()
            var maximum = 0.0
            var secondCount = 0L
            forEach { anchor ->
                val sample = anchor.upInAnchor()
                maximum =
                    maxOf(
                        maximum,
                        acos(sample.indices.sumOf { sample[it] * up[it] }.coerceIn(-1.0, 1.0)) *
                            DEGREES,
                    )
                secondCount++
            }
            require(secondCount == seen) { "Anchor observations changed" }
            require(maximum <= MAX_UP_DEVIATION_DEG) {
                "Anchor gravity varies by more than 1 degree"
            }
            // Shortest rotation around cross(up,Y); atan2 stays stable near antiparallel.
            val horizontal = sqrt(up[0] * up[0] + up[2] * up[2])
            val q =
                if (horizontal < ROTATION_AXIS_EPSILON) {
                    if (up[1] < 0) doubleArrayOf(1.0, 0.0, 0.0, 0.0)
                    else doubleArrayOf(0.0, 0.0, 0.0, 1.0)
                } else {
                    val half = atan2(horizontal, up[1]) / 2
                    val scale = sin(half) / horizontal
                    doubleArrayOf(-up[2] * scale, 0.0, up[0] * scale, cos(half))
                }
            return ReplayBasis(ReplayPose(DoubleArray(AXES) + q), maximum)
        }
    }
}
