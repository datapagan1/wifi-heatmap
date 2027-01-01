package dev.datapagan.heatmap.capture

import dev.datapagan.heatmap.ReconstructionFrame
import dev.datapagan.heatmap.reconstruction.ReplayBasis
import dev.datapagan.heatmap.reconstruction.transform
import java.io.File
import kotlin.math.abs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class CandidateDigest(val bytes: Long, val sha256: String)

internal data class CandidateModel(val name: String, val weightsSha256: String)

internal data class CandidateArtifact(
    val kind: String,
    val path: String,
    val role: String,
    val evidence: String,
    val models: List<CandidateModel>,
    val digest: CandidateDigest,
)

internal data class CandidateSource(
    val segment: Long,
    val captureComplete: Boolean,
    val inputs: List<String>,
    val observations: Map<String, Long>,
    val files: Map<String, CandidateDigest>,
)

internal data class CandidateResult(
    val engine: String,
    val version: String,
    val settings: JsonObject,
    val status: String,
    val poseBasis: String,
    val coordinateFrame: ReconstructionFrame? = null,
) {
    val comparisonOnly: Boolean
        get() = settings["experimental_unvalidated_geometry"] == JsonPrimitive(true)
}

internal data class CandidateManifest(
    val source: CandidateSource,
    val result: CandidateResult,
    val artifacts: List<CandidateArtifact>,
)

private val InputFiles =
    mapOf(
        "poses" to setOf("poses.csv"),
        "raw_depth" to setOf("depth.csv", "depth.bin"),
        "smoothed_depth" to setOf("depth.csv", "depth.bin"),
        "video" to setOf("video_clips.csv", "video_config.bin", "video.csv", "video.bin"),
        "feature_points" to setOf("feature_points.csv", "feature_points.bin"),
        "planes" to setOf("planes.csv", "planes.bin"),
    )

internal val CandidateInputNames = InputFiles.keys

internal val CandidateSourceNames =
    InputFiles.values.flatten().toSet() +
        setOf("manifest.json", "complete.json", "wifi.csv") +
        setOf(
                "accelerometer",
                "gyroscope",
                "magnetometer",
                "barometer",
                "accelerometer_uncalibrated",
                "gyroscope_uncalibrated",
                "magnetometer_uncalibrated",
                "connected_identity",
                "wifi_scan",
                "tracking",
                "light",
                "camera_intrinsics",
            )
            .map { "$it.jsonl" }

private val CandidateRoles =
    mapOf(
        "surface_points" to "derived_geometry_candidate",
        "mesh" to "derived_geometry_candidate",
        "wall_proposals" to "derived_plan_candidate",
        "pose_solution" to "derived_pose_candidate",
        "gaussian_splat" to "appearance_only",
    )

// Only path metadata is bounded: the selected provider may synthesize arbitrary tree depth.
// Keep prefix bookkeeping proportional to a small, portable relative path.
private const val MAX_ARTIFACT_PATH_BYTES = 4096
private const val MAX_ARTIFACT_PATH_COMPONENTS = 64

internal fun safeCandidatePath(path: String): Boolean =
    path.isNotEmpty() &&
        path != "reconstruction.json" &&
        path.length <= MAX_ARTIFACT_PATH_BYTES &&
        path.encodeToByteArray().size <= MAX_ARTIFACT_PATH_BYTES &&
        path.count { it == '/' } < MAX_ARTIFACT_PATH_COMPONENTS &&
        path.none { it == '\\' || it.isISOControl() } &&
        path.split('/').none { it.isEmpty() || it == "." || it == ".." }

private fun JsonObject.digest() =
    CandidateDigest(candidateInteger("bytes"), candidateText("sha256").candidateHash())

internal fun JsonObject.candidateSource(): CandidateSource {
    candidateFields(
        "schema_version",
        "segment",
        "anchor_coordinates",
        "capture_complete",
        "declared_inputs",
        "segment_observations",
        "files",
    )
    require(candidateInteger("schema_version") == 1L)
    require(candidateText("anchor_coordinates") == "observed_anchor_relative_metres")
    val inputs = getValue("declared_inputs").candidateArray().map { it.candidateString() }
    require(inputs.size > 1 && inputs == inputs.distinct().sorted())
    require("poses" in inputs && InputFiles.keys.containsAll(inputs))
    val observations =
        getValue("segment_observations").candidateObject().mapValues { it.value.candidateCount() }
    require(observations.keys == InputFiles.keys && inputs.all { observations.getValue(it) > 0 })
    val files =
        getValue("files").candidateObject().mapValues {
            val digest = it.value.candidateObject()
            digest.candidateFields("bytes", "sha256")
            digest.digest()
        }
    require(CandidateSourceNames.containsAll(files.keys))
    require(
        "manifest.json" in files && inputs.all { files.keys.containsAll(InputFiles.getValue(it)) }
    )
    val complete = candidateBoolean("capture_complete")
    require(complete == ("complete.json" in files))
    return CandidateSource(candidateInteger("segment"), complete, inputs, observations, files)
}

private fun JsonObject.artifact(): CandidateArtifact {
    candidateFields("kind", "path", "role", "evidence", "models", "bytes", "sha256")
    val kind = candidateText("kind")
    val path = candidateText("path")
    val role = candidateText("role")
    require(CandidateRoles[kind] == role && safeCandidatePath(path))
    val evidence = candidateText("evidence")
    require(evidence == "measured" || evidence == "learned_assisted")
    val models =
        getValue("models").candidateArray().map {
            val model = it.candidateObject()
            model.candidateFields("name", "weights_sha256")
            CandidateModel(
                model.candidateText("name"),
                model.candidateText("weights_sha256").candidateHash(),
            )
        }
    require(models.distinct() == models && (evidence == "learned_assisted") == models.isNotEmpty())
    return CandidateArtifact(kind, path, role, evidence, models, digest())
}

private fun JsonObject.coordinateFrame(): ReconstructionFrame {
    candidateFields("name", "origin", "level_from_anchor", "max_up_deviation_deg")
    require(candidateText("name") == "gravity_aligned_anchor_relative_metres")
    require(candidateText("origin") == "observed_anchor_origin")
    return ReconstructionFrame(
            getValue("level_from_anchor").candidateArray().map { it.candidateFiniteNumber() },
            getValue("max_up_deviation_deg").candidateFiniteNumber(),
        )
        .also { require(it.valid()) { "Invalid gravity-aligned result frame" } }
}

private fun JsonObject.result(artifacts: List<CandidateArtifact>, schema: Long): CandidateResult {
    val fields = listOf("engine", "version", "settings", "status", "pose_basis", "candidate_only")
    require(keys == (if (schema == 2L) fields + "coordinate_frame" else fields).toSet()) {
        "Unexpected or missing manifest fields"
    }
    require(candidateBoolean("candidate_only"))
    val status = candidateText("status")
    val basis = candidateText("pose_basis")
    require(status == "complete" || status == "partial")
    require(basis == "recorded" || basis == "refined")
    require((basis == "refined") == artifacts.any { it.kind == "pose_solution" })
    return CandidateResult(
        candidateText("engine"),
        candidateText("version"),
        getValue("settings").candidateObject(),
        status,
        basis,
        if (schema == 2L) {
            require(basis == "recorded") { "Levelling is not a refined pose solution" }
            getValue("coordinate_frame").candidateObject().coordinateFrame()
        } else null,
    )
}

/** Parse metadata only. This does not authenticate, validate geometry, or accept a plan. */
internal fun parseCandidateManifest(json: String): CandidateManifest {
    val root = Json.parseToJsonElement(json).candidateObject()
    root.candidateFields("schema_version", "source", "result", "artifacts")
    val schema = root.candidateInteger("schema_version")
    require(schema == 1L || schema == 2L)
    val artifacts =
        root.getValue("artifacts").candidateArray().map { it.candidateObject().artifact() }
    require(artifacts.isNotEmpty())
    require(artifacts.map { it.kind }.distinct().size == artifacts.size)
    require(artifacts.map { it.path }.distinct().size == artifacts.size)
    return CandidateManifest(
        root.getValue("source").candidateObject().candidateSource(),
        root.getValue("result").candidateObject().result(artifacts, schema),
        artifacts,
    )
}

private const val FRAME_MATCH_TOLERANCE = 1e-6
private const val UP_DEVIATION_MATCH_DEGREES = 1e-5

/** v2 provenance must agree with the exact source anchors, not merely be a proper rotation. */
internal fun checkCandidateCoordinateFrame(
    root: File,
    manifest: CandidateManifest,
    checkpoint: () -> Unit,
) {
    val declared = manifest.result.coordinateFrame ?: return
    require(manifest.source.captureComplete) { "Gravity-aligned frame requires a complete source" }
    require(root.listFiles()?.map { it.name }?.toSet() == manifest.source.files.keys) {
        "Unknown capture source files"
    }
    val actual = ReplayBasis.fromAnchors { consume ->
        readCandidateIndexRows(
            resolveCandidateFile(root, "poses.csv"),
            POSE_HEADER,
            manifest.source.files.getValue("poses.csv"),
            checkpoint,
        ) { row ->
            if (
                row.integer("segment") == manifest.source.segment &&
                    row["tracking"] == CaptureTracking.TRACKING.name
            ) {
                row.transform("anchor_")?.let(consume)
            }
        }
    }
    require(
        actual.matrix().zip(declared.levelFromAnchor).all { (a, b) ->
            abs(a - b) <= FRAME_MATCH_TOLERANCE
        } &&
            abs(actual.maximumUpDeviationDegrees - declared.maxUpDeviationDegrees) <=
                UP_DEVIATION_MATCH_DEGREES
    ) {
        "Declared coordinate frame does not match the recorded anchors"
    }
}
