package dev.datapagan.heatmap

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.DocumentsContract
import dev.datapagan.heatmap.capture.CaptureAux
import dev.datapagan.heatmap.capture.CaptureDrops
import dev.datapagan.heatmap.capture.CaptureEnd
import dev.datapagan.heatmap.capture.CaptureInfo
import dev.datapagan.heatmap.capture.CaptureLight
import dev.datapagan.heatmap.capture.CaptureMode
import dev.datapagan.heatmap.capture.CaptureWriter
import dev.datapagan.heatmap.capture.RunState
import dev.datapagan.heatmap.capture.activeRecordings
import dev.datapagan.heatmap.capture.deleteRecording
import dev.datapagan.heatmap.capture.exportRecording
import dev.datapagan.heatmap.capture.listRecordings
import dev.datapagan.heatmap.capture.recordingsDirectory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val AUTHORITY = "test.documents"

/** Records which documents the app asked to delete. */
class DeletingProvider : ContentProvider() {
    val deleted = mutableListOf<Uri>()

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        @Suppress("DEPRECATION") extras?.getParcelable<Uri>("uri")?.let(deleted::add)
        return Bundle()
    }

    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ) = null

    override fun getType(uri: Uri) = null

    override fun insert(uri: Uri, values: ContentValues?) = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingsTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val root
        get() = recordingsDirectory(app)

    private val uri = DocumentsContract.buildDocumentUri(AUTHORITY, "export.zip")
    private lateinit var documents: DeletingProvider
    private lateinit var vm: Maps

    @Before
    fun setUp() {
        documents =
            Robolectric.buildContentProvider(DeletingProvider::class.java).create(AUTHORITY).get()
        vm = Maps(app)
        root.mkdirs()
    }

    private fun run(name: String, end: CaptureEnd? = CaptureEnd.STOPPED, start: Long = 1000): File {
        val directory = File(root, name)
        val info =
            CaptureInfo(name, 0, start, "test", "synthetic", "35", null, CaptureMode.STANDALONE)
        CaptureWriter.create(directory, info).use {
            val light: CaptureAux = CaptureLight(10, 1, 0, false, null, null)
            it.auxiliary(light)
            if (end != null) it.finish(2_000_000_000, CaptureDrops(0, 0, 0), end)
        }
        return directory
    }

    private fun contents(directory: File) =
        directory.listFiles()!!.associate { it.name to it.readBytes().toList() }

    private fun await(done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("Timed out", System.currentTimeMillis() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun export(run: File, sink: OutputStream) {
        shadowOf(app.contentResolver).registerOutputStream(uri, sink)
        vm.exportRecording(uri, run)
    }

    private fun outcome(): String {
        await { vm.error.value != null }
        return vm.error.value!!.also { vm.error.value = null }
    }

    @Test
    fun listsEveryRunWithWhatItsMetadataSays() {
        run("complete", start = 4000)
        run("full", CaptureEnd.STORAGE_FULL, start = 3000)
        run("cut", end = null, start = 2000)
        File(run("damaged"), "manifest.json").writeText("{\"start_wall_ms\":")
        val runs = listRecordings(root).associateBy { it.directory.name }
        assertEquals(RunState.COMPLETE, runs.getValue("complete").state)
        assertEquals(2000L, runs.getValue("complete").durationMs)
        assertEquals(RunState.STORAGE_FULL, runs.getValue("full").state)
        assertEquals(RunState.INCOMPLETE, runs.getValue("cut").state)
        assertNull(runs.getValue("cut").durationMs)
        assertEquals(RunState.DAMAGED, runs.getValue("damaged").state)
        assertNull(runs.getValue("damaged").startedMs)
        assertTrue(runs.values.all { it.bytes > 0 })
        assertEquals(
            listOf("complete", "full", "cut"),
            listRecordings(root).map { it.directory.name }.filter { it != "damaged" },
        )
    }

    @Test
    fun exportsAZipThatTheHostReaderAccepts() {
        for ((name, end) in listOf("whole" to CaptureEnd.STOPPED, "partial" to null)) {
            val run = run(name, end)
            val before = contents(run)
            val sink = ByteArrayOutputStream()
            export(run, sink)
            assertEquals("Recording exported.", outcome())
            assertNull(vm.recordingExport.value)
            assertEquals(before, contents(run))
            val unpacked = File(app.cacheDir, "unpacked-$name")
            ZipInputStream(ByteArrayInputStream(sink.toByteArray())).use { zip ->
                generateSequence { zip.nextEntry }
                    .forEach {
                        val file = File(unpacked, it.name)
                        file.parentFile!!.mkdirs()
                        file.outputStream().use(zip::copyTo)
                    }
            }
            assertEquals(before, contents(File(unpacked, name)))
            val reader =
                ProcessBuilder(
                        "python3",
                        "-m",
                        "tools.capture.reader",
                        File(unpacked, name).absolutePath,
                    )
                    .directory(File(".."))
                    .redirectErrorStream(true)
                    .start()
            val report = reader.inputStream.bufferedReader().readText()
            assertEquals(report, 0, reader.waitFor())
            assertTrue(report, "\"complete\": ${end != null}" in report)
        }
        assertTrue(documents.deleted.isEmpty())
    }

    @Test
    fun aFailedExportRemovesThePartialDocument() {
        export(
            run("run"),
            object : OutputStream() {
                override fun write(b: Int) = throw IOException("Disk full")
            },
        )
        assertEquals("Could not export the recording. The partial file was removed.", outcome())
        assertEquals(listOf(uri), documents.deleted)
        assertNull(vm.recordingExport.value)
    }

    @Test
    fun aCancelledExportRemovesThePartialDocument() {
        val run = run("run")
        // Large and incompressible enough that bytes reach the destination during the copy.
        File(run, "depth.bin")
            .writeBytes(java.util.Random(1).run { ByteArray(1 shl 20).also(::nextBytes) })
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        export(
            run,
            object : OutputStream() {
                override fun write(b: Int) = Unit

                override fun write(b: ByteArray, off: Int, len: Int) {
                    writing.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            },
        )
        await { writing.count == 0L }
        assertNotNull(vm.recordingExport.value)
        // The run being exported cannot be deleted.
        runBlocking { vm.deleteRecording(run) }
        assertEquals("Could not delete the recording.", outcome())
        vm.recordingExportJob!!.cancel()
        release.countDown()
        assertEquals("Export cancelled. The partial file was removed.", outcome())
        assertEquals(listOf(uri), documents.deleted)
        assertTrue(run.exists())
    }

    @Test
    fun aRunBeingDeletedCannotBeExportedOrDeletedAgain() {
        val run = run("run")
        vm.recordingDeletions.value = setOf("run")
        runBlocking { vm.deleteRecording(run) }
        assertEquals("Could not delete the recording.", outcome())
        export(run, ByteArrayOutputStream())
        assertNull(vm.recordingExport.value)
        assertTrue(outcome().startsWith("Could not export"))
        assertTrue(run.exists())
        vm.recordingDeletions.value = emptySet()

        val reserved = mutableListOf<Set<String>>()
        val watch =
            CoroutineScope(Dispatchers.Unconfined).launch {
                vm.recordingDeletions.collect(reserved::add)
            }
        runBlocking { vm.deleteRecording(run) }
        watch.cancel()
        assertEquals(listOf(emptySet(), setOf("run"), emptySet()), reserved)
        assertTrue(!run.exists())
        // The document picker may still return to a run that is gone, or to none at all.
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), app.filesDir.toPath())
        val wrong = listOf(link, File(root, "."), File(root, ".."), File(root, ""))
        for (gone in wrong) {
            runBlocking { vm.deleteRecording(gone) }
            assertEquals("Could not delete the recording.", outcome())
        }
        assertTrue(app.filesDir.exists() && root.exists())
        for (gone in wrong + run) {
            export(gone, ByteArrayOutputStream())
            assertTrue(outcome().startsWith("Could not export"))
        }
        assertEquals(6, documents.deleted.size)
    }

    @Test
    fun deletesOnlyThatRunAndNeverTheOneBeingRecorded() {
        val first = run("first")
        val second = run("second")
        val kept = contents(second)
        activeRecordings.value = setOf("second")
        try {
            runBlocking { vm.deleteRecording(second) }
            assertEquals("Could not delete the recording.", outcome())
            export(second, ByteArrayOutputStream())
            assertTrue(outcome().startsWith("Could not export"))
        } finally {
            activeRecordings.value = emptySet()
        }
        runBlocking { vm.deleteRecording(first) }
        assertTrue(!first.exists())
        assertArrayEquals(arrayOf("second"), root.list())
        assertEquals(kept, contents(second))
    }
}
