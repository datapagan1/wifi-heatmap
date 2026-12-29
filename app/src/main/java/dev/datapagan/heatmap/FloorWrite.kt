package dev.datapagan.heatmap

/**
 * An immutable full-floor snapshot with a per-attempt identity. More recent snapshots supersede
 * earlier ones without retrying individual edit/sample operations.
 */
internal data class FloorWrite(
    val floor: Floor,
    val failed: Boolean = false,
    val retrying: Boolean = false,
    val token: Any = Any(),
)

/**
 * Applies the result of [write]: success removes the entry, failure marks it failed. A result for a
 * superseded snapshot changes nothing.
 */
internal fun completeFloorWrite(
    writes: Map<String, FloorWrite>,
    write: FloorWrite,
    saved: Boolean,
): Map<String, FloorWrite> {
    val id = write.floor.id
    return when {
        writes[id]?.token !== write.token -> writes
        saved -> writes - id
        else -> writes + (id to write.copy(failed = true, retrying = false))
    }
}
