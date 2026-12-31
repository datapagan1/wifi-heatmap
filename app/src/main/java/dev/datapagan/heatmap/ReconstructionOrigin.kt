package dev.datapagan.heatmap

import kotlinx.serialization.Serializable

private const val MAX_LABEL = 500
private const val MAX_MODELS = 1_000
private val digest = Regex("[0-9a-f]{64}")

@Serializable data class ReconstructionModel(val name: String, val weightsSha256: String)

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
        return identified && declared && evidenceValid && validModels(::label)
    }

    private fun validModels(label: (String) -> Boolean) =
        models.size <= MAX_MODELS &&
            models.distinct() == models &&
            models.all { label(it.name) && digest.matches(it.weightsSha256) }
}
