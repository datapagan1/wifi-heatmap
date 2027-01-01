package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.DepthWalls
import dev.datapagan.heatmap.Wall
import kotlin.math.abs
import kotlin.math.floor

internal const val VOXEL_M = .05f // The wall fitter needs this; at 10 cm it finds almost nothing.
private const val TRUNCATION_M = .3f
private const val REACH_M = 8f // At 5 m, simulated homes lose a quarter of their walls.
private const val BELOW_FLOOR_M = .1f
private const val ABOVE_FLOOR_M = 2.4f
internal const val MAX_CELLS = 48_000_000 // 8 bytes each: 384 MB, or about 2,400 m² with the reach.
internal const val MAX_POINTS = 2_000_000 // 24 MB, and the same again while it is copied.
private const val MAX_COORDINATE = 999f // As in the live walk.
private const val ROWS = 3
private const val COLUMNS = 4
private const val POSE = ROWS * COLUMNS
private const val RIGID_ERROR = 1e-3f

/** One depth picture of the chosen segment, in metres of that segment's anchor. */
internal class DepthFrame(
    val width: Int,
    val height: Int,
    /** Unsigned, 0 is missing. */
    val millimetres: ShortArray,
    /** Unsigned, null if none was recorded. */
    val confidence: ByteArray?,
    /** fx, fy, cx and cy for this raster. */
    val intrinsics: FloatArray,
    /** 3x4, row by row. The camera looks along +z and its y points down. */
    val anchorToCamera: FloatArray,
)

/**
 * @property frames gives the same pictures each time; they are read twice and none is kept.
 * @property route three numbers for each walked position: one that changes after a gap, x and z.
 */
internal class EngineInput(
    val frames: () -> Sequence<DepthFrame>,
    val floorY: Float,
    val route: FloatArray,
)

/** [surface] has x, y and z for each point. No walls is a valid result. */
internal class EngineResult(
    val walls: List<Wall>,
    val surface: FloatArray,
    val settings: Map<String, String>,
)

private object Tsdf {
    init {
        System.loadLibrary("walls")
    }

    external fun create(bounds: FloatArray, voxel: Float, truncation: Float, budget: Int): Long

    @Suppress("LongParameterList") // One picture; an object would be taken apart through JNI.
    external fun integrate(
        handle: Long,
        millimetres: ShortArray,
        confidence: ByteArray?,
        width: Int,
        intrinsics: FloatArray,
        pose: FloatArray,
        reach: Float,
    )

    /** How much weight a point needs here: the median of the surface, and at least 0.7. */
    external fun enough(handle: Long): Float

    external fun surface(handle: Long, least: Float, most: Int): FloatArray

    external fun evidence(handle: Long, least: Float, floor: Float): FloatArray

    external fun release(handle: Long)
}

private fun DepthFrame.check() {
    val pixels = width.toLong() * height
    require(width > 0 && height > 0 && millimetres.size.toLong() == pixels) { "Depth size" }
    require(confidence == null || confidence.size == millimetres.size) { "Confidence size" }
    require(
        intrinsics.size == COLUMNS &&
            intrinsics.all { it.isFinite() } &&
            intrinsics[0] > 0 &&
            intrinsics[1] > 0
    ) {
        "Camera intrinsics"
    }
    val m = anchorToCamera
    require(m.size == POSE && m.all { it.isFinite() }) { "Camera pose" }
    fun row(i: Int) = m.copyOfRange(i * COLUMNS, i * COLUMNS + ROWS)
    fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    val (x, y, z) = List(ROWS, ::row)
    val cross =
        floatArrayOf(
            x[1] * y[2] - x[2] * y[1],
            x[2] * y[0] - x[0] * y[2],
            x[0] * y[1] - x[1] * y[0],
        )
    require(
        listOf(dot(x, x) - 1, dot(y, y) - 1, dot(x, y), dot(cross, z) - 1, dot(z, z) - 1).all {
            abs(it) < RIGID_ERROR
        }
    ) {
        "Camera pose is not a rotation"
    }
    require((0 until ROWS).all { abs(camera(it)) < MAX_COORDINATE }) { "Camera too far away" }
}

/** Where the camera stands along [axis]. */
private fun DepthFrame.camera(axis: Int) =
    -(0 until ROWS)
        .sumOf {
            (anchorToCamera[it * COLUMNS + axis] * anchorToCamera[it * COLUMNS + ROWS]).toDouble()
        }
        .toFloat()

/** The box that depth may fill: lowest x, y, z, then highest. Also how many pictures there are. */
internal fun depthBounds(input: EngineInput, step: (Int) -> Unit): Pair<FloatArray, Int> {
    require(abs(input.floorY) < MAX_COORDINATE) { "No usable floor height" }
    require(
        input.route.size % ROWS == 0 &&
            input.route.withIndex().all { (i, value) ->
                if (i % ROWS == 0) value.isFinite() else abs(value) < MAX_COORDINATE
            }
    ) {
        "Route"
    }
    val lo = FloatArray(ROWS) { Float.POSITIVE_INFINITY }
    val hi = FloatArray(ROWS) { Float.NEGATIVE_INFINITY }
    var count = 0
    for (frame in input.frames()) {
        frame.check()
        for (axis in intArrayOf(0, 2)) {
            val at = frame.camera(axis)
            // On the 5 cm lattice of the wall fitter, or its cells would be filled unevenly.
            lo[axis] = minOf(lo[axis], floor((at - REACH_M) / VOXEL_M) * VOXEL_M)
            hi[axis] = maxOf(hi[axis], at + REACH_M)
        }
        step(++count)
    }
    require(count > 0) { "No depth pictures" }
    lo[1] = input.floorY - BELOW_FLOOR_M
    hi[1] = input.floorY + ABOVE_FLOOR_M
    return lo + hi to count
}

/**
 * Walls and the surface from measured depth alone. Nothing is closed, joined or moved, and no door
 * is guessed. Depth more than 8 m from its camera or outside the height of a room is left out.
 *
 * @param least the weight a point needs. Null takes the median of the surface, which draws fewer
 *   false walls from many pictures but can also drop the less seen half of correct ones (#410).
 * @param admit gets the bounds after the first reading, before memory is taken for them. To refuse,
 *   throw from it.
 * @param step gets the number of pictures read so far, twice the number of pictures in the end, and
 *   that last number again between the final stages. To cancel, throw from it. Fitting the walls
 *   cannot be stopped halfway; for the largest area it took 4 s on a computer.
 * @throws IllegalArgumentException for input that cannot be used
 * @throws IllegalStateException if the area or the surface is too large or the second reading
 *   differs
 * @throws OutOfMemoryError if the phone has less memory left than the limits allow
 */
internal fun measuredDepth(
    input: EngineInput,
    least: Float? = null,
    admit: (FloatArray) -> Unit = {},
    step: (Int) -> Unit,
): EngineResult {
    require(least == null || (least > 0 && least.isFinite())) { "Minimum weight" }
    val (bounds, count) = depthBounds(input, step)
    admit(bounds.copyOf())
    val grid = Tsdf.create(bounds, VOXEL_M, TRUNCATION_M, MAX_CELLS)
    check(grid != 0L) { "The area is too large for this phone's memory" }
    try {
        var read = 0
        for (frame in input.frames()) {
            frame.check()
            check(
                read < count &&
                    (0 until ROWS step 2).all {
                        frame.camera(it) - REACH_M >= bounds[it] - VOXEL_M &&
                            frame.camera(it) + REACH_M <= bounds[it + ROWS]
                    }
            ) {
                "The recording changed while it was read"
            }
            Tsdf.integrate(
                grid,
                frame.millimetres,
                frame.confidence,
                frame.width,
                frame.intrinsics,
                frame.anchorToCamera,
                REACH_M,
            )
            step(count + ++read)
        }
        check(read == count) { "The recording changed while it was read" }
        val needed = least ?: Tsdf.enough(grid)
        step(2 * count)
        val evidence = Tsdf.evidence(grid, needed, input.floorY)
        step(2 * count)
        val surface = Tsdf.surface(grid, needed, MAX_POINTS)
        step(2 * count)
        return EngineResult(
            DepthWalls.extract(evidence, input.route),
            surface,
            mapOf(
                "voxel_m" to "$VOXEL_M",
                "truncation_m" to "$TRUNCATION_M",
                "min_weight" to "$needed",
                "min_weight_rule" to if (least == null) "median" else "fixed",
                "reach_m" to "$REACH_M",
                "bounds_m" to bounds.joinToString(" "),
                "pictures" to "$count",
            ),
        )
    } finally {
        Tsdf.release(grid)
    }
}
