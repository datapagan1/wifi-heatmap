package dev.datapagan.heatmap

import kotlin.math.abs
import kotlinx.serialization.Serializable

private const val MAX_LABEL = 500
private const val MAX_MODELS = 1_000
private const val ROTATION_DIM = 3
private const val ROTATION_TOLERANCE = 1e-6
private const val MAX_UP_DEVIATION = 1.0
private val digest = Regex("[0-9a-f]{64}")

@Serializable data class ReconstructionModel(val name: String, val weightsSha256: String)

/** Fixed rotation from observed anchor axes into the new gravity-aligned frame. */
@Serializable
data class ReconstructionFrame(
    val levelFromAnchor: List<Double>,
    val maxUpDeviationDegrees: Double,
) {
    internal fun valid(): Boolean {
        if (
            levelFromAnchor.size != ROTATION_DIM * ROTATION_DIM ||
                levelFromAnchor.any { !it.isFinite() } ||
                maxUpDeviationDegrees !in 0.0..MAX_UP_DEVIATION
        )
            return false
        val (x, y, z) = levelFromAnchor.chunked(ROTATION_DIM)
        fun dot(a: List<Double>, b: List<Double>) = a.indices.sumOf { a[it] * b[it] }
        val cross =
            listOf(x[1] * y[2] - x[2] * y[1], x[2] * y[0] - x[0] * y[2], x[0] * y[1] - x[1] * y[0])
        return listOf(
                dot(x, x) - 1,
                dot(y, y) - 1,
                dot(z, z) - 1,
                dot(x, y),
                dot(y, z),
                dot(z, x),
                dot(cross, z) - 1,
            )
            .all { abs(it) <= ROTATION_TOLERANCE }
    }
}

/** Original candidate provenance. Later manual edits never imply it is a verified floor. */
@Serializable
data class ReconstructionOrigin(
    val engine: String,
    val engineVersion: String,
    val segment: Long,
    val status: String,
    val poseBasis: String,
    val evidence: String,
    val artifactSha256: String,
    val models: List<ReconstructionModel>,
    val coordinateFrame: ReconstructionFrame? = null,
) {
    internal fun valid(): Boolean {
        fun label(value: String) =
            value.isNotBlank() && value.length <= MAX_LABEL && value.none { it.isISOControl() }
        val identified = label(engine) && label(engineVersion) && digest.matches(artifactSha256)
        val declared =
            segment >= 0 &&
                status in listOf("complete", "partial") &&
                poseBasis in listOf("recorded", "refined")
        val evidenceValid =
            evidence in listOf("measured", "learned_assisted") &&
                (evidence == "learned_assisted") == models.isNotEmpty()
        return identified &&
            declared &&
            evidenceValid &&
            validModels(::label) &&
            validCoordinateFrame()
    }

    private fun validCoordinateFrame() =
        (coordinateFrame?.valid() != false) && (coordinateFrame == null || poseBasis == "recorded")

    private fun validModels(label: (String) -> Boolean) =
        models.size <= MAX_MODELS &&
            models.distinct() == models &&
            models.all { label(it.name) && digest.matches(it.weightsSha256) }
}
