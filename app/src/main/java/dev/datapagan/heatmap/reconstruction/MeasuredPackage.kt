package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.capture.CandidateDigest
import dev.datapagan.heatmap.capture.CandidateSource
import dev.datapagan.heatmap.capture.MAX_PLAN_METADATA_BYTES
import dev.datapagan.heatmap.capture.fileDigest
import dev.datapagan.heatmap.capture.parseCandidatePlan
import dev.datapagan.heatmap.capture.readFingerprintCheckedCandidate
import dev.datapagan.heatmap.capture.readFingerprintedText
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val POINT_AXES = 3
private const val BUFFER_FLOATS = 16_384
private const val ENGINE_NAME = "android-measured-tsdf"

internal data class MeasuredPackageResult(
    val result: EngineResult,
    val floorY: Float,
    val engineVersion: String,
)

private fun CandidateDigest.json() = buildJsonObject {
    put("bytes", bytes)
    put("sha256", sha256)
}

private fun CandidateSource.json() = buildJsonObject {
    put("schema_version", 1)
    put("segment", segment)
    put("anchor_coordinates", "observed_anchor_relative_metres")
    put("capture_complete", captureComplete)
    put("declared_inputs", JsonArray(inputs.map { JsonPrimitive(it) }))
    put("segment_observations", JsonObject(observations.mapValues { JsonPrimitive(it.value) }))
    put("files", JsonObject(files.mapValues { it.value.json() }))
}

private fun Pt.json() = JsonArray(listOf(JsonPrimitive(x), JsonPrimitive(y)))

private fun List<Wall>.json(door: Boolean) =
    JsonArray(filter { it.door == door }.map { JsonArray(listOf(it.a.json(), it.b.json())) })

private fun writeSynced(file: File, write: (OutputStream) -> Unit) {
    require(file.createNewFile()) { "Candidate artifact already exists" }
    FileOutputStream(file).use { stream ->
        val output = BufferedOutputStream(stream)
        write(output)
        output.flush()
        stream.fd.sync()
    }
}

/** Stream binary little-endian PLY without allocating a second surface-sized buffer. */
private fun writeSurface(file: File, surface: FloatArray, checkpoint: () -> Unit) {
    require(surface.size % POINT_AXES == 0) { "Invalid surface coordinate count" }
    writeSynced(file) { out ->
        out.write(
            ("ply\nformat binary_little_endian 1.0\n" +
                    "element vertex ${surface.size / POINT_AXES}\n" +
                    "property float x\nproperty float y\nproperty float z\nend_header\n")
                .encodeToByteArray()
        )
        val buffer =
            ByteBuffer.allocate(BUFFER_FLOATS * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        var at = 0
        while (at < surface.size) {
            checkpoint()
            buffer.clear()
            repeat(minOf(BUFFER_FLOATS, surface.size - at)) {
                val value = surface[at++]
                require(value.isFinite()) { "Nonfinite surface coordinate" }
                buffer.putFloat(value)
            }
            out.write(buffer.array(), 0, buffer.position())
        }
    }
}

private fun artifact(kind: String, role: String, file: File, checkpoint: () -> Unit) =
    buildJsonObject {
        put("kind", kind)
        put("path", file.name)
        put("role", role)
        put("evidence", "measured")
        put("models", JsonArray(emptyList()))
        val digest = fileDigest(file, checkpoint)
        put("bytes", digest.bytes)
        put("sha256", digest.sha256)
    }

private fun MeasuredReplayIndex.settings(run: MeasuredPackageResult) = buildJsonObject {
    put("engine_settings", JsonObject(run.result.settings.mapValues { JsonPrimitive(it.value) }))
    put("floor_y_m", run.floorY)
    put("floor_basis", "explicitly_confirmed_level_y")
    put("experimental_unvalidated_geometry", true)
    put("selected_frames", frameCount)
    val policy =
        requireNotNull(metadata.sampling) { "Specify a development frame selection policy" }
    put(
        "selection",
        buildJsonObject {
            put("translation_m", policy.translationMetres)
            put("rotation_deg", policy.rotationDegrees?.let { JsonPrimitive(it) } ?: JsonNull)
        },
    )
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
    metadata.floorObservations?.let { floor ->
        put(
            "cached_floor_candidates",
            buildJsonObject {
                put("last_y_m", floor.lastY)
                put("min_y_m", floor.minY)
                put("max_y_m", floor.maxY)
                put("last_elapsed_ns", floor.lastElapsedNs)
                put("late_min_y_m", floor.lateMinY)
                put("late_max_y_m", floor.lateMaxY)
            },
        )
    }
}

private fun MeasuredReplayIndex.manifest(run: MeasuredPackageResult, records: List<JsonObject>) =
    buildJsonObject {
        put("schema_version", 2)
        put("source", source.json())
        put(
            "result",
            buildJsonObject {
                put("engine", ENGINE_NAME)
                put("version", run.engineVersion)
                put("settings", settings(run))
                // A successful numerical run is not proof of complete/reliable floor geometry.
                put("status", "partial")
                put("pose_basis", "recorded")
                put("candidate_only", true)
                put(
                    "coordinate_frame",
                    buildJsonObject {
                        put("name", "gravity_aligned_anchor_relative_metres")
                        put("origin", "observed_anchor_origin")
                        put(
                            "level_from_anchor",
                            JsonArray(metadata.basis.matrix().map { JsonPrimitive(it) }),
                        )
                        put("max_up_deviation_deg", metadata.basis.maximumUpDeviationDegrees)
                    },
                )
            },
        )
        put("artifacts", JsonArray(records))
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
    require(Files.isDirectory(outputParent.toPath(), LinkOption.NOFOLLOW_LINKS))
    val sourcePath = index.root.canonicalFile.toPath()
    val destination = outputParent.canonicalFile.toPath()
    require(!sourcePath.startsWith(destination) && !destination.startsWith(sourcePath)) {
        "Use a separate candidate directory"
    }
    checkpoint()
    val stage = Files.createTempDirectory(destination, ".pending-").toFile()
    val published = File(outputParent, "candidate-${UUID.randomUUID()}")
    try {
        val surface = File(stage, "surface.ply")
        writeSurface(surface, run.result.surface, checkpoint)
        val plan = File(stage, "plan.json")
        val planJson = buildJsonObject {
            put("walls_xz_m", run.result.walls.json(false))
            put("doors_xz_m", run.result.walls.json(true))
        }
        writeSynced(plan) { it.write(planJson.toString().encodeToByteArray()) }
        val records =
            listOf(
                artifact("surface_points", "derived_geometry_candidate", surface, checkpoint),
                artifact("wall_proposals", "derived_plan_candidate", plan, checkpoint),
            )
        writeSynced(File(stage, "reconstruction.json")) {
            it.write(index.manifest(run, records).toString().encodeToByteArray())
        }
        val verified =
            readFingerprintCheckedCandidate(index.root, stage, index.source.segment, checkpoint)
        val wallArtifact = verified.artifacts.single { it.kind == "wall_proposals" }
        parseCandidatePlan(
            readFingerprintedText(
                stage,
                wallArtifact.path,
                wallArtifact.digest,
                MAX_PLAN_METADATA_BYTES,
                checkpoint,
            ),
            verified,
            wallArtifact,
        )
        checkpoint()
        require(!Files.exists(published.toPath(), LinkOption.NOFOLLOW_LINKS))
        Files.move(stage.toPath(), published.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return published
    } finally {
        // After atomic rename, the old staging name is absent.
        if (stage.exists()) stage.deleteRecursively()
    }
}
