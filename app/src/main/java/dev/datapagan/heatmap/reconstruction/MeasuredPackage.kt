@file:Suppress(
    "MatchingDeclarationName"
) // The measured package entry point and its result belong together.

package dev.datapagan.heatmap.reconstruction

import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class MeasuredPackageResult(
    val result: EngineResult,
    val floorY: Float,
    val engineVersion: String,
)

private fun MeasuredReplayIndex.settings(run: MeasuredPackageResult) = buildJsonObject {
    put("engine_settings", JsonObject(run.result.settings.mapValues { JsonPrimitive(it.value) }))
    put("floor_y_m", run.floorY)
    put("floor_basis", "explicitly_confirmed_level_y")
    put("experimental_unvalidated_geometry", true)
    put("selected_frames", frameCount)
    val policy =
        requireNotNull(metadata.sampling) { "Specify a development frame selection policy" }
    put("selection", policy.json())
    put(
        "excluded",
        buildJsonObject {
            put("no_pose", metadata.exclusions.noPose)
            put("no_anchor", metadata.exclusions.noAnchor)
            put("nonfresh", metadata.exclusions.nonfresh)
            put("thinned", metadata.exclusions.thinned)
            put("invalid_route", metadata.exclusions.invalidRoute)
        },
    )
    metadata.floorObservations?.let { put("cached_floor_candidates", it.json()) }
}

/**
 * Publish a new isolated, local candidate only after all bytes and the original source have been
 * verified. Caller must reserve the app-private recording against delete/export while running. No
 * normal floor or capture is edited. A cancellation/failure attempts to discard only the private
 * staging directory; successful publication is a single same-filesystem atomic directory rename.
 */
internal fun publishMeasuredPackage(
    index: MeasuredReplayIndex,
    run: MeasuredPackageResult,
    outputParent: File,
    checkpoint: () -> Unit,
): File {
    require(run.floorY.isFinite() && run.engineVersion.isNotBlank())
    requireNotNull(index.metadata.sampling) { "Specify a development frame selection policy" }
    require(run.result.settings["pictures"]?.toIntOrNull() == index.frameCount) {
        "Engine frame count does not match replay selection"
    }
    return publishPackage(
        PackageMetadata(
            index.root,
            index.source,
            index.metadata.basis,
            PackageMethod.MEASURED,
            run.engineVersion,
            index.settings(run),
            emptyList(),
        ),
        run.result,
        outputParent,
        checkpoint,
    )
}
