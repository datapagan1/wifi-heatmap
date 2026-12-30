package dev.datapagan.heatmap

import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.security.MessageDigest
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

private const val PHRASE = "K\u00e4ytt\u00e4j\u00e4n \u00e5ngstr\u00f6m \ud83d\udd11"
private const val WRONG = "Wrong passphrase, or the backup is damaged."

private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

// The expected bytes were made without the app, with Python cryptography 50.0.1 (OpenSSL 4.0.2):
//   h = b'WIFIHMB\x01' + bytes(range(28))  # salt is bytes 0..15, nonce 16..27
//   k = Argon2id(salt=h[8:24], length=32, iterations=3, lanes=4, memory_cost=262144).derive(p)
//   fixture = h + AESGCM(k).encrypt(h[24:], b'floor backup\x00\x01\xff', h)
// golang.org/x/crypto/argon2 0.62.0 gives the same key.
//
// Named to run first: it opens no activity, and on API 37 the emulator can crash the system about a
// second after another test closes one (#65).
class BackupDeviceTest {
    private val fixture =
        hex(
            "57494649484d4201000102030405060708090a0b0c0d0e0f1011121314151617" +
                "18191a1b3f4a05badc2f9052d0227753f7ba203f809e6c3d996ad5ca20cc6dde" +
                "53c4f0"
        )
    private val plain = "floor backup".encodeToByteArray() + byteArrayOf(0, 1, -1)

    private fun refused(block: () -> Unit) =
        assertEquals(WRONG, assertThrows(Rejected::class.java) { block() }.message)

    @Test
    fun derivesTheIndependentlyMadeKey() {
        assertArrayEquals(
            hex("96cf31eb5b7e3314f9738150d712c34b73a470285af2ada4dfb99bee01737598"),
            Argon2.key(PHRASE.encodeToByteArray(), ByteArray(16) { it.toByte() }),
        )
    }

    @Test
    fun opensTheFixtureAndRefusesAWrongPassphraseOrTag() {
        assertArrayEquals(plain, unseal(fixture, PHRASE.toCharArray()))
        // The empty and the longest passphrase that reach the native code.
        for (wrong in listOf("not the passphrase", "", "a".repeat(MAX_PHRASE_BYTES))) refused {
            unseal(fixture, wrong.toCharArray())
        }
        val flipped = fixture.copyOf()
        flipped[flipped.lastIndex] = (flipped.last().toInt() xor 1).toByte()
        refused { unseal(flipped, PHRASE.toCharArray()) }
    }

    // Shows whether the heap holds the largest backup. Running out fails with the memory message.
    @Test
    fun roundTripOfTheLargestBackup() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val flags = instrumentation.targetContext.applicationInfo.flags
        val heap =
            "Heap limit ${Runtime.getRuntime().maxMemory() shr 20} MiB, large heap " +
                "${flags and ApplicationInfo.FLAG_LARGE_HEAP != 0}"
        val status = Bundle()
        status.putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$heap\n")
        instrumentation.sendStatus(0, status)
        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        var zip: ByteArray? = Random(0).nextBytes(MAX_BACKUP_BYTES)
        val expected = digest(zip!!)
        val sealed = seal(zip, PHRASE.toCharArray())
        zip = null
        assertArrayEquals(expected, digest(unseal(sealed, PHRASE.toCharArray())))
    }
}
