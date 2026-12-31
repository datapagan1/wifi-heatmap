package dev.datapagan.heatmap.capture

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Preview plan JSON is metadata. Raw/derived binary recording sizes remain streamed and uncapped.
internal const val MAX_PLAN_METADATA_BYTES = 16 shl 20

/**
 * A fingerprint-checked snapshot is not an accuracy or registration check. A separate explicit copy
 * action rechecks the recording before creating an estimated floor.
 */
internal sealed interface CandidatePlanRead {
    data class FingerprintChecked(
        val manifest: CandidateManifest,
        val plan: CandidatePlan,
        val sourceIndex: CandidateSourceIndex,
    ) : CandidatePlanRead

    data object NoMetricPlan : CandidatePlanRead

    data object Invalid : CandidatePlanRead
}

private fun checkedLocalPlan(
    source: File,
    packageRoot: File,
    expectedSegment: Long,
    checkpoint: () -> Unit,
): CandidatePlanRead {
    val manifest = readFingerprintCheckedCandidate(source, packageRoot, expectedSegment, checkpoint)
    val artifact =
        manifest.artifacts.singleOrNull { it.kind == "wall_proposals" }
            ?: return CandidatePlanRead.NoMetricPlan
    val plan =
        parseCandidatePlan(
            readFingerprintedText(
                packageRoot,
                artifact.path,
                artifact.digest,
                MAX_PLAN_METADATA_BYTES,
                checkpoint,
            ),
            manifest,
            artifact,
        )
    val index = validateCandidateSourceIndex(source, manifest.source, checkpoint)
    return CandidatePlanRead.FingerprintChecked(manifest, plan, index)
}

/**
 * A local parse failure has one safe outcome. Cancellation and interruption are not invalid files.
 */
internal fun readCandidatePlan(
    source: File,
    packageRoot: File,
    expectedSegment: Long,
    checkpoint: () -> Unit = {},
): CandidatePlanRead = candidatePlanRead {
    checkedLocalPlan(source, packageRoot, expectedSegment, checkpoint)
}

internal inline fun candidatePlanRead(read: () -> CandidatePlanRead): CandidatePlanRead =
    try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (interrupted: InterruptedIOException) {
        throw interrupted
    } catch (_: IOException) {
        CandidatePlanRead.Invalid
    } catch (_: IllegalArgumentException) {
        CandidatePlanRead.Invalid
    } catch (_: IllegalStateException) {
        CandidatePlanRead.Invalid
    } catch (_: NoSuchElementException) {
        CandidatePlanRead.Invalid
    } catch (_: SecurityException) {
        CandidatePlanRead.Invalid
    }

// A document provider can throw unexpected exceptions. At the optional screen
// boundary, surface an unavailable candidate without swallowing cancellation.
@Suppress("TooGenericExceptionCaught")
internal suspend fun previewCandidateRead(read: () -> CandidatePlanRead): CandidatePlanRead =
    try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        CandidatePlanRead.Invalid
    }
