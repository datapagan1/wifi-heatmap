package dev.datapagan.heatmap.reconstruction

private const val MIB = 1024L * 1024
private const val SMALL_GROUP = 16
private const val LARGE_GROUP = 25
// The whole app's peak on a Galaxy S24+ was 2.3 and 3.2 GB for sideways pictures. Upright ones have
// as many pixels but were not measured there, so this leaves some room.
private const val SMALL_GROUP_BYTES = 2560 * MIB
private const val LARGE_GROUP_BYTES = 3584 * MIB
private const val GROUP_PICTURE_BYTES = 4 * MIB // Input, depth and copies of one picture.
private const val SIZING_HEADROOM_BYTES = 32 * MIB
private const val FRAME_BYTES = MIB // One depth picture of the network in both forms.
private const val ROUTE_VALUES = 3
private const val SYSTEMS = 2
private const val PICTURES = 4L

/** How many pictures the network may compare at once with the memory there is now. */
internal fun learnedGroupSize(available: MeasuredMemoryAvailable): Int {
    check(!available.systemLowMemory && available.systemHeadroomBytes >= SMALL_GROUP_BYTES) {
        "Not enough available memory for the network"
    }
    return if (available.systemHeadroomBytes >= LARGE_GROUP_BYTES) LARGE_GROUP else SMALL_GROUP
}

/** The group size is fixed for a whole run, so it stops if the memory for it is gone. */
internal fun requireGroupMemory(most: Int, available: MeasuredMemoryAvailable) =
    check(
        learnedGroupSize(available) >= most &&
            available.javaHeadroomBytes >= most * GROUP_PICTURE_BYTES
    ) {
        "Not enough available memory to go on"
    }

internal fun requireSizingMemory(bytes: Long, available: MeasuredMemoryAvailable) =
    check(
        !available.systemLowMemory &&
            minOf(available.javaHeadroomBytes, available.systemHeadroomBytes) >=
                bytes + SIZING_HEADROOM_BYTES
    ) {
        "Not enough memory to join so many pictures"
    }

/** What [sizedDepth] may take for this many groups: two systems of equations and two pictures. */
internal fun sizingBytes(groups: Int, pixels: Int): Long {
    val system = Math.multiplyExact(groups.toLong(), groups + 1L) * Double.SIZE_BYTES
    return Math.addExact(SYSTEMS * system, PICTURES * pixels * Double.SIZE_BYTES)
}

internal fun memoryFor(bounds: FloatArray, route: FloatArray) =
    estimateMeasuredMemory(
        MeasuredMemoryInput(
            bounds,
            VOXEL_M,
            MAX_CELLS,
            MAX_POINTS,
            route.size / ROUTE_VALUES,
            FRAME_BYTES,
        )
    )
