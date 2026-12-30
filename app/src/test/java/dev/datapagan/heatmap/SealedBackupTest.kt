package dev.datapagan.heatmap

import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

private const val NOT_SEALED = "This is not an encrypted floor backup."
private const val INVALID = "This is not a valid floor backup."
private const val NEWER = "This backup needs a newer version of the app."
private const val WRONG = "Wrong passphrase, or the backup is damaged."
private const val TOO_LARGE = "The backup is too large."
private const val NO_MEMORY =
    "Your phone did not have enough free memory. Close other apps and try again."

private const val COMPOSED = "K\u00e4ytt\u00e4j\u00e4n \u00e5ngstr\u00f6m \ud83d\udd11"
private const val DECOMPOSED = "Ka\u0308ytta\u0308ja\u0308n a\u030angstro\u0308m \ud83d\udd11"

// NOT a key derivation. The host JVM cannot load the library, so Robolectric swaps the native
// method
// for this. The real one is checked in argon2_test.cpp and BackupDeviceTest.
@Implements(className = "dev.datapagan.heatmap.Argon2")
class FakeArgon2 {
    @Implementation
    fun derive(passphrase: ByteArray, salt: ByteArray, key: ByteArray): Int {
        check(mayDerive) { "Derived a key for a refused input" }
        assertTrue(Thread.holdsLock(Argon2))
        derived++
        if (result == 1) throw OutOfMemoryError()
        if (result == 0)
            MessageDigest.getInstance("SHA-256").digest(salt + passphrase).copyInto(key)
        return result
    }

    companion object {
        var mayDerive = true
        var result = 0
        var derived = 0
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    shadows = [FakeArgon2::class],
    instrumentedPackages = ["dev.datapagan.heatmap.Argon2"],
)
class SealedBackupTest {
    private val plain = "floor backup".encodeToByteArray() + byteArrayOf(0, 1, -1)

    // Made independently of the app with Python:
    //   p = 'K\u00e4ytt\u00e4j\u00e4n \u00e5ngstr\u00f6m \U0001F511'  # NFC
    //   h = b'WIFIHMB\x01' + bytes(range(28))  # salt is bytes 0..15, nonce 16..27
    //   k = hashlib.sha256(h[8:24] + p.encode()).digest()  # the fake above
    //   print((h + AESGCM(k).encrypt(h[24:], b'floor backup\x00\x01\xff', h)).hex())
    private val fixture =
        ("57494649484d4201000102030405060708090a0b0c0d0e0f1011121314151617" +
                "18191a1b36bcb675d292b40d3956f69d058e7791dfcfe0bae69b92daf48b43d0" +
                "bb03da")
            .chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()

    private val phrase
        get() = COMPOSED.toCharArray()

    private fun open(file: ByteArray, passphrase: CharArray = phrase) = unseal(file, passphrase)

    // For input that must be refused before any key is derived.
    private fun unopened(file: ByteArray) {
        FakeArgon2.mayDerive = false
        try {
            unseal(file, phrase)
        } finally {
            FakeArgon2.mayDerive = true
        }
    }

    private fun refused(reason: String, block: () -> Unit) =
        assertEquals(reason, assertThrows(Rejected::class.java) { block() }.message)

    private fun ByteArray.flip(at: Int, mask: Int = 1) =
        copyOf().also { it[at] = (it[at].toInt() xor mask).toByte() }

    @Test
    fun opensIndependentlyMadeFileWithEitherUnicodeForm() {
        for (form in listOf(COMPOSED, DECOMPOSED)) {
            assertArrayEquals(plain, open(fixture, form.toCharArray()))
        }
    }

    @Test
    fun everySealIsFreshAndOpens() {
        val a = seal(plain, phrase)
        val b = seal(plain, phrase)
        assertTrue(isSealed(a))
        assertFalse(a.copyOfRange(8, 24).contentEquals(b.copyOfRange(8, 24)))
        assertFalse(a.copyOfRange(24, 36).contentEquals(b.copyOfRange(24, 36)))
        assertArrayEquals(plain, open(a))
        assertArrayEquals(plain, open(b))
    }

    @Test
    fun wrongPassphraseAndChangedBytesAreRefused() {
        refused(WRONG) { open(fixture, "not the passphrase".toCharArray()) }
        refused(WRONG) { open(fixture, CharArray(0)) }
        for (i in 0..6) refused(NOT_SEALED) { unopened(fixture.flip(i)) }
        refused(INVALID) { unopened(fixture.flip(7)) } // version 0
        refused(NEWER) { unopened(fixture.flip(7, 2)) } // version 3
        refused(NEWER) { unopened(fixture.flip(7, 0x80)) }
        // Salt, nonce, ciphertext and tag.
        for (i in 8..fixture.lastIndex) refused(WRONG) { open(fixture.flip(i)) }
    }

    @Test
    fun otherLengthsAndFilesAreRefused() {
        for (n in 0..6) refused(NOT_SEALED) { unopened(fixture.copyOf(n)) }
        for (n in 7..51) refused(INVALID) { unopened(fixture.copyOf(n)) }
        for (n in 52..fixture.size + 1) {
            if (n != fixture.size) refused(WRONG) { open(fixture.copyOf(n)) }
        }
        val zip = byteArrayOf(0x50, 0x4b, 3, 4) + ByteArray(60)
        assertFalse(isSealed(zip))
        refused(NOT_SEALED) { unopened(zip) }
    }

    @Test
    fun sizeIsCheckedBeforeTheKeyIsDerived() {
        val largest = fixture.copyOf(MAX_SEALED_BYTES + 1)
        refused(TOO_LARGE) { unopened(largest) }
        refused(WRONG) { open(largest.copyOf(MAX_SEALED_BYTES)) }
        FakeArgon2.mayDerive = false
        refused("This floor is too large to back up.") {
            seal(ByteArray(MAX_SEALED_ZIP + 1), phrase)
        }
        FakeArgon2.mayDerive = true
    }

    @Test
    fun shortPassphrasesAreNotUsedToSeal() {
        // The last two are 22 and 12 chars, but 11 code points after normalization.
        FakeArgon2.mayDerive = false
        for (short in listOf("elevenchars", "a\u0308".repeat(11), "ten chars!\ud83d\udd11")) {
            refused("Use a passphrase of at least 12 characters.") {
                seal(plain, short.toCharArray())
            }
        }
        FakeArgon2.mayDerive = true
        val twelve = "twelve chars".toCharArray()
        assertArrayEquals(plain, open(seal(plain, twelve), twelve))
        assertEquals("twelve chars", String(twelve)) // The caller's array is left alone.
    }

    @Test
    fun overlongPassphrasesAreRefusedBeforeTheKeyIsDerived() {
        // Two bytes each in UTF-8.
        val longest = "\u00e4".repeat(MAX_PHRASE_BYTES / 2)
        assertArrayEquals(plain, open(seal(plain, longest.toCharArray()), longest.toCharArray()))
        val tooLong = (longest + "a").toCharArray()
        FakeArgon2.mayDerive = false
        refused("This passphrase is too long.") { seal(plain, tooLong) }
        refused("This passphrase is too long.") { open(fixture, tooLong) }
    }

    @Test
    fun tooLittleMemoryForTheKeyIsReported() {
        // ARGON2_MEMORY_ALLOCATION_ERROR and a full Java heap.
        for (failure in listOf(-22, 1)) {
            FakeArgon2.result = failure
            refused(NO_MEMORY) { seal(plain, phrase) }
            refused(NO_MEMORY) { open(fixture) }
        }
        FakeArgon2.result = -1
        assertThrows(IllegalStateException::class.java) { seal(plain, phrase) }
    }

    @Before
    fun resetFake() {
        FakeArgon2.mayDerive = true
        FakeArgon2.result = 0
    }
}
