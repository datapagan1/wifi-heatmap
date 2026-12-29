package dev.datapagan.heatmap

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var vm: Maps
    private val archive by lazy { File(app.cacheDir, "floor.zip") }

    private val secrets = listOf("aa:bb:cc:dd:ee:ff", "secret.example", "SecretNetwork")
    private val sample =
        Sample(
            Pt(1f, 2f),
            time = 1234,
            height = 1.5f,
            rssi = -60,
            frequency = 5180,
            link = 400,
            bssid = secrets[0],
            ping = 3f,
            loss = 1f,
            down = 100f,
            up = 20f,
            target = secrets[1],
            automatic = true,
            rssiUnchangedMs = 10,
            apIdentityAvailable = true,
            pingOutcome = PingOutcome.Measured,
        )
    private val floor =
        Floor(
            "Home",
            "Ground",
            width = 10f,
            height = 5f,
            image = true,
            walls = room(Pt(0f, 0f), Pt(3f, 3f)).insertDoor(Pt(1.5f, 0f)),
            surveys =
                listOf(
                    Survey(started = 5, samples = listOf(sample), ssid = "\"${secrets[2]}\""),
                    Survey(started = 6, geometry = true),
                ),
            origin = Pt(-1f, -2f),
        )
    private val plan =
        ByteArrayOutputStream()
            .also {
                val b = Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888)
                b.eraseColor(Color.GREEN)
                b.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            .toByteArray()
    private val cloud = floats(1f, 2f, 3f)

    private fun floats(vararg values: Float) =
        ByteArrayOutputStream()
            .also { out -> DataOutputStream(out).use { d -> values.forEach(d::writeFloat) } }
            .toByteArray()

    private fun idleUntil(done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!done()) {
            check(System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
    }

    private fun load(): Maps = Maps(app).also { m -> idleUntil { m.floors.value != null } }

    private fun await(job: Job?): String {
        idleUntil { job!!.isCompleted }
        return vm.error.value!!.also { vm.error.value = null }
    }

    private fun save(f: Floor) {
        vm.save(f)
        idleUntil { vm.writes.value.isEmpty() }
    }

    private fun restore(file: File = archive) = await(vm.restore(Uri.fromFile(file)))

    private fun backup(f: Floor = floor) = await(vm.backup(Uri.fromFile(archive), f))

    private fun files() = app.filesDir.walk().filter { it.isFile }.map { it.name }.toSet()

    @Before
    fun seed() {
        vm = load()
        vm.image(floor).writeBytes(plan)
        vm.cloud(floor.surveys[1]).writeBytes(cloud)
        save(floor)
    }

    private val open = mutableListOf<MapsDb>()

    private fun db() =
        Room.databaseBuilder(app, MapsDb::class.java, "homes.db").build().also { open += it }

    @After fun close() = open.forEach { it.close() }

    private fun entries(file: File = archive): Map<String, ByteArray> =
        ZipInputStream(file.inputStream()).use { zip ->
            buildMap {
                while (true) {
                    val name = zip.nextEntry?.name ?: break
                    put(name, zip.readBytes())
                }
            }
        }

    private fun zip(entries: List<Pair<String, ByteArray>>) =
        File(app.cacheDir, "bad.zip").also { file ->
            ZipOutputStream(file.outputStream()).use { out ->
                entries.forEach { (name, bytes) ->
                    out.putNextEntry(ZipEntry(name))
                    out.write(bytes)
                    out.closeEntry()
                }
            }
        }

    // ZipOutputStream refuses duplicate names, so rename an entry to one of the same length.
    private fun renamed(file: File, from: String, to: String) = file.apply {
        val bytes = Charsets.ISO_8859_1
        writeText(readText(bytes).replace(from, to), bytes)
    }

    @Test
    fun restoresACompleteCopyThatCanBeEditedAndReloaded() {
        assertEquals("Backup saved.", backup())
        assertEquals("Restored Ground (restored).", restore())
        val (original, copy) = vm.floors.value!!
        assertEquals(floor, original)
        assertNotEquals(floor.id, copy.id)
        assertTrue(copy.surveys.none { new -> floor.surveys.any { it.id == new.id } })
        val expected =
            floor.copy(
                id = copy.id,
                name = "Ground (restored)",
                surveys =
                    listOf(
                        floor.surveys[0].copy(
                            id = copy.surveys[0].id,
                            ssid = null,
                            hasUnverifiedReadings = true,
                            samples = listOf(sample.copy(bssid = null, target = null)),
                        ),
                        floor.surveys[1].copy(id = copy.surveys[1].id),
                    ),
            )
        assertEquals(expected, copy)
        assertEquals("Wi-Fi · network not verified", copy.surveys[0].networkLabel())
        assertArrayEquals(plan, vm.image(copy).readBytes())
        assertArrayEquals(cloud, vm.cloud(copy.surveys[1]).readBytes())
        assertArrayEquals(plan, vm.image(floor).readBytes())

        val edited = copy.copy(walls = copy.walls + Wall(Pt(0f, 0f), Pt(1f, 1f)))
        save(edited)
        assertEquals(listOf(floor, edited), load().floors.value!!.sortedBy { it.name })
        // Restored files survive the clean-up at the next start, and a second restore is separate.
        assertEquals("Restored Ground (restored 2).", restore())
        assertEquals(3, load().floors.value!!.size)
        assertTrue(vm.image(edited).exists() && vm.cloud(edited.surveys[1]).exists())
    }

    @Test
    fun suggestedFileNameTellsFloorsApart() {
        assertEquals("Σπίτι 1_2 Ground backup.zip", Floor("Σπίτι 1/2", "Ground").backupName())
    }

    @Test
    fun restoresOntoAFreshInstallUnderTheSameName() {
        backup()
        runBlocking { db().plans().delete(floor.id) }
        files().forEach { File(app.filesDir, it).delete() }
        vm = load()
        assertEquals("Restored Ground.", restore())
        assertEquals(1, load().floors.value!!.size)
    }

    @Test
    fun archiveHoldsNoIdentifiersSettingsOrDraft() {
        backup()
        val entries = entries()
        assertEquals(setOf("floor.json", "plan.png", "geometry-1.xyz"), entries.keys)
        val text = entries.values.joinToString { it.decodeToString() }
        (secrets + listOf("walkDraft", "theme", "identifiers", "server")).forEach {
            assertFalse(it, it in text)
        }
    }

    @Test
    fun anInterruptedWalkOrAMissingFileIsNotSilentlyLeftOut() {
        assertEquals(
            "Could not save the backup. Keep or discard the interrupted walk first.",
            backup(floor.copy(walkDraft = WalkDraft(Survey()))),
        )
        vm.cloud(floor.surveys[1]).delete()
        assertEquals("Could not save the backup. The file may be incomplete.", backup())
        assertFalse(archive.exists())
    }

    @Test
    fun aTooLargeFloorIsRefusedBeforeAllOfItIsRead() {
        fun scans(n: Int) = floor.copy(image = false, surveys = List(n) { Survey(geometry = true) })
        val fits = MAX_BACKUP_BYTES / MAX_GEOMETRY_BYTES
        val large = scans(fits + 2)
        // The last file is missing: reaching it would report a different problem.
        large.surveys.dropLast(1).forEach {
            RandomAccessFile(vm.cloud(it), "rw").use { f ->
                f.setLength(MAX_GEOMETRY_BYTES.toLong())
            }
        }
        val refused = "Could not save the backup. This floor is too large to back up."
        assertEquals(refused, backup(large))
        assertEquals("Backup saved.", backup(large.copy(surveys = large.surveys.take(fits))))
        val many = scans(MAX_BACKUP_ENTRIES + 1)
        many.surveys.dropLast(1).forEach { vm.cloud(it).createNewFile() }
        assertEquals(refused, backup(many))
    }

    // Every door would split every wall, into about a million pieces.
    @Test(timeout = 20_000)
    fun wallsThatMultiplyWhenCutAreRejected() {
        val n = 900
        val walls = List(n) { Wall(Pt(-1f - it * .001f, 0f), Pt(n.toFloat(), 0f)) }
        val doors = List(n) { Wall(Pt(it.toFloat(), 0f), Pt(it + .5f, 0f), door = true) }
        fun entries(all: List<Wall>) =
            mapOf(
                MANIFEST_ENTRY to
                    Json.encodeToString(Manifest(BACKUP_VERSION, Floor("a", "b", walls = all)))
                        .encodeToByteArray()
            )
        assertThrows(IllegalArgumentException::class.java) { validate(entries(walls + doors)) }
        assertEquals(2 * n + 1, validate(entries(walls.take(1) + doors)).walls.size)
    }

    @Test
    fun restoreDoesNotTrustIdentifiersInTheFile() {
        backup()
        val edited = Json.encodeToString(Manifest(BACKUP_VERSION, floor)).encodeToByteArray()
        secrets.forEach { assertTrue(it in edited.decodeToString()) }
        val file =
            zip(
                entries().toList().filterNot { it.first == "floor.json" } + ("floor.json" to edited)
            )
        assertEquals("Restored Ground (restored).", restore(file))
        val copy = load().floors.value!!.single { it.id != floor.id }
        val stored = Json.encodeToString(copy)
        secrets.forEach { assertFalse(it, it in stored) }
        assertTrue(copy.surveys[0].hasUnverifiedReadings)
    }

    @Test
    fun aFailedWriteIsReported() {
        val uri = Uri.parse("content://test/backup")
        shadowOf(app.contentResolver)
            .registerOutputStream(
                uri,
                object : OutputStream() {
                    override fun write(b: Int) = throw IOException("disk full")
                },
            )
        assertEquals(
            "Could not save the backup. The file may be incomplete.",
            await(vm.backup(uri, floor)),
        )
    }

    @Test
    fun rejectsBadArchivesWithoutChangingAnything() {
        backup()
        val good = entries().toList()
        val manifest = good.first { it.first == "floor.json" }.second.decodeToString()
        val before = files()
        fun rejected(case: String, file: File, reason: String = "not a valid floor backup") {
            val outcome = restore(file)
            assertTrue("$case: $outcome", outcome.startsWith("Could not restore. "))
            assertTrue("$case: $outcome", reason in outcome)
            assertEquals(case, before, files())
            assertEquals(case, listOf(floor), vm.floors.value)
        }
        fun with(name: String, bytes: ByteArray) =
            zip(good.filterNot { it.first == name } + (name to bytes))
        fun json(from: String, to: String): File {
            assertTrue(from, from in manifest)
            return with("floor.json", manifest.replaceFirst(from, to).encodeToByteArray())
        }
        val raw = File(app.cacheDir, "raw.zip")
        rejected("garbage", raw.apply { writeText("not a zip") })
        rejected("truncated", raw.apply { writeBytes(archive.readBytes().copyOf(200)) })
        rejected(
            "newer",
            json("\"version\":1", "\"new\":[[{}]],\"version\":2"),
            "newer version of the app",
        )
        rejected("no version", json("\"version\":1,", ""))
        rejected("malformed", with("floor.json", "{".encodeToByteArray()))
        rejected("deep", with("floor.json", "[".repeat(100_000).encodeToByteArray()))
        good.forEach { (name, _) -> rejected("no $name", zip(good.filterNot { it.first == name })) }
        rejected("duplicate", renamed(zip(good + ("plan.pn_" to plan)), "plan.pn_", "plan.png"))
        val notes = zip(good + listOf("note1" to cloud, "note2" to cloud))
        rejected("duplicate unknown", renamed(notes, "note2", "note1"))
        listOf("../floor.json", "/plan.png", "a/../../x", "a\\b").forEach {
            rejected(it, zip(good + (it to plan)))
        }
        rejected("image flag", json("\"image\":true,", ""))
        rejected("geometry flag", json("\"geometry\":true", "\"geometry\":false"))
        rejected("extra scan", zip(good + ("geometry-0.xyz" to cloud)))
        rejected("not an image", with("plan.png", cloud))
        rejected("geometry size", with("geometry-1.xyz", ByteArray(13)))
        rejected("empty geometry", with("geometry-1.xyz", ByteArray(0)))
        rejected("geometry NaN", with("geometry-1.xyz", floats(1f, Float.NaN, 3f)))
        rejected("NaN", json("\"x\":-1.0", "\"x\":NaN"))
        rejected("infinity", json("\"x\":-1.0", "\"x\":1e999"))
        rejected("far", json("\"x\":-1.0", "\"x\":1e30"))
        rejected("width", json("\"width\":10.0", "\"width\":0.0"))
        rejected("no surveys", json("\"surveys\":[", "\"surveys\":[],\"gone\":["))
        rejected(
            "too large entry",
            with("geometry-1.xyz", ByteArray(MAX_GEOMETRY_BYTES + 12)),
            "too large",
        )
        rejected(
            "too large in total",
            zip(good + ("ignored" to ByteArray(MAX_BACKUP_BYTES))),
            "too large",
        )
        rejected(
            "too many",
            zip(good + List(MAX_BACKUP_ENTRIES) { "extra$it" to ByteArray(0) }),
        )
        // Unknown entries are ignored.
        assertEquals("Restored Ground (restored).", restore(zip(good + ("notes.txt" to cloud))))
    }

    @Test
    fun aFailedDatabaseWriteLeavesNoFilesAndNoFloor() {
        backup()
        val before = files()
        val db = db()
        fun sql(statement: String) =
            runBlocking(Dispatchers.IO) { db.openHelper.writableDatabase.execSQL(statement) }
        sql("CREATE TRIGGER fail BEFORE INSERT ON Part BEGIN SELECT RAISE(ABORT, 'x'); END")
        assertEquals(
            "Could not restore. Check free storage, then try again. Nothing was added.",
            restore(),
        )
        assertEquals(before, files())
        assertEquals(listOf(floor), vm.floors.value)
        assertTrue(vm.writes.value.isEmpty())
        sql("DROP TRIGGER fail")
        vm.retryFailedWrites()
        assertEquals(listOf(floor), load().floors.value)
        assertNull(vm.error.value)
    }
}
