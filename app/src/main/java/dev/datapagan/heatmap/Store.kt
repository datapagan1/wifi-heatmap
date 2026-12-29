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
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@HiltAndroidApp class HeatApp : Application()

// Keep individual cursor rows below the Android CursorWindow size for long walks.
@Entity(primaryKeys = ["floorId", "position"])
data class Part(val floorId: String, val position: Int, val payload: String)

internal fun decodeFloor(parts: List<Part>): Floor {
    // With a part missing, the rest can still parse as a different, valid floor.
    require(parts.withIndex().all { (i, part) -> part.position == i })
    val floor = Json.decodeFromString<Floor>(parts.joinToString("") { it.payload })
    // Empty surveys would crash Home; a mismatched id could overwrite another record.
    require(floor.surveys.isNotEmpty() && floor.id == parts[0].floorId)
    return floor.copy(walls = floor.walls.resolveOpenings())
}

@Dao
abstract class Plans {
    @Query("SELECT * FROM Part ORDER BY floorId,position") abstract suspend fun all(): List<Part>

    @Query("DELETE FROM Part WHERE floorId = :id") abstract suspend fun delete(id: String)

    @Insert abstract suspend fun put(data: List<Part>)

    @Transaction
    open suspend fun replace(id: String, parts: List<Part>) {
        delete(id)
        put(parts)
    }
}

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

// Renames only, in the given order. If one fails, the files already moved go back.
internal fun moveAside(files: List<File>, dir: File): Boolean {
    if (!dir.mkdir()) return false
    val moved = files.takeWhile { it.renameTo(File(dir, it.name)) }
    val done = moved.size == files.size
    if (!done) {
        moved.forEach { File(dir, it.name).renameTo(it) }
        dir.delete() // Only succeeds if empty.
    }
    return done
}

// The database goes last: SQLite discards side files that are left without it.
private fun moveDatabaseAside(database: File) =
    moveAside(
        listOf("-wal", "-shm", "-journal", "")
            .map { File(database.path + it) }
            .filter { it.exists() },
        File(database.parentFile, "damaged-${System.currentTimeMillis()}"),
    )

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
) {
    val unit
        get() = if (feet) "ft" else "m"

    val conversion
        get() = if (feet) 3.28084f else 1f

    fun distance(meters: Float) = "%.2f %s".format(meters * conversion, unit)
}

private val Context.settings by preferencesDataStore("options")
private val key = stringPreferencesKey("prefs")

private fun openDb(app: Context) =
    Room.databaseBuilder(app, MapsDb::class.java, "homes.db")
        .openHelperFactory(keepDamagedFactory)
        .build()

@HiltViewModel
class Maps @Inject constructor(val app: Application) : ViewModel() {
    private var db = openDb(app)

    private data class SaveRequest(
        val floor: Floor,
        val result: CompletableDeferred<Boolean>? = null,
        val write: FloorWrite? = null,
    )

    private val pending = Channel<SaveRequest>(Channel.UNLIMITED)
    val floors = MutableStateFlow<List<Floor>?>(null)
    val error = MutableStateFlow<String?>(null)
    val unreadable = MutableStateFlow(0)
    val loadFailed = MutableStateFlow(false)
    // true: move the saved files aside first and start with an empty list.
    internal val retries = Channel<Boolean>(Channel.CONFLATED)
    private val _writes = MutableStateFlow<Map<String, FloorWrite>>(emptyMap())
    internal val writes = _writes.asStateFlow()
    private val _walkSaving = MutableStateFlow(false)
    val walkSaving = _walkSaving.asStateFlow()
    val prefs =
        app.settings.data
            .map {
                it[key]?.let { value -> Json.decodeFromString<Prefs>(value) } ?: Prefs()
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, Prefs())

    init {
        viewModelScope.launch(Dispatchers.IO) {
            // No write runs before a successful load: this loop precedes the only consumer.
            while (floors.value == null) {
                try {
                    val records = db.plans().all().groupBy { it.floorId }.values
                    floors.value = records.mapNotNull {
                        try {
                            decodeFloor(it)
                        } catch (e: Exception) {
                            unreadable.value++
                            null
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    loadFailed.value = true
                    val startFresh = retries.receive()
                    loadFailed.value = false
                    if (startFresh) {
                        // A closed Room instance cannot reopen, so rebuild even if the move fails.
                        db.close()
                        if (!moveDatabaseAside(app.getDatabasePath("homes.db")))
                            error.value =
                                "Could not start fresh. Check free storage, then try again."
                        db = openDb(app)
                    }
                }
            }
            for (request in pending) {
                val floor = request.floor
                val saved =
                    try {
                        val parts =
                            Json.encodeToString(floor).chunked(120000).mapIndexed { i, text ->
                                Part(floor.id, i, text)
                            }
                        db.plans().replace(floor.id, parts)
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
                        publish(floor)
                        request.write?.let { completeWrite(it, true) }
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

    fun save(floor: Floor) {
        publish(floor)
        enqueue(floor)
    }

    fun retryFailedWrites() {
        if (!_walkSaving.value) {
            _writes.value.values
                .filter { it.failed }
                .forEach { write ->
                    if (_writes.value[write.floor.id] === write) enqueue(write.floor)
                }
        }
    }

    fun checkpoint(floor: Floor) {
        // Keep the draft in the retained view model, too. App hides only the active walk's draft.
        if (!_walkSaving.value) save(floor)
    }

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

    fun settings(p: Prefs) {
        viewModelScope.launch { app.settings.edit { it[key] = Json.encodeToString(p) } }
    }

    fun image(f: Floor) = File(app.filesDir, "${f.id}.png")

    fun cloud(s: Survey) = File(app.filesDir, "${s.id}.xyz")
}
