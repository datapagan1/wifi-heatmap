package dev.datapagan.heatmap.capture

import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.count(name: String): Int? = text(name)?.toIntOrNull()?.takeIf { it >= 0 }

private fun JsonObject.number(name: String): Double? =
    text(name)?.toDoubleOrNull()?.takeIf { it.isFinite() }

/** A manifest records the engine's declared settings, not measured reconstruction accuracy. */
internal fun comparisonPreviewDetails(
    result: CandidateResult,
    artifact: CandidateArtifact,
): List<String> {
    if (!result.comparisonOnly) return emptyList()
    val selected = result.settings.count("selected_frames")?.takeIf { it > 0 }
    return when {
        result.engine == "android-measured-tsdf" && artifact.evidence == "measured" ->
            measuredDetails(result.settings, selected)
        result.engine == "android-learned-depth-tsdf" && artifact.evidence == "learned_assisted" ->
            learnedDetails(result.settings, selected, artifact.models.size)
        else -> emptyList()
    }
}

private fun measuredDetails(settings: JsonObject, selected: Int?): List<String> = buildList {
    val engine = settings["engine_settings"] as? JsonObject
    when (engine?.text("min_weight_rule")) {
        "fixed",
        "median" -> {
            val label =
                if (engine.text("min_weight_rule") == "fixed") "Fixed weight" else "Median weight"
            val weight = engine.number("min_weight")?.takeIf { it >= 0 }
            add(
                "Reported wall weighting: " +
                    label +
                    (weight?.let { String.format(Locale.ROOT, " (%.2f)", it) } ?: "")
            )
        }
    }
    selected?.let { add("Selected depth images: $it") }
}

private fun learnedDetails(settings: JsonObject, selected: Int?, modelCount: Int): List<String> =
    buildList {
        if (selected != null) {
            val integrated = settings.count("integrated_frames")?.takeIf { it in 1..selected }
            add(
                "Selected camera images: $selected" +
                    (integrated?.let { " · sent to TSDF: $it" } ?: "")
            )
            val matrix = settings.count("assumed_colour_matrix_frames")?.takeIf { it <= selected }
            val range = settings.count("assumed_colour_range_frames")?.takeIf { it <= selected }
            if (matrix != null || range != null)
                add(
                    "Reported colour assumptions: matrix ${matrix ?: "unknown"}/$selected · " +
                        "range ${range ?: "unknown"}/$selected"
                )
        }
        val group = settings.count("network_group_size")?.takeIf { it > 1 }
        val overlap = settings.count("network_overlap")
        if (group != null && overlap != null && overlap < group)
            add("Network window: $group · overlap: $overlap")
        // Preview has not loaded the model files; these are declared hashes, not verified weights.
        if (modelCount > 0) add("Declared model file hashes: $modelCount")
    }
