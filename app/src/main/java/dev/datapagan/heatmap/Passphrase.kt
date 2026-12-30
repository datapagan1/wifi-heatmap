package dev.datapagan.heatmap

import java.security.SecureRandom

// Crockford's Base32: no I, L, O or U. 28 characters are 140 random bits.
private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
private const val GENERATED_CHARS = 28
private const val GROUP = 4

internal fun generatedPassphrase(random: SecureRandom = SecureRandom()) =
    CharArray(GENERATED_CHARS) { ALPHABET[random.nextInt(ALPHABET.length)] }
        .concatToString()
        .chunked(GROUP)
        .joinToString("-")

// What [typed] would be as a generated passphrase, or null if it cannot be one.
private fun asGenerated(typed: String) =
    typed
        .filterNot { it.isWhitespace() || it.category == CharCategory.DASH_PUNCTUATION }
        .uppercase()
        .replace('O', '0')
        .replace('I', '1')
        .replace('L', '1')
        .takeIf { it.length == GENERATED_CHARS && it.all(ALPHABET::contains) }
        ?.chunked(GROUP)
        ?.joinToString("-")

// A generated passphrase opens however its groups and letters are typed. A person's own may look
// like one, so what was typed is also tried unchanged.
internal fun unlock(file: ByteArray, typed: String): ByteArray {
    fun attempt(phrase: String) = runCatching { unseal(file, phrase.toCharArray()) }
    val first = asGenerated(typed) ?: typed
    var result = attempt(first)
    if (result.isFailure && first != typed) result = attempt(typed)
    return result.getOrThrow()
}

// Counted as sealing counts it.
internal fun longEnough(passphrase: String) =
    normalized(passphrase.toCharArray()).let { it.codePointCount(0, it.length) } >= MIN_PASSPHRASE

internal fun acceptable(typed: String, again: String) = longEnough(typed) && typed == again
