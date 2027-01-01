package dev.datapagan.heatmap.backup

import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.viewModelScope
import dev.datapagan.heatmap.BACKUP_VERSION
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.LEGACY_BACKUP_VERSION
import dev.datapagan.heatmap.MANIFEST_ENTRY
import dev.datapagan.heatmap.MAX_BACKUP_BYTES
import dev.datapagan.heatmap.MAX_BACKUP_ENTRIES
import dev.datapagan.heatmap.MAX_SEALED_BYTES
import dev.datapagan.heatmap.Manifest
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.PLAN_ENTRY
import dev.datapagan.heatmap.PROVENANCE_BACKUP_VERSION
import dev.datapagan.heatmap.Rejected
import dev.datapagan.heatmap.accept
import dev.datapagan.heatmap.cloud
import dev.datapagan.heatmap.forBackup
import dev.datapagan.heatmap.geometryEntry
import dev.datapagan.heatmap.image
import dev.datapagan.heatmap.inMemory
import dev.datapagan.heatmap.isSealed
import dev.datapagan.heatmap.limit
import dev.datapagan.heatmap.readAtMost
import dev.datapagan.heatmap.readEntries
import dev.datapagan.heatmap.report
import dev.datapagan.heatmap.seal
import dev.datapagan.heatmap.validate
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

// Neutral: no property or floor name, which the file's location would otherwise show.
internal fun backupName(date: LocalDate = LocalDate.now()) = "wifi-heatmap backup $date.whbackup"

private fun Maps.zipOf(floor: Floor): ByteArray {
    accept(floor.walkDraft == null, "Keep or discard the interrupted walk first.")
    val clean = floor.forBackup()
    val entries = mutableMapOf<String, ByteArray>()
    var total = 0L
    // Checks each size before reading, so that a large floor is refused without loading all of it.
    fun add(name: String, size: Long, read: () -> ByteArray) {
        total += size
        accept(
            size <= limit(name) && total <= MAX_BACKUP_BYTES && entries.size < MAX_BACKUP_ENTRIES,
            "This floor is too large to back up.",
        )
        entries[name] = read()
    }
    fun add(name: String, file: File) = add(name, file.length(), file::readBytes)
    val version =
        when {
            clean.reconstructionOrigin == null -> LEGACY_BACKUP_VERSION
            clean.reconstructionOrigin.coordinateFrame == null -> PROVENANCE_BACKUP_VERSION
            else -> BACKUP_VERSION
        }
    val manifest = Json.encodeToString(Manifest(version, clean)).encodeToByteArray()
    add(MANIFEST_ENTRY, manifest.size.toLong()) { manifest }
    if (clean.image) add(PLAN_ENTRY, image(clean))
    clean.surveys.forEachIndexed { i, s -> if (s.geometry) add(geometryEntry(i), cloud(s)) }
    validate(entries)
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        // Each entry is released once written, to hold fewer copies of a large floor.
        entries.keys.toList().forEach { name ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(entries.remove(name)!!)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

// The first free name, so a restored floor can be told apart from the one already here.
private fun freeName(floor: Floor, floors: List<Floor>): String {
    val used = floors.filter { it.property == floor.property }.map { it.name }.toSet()
    return (sequenceOf(floor.name, "${floor.name} (restored)") +
            generateSequence(2) { it + 1 }.map { "${floor.name} (restored $it)" })
        .first { it !in used }
}

// Always adds a new floor. Files are written first and the record last; unless the record is
// stored, the files made here are removed.
private suspend fun Maps.addBackup(entries: Map<String, ByteArray>, source: Floor): String {
    val floor =
        source.copy(
            id = UUID.randomUUID().toString(),
            name = freeName(source, floors.value.orEmpty()),
            surveys = source.surveys.map { it.copy(id = UUID.randomUUID().toString()) },
        )
    val created = mutableListOf<File>()
    var stored = false
    try {
        fun write(name: String, file: File) {
            check(file.createNewFile())
            created += file
            file.writeBytes(entries.getValue(name))
        }
        if (floor.image) write(PLAN_ENTRY, image(floor))
        floor.surveys.forEachIndexed { i, s ->
            if (s.geometry) write(geometryEntry(i), cloud(s))
        }
        currentCoroutineContext().ensureActive()
        // Once started, the database write must report its real outcome.
        withContext(NonCancellable) {
            insert(floor)
            stored = true
        }
    } finally {
        if (!stored) created.forEach { it.delete() }
    }
    return "Restored ${floor.name}."
}

// A chosen backup that needs its passphrase, and why the last try failed.
internal data class Locked(val uri: Uri, val error: String? = null)

// The entries of the file, or null if it is encrypted and no passphrase was given.
private fun Maps.read(uri: Uri, passphrase: String?): Map<String, ByteArray>? =
    app.contentResolver.openInputStream(uri)!!.buffered().use { input ->
        val start = ByteArray(Long.SIZE_BYTES)
        input.mark(start.size)
        var n = 0
        while (n < start.size) {
            val more = input.read(start, n, start.size - n)
            if (more < 0) break
            n += more
        }
        input.reset()
        when {
            // Once a passphrase was asked for, only an encrypted file will do: the file may have
            // been replaced since, and unlocking checks what is read now.
            passphrase != null -> {
                val file = input.readAtMost(MAX_SEALED_BYTES, keep = true).second
                readEntries(unlock(file, passphrase).inputStream())
            }
            isSealed(start) -> null
            else -> readEntries(input) // A backup from before encryption.
        }
    }

// One backup or restore at a time, in viewModelScope so that it outlives the activity.
private fun Maps.archive(work: suspend () -> String?) =
    if (!archiving.compareAndSet(expect = false, update = true)) null
    else
        viewModelScope.launch {
            val outcome =
                try {
                    withContext(Dispatchers.IO) { work() }
                } finally {
                    archiving.value = false
                }
            outcome?.let { report(it) }
        }

// Removes a file that holds no backup. With [onlyIfEmpty], one with older contents is kept.
private fun Maps.discard(uri: Uri, onlyIfEmpty: Boolean) = runCatching {
    val resolver = app.contentResolver
    (!onlyIfEmpty || resolver.openInputStream(uri)!!.use { it.read() } < 0) &&
        DocumentsContract.deleteDocument(resolver, uri)
}
    .getOrDefault(false)

// The picker makes the file before there is anything to put in it.
internal fun Maps.abandonBackup(uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) { discard(uri, onlyIfEmpty = true) }
}

internal fun Maps.backup(uri: Uri, floor: Floor, passphrase: String) = archive {
    var writing = false
    runCatching {
        inMemory {
            // Sealed in full first, so that a failure until here leaves the file as it was.
            val sealed = seal(zipOf(floor), passphrase.toCharArray())
            app.contentResolver.openOutputStream(uri, "wt")!!.use {
                writing = true
                it.write(sealed)
            }
        }
        "Backup saved."
    }
        .getOrElse {
            val removed = discard(uri, onlyIfEmpty = !writing)
            if (it is CancellationException) throw it
            listOfNotNull(
                    "Could not save the backup.",
                    (it as? Rejected)?.message,
                    if (writing && !removed) "The file may be incomplete; delete it."
                    else "No backup was saved.".takeIf { _ -> it !is Rejected },
                )
                .joinToString(" ")
        }
}

internal fun Maps.restore(uri: Uri, passphrase: String? = null) = archive {
    var failure = "This is not a valid floor backup."
    locked.update { it?.copy(error = null) }
    runCatching {
        inMemory {
            val entries = read(uri, passphrase)
            if (entries == null) {
                locked.value = Locked(uri)
                null
            } else {
                val floor = validate(entries)
                failure = "Check free storage, then try again."
                addBackup(entries, floor).also { locked.value = null }
            }
        }
    }
        // Also any other error from a hostile file.
        .getOrElse {
            if (it is CancellationException) throw it
            val reason = if (it is Rejected) it.message else failure
            val outcome = "Could not restore. $reason Nothing was added."
            // With a passphrase, the page stays open for another try and shows why.
            if (passphrase != null) locked.value = Locked(uri, outcome)
            outcome.takeIf { passphrase == null }
        }
}
