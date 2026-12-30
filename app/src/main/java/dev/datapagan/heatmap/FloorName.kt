package dev.datapagan.heatmap

/** "Floor" with the first number that [property] does not use yet. */
internal fun List<Floor>.freeFloorName(property: String): String {
    val used = filter { it.property == property }.map { it.name }.toSet()
    return generateSequence(1) { it + 1 }.map { "Floor $it" }.first { it !in used }
}
