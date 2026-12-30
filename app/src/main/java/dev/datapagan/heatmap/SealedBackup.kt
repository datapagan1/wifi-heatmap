package dev.datapagan.heatmap

import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// The encrypted format is described in docs/developer/data-model.md.
private val magic = "WIFIHMB".encodeToByteArray()
private const val SEALED_VERSION = 1
private const val SALT_BYTES = 16
private const val NONCE_BYTES = 12
private const val TAG_BYTES = 16
private const val HEADER_BYTES = 7 + 1 + SALT_BYTES + NONCE_BYTES
private const val NONCE_AT = HEADER_BYTES - NONCE_BYTES
private const val KEY_BYTES = 32
internal const val MIN_PASSPHRASE = 12
// Fixed by the format, and by the buffer in argon2key.cpp.
internal const val MAX_PHRASE_BYTES = 1024
// Argon2 error codes from argon2.h.
private const val ARGON2_OK = 0
private const val ARGON2_MEMORY_ALLOCATION_ERROR = -22
private const val NO_MEMORY =
    "Your phone did not have enough free memory. Close other apps and try again."
// A backup's contents plus room for the ZIP's own records.
internal const val MAX_SEALED_ZIP = MAX_BACKUP_BYTES + (1 shl 20)
internal const val MAX_SEALED_BYTES = HEADER_BYTES + MAX_SEALED_ZIP + TAG_BYTES

// The same passphrase can be typed composed or decomposed, depending on the keyboard.
internal fun normalized(passphrase: CharArray) =
    Normalizer.normalize(java.nio.CharBuffer.wrap(passphrase), Normalizer.Form.NFC)

// Argon2id with the cost fixed in argon2key.cpp. It belongs to the format version and is never read
// from the file, or an edited file could lower it or stall the phone.
internal object Argon2 {
    init {
        System.loadLibrary("walls")
    }

    // Writes [key] and returns ARGON2_OK, or leaves it alone and returns an Argon2 error code.
    private external fun derive(passphrase: ByteArray, salt: ByteArray, key: ByteArray): Int

    // One at a time: each derivation takes 256 MiB.
    @Synchronized
    fun key(passphrase: ByteArray, salt: ByteArray): ByteArray {
        val key = ByteArray(KEY_BYTES)
        return when (val result = derive(passphrase, salt, key)) {
            ARGON2_OK -> key
            ARGON2_MEMORY_ALLOCATION_ERROR -> throw Rejected(NO_MEMORY)
            else -> error("Argon2 error $result")
        }
    }
}

// The tag did not match, which a damaged file causes too.
internal class WrongPassphrase : Rejected("Wrong passphrase, or the backup is damaged.")

// The Java heap can run out too: the whole backup is held in memory.
internal inline fun <T> inMemory(block: () -> T) =
    try {
        block()
    } catch (_: OutOfMemoryError) {
        throw Rejected(NO_MEMORY)
    }

private fun cipher(mode: Int, passphrase: String, header: ByteArray): Cipher {
    val utf8 = passphrase.encodeToByteArray()
    var key: ByteArray? = null
    try {
        accept(utf8.size <= MAX_PHRASE_BYTES, "This passphrase is too long.")
        key = Argon2.key(utf8, header.copyOfRange(magic.size + 1, NONCE_AT))
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            val nonce = GCMParameterSpec(TAG_BYTES * Byte.SIZE_BITS, header, NONCE_AT, NONCE_BYTES)
            init(mode, SecretKeySpec(key, "AES"), nonce)
            updateAAD(header, 0, HEADER_BYTES)
        }
    } finally {
        key?.fill(0)
        utf8.fill(0)
    }
}

internal fun isSealed(bytes: ByteArray) =
    bytes.size >= magic.size && magic.indices.all { bytes[it] == magic[it] }

internal fun seal(zip: ByteArray, passphrase: CharArray): ByteArray = inMemory {
    accept(zip.size <= MAX_SEALED_ZIP, "This floor is too large to back up.")
    val phrase = normalized(passphrase)
    // Code points, so that an emoji counts once, as does a letter typed with a separate accent.
    accept(
        phrase.codePointCount(0, phrase.length) >= MIN_PASSPHRASE,
        "Use a passphrase of at least $MIN_PASSPHRASE characters.",
    )
    val random = SecureRandom()
    val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
    val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
    val header = magic + SEALED_VERSION.toByte() + salt + nonce
    // Derive first, so that the output is not held while Argon2 has its 256 MiB.
    val cipher = cipher(Cipher.ENCRYPT_MODE, phrase, header)
    val out = header.copyOf(HEADER_BYTES + zip.size + TAG_BYTES)
    cipher.doFinal(zip, 0, zip.size, out, HEADER_BYTES)
    out
}

internal fun unseal(file: ByteArray, passphrase: CharArray): ByteArray = inMemory {
    accept(isSealed(file), "This is not an encrypted floor backup.")
    val version = file.getOrNull(magic.size)?.toUByte()?.toInt() ?: 0
    accept(version <= SEALED_VERSION, "This backup needs a newer version of the app.")
    accept(version == SEALED_VERSION && file.size >= HEADER_BYTES + TAG_BYTES)
    accept(file.size <= MAX_SEALED_BYTES, "The backup is too large.")
    val cipher = cipher(Cipher.DECRYPT_MODE, normalized(passphrase), file)
    // One doFinal, so that no plaintext exists outside the cipher before the tag is verified.
    // A wrong passphrase and a damaged file fail in the same way.
    try {
        cipher.doFinal(file, HEADER_BYTES, file.size - HEADER_BYTES)
    } catch (_: AEADBadTagException) {
        throw WrongPassphrase()
    }
}
