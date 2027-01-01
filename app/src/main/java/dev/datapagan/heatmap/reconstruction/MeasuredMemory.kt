package dev.datapagan.heatmap.reconstruction

import android.app.ActivityManager
import android.content.Context
import kotlin.math.ceil
import kotlin.math.floor

private const val AXES = 3
private const val BOUND_VALUES = 6
private const val NATIVE_SIZE_EPSILON = 1e-4
private const val MAX_NATIVE_METRES = 1100f
private const val FITTER_CELL_METRES = .05f
private const val GRID_BYTES_PER_CELL = 8L // float sums and weights
private const val JAVA_EVIDENCE_BYTES_PER_CELL = 11L * Float.SIZE_BYTES
// Conservative allowance for simultaneously live seen/evidence vectors, JNI arrays, wall fitter
// maps, cells, items, candidate pieces and allocator overhead. Not a native hard workspace cap.
private const val SYSTEM_EVIDENCE_BYTES_PER_CELL = 512L
private const val HORIZONTAL_ROUNDING_PAD = 2L
private const val VOXEL_CENTRE = .5f
private const val JAVA_SURFACE_BYTES_PER_POINT = AXES * Float.SIZE_BYTES.toLong()
// Native vector growth plus JNI copy, while Java evidence is still retained.
private const val SYSTEM_SURFACE_BYTES_PER_POINT = 3 * JAVA_SURFACE_BYTES_PER_POINT
private const val JAVA_ROUTE_BYTES_PER_POINT = 24L
private const val SYSTEM_ROUTE_BYTES_PER_POINT = 64L
private const val MIB = 1024L * 1024
private const val JAVA_HEADROOM_BYTES = 32 * MIB
private const val SYSTEM_HEADROOM_BYTES = 128 * MIB

internal data class MeasuredMemoryInput(
    val bounds: FloatArray,
    val voxel: Float,
    val maxGridCells: Int,
    val maxSurfacePoints: Int,
    val routePoints: Int,
    val frameWorkingBytes: Long,
)

internal data class MeasuredMemoryEstimate(
    val gridCells: Long,
    val paddedHorizontalCells: Long,
    val gridBytes: Long,
    val javaBytes: Long,
    val systemBytes: Long,
)

private fun sumBytes(vararg terms: Long) =
    terms.fold(0L) { total, value -> Math.addExact(total, value) }

private fun product(a: Long, b: Long) = Math.multiplyExact(a, b)

/** Same cell rounding as tsdfCreate: float subtraction, then double division and epsilon. */
private fun nativeDimension(lo: Float, hi: Float, voxel: Float, maximum: Int): Long {
    val n = ceil((hi - lo).toDouble() / voxel.toDouble() - NATIVE_SIZE_EPSILON)
    require(n in 1.0..maximum.toDouble()) { "Reconstruction grid exceeds cell budget" }
    return n.toLong()
}

/** Native evidence uses its own 5cm horizontal grid, including a rounding margin. */
private fun evidenceDimension(lo: Float, cells: Long, voxel: Float): Long {
    val end = lo + (cells.toFloat() + VOXEL_CENTRE) * voxel
    // Native cell(x) floors float division; allow two extra cells for CPU rounding/FMA.
    val from = floor((lo / FITTER_CELL_METRES).toDouble()).toLong() - 1
    val until = floor((end / FITTER_CELL_METRES).toDouble()).toLong() + 2
    return until - from + HORIZONTAL_ROUNDING_PAD
}

/**
 * Conservative pre-allocation estimate, not a proof of native peak or an OS allocation guarantee.
 * The recording remains untouched when a specific reconstruction cannot fit. Estimate only after
 * the real first-pass bounds are known; never read depth a third time or coarsen it silently.
 */
internal fun estimateMeasuredMemory(input: MeasuredMemoryInput): MeasuredMemoryEstimate {
    val bounds = input.bounds
    require(
        bounds.size == BOUND_VALUES && bounds.all { it in -MAX_NATIVE_METRES..MAX_NATIVE_METRES }
    )
    require(input.voxel.isFinite() && input.voxel > 0 && input.maxGridCells > 0)
    require(input.maxSurfacePoints > 0 && input.routePoints >= 0 && input.frameWorkingBytes > 0)
    val dimensions =
        List(AXES) { axis ->
            nativeDimension(bounds[axis], bounds[axis + AXES], input.voxel, input.maxGridCells)
        }
    var cells = 1L
    for (n in dimensions) {
        require(cells <= input.maxGridCells / n) { "Reconstruction grid exceeds cell budget" }
        cells *= n
    }
    val horizontal =
        product(
            evidenceDimension(bounds[0], dimensions[0], input.voxel),
            evidenceDimension(bounds[2], dimensions[2], input.voxel),
        )
    val grid = product(cells, GRID_BYTES_PER_CELL)
    val java =
        sumBytes(
            product(horizontal, JAVA_EVIDENCE_BYTES_PER_CELL),
            product(input.maxSurfacePoints.toLong(), JAVA_SURFACE_BYTES_PER_POINT),
            product(input.routePoints.toLong(), JAVA_ROUTE_BYTES_PER_POINT),
            input.frameWorkingBytes,
            JAVA_HEADROOM_BYTES,
        )
    val system =
        sumBytes(
            grid,
            product(horizontal, SYSTEM_EVIDENCE_BYTES_PER_CELL),
            product(input.maxSurfacePoints.toLong(), SYSTEM_SURFACE_BYTES_PER_POINT),
            product(input.routePoints.toLong(), SYSTEM_ROUTE_BYTES_PER_POINT),
            input.frameWorkingBytes,
            SYSTEM_HEADROOM_BYTES,
        )
    return MeasuredMemoryEstimate(cells, horizontal, grid, java, system)
}

/** System headroom is available RAM less Android's reported low-memory threshold. */
internal data class MeasuredMemoryAvailable(
    val systemHeadroomBytes: Long,
    val javaHeadroomBytes: Long,
    val systemLowMemory: Boolean,
)

internal fun requireMeasuredMemory(
    estimate: MeasuredMemoryEstimate,
    available: MeasuredMemoryAvailable,
) {
    check(!available.systemLowMemory && available.systemHeadroomBytes >= estimate.systemBytes) {
        "Not enough available system memory for this reconstruction"
    }
    check(available.javaHeadroomBytes >= estimate.javaBytes) {
        "Not enough Java heap headroom for this reconstruction"
    }
}

/** Sample actual Android and managed heap headroom at the engine pre-allocation checkpoint. */
internal fun measuredMemoryAvailable(context: Context): MeasuredMemoryAvailable {
    val manager =
        checkNotNull(context.getSystemService(ActivityManager::class.java)) {
            "Could not check available reconstruction memory"
        }
    val info = ActivityManager.MemoryInfo()
    manager.getMemoryInfo(info)
    val runtime = Runtime.getRuntime()
    return MeasuredMemoryAvailable(
        (info.availMem - info.threshold).coerceAtLeast(0L),
        (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L),
        info.lowMemory,
    )
}
