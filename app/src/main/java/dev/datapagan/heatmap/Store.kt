package dev.datapagan.heatmap

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.datapagan.heatmap.backup.Locked
import dev.datapagan.heatmap.capture.RecordingExport
import java.io.File
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@HiltAndroidApp class HeatApp : Application()

/**
 * One piece of a floor's JSON. Parts keep individual cursor rows below the Android CursorWindow
 * size for long walks.
 *
 * @property position index of the piece, from 0 without gaps.
 */
@Entity(primaryKeys = ["floorId", "position"])
data class Part(val floorId: String, val position: Int, val payload: String)

internal fun decodeFloor(parts: List<Part>): Floor {
    // With a part missing, the rest can still parse as a different, valid floor.
    require(parts.withIndex().all { (i, part) -> part.position == i })
    val floor = Json.decodeFromString<Floor>(parts.joinToString("") { it.payload })
    // Empty surveys would crash Home; a mismatched id could overwrite another record.
    require(floor.surveys.isNotEmpty() && floor.id == parts[0].floorId)
    require(floor.reconstructionOrigin?.valid() != false)
    return floor.copy(walls = floor.walls.resolveOpenings())
}

/** Database access to floors, each stored as ordered [Part] rows. */
@Dao
abstract class Plans {
    @Query("SELECT * FROM Part ORDER BY floorId,position") abstract suspend fun all(): List<Part>

    @Query("DELETE FROM Part WHERE floorId = :id") abstract suspend fun delete(id: String)

    @Insert abstract suspend fun put(data: List<Part>)

    /** The readable floors, and how many records could not be read. */
    suspend fun floors(): Pair<List<Floor>, Int> {
        val records = all().groupBy { it.floorId }.values
        val floors = records.mapNotNull {
            try {
                decodeFloor(it)
            } catch (_: Exception) {
                null
            }
        }
        return floors to records.size - floors.size
    }

    /** Replaces all parts of floor [id] in one transaction. */
    @Transaction
    open suspend fun replace(id: String, parts: List<Part>) {
        delete(id)
        put(parts)
    }
}

/** Room database of floors, kept in app-private storage. A damaged file is not deleted. */
@Database(entities = [Part::class], version = 1, exportSchema = false)
abstract class MapsDb : RoomDatabase() {
    abstract fun plans(): Plans
}

// AndroidX's default onCorruption deletes the file, and Room then starts empty.
private class KeepDamaged(private val room: SupportSQLiteOpenHelper.Callback) :
    SupportSQLiteOpenHelper.Callback(room.version) {
    override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)

    override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        room.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        room.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)

    override fun onCorruption(db: SupportSQLiteDatabase) = Unit
}

private val keepDamagedFactory = SupportSQLiteOpenHelper.Factory {
    FrameworkSQLiteOpenHelperFactory()
        .create(
            SupportSQLiteOpenHelper.Configuration(
                it.context,
                it.name,
                KeepDamaged(it.callback),
                it.useNoBackupDirectory,
                allowDataLossOnRecovery = false,
            )
        )
}

// The highest number is in use. Starting fresh adds the next file and never touches older ones.
private fun databaseFile(app: Context, next: Int = 0): File {
    val first = app.getDatabasePath("homes.db")
    val dir = first.parentFile!!
    // A failed listing must not silently bring back an older file.
    val files = dir.listFiles() ?: if (dir.exists()) throw IOException() else emptyArray()
    val name = Regex("""homes-(\d+)\.db""")
    val used =
        files
            .filter { it.isFile }
            .mapNotNull { name.matchEntire(it.name)?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: 1
    val number = used + next
    return if (number == 1) first else File(dir, "homes-$number.db")
}

/**
 * Settings, stored as JSON in the DataStore `options`.
 *
 * @property feet show and enter lengths in feet. Stored lengths stay in metres.
 * @property radius heatmap interpolation radius in metres.
 * @property host ping target; blank means the IPv4 default gateway.
 * @property server ndt7 speed test host; empty means M-Lab chooses one.
 * @property identifiers store BSSID and probe targets with samples.
 * @property probe run ping probes.
 * @property cap data limit of a speed test in MB, per direction.
 * @property lightWalk walk with as little work beside tracking as possible, to compare tracking.
 * @property recordingOff data recording sources switched off, by manifest name.
 */
@Serializable
data class Prefs(
    val theme: String = "System",
    val feet: Boolean = false,
    val radius: Float = 3f,
    val host: String = "",
    val server: String = "",
    val identifiers: Boolean = false,
    val dynamic: Boolean = true,
    val probe: Boolean = true,
    val cap: Int = 50,
    val lightWalk: Boolean = false,
    val recordingOff: Set<String> = emptySet(),
) {
    val unit
        get() = if (feet) "ft" else "m"

    /** Multiply metres by this to get [unit]. */
    val conversion
        get() = if (feet) 3.28084f else 1f

    fun distance(meters: Float) = "%.2f %s".format(meters * conversion, unit)
}

/** The private plan PNG of [f]. The file may not exist. */
internal fun Maps.image(f: Floor) = File(app.filesDir, "${f.id}.png")

/** The private binary XYZ depth file of [s]. The file may not exist. */
internal fun Maps.cloud(s: Survey) = File(app.filesDir, "${s.id}.xyz")

// What a delete leaves of the floor, or null for nothing. A floor always keeps one survey.
private fun Floor.without(removal: Removal) =
    removal.survey?.let { gone ->
        copy(surveys = surveys.filterNot { it.id == gone.id }.ifEmpty { listOf(Survey()) })
    }

private fun Maps.doomed(floor: Floor, removal: Removal): List<File> {
    val surveys =
        removal.survey?.let(::listOf) ?: (floor.surveys + listOfNotNull(floor.walkDraft?.survey))
    return surveys.map(::cloud) + listOfNotNull(image(floor).takeIf { removal.survey == null })
}

private fun Maps.used(floors: List<Floor>) =
    floors
        .flatMap { f -> (f.surveys + listOfNotNull(f.walkDraft?.survey)).map(::cloud) + image(f) }
        .toSet()

// Beside a file that is about to be deleted, so an interrupted delete can be finished later.
private fun marker(file: File) = File("${file.path}.deleted")

// Run only after the database change. The marker stays for as long as an unused file does.
private fun finishDelete(file: File, used: Set<File>) = runCatching {
    val done = file in used || file.delete() || !file.exists()
    if (done) marker(file).delete()
    done
}
    .getOrDefault(false)

// Returns what to tell the user, if anything.
// After a fresh start, the older database cannot refer to these files: floors and surveys get new
// random ids. Restore gives new ids too.
private fun Maps.finishDeletion(doomed: List<File>, stored: Pair<List<Floor>, Int>?): String? {
    val (saved, skipped) = stored ?: (null to 0)
    val failure =
        "Deleted, but some files could not be removed." +
            if (cleansAtStart && skipped == 0) " The app will try again when it next starts."
            else ""
    // Without the saved records no file is known to be unused. The markers stay.
    if (saved == null) return failure.takeIf { doomed.isNotEmpty() }
    // floors also holds changes that are not saved yet.
    val used = used(saved + floors.value.orEmpty())
    // An unreadable floor may refer to any depth scan. Its marker leaves it for a later launch.
    val kept =
        if (skipped == 0) emptySet()
        else doomed.filter { it.extension == "xyz" && it !in used }.toSet()
    return when {
        !(doomed - kept).map { finishDelete(it, used) }.all { it } -> failure
        kept.isNotEmpty() ->
            "Deleted. Depth scans were kept because an unreadable floor may still need them."
        else -> null
    }
}

private val Context.settings by preferencesDataStore("options")
private val key = stringPreferencesKey("prefs")

// Upgrades must retain other preferences when a setting is retired.
internal val prefsJson = Json { ignoreUnknownKeys = true }

/** What to delete. A null survey means the whole floor. */
internal class Removal(val survey: Survey?)

/**
 * Owns the saved floors. Loading and queued writes run on `Dispatchers.IO`, one write at a time in
 * request order.
 *
 * @property floors null until the database has loaded. [save] shows a change here before it is
 *   durable.
 * @property error message to show to the user, or null.
 * @property unreadable number of stored floors that could not be read.
 * @property loadFailed the database could not be opened; loading waits for a retry.
 * @property walkSaving a walk result or a deletion is being written.
 */
@HiltViewModel
class Maps @Inject constructor(val app: Application) : ViewModel() {
    private lateinit var db: MapsDb
    internal var cleansAtStart = false
        private set

    private data class SaveRequest(
        val floor: Floor,
        val result: CompletableDeferred<Boolean>? = null,
        val write: FloorWrite? = null,
        val removal: Removal? = null,
    )

    private val pending = Channel<SaveRequest>(Channel.UNLIMITED)
    val floors = MutableStateFlow<List<Floor>?>(null)
    val error = MutableStateFlow<String?>(null)
    val unreadable = MutableStateFlow(0)
    val loadFailed = MutableStateFlow(false)
    /**
     * true: leave the saved file as it is and start with an empty list. false: try to load again.
     */
    internal val retries = Channel<Boolean>(Channel.CONFLATED)
    private val _writes = MutableStateFlow<Map<String, FloorWrite>>(emptyMap())
    internal val writes = _writes.asStateFlow()
    private val _walkSaving = MutableStateFlow(false)
    val walkSaving = _walkSaving.asStateFlow()
    /** A backup or restore is running. */
    internal val archiving = MutableStateFlow(false)
    /** A restore waiting for its passphrase. In memory only. */
    internal val locked = MutableStateFlow<Locked?>(null)
    /** How the last data recording ended, until the user dismisses it. */
    internal val recordingNotice = MutableStateFlow<String?>(null)
    internal val recordingExport = MutableStateFlow<RecordingExport?>(null)
    internal var recordingExportJob: Job? = null
    internal val candidateSavingRun = MutableStateFlow<String?>(null)
    internal val comparisonRun = MutableStateFlow<String?>(null)
    internal var candidateSaveJob: Job? = null
    internal val recordingDeletions = MutableStateFlow(emptySet<String>())
    val prefs =
        app.settings.data
            .map {
                it[key]?.let { value -> prefsJson.decodeFromString<Prefs>(value) } ?: Prefs()
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, Prefs())

    init {
        viewModelScope.launch(Dispatchers.IO) {
            // No write runs before a successful load: this loop precedes the only consumer.
            while (floors.value == null) {
                try {
                    val name = databaseFile(app).name
                    db =
                        Room.databaseBuilder(app, MapsDb::class.java, name)
                            .openHelperFactory(keepDamagedFactory)
                            .build()
                    val (loaded, skipped) = db.plans().floors()
                    unreadable.value = skipped
                    // Unreadable or older kept data may still need a marked file.
                    cleansAtStart = name == "homes.db" && skipped == 0
                    if (cleansAtStart) {
                        val used = used(loaded)
                        app.filesDir
                            .listFiles()
                            ?.filter {
                                it.name.endsWith(".png.deleted") || it.name.endsWith(".xyz.deleted")
                            }
                            ?.forEach { finishDelete(File(it.path.removeSuffix(".deleted")), used) }
                    }
                    floors.value = loaded
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Do not hold on to a file that a fresh start may leave behind.
                    if (::db.isInitialized) runCatching { db.close() }
                    loadFailed.value = true
                    val startFresh = retries.receive()
                    loadFailed.value = false
                    try {
                        // An empty file is a valid new database, so creating it is the only step.
                        if (startFresh) check(databaseFile(app, next = 1).createNewFile())
                    } catch (_: Exception) {
                        error.value = "Could not start fresh. Check free storage, then try again."
                    }
                }
            }
            for (request in pending) {
                val floor = request.floor
                val removal = request.removal
                val left = if (removal == null) floor else floor.without(removal)
                val doomed = removal?.let { doomed(floor, it).filter(File::exists) }.orEmpty()
                val saved =
                    try {
                        doomed.forEach { check(marker(it).run { createNewFile() || isFile }) }
                        if (left == null) db.plans().delete(floor.id)
                        else db.plans().replace(floor.id, left.parts())
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                val result = request.result
                if (result == null) {
                    request.write?.let { completeWrite(it, saved) }
                } else {
                    // The activity awaiting this result may have been recreated. Publish the
                    // durable resolution from the queue, not its potentially cancelled caller.
                    if (saved) {
                        if (left != null) publish(left)
                        else floors.update { list -> list?.filterNot { it.id == floor.id } }
                        request.write?.let { completeWrite(it, true) }
                        // Another instance may have saved a floor that uses one of these files.
                        val stored = runCatching { db.plans().floors() }.getOrNull()
                        finishDeletion(doomed, stored)?.let { error.value = it }
                    } else if (removal != null) {
                        doomed.forEach { marker(it).delete() }
                        error.value = "Could not delete. Nothing was removed."
                    } else {
                        // The caller may have been destroyed by activity recreation.
                        error.compareAndSet(
                            null,
                            "Could not save the walk. Recovery may contain only the last checkpoint.",
                        )
                    }
                    _walkSaving.value = false
                    result.complete(saved)
                }
            }
        }
    }

    /**
     * Adds a floor without queueing it: it is not listed, and nothing retries, unless stored.
     * Throws if the write fails.
     */
    internal suspend fun insert(floor: Floor) {
        db.plans().replace(floor.id, floor.parts())
        publish(floor)
    }

    private fun publish(floor: Floor) {
        floors.update { list -> list?.filterNot { it.id == floor.id }?.plus(floor) }
    }

    private fun completeWrite(write: FloorWrite, saved: Boolean) {
        _writes.update { completeFloorWrite(it, write, saved) }
    }

    private fun enqueue(floor: Floor) {
        val previous = _writes.value[floor.id]
        val write = FloorWrite(floor, retrying = previous?.let { it.failed || it.retrying } == true)
        _writes.update { it + (floor.id to write) }
        if (pending.trySend(SaveRequest(floor, write = write)).isFailure)
            completeWrite(write, false)
    }

    /**
     * Lists [floor] at once and queues a full snapshot. It is not durable on return; a failed write
     * can be retried with [retryFailedWrites].
     */
    fun save(floor: Floor) {
        publish(floor)
        enqueue(floor)
    }

    /** Queues failed snapshots again. Does nothing while [walkSaving]. */
    fun retryFailedWrites() {
        if (!_walkSaving.value) {
            _writes.value.values
                .filter { it.failed }
                .forEach { write ->
                    if (_writes.value[write.floor.id] === write) enqueue(write.floor)
                }
        }
    }

    /** [save] for a floor with a walk draft. Skipped while [walkSaving]. */
    fun checkpoint(floor: Floor) {
        // Keep the draft in the retained view model, too. App hides only the active walk's draft.
        if (!_walkSaving.value) save(floor)
    }

    /**
     * Deletes the whole floor, or one of its surveys, through the same gate and queue as a walk.
     * Returns before it is done, and does nothing while [walkSaving].
     */
    fun delete(floor: Floor, survey: Survey? = null) {
        if (!_walkSaving.compareAndSet(false, true)) return
        val previous = _writes.value[floor.id]
        val request = SaveRequest(floor, CompletableDeferred(), previous, removal = Removal(survey))
        if (pending.trySend(request).isFailure) _walkSaving.value = false
    }

    /**
     * Queues [floor] and waits until it is written. Returns false if the write failed or another
     * walk save or deletion is running. [floors] changes only after success.
     */
    suspend fun saveWalk(floor: Floor): Boolean {
        if (!_walkSaving.compareAndSet(false, true)) return false
        val result = CompletableDeferred<Boolean>()
        // This resolution supersedes earlier queued snapshots of this floor. Never retry
        // one of those snapshots after a successful Finish/Keep/Discard.
        val previous = _writes.value[floor.id]
        return if (pending.trySend(SaveRequest(floor, result, previous)).isFailure) {
            _walkSaving.value = false
            false
        } else result.await()
    }

    /** Persists [p] asynchronously. */
    fun settings(p: Prefs) {
        viewModelScope.launch { app.settings.edit { it[key] = prefsJson.encodeToString(p) } }
    }
}
