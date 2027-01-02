package dev.datapagan.heatmap.reconstruction

import java.io.File
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LearnedImportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun otherFilesAndCancelledImportsLeaveNothing() {
        val root = File(folder.root, "networks")
        assertThrows(IllegalArgumentException::class.java) {
            importNetwork("something else".byteInputStream(), root) {}
        }
        // Never ends, as a broken provider might.
        val endless =
            object : InputStream() {
                override fun read() = 0

                override fun read(b: ByteArray, off: Int, len: Int) = len
            }
        assertThrows(IllegalArgumentException::class.java) { importNetwork(endless, root) {} }
        assertThrows(InterruptedException::class.java) {
            importNetwork("x".byteInputStream(), root) { throw InterruptedException() }
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test
    fun missingAndDamagedFilesAreRefused() {
        assertThrows(IllegalStateException::class.java) { networkFiles(folder.root, true) {} }
        for (part in NetworkPart.entries.filter { it.upright }) {
            java.io.RandomAccessFile(part.file(folder.root), "rw").use { it.setLength(part.bytes) }
        }
        assertEquals(2, importedNetworks(folder.root).size)
        val error =
            assertThrows(IllegalStateException::class.java) { networkFiles(folder.root, true) {} }
        assertTrue(error.message!!.contains("damaged"))
    }

    /** With `-PtrialNetworks=FOLDER`, which has the four files under any name. */
    @Test
    fun realFilesAreRecognisedByTheirContent() {
        val files = System.getProperty("trialNetworks")?.let { File(it).listFiles() }
        assumeTrue("The network files are not in the repository", files != null)
        val sizes = NetworkPart.entries.map { it.bytes }
        for (file in files!!.filter { it.length() in sizes }) {
            file.inputStream().use { importNetwork(it, folder.root) {} }
        }
        assertEquals(NetworkPart.entries.toSet(), importedNetworks(folder.root))
        assertEquals(NetworkPart.entries.size, folder.root.listFiles()!!.size)
        for (upright in listOf(true, false)) {
            val found = networkFiles(folder.root, upright) {}
            assertEquals(2, found.models.map { it.name }.distinct().size)
            assertTrue(found.files.first.length() > found.files.second.length())
        }
    }
}
