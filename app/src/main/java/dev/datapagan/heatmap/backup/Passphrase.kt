package dev.datapagan.heatmap.backup

import dev.datapagan.heatmap.MAX_PHRASE_BYTES
import dev.datapagan.heatmap.MIN_PASSPHRASE
import dev.datapagan.heatmap.WrongPassphrase
import dev.datapagan.heatmap.normalized
import dev.datapagan.heatmap.unseal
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
// like one, so what was typed is also tried unchanged, but only if the first was wrong.
internal fun unlock(file: ByteArray, typed: String): ByteArray {
    val generated = asGenerated(typed)?.takeIf { it != typed }
    if (generated != null)
        try {
            return unseal(file, generated.toCharArray())
        } catch (_: WrongPassphrase) {}
    return unseal(file, typed.toCharArray())
}

// Why a person's own passphrase cannot be used, by the rules of sealing.
internal fun passphraseProblem(passphrase: String): String? {
    val phrase = normalized(passphrase.toCharArray())
    return when {
        phrase.codePointCount(0, phrase.length) < MIN_PASSPHRASE ->
            "At least $MIN_PASSPHRASE characters"
        phrase.encodeToByteArray().size > MAX_PHRASE_BYTES -> "This passphrase is too long"
        else -> null
    }
}

internal fun acceptable(typed: String, again: String) =
    typed == again && passphraseProblem(typed) == null
