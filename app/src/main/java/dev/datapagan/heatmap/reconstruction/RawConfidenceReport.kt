package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.deriveCompleteCandidateSource
import java.io.File
import java.util.Locale

private const val PERCENT = 100.0

/**
 * Numeric evidence only, not a reconstruction or a proof that raw confidence is correctly paired.
 */
internal data class RawConfidenceReport(
    val counts: RawConfidenceReplayCounts,
    val same: ConfidenceCount,
    val matched: ConfidenceCount,
    val previous: ConfidenceCount,
) {
    fun text(): String = buildString {
        appendLine("Raw depth confidence diagnostic")
        appendLine(
            "Distinct raw images: ${counts.distinct} · old/nonfresh skipped: ${counts.nonfresh}"
        )
        appendLine("All same-image pairs: ${same.text()}")
        appendLine("Matched same-image pairs: ${matched.text()}")
        appendLine("Previous-image confidence control: ${previous.text()}")
        appendLine()
        appendLine(
            "Compare only the matched same-image and previous-image counts, which use the same empty pixels. " +
                "A low same-image share is necessary, not proof of correct pairing."
        )
        append(
            "Few empty pixels or similar shares are inconclusive. No raw reconstruction is enabled. " +
                "No images or coordinates are included."
        )
    }

    private fun ConfidenceCount.text(): String {
        val rate =
            if (empty == 0L) "no empty depth pixels"
            else String.format(Locale.ROOT, "%.2f%%", confident * PERCENT / empty)
        return "Pairs: ${pairs} · ${confident}/${empty} empty pixels with confidence ($rate)"
    }
}

internal fun rawConfidenceReport(
    root: File,
    segment: Long,
    maxWorkingBytes: Long,
    checkpoint: () -> Unit,
): RawConfidenceReport {
    val source =
        deriveCompleteCandidateSource(root, segment, listOf("poses", "raw_depth"), checkpoint)
    val diagnostic = ConfidenceCheck()
    val counts = streamRawConfidence(root, source, maxWorkingBytes, checkpoint, diagnostic::add)
    return RawConfidenceReport(counts, diagnostic.same, diagnostic.matched, diagnostic.previous)
}
