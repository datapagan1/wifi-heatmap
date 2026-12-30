package dev.datapagan.heatmap.capture

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** Metres in the declared recording anchor's X/Z plane, not editable plan coordinates. */
internal data class CandidateXZ(val x: Double, val z: Double)

internal data class CandidateSpan(val from: CandidateXZ, val to: CandidateXZ)

internal data class CandidatePlan(
    val walls: List<CandidateSpan>,
    val doors: List<CandidateSpan>,
    val coverage: CandidateCoverage?,
)

internal fun JsonElement.candidateFiniteNumber(): Double {
    val value = this as? JsonPrimitive ?: error("Expected number")
    require(!value.isString) { "Expected number" }
    val number = requireNotNull(value.doubleOrNull)
    require(number.isFinite() && number.toFloat().isFinite()) { "Invalid metric number" }
    return if (number == 0.0) 0.0 else number
}

private fun JsonElement.point(): CandidateXZ {
    val pair = candidateArray()
    require(pair.size == 2) { "Expected an X/Z point" }
    return CandidateXZ(pair[0].candidateFiniteNumber(), pair[1].candidateFiniteNumber())
}

private fun JsonElement.span(): CandidateSpan {
    val pair = candidateArray()
    require(pair.size == 2) { "Expected a line segment" }
    val a = pair[0].point()
    val b = pair[1].point()
    require(a.x.toFloat() != b.x.toFloat() || a.z.toFloat() != b.z.toFloat()) {
        "Degenerate candidate segment"
    }
    return CandidateSpan(a, b)
}

private fun JsonElement.spans(): List<CandidateSpan> {
    val spans = candidateArray().map { it.span() }
    // A wall direction is not an identity: the same reversed segment is still a duplicate.
    require(spans.map { setOf(it.from, it.to) }.distinct().size == spans.size) {
        "Duplicate candidate segment"
    }
    return spans
}

/** Parse only declared plan geometry and optional coverage. Other engine diagnostics are opaque. */
internal fun parseCandidatePlan(
    json: String,
    manifest: CandidateManifest,
    artifact: CandidateArtifact,
): CandidatePlan {
    require(artifact.kind == "wall_proposals" && artifact.role == "derived_plan_candidate")
    require(artifact in manifest.artifacts)
    val root = Json.parseToJsonElement(json).candidateObject()
    val walls = root.getValue("walls_xz_m").spans()
    val doors = root.getValue("doors_xz_m").spans()
    val coverage =
        root["coverage"]?.let {
            parseCandidateCoverage(it.candidateObject(), walls.size, manifest.source.inputs)
        }
    return CandidatePlan(walls, doors, coverage)
}
