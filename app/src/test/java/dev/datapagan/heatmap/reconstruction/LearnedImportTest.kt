package dev.datapagan.heatmap.reconstruction

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LearnedImportTest {
    @get:Rule val folder = TemporaryFolder()

    private fun specFor(name: String, bytes: ByteArray): VerifiedFileSpec {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sha = digest.joinToString("") { "%02x".format(it) }
        return VerifiedFileSpec(name, bytes.size.toLong(), sha)
    }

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

    @Test
    fun verifiedImportIsIdempotentAndReplacesCorruptedFileAtomically() {
        val root = File(folder.root, "verified")
        val payload = "verified-model-bytes".toByteArray()
        val spec = specFor("part.onnx", payload)
        val specs = listOf(spec)

        assertEquals(spec, importVerifiedFile(payload.inputStream(), root, specs) {})
        val target = spec.file(root)
        assertArrayEquals(payload, target.readBytes())
        val sentinelTime = 1_000_000L
        assertTrue(target.setLastModified(sentinelTime))

        // Re-importing the exact verified file returns without replacing it.
        assertEquals(spec, importVerifiedFile(payload.inputStream(), root, specs) {})
        assertEquals(sentinelTime, target.lastModified())
        assertEquals(listOf(spec.name), root.list()!!.toList())

        // Same-length corruption is never replaced by an unverified payload.
        val sameLengthCorrupt = ByteArray(payload.size) { 'X'.code.toByte() }
        target.writeBytes(sameLengthCorrupt)
        assertThrows(IllegalArgumentException::class.java) {
            importVerifiedFile("wrong".byteInputStream(), root, specs) {}
        }
        assertArrayEquals(sameLengthCorrupt, target.readBytes())

        // A verified import atomically replaces the corrupted file.
        assertEquals(spec, importVerifiedFile(payload.inputStream(), root, specs) {})
        assertArrayEquals(payload, target.readBytes())
        assertEquals(listOf(spec.name), root.list()!!.toList())

        // Wrong-length corruption is also replaced atomically by a verified import.
        target.writeBytes("short".toByteArray())
        assertEquals(spec, importVerifiedFile(payload.inputStream(), root, specs) {})
        assertArrayEquals(payload, target.readBytes())
        assertEquals(listOf(spec.name), root.list()!!.toList())
    }

    @Test
    fun checkpointBeforeRenameCancelsWithoutReplacing() {
        val root = File(folder.root, "cancel-rename")
        val payload = "verified-model-bytes".toByteArray()
        val corrupt = ByteArray(payload.size) { 'C'.code.toByte() }
        val spec = specFor("part.onnx", payload)
        val specs = listOf(spec)
        assertTrue(root.mkdirs())
        val target = spec.file(root)
        target.writeBytes(corrupt)

        var totalCheckpoints = 0
        importVerifiedFile(payload.inputStream(), root, specs) { totalCheckpoints++ }
        assertTrue(totalCheckpoints >= 2)
        assertArrayEquals(payload, target.readBytes())

        target.writeBytes(corrupt)
        var count = 0
        assertThrows(InterruptedException::class.java) {
            importVerifiedFile(payload.inputStream(), root, specs) {
                count++
                if (count == totalCheckpoints) throw InterruptedException("cancelled before rename")
            }
        }
        assertArrayEquals(corrupt, target.readBytes())
        assertEquals(listOf(spec.name), root.list()!!.toList())
    }

    @Test
    fun nonRegularTargetAndSymlinkAreRefused() {
        val payload = "verified-model-bytes".toByteArray()
        val spec = specFor("part.onnx", payload)
        val specs = listOf(spec)

        // Directory at the target path is refused without leaving temp files behind.
        val dirRoot = File(folder.root, "dir-target")
        val dirTarget = spec.file(dirRoot)
        assertTrue(dirTarget.mkdirs())
        assertThrows(IllegalStateException::class.java) {
            importVerifiedFile(payload.inputStream(), dirRoot, specs) {}
        }
        assertEquals(listOf(spec.name), dirRoot.list()!!.toList())

        // Symlink at the target path is refused.
        val linkRoot = File(folder.root, "link-target")
        assertTrue(linkRoot.mkdirs())
        val outside = File(folder.root, "outside.bin").apply { writeBytes(payload) }
        val targetLink = spec.file(linkRoot).toPath()
        Files.createSymbolicLink(targetLink, outside.toPath())
        assertThrows(IllegalStateException::class.java) {
            importVerifiedFile(payload.inputStream(), linkRoot, specs) {}
        }
        assertTrue(Files.isSymbolicLink(targetLink))
        assertEquals(listOf(spec.name), linkRoot.list()!!.toList())

        // Symlinked folder is refused by both import and importedNetworks.
        val realFolder = File(folder.root, "real-folder").apply { assertTrue(mkdirs()) }
        val part = NetworkPart.UPRIGHT_FIRST
        java.io.RandomAccessFile(part.file(realFolder), "rw").use { it.setLength(part.bytes) }
        val folderLink = File(folder.root, "folder-link")
        Files.createSymbolicLink(folderLink.toPath(), realFolder.toPath())
        assertTrue(importedNetworks(folderLink).isEmpty())
        assertThrows(IllegalStateException::class.java) {
            importVerifiedFile(payload.inputStream(), folderLink, specs) {}
        }
    }
}
