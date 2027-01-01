package dev.datapagan.heatmap.capture

import androidx.lifecycle.viewModelScope
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.MAX_WALLS
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.ReconstructionModel
import dev.datapagan.heatmap.ReconstructionOrigin
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.checkFloor
import dev.datapagan.heatmap.report
import dev.datapagan.heatmap.resolveOpenings
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PROPERTY = "Reconstructed plans"
private const val PADDING = .6f
private const val SHORT_DIGEST = 12

internal fun CandidatePlanRead.FingerprintChecked.canCopy() =
    !manifest.result.comparisonOnly &&
        sourceIndex == CandidateSourceIndex.MATCHED_COMPLETE_INDEX &&
        manifest.source.captureComplete &&
        plan.walls.isNotEmpty() &&
        plan.walls.size.toLong() + plan.doors.size <= MAX_WALLS

/** Copy metric X/Z as plan X/Y, without registration, scaling, snapping or copying surveys. */
internal fun candidateFloor(
    value: CandidatePlanRead.FingerprintChecked,
    existing: List<Floor>,
): Floor {
    val manifest = value.manifest
    require(value.canCopy())
    val artifact =
        manifest.artifacts.single {
            it.kind == "wall_proposals" && it.role == "derived_plan_candidate"
        }
    val plan = value.plan
    fun CandidateXZ.point() = Pt(x.toFloat(), z.toFloat())
    fun CandidateSpan.wall(door: Boolean): Wall {
        val a = from.point()
        val b = to.point()
        require(a.x.isFinite() && a.y.isFinite() && b.x.isFinite() && b.y.isFinite() && a != b)
        return Wall(a, b, door = door, estimated = true)
    }
    val raw = plan.walls.map { it.wall(false) } + plan.doors.map { it.wall(true) }
    val points = raw.flatMap { listOf(it.a, it.b) }
    val origin = Pt(points.minOf { it.x } - PADDING, points.minOf { it.y } - PADDING)
    val width = points.maxOf { it.x } - origin.x + PADDING
    val height = points.maxOf { it.y } - origin.y + PADDING
    val base =
        (if (manifest.result.status == "complete") "Estimate" else "Partial estimate") +
            " s" +
            manifest.source.segment +
            " " +
            artifact.digest.sha256.take(SHORT_DIGEST)
    val names = existing.filter { it.property == PROPERTY }.map { it.name }.toSet()
    val name =
        generateSequence(1) { it + 1 }
            .map { if (it == 1) base else "$base ($it)" }
            .first { it !in names }
    val floor =
        Floor(
            property = PROPERTY,
            name = name,
            width = width,
            height = height,
            walls = raw,
            origin = origin,
            reconstructionOrigin =
                ReconstructionOrigin(
                    manifest.result.engine,
                    manifest.result.version,
                    manifest.source.segment,
                    manifest.result.status,
                    manifest.result.poseBasis,
                    artifact.evidence,
                    artifact.digest.sha256,
                    artifact.models.map { ReconstructionModel(it.name, it.weightsSha256) },
                    manifest.result.coordinateFrame,
                ),
        )
    checkFloor(floor)
    val resolved = floor.copy(walls = raw.resolveOpenings(MAX_WALLS))
    require(resolved.walls.any { !it.door })
    checkFloor(resolved)
    return resolved
}

/** Main-thread reservation prevents delete/export while the exact local recording is rechecked. */
@Suppress("TooGenericExceptionCaught")
internal fun Maps.saveCandidateCopy(source: File, value: CandidatePlanRead.FingerprintChecked) {
    val ready =
        candidateSavingRun.value == null && comparisonRun.value == null && floors.value != null
    if (!ready || !source.isDirectory || inUse(source)) {
        viewModelScope.launch { report("Recording or floor store is not available for saving.") }
        return
    }
    candidateSavingRun.value = source.name
    candidateSaveJob = viewModelScope.launch {
        var saved: Floor? = null
        var outcome = "Could not save an editable floor. Nothing was changed."
        try {
            val before = checkNotNull(floors.value)
            val floor =
                withContext(Dispatchers.IO) {
                    val expected = value.manifest.source
                    checkCandidateSourceFingerprints(expected, source, expected.segment) {
                        ensureActive()
                    }
                    checkCandidateCoordinateFrame(source, value.manifest) { ensureActive() }
                    checkCandidateSourceFileSet(source, expected)
                    candidateFloor(value, before)
                }
            ensureActive()
            // The chosen recording is app-private; other recording actions are reserved above.
            check(source.isDirectory && !inUse(source, includeCandidateSave = false))
            withContext(NonCancellable) {
                insert(floor)
                saved = floor
            }
        } catch (_: CancellationException) {
            outcome = "Save cancelled. Nothing was changed."
        } catch (_: Exception) {
            // The database insert is transactional; no other floor or source is written.
        } finally {
            withContext(NonCancellable) {
                candidateSavingRun.value = null
                saved?.let {
                    outcome =
                        "Saved ${it.name} in Reconstructed plans. No Wi-Fi readings were copied."
                }
                report(outcome)
            }
        }
    }
}

internal fun recordingBusy(
    id: String,
    active: Set<String>,
    removing: Set<String>,
    saving: String?,
    comparing: String? = null,
) =
    when {
        id in active -> "Still being recorded or saved"
        id == comparing -> "Comparing recorded depth…"
        id == saving -> "Checking plan before saving…"
        id in removing -> "Deleting…"
        else -> null
    }
