package dev.datapagan.heatmap.capture

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

private val Sha256 = Regex("[0-9a-f]{64}")

internal fun JsonElement.candidateObject() = this as? JsonObject ?: error("Expected object")

internal fun JsonElement.candidateArray() = this as? JsonArray ?: error("Expected array")

internal fun JsonElement.candidateString(): String {
    val value = this as? JsonPrimitive ?: error("Expected string")
    require(value.isString) { "Expected string" }
    return value.content.also { require(it.isNotBlank()) { "Empty string" } }
}

internal fun JsonElement.candidateCount(): Long {
    val value = this as? JsonPrimitive ?: error("Expected integer")
    require(!value.isString) { "Expected integer" }
    return requireNotNull(value.longOrNull).also { require(it >= 0) }
}

internal fun JsonElement.candidateBoolean(): Boolean {
    val value = this as? JsonPrimitive ?: error("Expected boolean")
    require(!value.isString) { "Expected boolean" }
    return requireNotNull(value.booleanOrNull)
}

internal fun JsonObject.candidateFields(vararg names: String) {
    require(keys == names.toSet()) { "Unexpected or missing manifest fields" }
}

internal fun JsonObject.candidateText(name: String) = getValue(name).candidateString()

internal fun JsonObject.candidateInteger(name: String) = getValue(name).candidateCount()

internal fun JsonObject.candidateBoolean(name: String) = getValue(name).candidateBoolean()

internal fun String.candidateHash() = also { require(Sha256.matches(it)) { "Invalid SHA-256" } }
