package dev.datapagan.heatmap.reconstruction

import java.io.File
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
}
