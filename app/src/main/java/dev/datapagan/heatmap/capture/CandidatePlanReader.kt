package dev.datapagan.heatmap.capture

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

// Preview plan JSON is metadata. Raw/derived binary recording sizes remain streamed and uncapped.
private const val MAX_PLAN_METADATA_BYTES = 16 shl 20
private const val PLAN_BYTE_MASK = 0xff
private const val PLAN_READ_BUFFER = 65_536

/**
 * No result here is authorized for acceptance; selected-source stream validation remains separate.
 */
internal sealed interface CandidatePlanRead {
    data class FingerprintChecked(
        val manifest: CandidateManifest,
        val plan: CandidatePlan,
    ) : CandidatePlanRead

    data object NoMetricPlan : CandidatePlanRead

    data object Invalid : CandidatePlanRead
}

private fun readPlanText(root: File, artifact: CandidateArtifact, checkpoint: () -> Unit): String {
    val expected = artifact.digest
    require(expected.bytes in 1..MAX_PLAN_METADATA_BYTES.toLong()) { "Plan metadata exceeds bound" }
    val file = resolveCandidateFile(root, artifact.path)
    // The fingerprint was checked by the package validator; retain and verify the exact bytes
    // parsed now rather than trusting a subsequent read from a mutable path.
    require(
        java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    )
    val content = ByteArray(expected.bytes.toInt())
    file.inputStream().use { input ->
        var offset = 0
        while (offset < content.size) {
            checkpoint()
            val n = input.read(content, offset, minOf(PLAN_READ_BUFFER, content.size - offset))
            require(n > 0) { "Plan changed during read" }
            offset += n
        }
        require(input.read() == -1) { "Plan changed during read" }
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(content)
    val hash = digest.joinToString("") { "%02x".format(it.toInt() and PLAN_BYTE_MASK) }
    require(hash == expected.sha256) { "Plan changed during read" }
    return content.decodeToString(throwOnInvalidSequence = true)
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
        parseCandidatePlan(readPlanText(packageRoot, artifact, checkpoint), manifest, artifact)
    return CandidatePlanRead.FingerprintChecked(manifest, plan)
}

/**
 * A local parse failure has one safe outcome. Cancellation and interruption are not invalid files.
 */
internal fun readCandidatePlan(
    source: File,
    packageRoot: File,
    expectedSegment: Long,
    checkpoint: () -> Unit = {},
): CandidatePlanRead =
    try {
        checkedLocalPlan(source, packageRoot, expectedSegment, checkpoint)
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
