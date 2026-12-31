package dev.datapagan.heatmap.capture

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

internal const val COVERAGE_HEADER = "coverage.json"
internal const val COVERAGE_ROWS = "cells.csv"
private const val JSON_NESTING_LIMIT = 12
private const val COORDINATE_DIMENSIONS = 3
private const val MAX_RAW_CONFIDENCE = 255

internal data class CoverageGrid(
    val origin: List<Double>,
    val spacing: List<Double>,
    val shape: CoverageShape,
) {
    init {
        val dimensions = listOf(shape.nx, shape.ny, shape.nz)
        require(
            origin.size == COORDINATE_DIMENSIONS &&
                spacing.size == COORDINATE_DIMENSIONS &&
                spacing[0] == spacing[2]
        )
        require(origin.all(Double::isFinite) && spacing.all { it.isFinite() && it > 0 })
        val cell = spacing[0]
        require(cell * cell > 0 && (shape.nx.toDouble() * shape.nz * cell * cell).isFinite())
        for (i in dimensions.indices) {
            require((origin[i] + dimensions[i] * spacing[i]).isFinite())
            require(origin[i] + spacing[i] > origin[i])
        }
    }

    fun height(band: Int): List<Double> {
        require(band in 0 until shape.ny)
        return listOf(origin[1] + band * spacing[1], origin[1] + (band + 1) * spacing[1])
    }
}

/** Selection hash/counts are declared by the host; the Android reader checks the source indices. */
internal data class CoverageSelection(
    val pictures: Long,
    val validPixels: Long,
    val invalidPixels: Long,
    val selectedIdsSha256: String,
)

internal data class CoveragePackageMetadata(
    val source: CandidateSource,
    val grid: CoverageGrid,
    val minConfidence: Int,
    val marginMetres: Double,
    val selection: CoverageSelection,
    val rows: CoverageRowsSpec,
)

// kotlinx JsonObject retains the last occurrence of a repeated name. Check duplicate fields first
// using the platform streaming tokenizer, and bound nesting to this small fixed metadata schema.
private fun JsonReader.noDuplicateNames(depth: Int) {
    require(depth <= JSON_NESTING_LIMIT)
    when (peek()) {
        JsonToken.BEGIN_OBJECT -> {
            beginObject()
            val names = mutableSetOf<String>()
            while (hasNext()) {
                require(names.add(nextName())) { "Duplicate coverage metadata field" }
                noDuplicateNames(depth + 1)
            }
            endObject()
        }
        JsonToken.BEGIN_ARRAY -> {
            beginArray()
            while (hasNext()) noDuplicateNames(depth + 1)
            endArray()
        }
        else -> skipValue()
    }
}

private fun JsonObject.metric(name: String): Double {
    val value = getValue(name) as? JsonPrimitive ?: error("Expected metric value")
    require(!value.isString)
    return requireNotNull(value.doubleOrNull).also { require(it.isFinite()) }
}

private fun JsonObject.metricVector(name: String): List<Double> =
    getValue(name).candidateArray().map {
        val value = it as? JsonPrimitive ?: error("Expected metric coordinate")
        require(!value.isString)
        requireNotNull(value.doubleOrNull).also { n -> require(n.isFinite()) }
    }

private fun JsonObject.coverageGrid(): CoverageGrid {
    val shape = getValue("shape_xyz").candidateArray().map { it.candidateCount() }
    require(
        shape.size == COORDINATE_DIMENSIONS && shape.all { it in 1..COVERAGE_MAX_CELLS.toLong() }
    )
    return CoverageGrid(
        metricVector("origin_xyz_m"),
        metricVector("spacing_xyz_m"),
        CoverageShape(shape[0].toInt(), shape[1].toInt(), shape[2].toInt()),
    )
}

private fun JsonObject.selection(source: CandidateSource): CoverageSelection {
    val pictures = candidateInteger("pictures")
    val valid = candidateInteger("valid_pixels")
    val invalid = candidateInteger("invalid_pixels")
    require(pictures > 0 && valid <= Long.MAX_VALUE - invalid && valid + invalid >= pictures)
    val replay = getValue("depth_replay").candidateObject()
    replay.candidateFields("segment", "capture_complete", "by_kind")
    require(replay.candidateInteger("segment") == source.segment)
    require(replay.candidateBoolean("capture_complete") == source.captureComplete)
    val kinds = replay.getValue("by_kind").candidateObject()
    kinds.candidateFields("RAW")
    val counts = kinds.getValue("RAW").candidateObject()
    counts.candidateFields(
        "available",
        "selected",
        "excluded_no_pose",
        "excluded_missing_pose",
        "excluded_no_anchor",
        "excluded_nonfresh",
    )
    val available = counts.candidateInteger("available")
    require(available == source.observations.getValue("raw_depth"))
    require(counts.candidateInteger("selected") == pictures)
    var remaining = available
    for ((key, value) in counts) {
        if (key == "available") continue
        val count = value.candidateCount()
        require(count <= remaining)
        remaining -= count
    }
    require(remaining == 0L)
    return CoverageSelection(
        pictures,
        valid,
        invalid,
        candidateText("selected_ids_sha256_le_u64").candidateHash(),
    )
}

private fun JsonObject.rows(shape: CoverageShape, pictures: Long): CoverageRowsSpec {
    val rows = getValue("rows").candidateObject()
    rows.candidateFields("path", "bytes", "sha256", "count")
    require(rows.candidateText("path") == COVERAGE_ROWS)
    val count = rows.candidateInteger("count")
    require(count <= shape.capacity)
    return CoverageRowsSpec(
        shape,
        pictures,
        count.toInt(),
        CandidateDigest(rows.candidateInteger("bytes"), rows.candidateText("sha256")),
    )
}

/** Strict standalone RAW coverage metadata; not a reconstruction envelope or accepted geometry. */
internal fun parseCoveragePackageMetadata(json: String): CoveragePackageMetadata {
    JsonReader(StringReader(json)).use { reader ->
        reader.noDuplicateNames(0)
        require(reader.peek() == JsonToken.END_DOCUMENT)
    }
    val root = Json.parseToJsonElement(json).candidateObject()
    root.candidateFields(
        "schema_version",
        "format",
        "coordinates",
        "source_kind",
        "count_basis",
        "origin_xyz_m",
        "shape_xyz",
        "spacing_xyz_m",
        "min_raw_confidence",
        "endpoint_axial_margin_m",
        "pictures",
        "valid_pixels",
        "invalid_pixels",
        "source",
        "depth_replay",
        "selected_ids_sha256_le_u64",
        "rows",
    )
    require(root.candidateInteger("schema_version") == 2L)
    require(root.candidateText("format") == "raw_coverage_rows")
    require(root.candidateText("coordinates") == "observed_anchor_relative_metres")
    require(
        root.candidateText("source_kind") == "RAW" &&
            root.candidateText("count_basis") == "pictures"
    )
    val source = root.getValue("source").candidateObject().candidateSource()
    require(source.inputs == listOf("poses", "raw_depth"))
    val grid = root.coverageGrid()
    val confidence = root.candidateInteger("min_raw_confidence")
    val margin = root.metric("endpoint_axial_margin_m")
    require(confidence in 1..MAX_RAW_CONFIDENCE && margin > 0)
    val selection = root.selection(source)
    return CoveragePackageMetadata(
        source,
        grid,
        confidence.toInt(),
        margin,
        selection,
        root.rows(grid.shape, selection.pictures),
    )
}
