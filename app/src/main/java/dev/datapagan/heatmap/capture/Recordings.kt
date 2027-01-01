package dev.datapagan.heatmap.capture

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

private const val MAX_METADATA_BYTES = 16_384 // The host reader's bound.
private const val COPY_BUFFER = 65_536
private const val NS_PER_MS = 1_000_000

internal enum class RunState {
    COMPLETE,
    STORAGE_FULL,
    INCOMPLETE,
    DAMAGED,
}

/** A run on disk. Times are null when its metadata cannot say. */
internal data class SavedRecording(
    val directory: File,
    val startedMs: Long?,
    val durationMs: Long?,
    val bytes: Long,
    val state: RunState,
)

private fun File.metadata(): JsonObject? = runCatching {
    require(length() <= MAX_METADATA_BYTES)
    Json.parseToJsonElement(readText()).jsonObject
}
    .getOrNull()

private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

/** Reads only the manifest and completion marker, never the streams. */
internal fun readRecording(directory: File): SavedRecording {
    val manifest = File(directory, "manifest.json").metadata()
    val started = manifest?.long("start_wall_ms")
    val start = manifest?.long("start_elapsed_ns")
    val marker = File(directory, "complete.json")
    val done = marker.metadata()
    val end = done?.long("end_elapsed_ns")
    val state =
        when {
            started == null || start == null -> RunState.DAMAGED
            !marker.exists() -> RunState.INCOMPLETE
            end == null -> RunState.DAMAGED
            done.text("reason") == CaptureEnd.STORAGE_FULL.name -> RunState.STORAGE_FULL
            done.text("reason") == CaptureEnd.STOPPED.name -> RunState.COMPLETE
            else -> RunState.DAMAGED
        }
    return SavedRecording(
        directory,
        started,
        if (start != null && end != null) (end - start) / NS_PER_MS else null,
        directory.listFiles()?.sumOf { it.length() } ?: 0,
        state,
    )
}

/** Every run under [root], newest first. */
internal fun listRecordings(root: File) =
    root
        .listFiles()
        .orEmpty()
        .filter { it.isDirectory }
        .map(::readRecording)
        .sortedByDescending { it.startedMs ?: it.directory.lastModified() }

/**
 * Streams the run's files into a ZIP on [out], which this closes. [copied] gets the number of
 * source bytes so far after every block, and may throw to stop.
 */
internal fun zipRecording(directory: File, out: OutputStream, copied: (Long) -> Unit) {
    ZipOutputStream(out.buffered()).use { zip ->
        // Depth data is large; favour speed over size.
        zip.setLevel(Deflater.BEST_SPEED)
        val buffer = ByteArray(COPY_BUFFER)
        var total = 0L
        fun write(length: Int) {
            zip.write(buffer, 0, length)
            total += length
            copied(total)
        }
        val files = directory.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
        if (files.isEmpty()) throw IOException("Recording is not readable")
        for (file in files) {
            zip.putNextEntry(ZipEntry("${directory.name}/${file.name}"))
            file.inputStream().use { input ->
                generateSequence { input.read(buffer).takeIf { it >= 0 } }.forEach(::write)
            }
            zip.closeEntry()
        }
    }
}

/** Derived packages live outside the capture directory, and are deleted with that source. */
internal fun comparisonDirectory(privateRoot: File, run: File): File {
    val root = File(privateRoot, "reconstruction-candidates")
    val directory = File(root, run.name)
    require(directory.canonicalFile == File(root.canonicalFile, run.name))
    return directory
}
