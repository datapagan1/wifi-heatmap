package dev.datapagan.heatmap.capture

import kotlinx.serialization.json.JsonObject

/**
 * Counts are reported evidence, not calibrated confidence or independently verified observations.
 */
internal data class CandidateHeightEvidence(val surface: Long, val freeSpace: Long) {
    val state: CandidateCoverageState
        get() =
            when {
                surface > 0 && freeSpace > 0 -> CandidateCoverageState.CONFLICTING
                surface > 0 -> CandidateCoverageState.SURFACE_EVIDENCE
                freeSpace > 0 -> CandidateCoverageState.FREE_SPACE_EVIDENCE
                else -> CandidateCoverageState.UNKNOWN
            }
}

internal enum class CandidateCoverageState {
    UNKNOWN,
    SURFACE_EVIDENCE,
    FREE_SPACE_EVIDENCE,
    CONFLICTING,
}

/** A fractional subspan of an existing candidate wall; never a new inferred wall or opening. */
internal data class CandidateWallCoverage(
    val wallIndex: Int,
    val start: Double,
    val end: Double,
    val bands: List<CandidateHeightEvidence>,
)

internal data class CandidateCoverage(
    val floorY: Double,
    val heightEdges: List<Double>,
    val observationBasis: String,
    val countBasis: String,
    val spans: List<CandidateWallCoverage>,
)

private fun JsonObject.heightEvidence(): CandidateHeightEvidence {
    candidateFields("surface_count", "free_space_count")
    return CandidateHeightEvidence(
        candidateInteger("surface_count"),
        candidateInteger("free_space_count"),
    )
}

private fun JsonObject.wallCoverage(wallCount: Int, bandCount: Int): CandidateWallCoverage {
    candidateFields("wall_index", "start_fraction", "end_fraction", "bands")
    val index = candidateInteger("wall_index")
    require(index < wallCount.toLong()) { "Coverage references a nonexistent wall" }
    val start = getValue("start_fraction").candidateFiniteNumber()
    val end = getValue("end_fraction").candidateFiniteNumber()
    require(start >= 0.0 && end <= 1.0 && start < end) { "Invalid coverage subspan" }
    val bands = getValue("bands").candidateArray().map { it.candidateObject().heightEvidence() }
    require(bands.size == bandCount) { "Coverage bands do not match height edges" }
    return CandidateWallCoverage(index.toInt(), start, end, bands)
}

internal fun parseCandidateCoverage(
    root: JsonObject,
    wallCount: Int,
    inputs: List<String>,
): CandidateCoverage {
    root.candidateFields(
        "schema_version",
        "floor_y_m",
        "height_edges_m",
        "observation_basis",
        "count_basis",
        "wall_spans",
    )
    require(root.candidateInteger("schema_version") == 1L)
    val basis = root.candidateText("observation_basis")
    require(basis in setOf("recorded_depth", "geometry_candidate", "mixed"))
    if (basis != "geometry_candidate") {
        require(inputs.any { it == "raw_depth" || it == "smoothed_depth" }) {
            "Recorded depth coverage requires declared depth input"
        }
    }
    val countBasis = root.candidateText("count_basis")
    require(countBasis in setOf("rays", "cells", "pictures"))
    val floorY = root.getValue("floor_y_m").candidateFiniteNumber()
    val edges = root.getValue("height_edges_m").candidateArray().map { it.candidateFiniteNumber() }
    require(edges.size >= 2 && edges[0] >= 0.0 && edges.zipWithNext().all { (a, b) -> a < b })
    val spans =
        root.getValue("wall_spans").candidateArray().map {
            it.candidateObject().wallCoverage(wallCount, edges.size - 1)
        }
    // No ambiguous double count for the same horizontal candidate interval.
    require(
        spans
            .groupBy { it.wallIndex }
            .values
            .all { group ->
                group.sortedBy { it.start }.zipWithNext().all { (a, b) -> a.end <= b.start }
            }
    ) {
        "Overlapping coverage subspans"
    }
    return CandidateCoverage(floorY, edges, basis, countBasis, spans)
}
