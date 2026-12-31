package dev.datapagan.heatmap

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import dev.datapagan.heatmap.backup.Locked
import dev.datapagan.heatmap.backup.backup
import dev.datapagan.heatmap.backup.restore
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val TEST_PHRASE = "synthetic floor passphrase"
private const val JOB_TIMEOUT = 60_000L
private const val POINTS_PER_SCAN = 180_000

// Real app storage, ZIP validation, JNI Argon2id and Android AES-GCM. No Activity: this
// runs before the UI tests that can trigger the API 37 emulator's graphics crash (#65).
// Only run instrumentation on a disposable device or test profile, never a personal installation.
class BackupFloorDeviceTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun fixture() =
        Floor(
            "Backup trial ${UUID.randomUUID()}",
            "Synthetic floor",
            width = 8f,
            height = 6f,
            image = true,
            walls = listOf(Wall(Pt(1f, 1f), Pt(2f, 1f))),
            surveys =
                (0..3).map { i ->
                    Survey(
                        started = 1000L + i,
                        geometry = i < 3,
                        ssid = "\"synthetic-test\"",
                        samples =
                            listOf(
                                Sample(
                                    Pt(i.toFloat(), 2f),
                                    time = 2000L + i,
                                    height = 1.2f,
                                    rssi = -55 - i,
                                    frequency = 5180,
                                    bssid = "02:00:00:00:00:01",
                                    target = "example.invalid",
                                    ping = 3.5f,
                                    loss = 0f,
                                    pingOutcome = PingOutcome.Measured,
                                    automatic = true,
                                    apIdentityAvailable = true,
                                )
                            ),
                    )
                },
        )

    private fun writeFixture(vm: Maps, floor: Floor) {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.BLUE)
            vm.image(floor).outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
        floor.surveys.forEachIndexed { index, survey ->
            if (survey.geometry) {
                val random = Random(index)
                // The app stores big-endian XYZ floats. Each full scan is 2,160,000 bytes.
                DataOutputStream(vm.cloud(survey).outputStream().buffered()).use { out ->
                    repeat(POINTS_PER_SCAN) {
                        out.writeFloat(random.nextFloat() * 8f)
                        out.writeFloat(random.nextFloat() * 6f)
                        out.writeFloat(random.nextFloat() * 2.5f)
                    }
                }
            }
        }
    }

    private fun digest(file: File): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                sha.update(bytes, 0, count)
            }
        }
        return sha.digest()
    }

    // Only names in the private storage directory, not the contents of any other file.
    private fun floorFiles() =
        app.filesDir
            .listFiles()
            .orEmpty()
            .filter {
                it.name.endsWith(".png") || it.name.endsWith(".xyz")
            }
            .map { it.name }
            .toSet()

    private suspend fun Maps.awaitLoaded() =
        withTimeout(JOB_TIMEOUT) {
            floors.first { it != null }!!
        }

    private suspend fun Maps.restoreAndWait(uri: Uri, phrase: String? = null) {
        withTimeout(JOB_TIMEOUT) { checkNotNull(restore(uri, phrase)).join() }
    }

    private suspend fun Maps.expectRefused(
        uri: Uri,
        phrase: String,
        existing: List<Floor>,
        files: Set<String>,
    ) {
        restoreAndWait(uri, phrase)
        assertEquals(
            "Could not restore. Wrong passphrase, or the backup is damaged. Nothing was added.",
            locked.value?.error,
        )
        assertEquals(existing, floors.value)
        assertEquals(files, floorFiles())
        assertNull(error.value)
    }

    private fun checkRestored(vm: Maps, source: Floor, restored: Floor) {
        assertNotEquals(source.id, restored.id)
        assertEquals("${source.name} (restored)", restored.name)
        assertTrue(source.surveys.zip(restored.surveys).all { (a, b) -> a.id != b.id })
        // Exact semantics including timestamps, geometry flags and identifier redaction.
        val expected =
            source.copy(
                id = restored.id,
                name = restored.name,
                surveys =
                    source.surveys.zip(restored.surveys).map { (a, b) ->
                        a.copy(
                            id = b.id,
                            ssid = null,
                            hasUnverifiedReadings = true,
                            samples = a.samples.map { it.copy(bssid = null, target = null) },
                        )
                    },
            )
        assertEquals(expected, restored)
        assertArrayEquals(digest(vm.image(source)), digest(vm.image(restored)))
        source.surveys.zip(restored.surveys).forEach { (a, b) ->
            if (a.geometry) assertArrayEquals(digest(vm.cloud(a)), digest(vm.cloud(b)))
            else assertTrue(!vm.cloud(b).exists())
        }
    }

    private suspend fun Maps.saveEncrypted(source: Floor, exported: File): Uri {
        val uri = Uri.fromFile(exported)
        withTimeout(JOB_TIMEOUT) { checkNotNull(backup(uri, source, TEST_PHRASE)).join() }
        assertEquals("Backup saved.", error.value)
        error.value = null
        val header = ByteArray(8)
        DataInputStream(exported.inputStream()).use { it.readFully(header) }
        assertTrue(isSealed(header))
        return uri
    }

    private fun damageTag(exported: File, corrupted: File) {
        exported.copyTo(corrupted, overwrite = true)
        RandomAccessFile(corrupted, "rw").use { file ->
            val end = file.length() - 1
            file.seek(end)
            val byte = file.readUnsignedByte()
            file.seek(end)
            file.writeByte(byte xor 1)
        }
    }

    private suspend fun Maps.removeTrial(property: String) {
        for (floor in floors.value.orEmpty().filter { it.property == property }) {
            error.value = null
            delete(floor)
            withTimeout(JOB_TIMEOUT) { walkSaving.first { !it } }
            assertNull(error.value)
        }
    }

    @Test
    fun encryptsAndRestoresAnEntireFloorWithoutPartialImport() = runBlocking {
        val vm = Maps(app)
        val source = fixture()
        val exported = File.createTempFile("synthetic-floor", ".whbackup", app.cacheDir)
        val corrupted = File.createTempFile("synthetic-damaged", ".whbackup", app.cacheDir)
        try {
            val original = vm.awaitLoaded()
            val originalFiles = floorFiles()
            writeFixture(vm, source)
            vm.insert(source)
            val existing = original + source
            val files = floorFiles()
            val uri = vm.saveEncrypted(source, exported)
            assertEquals(existing, vm.floors.value)
            assertEquals(files, floorFiles())

            vm.restoreAndWait(uri)
            assertEquals(Locked(uri), vm.locked.value)
            vm.expectRefused(uri, "incorrect synthetic passphrase", existing, files)
            damageTag(exported, corrupted)
            vm.expectRefused(Uri.fromFile(corrupted), TEST_PHRASE, existing, files)

            vm.restoreAndWait(uri, TEST_PHRASE)
            assertNull(vm.locked.value)
            val restored =
                vm.floors.value!!.single { it.property == source.property && it.id != source.id }
            assertEquals("Restored ${restored.name}.", vm.error.value)
            assertEquals(existing + restored, vm.floors.value)
            val added =
                setOf(vm.image(restored).name) +
                    restored.surveys.filter { it.geometry }.map { vm.cloud(it).name }
            assertEquals(files + added, floorFiles())
            checkRestored(vm, source, restored)

            val reopened = Maps(app)
            try {
                assertEquals(restored, reopened.awaitLoaded().single { it.id == restored.id })
            } finally {
                reopened.viewModelScope.cancel()
            }
            // The test-created files are removed through the app's normal deletion path.
            vm.removeTrial(source.property)
            assertEquals(original, vm.floors.value)
            assertEquals(originalFiles, floorFiles())
        } finally {
            withContext(NonCancellable) {
                try {
                    // A timed-out crypto operation may still be unwinding. Don't delete files
                    // underneath it; the disposable test profile may retain the synthetic trial.
                    if (!vm.archiving.value) {
                        // Only the unique test property, never other floors.
                        vm.removeTrial(source.property)
                        // A fixture whose insertion failed may not have a database record.
                        if (vm.floors.value?.none { it.id == source.id } == true) {
                            vm.image(source).delete()
                            source.surveys.filter { it.geometry }.forEach { vm.cloud(it).delete() }
                        }
                        exported.delete()
                        corrupted.delete()
                    }
                } finally {
                    vm.viewModelScope.cancel()
                }
            }
        }
    }
}
