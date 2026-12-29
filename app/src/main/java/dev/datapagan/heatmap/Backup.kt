package dev.datapagan.heatmap

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private const val MAX_FILE_NAME = 80

// Only a suggestion for the file picker, so that backups of several floors can be told apart.
internal fun Floor.backupName() =
    "$property $name".replace(Regex("""[^\p{L}\p{N} _-]"""), "_").take(MAX_FILE_NAME) +
        " backup.zip"

private fun Maps.writeBackup(uri: Uri, floor: Floor) {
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
    val manifest = Json.encodeToString(Manifest(BACKUP_VERSION, clean)).encodeToByteArray()
    add(MANIFEST_ENTRY, manifest.size.toLong()) { manifest }
    if (clean.image) add(PLAN_ENTRY, image(clean))
    clean.surveys.forEachIndexed { i, s -> if (s.geometry) add(geometryEntry(i), cloud(s)) }
    validate(entries)
    ZipOutputStream(app.contentResolver.openOutputStream(uri, "wt")!!.buffered()).use { zip ->
        entries.forEach { (name, bytes) ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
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
            walls = source.walls.resolveOpenings(), // as a reload would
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

// One backup or restore at a time, in viewModelScope so that it outlives the activity.
private fun Maps.archive(work: suspend () -> String) =
    if (!archiving.compareAndSet(expect = false, update = true)) null
    else
        viewModelScope.launch {
            val outcome =
                try {
                    withContext(Dispatchers.IO) { work() }
                } finally {
                    archiving.value = false
                }
            report(outcome)
        }

internal fun Maps.backup(uri: Uri, floor: Floor) = archive {
    runCatching {
        writeBackup(uri, floor)
        "Backup saved."
    }
        .getOrElse {
            if (it is CancellationException) throw it
            if (it is Rejected) "Could not save the backup. ${it.message}"
            else "Could not save the backup. The file may be incomplete."
        }
}

internal fun Maps.restore(uri: Uri) = archive {
    var failure = "This is not a valid floor backup."
    runCatching {
        val entries = app.contentResolver.openInputStream(uri)!!.use(::readEntries)
        val floor = validate(entries)
        failure = "Check free storage, then try again."
        addBackup(entries, floor)
    }
        // Also an OutOfMemoryError from a hostile file.
        .getOrElse {
            if (it is CancellationException) throw it
            "Could not restore. ${if (it is Rejected) it.message else failure} Nothing was added."
        }
}

@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
@Composable
internal fun BackupButton(vm: Maps, floor: Floor) {
    var asking by rememberSaveable { mutableStateOf(false) }
    val busy by vm.archiving.collectAsStateWithLifecycle()
    val pick =
        rememberLauncherForActivityResult(CreateDocument("application/zip")) { uri ->
            if (uri != null) vm.backup(uri, floor)
        }
    FilledTonalButton({ asking = true }, enabled = !busy) {
        Text(if (busy) "Working…" else "Back up floor")
    }
    if (asking)
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Back up this floor?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "The file is not encrypted. It contains your home layout and readings. " +
                            "Anyone who has the file can read them."
                    )
                    Text(
                        "Network names, access point IDs, test destinations and settings are " +
                            "left out."
                    )
                }
            },
            confirmButton = {
                TextButton({
                    asking = false
                    pick.launch(floor.backupName())
                }) {
                    Text("Choose location")
                }
            },
            dismissButton = { TextButton({ asking = false }) { Text("Cancel") } },
        )
}

@Suppress("FunctionNaming")
@Composable
internal fun RestoreButton(vm: Maps) {
    val busy by vm.archiving.collectAsStateWithLifecycle()
    val pick =
        rememberLauncherForActivityResult(OpenDocument()) { uri ->
            if (uri != null) vm.restore(uri)
        }
    // Providers disagree on the type of a ZIP file; the contents are checked instead.
    OutlinedButton({ pick.launch(arrayOf("*/*")) }, enabled = !busy) {
        Text(if (busy) "Working…" else "Restore floor from backup")
    }
}
