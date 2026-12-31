package dev.datapagan.heatmap.capture

/** Declared metric candidate extents; not a measured room boundary. */
internal data class CandidatePreviewBounds(
    val minX: Double,
    val minZ: Double,
    val maxX: Double,
    val maxZ: Double,
) {
    val width
        get() = maxX - minX

    val depth
        get() = maxZ - minZ
}

internal fun CandidatePlan.previewBounds(): CandidatePreviewBounds? {
    val points = (walls.asSequence() + doors.asSequence()).flatMap { sequenceOf(it.from, it.to) }
    val first = points.firstOrNull() ?: return null
    var minX = first.x
    var minZ = first.z
    var maxX = first.x
    var maxZ = first.z
    for (p in points) {
        minX = minOf(minX, p.x)
        minZ = minOf(minZ, p.z)
        maxX = maxOf(maxX, p.x)
        maxZ = maxOf(maxZ, p.z)
    }
    return CandidatePreviewBounds(minX, minZ, maxX, maxZ)
}

internal data class CandidateProjection(
    private val bounds: CandidatePreviewBounds,
    private val scale: Double,
    private val left: Double,
    private val top: Double,
) {
    fun point(p: CandidateXZ) =
        CandidateXZ(
            left + (p.x - bounds.minX) * scale,
            top + (p.z - bounds.minZ) * scale,
        )
}

/** Equal aspect in both axes; subtract anchor offsets before scaling to screen pixels. */
internal fun CandidatePreviewBounds.projection(
    width: Double,
    height: Double,
): CandidateProjection? {
    if (!listOf(width, height).all { it.isFinite() && it > 0 }) return null
    val scale =
        minOf(
            if (this.width > 0) width / this.width else Double.POSITIVE_INFINITY,
            if (depth > 0) height / depth else Double.POSITIVE_INFINITY,
        )
    return if (!scale.isFinite() || scale <= 0) null
    else
        CandidateProjection(
            this,
            scale,
            (width - this.width * scale) / 2,
            (height - depth * scale) / 2,
        )
}
