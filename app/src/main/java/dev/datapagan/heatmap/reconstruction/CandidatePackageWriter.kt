package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.capture.CandidateModel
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

private fun CandidateSource.json() = buildJsonObject {
    put("schema_version", 1)
    put("segment", segment)
    put("anchor_coordinates", "observed_anchor_relative_metres")
    put("capture_complete", captureComplete)
    put("declared_inputs", JsonArray(inputs.map { JsonPrimitive(it) }))
    put("segment_observations", JsonObject(observations.mapValues { JsonPrimitive(it.value) }))
    put(
        "files",
        JsonObject(
            files.mapValues { (_, digest) ->
                buildJsonObject {
                    put("bytes", digest.bytes)
                    put("sha256", digest.sha256)
                }
            }
        ),
    )
}

private fun List<Wall>.json(door: Boolean) =
    JsonArray(
        filter { it.door == door }
            .map { wall ->
                JsonArray(
                    listOf(wall.a, wall.b).map { point ->
                        JsonArray(listOf(JsonPrimitive(point.x), JsonPrimitive(point.y)))
                    }
                )
            }
    )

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

private fun artifact(
    kind: String,
    role: String,
    file: File,
    models: List<CandidateModel>,
    checkpoint: () -> Unit,
) = buildJsonObject {
    put("kind", kind)
    put("path", file.name)
    put("role", role)
    put("evidence", if (models.isEmpty()) "measured" else "learned_assisted")
    put(
        "models",
        JsonArray(
            models.map { model ->
                buildJsonObject {
                    put("name", model.name)
                    put("weights_sha256", model.weightsSha256)
                }
            }
        ),
    )
    val digest = fileDigest(file, checkpoint)
    put("bytes", digest.bytes)
    put("sha256", digest.sha256)
}

internal fun ReplaySampling.json() = buildJsonObject {
    put("translation_m", translationMetres)
    put("rotation_deg", rotationDegrees?.let { JsonPrimitive(it) } ?: JsonNull)
}

internal fun FloorObservations.json() = buildJsonObject {
    put("last_y_m", lastY)
    put("min_y_m", minY)
    put("max_y_m", maxY)
    put("last_elapsed_ns", lastElapsedNs)
    put("late_min_y_m", lateMinY)
    put("late_max_y_m", lateMaxY)
}

internal enum class PackageMethod(val engine: String) {
    MEASURED("android-measured-tsdf"),
    LEARNED_DEPTH("android-learned-depth-tsdf"),
}

internal data class PackageMetadata(
    val root: File,
    val source: CandidateSource,
    val basis: ReplayBasis,
    val method: PackageMethod,
    val version: String,
    val settings: JsonObject,
    val models: List<CandidateModel>,
)

private fun PackageMetadata.manifest(records: List<JsonObject>) = buildJsonObject {
    put("schema_version", 2)
    put("source", source.json())
    put(
        "result",
        buildJsonObject {
            put("engine", method.engine)
            put("version", version)
            put("settings", settings)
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
                        JsonArray(basis.matrix().map { JsonPrimitive(it) }),
                    )
                    put("max_up_deviation_deg", basis.maximumUpDeviationDegrees)
                },
            )
        },
    )
    put("artifacts", JsonArray(records))
}

@Suppress(
    "LongMethod"
) // Keep all artifact writes and verification in one atomic publication scope.
internal fun publishPackage(
    metadata: PackageMetadata,
    result: EngineResult,
    outputParent: File,
    checkpoint: () -> Unit,
): File {
    require((metadata.method == PackageMethod.MEASURED) == metadata.models.isEmpty())
    require(Files.isDirectory(outputParent.toPath(), LinkOption.NOFOLLOW_LINKS))
    val sourcePath = metadata.root.canonicalFile.toPath()
    val destination = outputParent.canonicalFile.toPath()
    require(!sourcePath.startsWith(destination) && !destination.startsWith(sourcePath)) {
        "Use a separate candidate directory"
    }
    checkpoint()
    val stage = Files.createTempDirectory(destination, ".pending-").toFile()
    val published = File(outputParent, "candidate-${UUID.randomUUID()}")
    try {
        val surface = File(stage, "surface.ply")
        writeSurface(surface, result.surface, checkpoint)
        val plan = File(stage, "plan.json")
        val planJson = buildJsonObject {
            put("walls_xz_m", result.walls.json(false))
            put("doors_xz_m", result.walls.json(true))
        }
        writeSynced(plan) { it.write(planJson.toString().encodeToByteArray()) }
        val records =
            listOf(
                artifact(
                    "surface_points",
                    "derived_geometry_candidate",
                    surface,
                    metadata.models,
                    checkpoint,
                ),
                artifact(
                    "wall_proposals",
                    "derived_plan_candidate",
                    plan,
                    metadata.models,
                    checkpoint,
                ),
            )
        writeSynced(File(stage, "reconstruction.json")) {
            it.write(metadata.manifest(records).toString().encodeToByteArray())
        }
        val verified =
            readFingerprintCheckedCandidate(
                metadata.root,
                stage,
                metadata.source.segment,
                checkpoint,
            )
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
