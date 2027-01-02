package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateModel
import dev.datapagan.heatmap.capture.CandidateSource
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Learned depth is distinct from measured sensor depth even when fused by the same TSDF. */
internal data class LearnedPackageProvenance(
    val root: File,
    val source: CandidateSource,
    val basis: ReplayBasis,
    val sampling: ReplaySampling,
    val floorObservations: FloorObservations?,
    val models: List<CandidateModel>,
    val selectedFrames: Int,
    val integratedFrames: Int, // Frames sent to TSDF, not a count of valid integrated pixels.
    val groupSize: Int,
    val overlap: Int,
    val assumedMatrixFrames: Int,
    val assumedRangeFrames: Int,
)

internal data class LearnedPackageResult(
    val result: EngineResult,
    val floorY: Float,
    val engineVersion: String,
)

private fun LearnedPackageProvenance.settings(run: LearnedPackageResult) = buildJsonObject {
    put("engine_settings", JsonObject(run.result.settings.mapValues { JsonPrimitive(it.value) }))
    put("floor_y_m", run.floorY)
    put("floor_basis", "explicitly_confirmed_level_y")
    put("experimental_unvalidated_geometry", true)
    put("selected_frames", selectedFrames)
    put("integrated_frames", integratedFrames)
    put("network_group_size", groupSize)
    put("network_overlap", overlap)
    put("assumed_colour_matrix_frames", assumedMatrixFrames)
    put("assumed_colour_range_frames", assumedRangeFrames)
    put("selection", sampling.json())
    floorObservations?.let { put("cached_floor_candidates", it.json()) }
}

/** Caller reserves the exact source and supplies the checked model hashes and actual run counts. */
internal fun publishLearnedPackage(
    provenance: LearnedPackageProvenance,
    run: LearnedPackageResult,
    outputParent: File,
    checkpoint: () -> Unit,
): File {
    require(
        provenance.source.captureComplete && provenance.source.inputs == listOf("poses", "video")
    )
    require(run.floorY.isFinite() && run.engineVersion.isNotBlank())
    require(
        provenance.models.isNotEmpty() &&
            provenance.models.map { it.name }.distinct().size == provenance.models.size
    )
    require(provenance.selectedFrames in 1..provenance.source.observations.getValue("video"))
    require(provenance.integratedFrames in 1..provenance.selectedFrames)
    require(run.result.settings["pictures"]?.toIntOrNull() == provenance.integratedFrames)
    require(provenance.groupSize > 1 && provenance.overlap in 0 until provenance.groupSize)
    require(provenance.assumedMatrixFrames in 0..provenance.selectedFrames)
    require(provenance.assumedRangeFrames in 0..provenance.selectedFrames)
    // The verified parser checks the model names and hashes and every source/artifact byte.
    return publishPackage(
        PackageMetadata(
            provenance.root,
            provenance.source,
            provenance.basis,
            PackageMethod.LEARNED_DEPTH,
            run.engineVersion,
            provenance.settings(run),
            provenance.models,
        ),
        run.result,
        outputParent,
        checkpoint,
    )
}
