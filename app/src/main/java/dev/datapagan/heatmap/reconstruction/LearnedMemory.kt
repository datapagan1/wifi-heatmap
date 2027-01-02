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
    val smallJava = Math.multiplyExact(SMALL_GROUP.toLong(), GROUP_PICTURE_BYTES)
    val largeJava = Math.multiplyExact(LARGE_GROUP.toLong(), GROUP_PICTURE_BYTES)
    check(
        !available.systemLowMemory &&
            available.systemHeadroomBytes >= SMALL_GROUP_BYTES &&
            available.javaHeadroomBytes >= smallJava
    ) {
        "Not enough available memory for the network"
    }
    return if (
        available.systemHeadroomBytes >= LARGE_GROUP_BYTES &&
            available.javaHeadroomBytes >= largeJava
    ) {
        LARGE_GROUP
    } else {
        SMALL_GROUP
    }
}

/** The group size is fixed for a whole run, so it stops if the memory for it is gone. */
internal fun requireGroupMemory(most: Int, available: MeasuredMemoryAvailable) {
    require(most > 0) { "Group size must be positive" }
    val javaNeeded = Math.multiplyExact(most.toLong(), GROUP_PICTURE_BYTES)
    check(learnedGroupSize(available) >= most && available.javaHeadroomBytes >= javaNeeded) {
        "Not enough available memory to go on"
    }
}

internal fun requireSizingMemory(bytes: Long, available: MeasuredMemoryAvailable) {
    require(bytes >= 0) { "Negative sizing memory" }
    val needed = Math.addExact(bytes, SIZING_HEADROOM_BYTES)
    check(
        !available.systemLowMemory &&
            minOf(available.javaHeadroomBytes, available.systemHeadroomBytes) >= needed
    ) {
        "Not enough memory to join so many pictures"
    }
}

/** What [sizedDepth] may take for this many groups: two systems of equations and two pictures. */
internal fun sizingBytes(groups: Int, pixels: Int): Long {
    require(groups >= 0 && pixels >= 0) { "Negative sizing count" }
    val cells = Math.multiplyExact(groups.toLong(), groups.toLong() + 1L)
    val system = Math.multiplyExact(cells, Double.SIZE_BYTES.toLong())
    val systems = Math.multiplyExact(SYSTEMS.toLong(), system)
    val pictures =
        Math.multiplyExact(
            Math.multiplyExact(PICTURES, pixels.toLong()),
            Double.SIZE_BYTES.toLong(),
        )
    return Math.addExact(systems, pictures)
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
