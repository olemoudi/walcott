package es.makensi.android.walcott.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * A pairing code a person can type, for a phone that cannot scan the pairing QR (no camera, or a
 * camera nobody can point at the parent's screen).
 *
 * The [PairingPayload] itself is hundreds of characters of base64 — nobody types that on a 4"
 * music player. So the parent shows twelve symbols instead and leaves the payload on the relay,
 * sealed: the code names the topic it waits on and the key that opens it (see [rendezvous]), and
 * the phone that types the code reads the topic, opens the envelope and goes on exactly as if it
 * had scanned the QR.
 *
 * Same trust as the QR: whoever sees the parent's screen can join. What is new is the copy on the
 * relay, which stays there for as long as the relay keeps messages (ntfy.sh: 12 h). Finding it
 * takes guessing the topic, and opening it the key, both derived from 55 random bits through
 * PBKDF2; and it is only honoured for [VALID_FOR_SEC] after the relay stamped it.
 *
 * The alphabet is Crockford's base32 (no I, L, O, U), so what looks like a 1 or a 0 reads as one,
 * and the last symbol is a Luhn mod 32 check: every single mistyped symbol and nearly every swap
 * of two neighbours is caught on the phone, before anything goes over the network.
 */
object PairingCode {

    const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** Symbols in a code, the check symbol included: three groups of four. */
    const val LENGTH = 12

    /** How long after the relay stamped an envelope a phone may still join with it. */
    const val VALID_FOR_SEC = 30L * 60

    /** How far a relay's "now" may trail its own stamp before the envelope looks forged. */
    private const val CLOCK_SKEW_SEC = 120L

    private const val DATA_LENGTH = LENGTH - 1
    private const val ENVELOPE_PREFIX = "walcottjoin1:"
    private const val TOPIC_PREFIX = "walcott-join-"
    private const val TOPIC_BYTES = 16
    private const val KEY_BYTES = 32

    /**
     * PBKDF2 cost. The code already carries 55 random bits, so this is defence in depth for the
     * copy left on the relay, not what keeps it safe — and it runs once per attempt on a slow
     * music player, where a few hundred milliseconds is the most anybody should wait.
     */
    private const val KDF_ITERATIONS = 100_000
    private val KDF_SALT = "walcott/pairing-code/v1".toByteArray()

    private val json = Json { ignoreUnknownKeys = true }

    /** What the code leads to: where the envelope waits, and the key that opens it. */
    class Rendezvous(val topic: String, val key: SecretKey)

    /** A message read from the rendezvous topic, with the relay's stamp on it. */
    data class Posted(val text: String, val timeSec: Long)

    /** What a phone made of what was typed. */
    sealed interface Entry {
        /** Not all of it typed yet: say nothing. */
        data object Incomplete : Entry

        /** Complete, and not a code this app could have shown: a symbol is wrong. */
        data object Typo : Entry

        /** A code, in its canonical form (no dashes, upper case). */
        data class Valid(val code: String) : Entry
    }

    @Serializable
    private data class Envelope(val pairing: String)

    fun generate(random: SecureRandom = SecureRandom()): String {
        val data = buildString { repeat(DATA_LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }
        return data + checkSymbol(data)
    }

    /** [code] the way a person reads it out: `ABCD-EFGH-JKMN`. */
    fun display(code: String): String = code.chunked(4).joinToString("-")

    fun read(typed: String): Entry {
        val symbols = buildString {
            for (char in typed.uppercase()) {
                when (char) {
                    ' ', '-' -> Unit
                    'O' -> append('0')
                    'I', 'L' -> append('1')
                    else -> append(char)
                }
            }
        }
        if (symbols.length > LENGTH) return Entry.Typo
        if (symbols.any { it !in ALPHABET }) return Entry.Typo
        if (symbols.length < LENGTH) return Entry.Incomplete
        val data = symbols.substring(0, DATA_LENGTH)
        return if (checkSymbol(data) == symbols.last()) Entry.Valid(symbols) else Entry.Typo
    }

    /**
     * Luhn mod N over [ALPHABET]. Doubling every other symbol and folding the result back into one
     * symbol is a permutation of the alphabet, so a single wrong symbol always changes the sum; a
     * swap of neighbours is missed only for the pair 0/Z.
     */
    fun checkSymbol(data: String): Char {
        val n = ALPHABET.length
        var factor = 2
        var sum = 0
        for (index in data.indices.reversed()) {
            var addend = factor * ALPHABET.indexOf(data[index])
            factor = if (factor == 2) 1 else 2
            addend = addend / n + addend % n
            sum += addend
        }
        return ALPHABET[(n - sum % n) % n]
    }

    fun rendezvous(code: String): Rendezvous {
        val spec = PBEKeySpec(code.toCharArray(), KDF_SALT, KDF_ITERATIONS, (TOPIC_BYTES + KEY_BYTES) * 8)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        val topic = TOPIC_PREFIX + bytes.copyOfRange(0, TOPIC_BYTES).joinToString("") { "%02x".format(it) }
        val key = SecretKeySpec(bytes.copyOfRange(TOPIC_BYTES, TOPIC_BYTES + KEY_BYTES), "AES")
        return Rendezvous(topic, key)
    }

    /** [payload] sealed under [code], as the text to publish on the code's topic. */
    fun seal(payload: PairingPayload, code: String): String = sealWith(payload, rendezvous(code).key)

    fun sealWith(payload: PairingPayload, key: SecretKey): String {
        val plain = json.encodeToString(Envelope.serializer(), Envelope(payload.encode())).toByteArray()
        return ENVELOPE_PREFIX + FamilyCrypto.toB64(FamilyCrypto.encrypt(key, plain))
    }

    private fun openWith(sealed: String, key: SecretKey): PairingPayload? {
        if (!sealed.startsWith(ENVELOPE_PREFIX)) return null
        return runCatching {
            val plain = FamilyCrypto.decrypt(key, FamilyCrypto.fromB64(sealed.removePrefix(ENVELOPE_PREFIX)))
            PairingPayload.decode(json.decodeFromString(Envelope.serializer(), String(plain)).pairing)
        }.getOrNull()
    }

    /**
     * Whether an envelope the relay stamped at [publishedAtSec] may still be used at [relayNowSec].
     * Both on the relay's clock: a music player straight out of a factory reset may think it is
     * 2020, and the parent's phone is not the one asking.
     */
    fun isFresh(publishedAtSec: Long, relayNowSec: Long): Boolean {
        val age = relayNowSec - publishedAtSec
        return age in -CLOCK_SKEW_SEC..VALID_FOR_SEC
    }

    /**
     * The payload behind [rendezvous] among what its topic holds: the newest fresh envelope that
     * opens. Takes the code already derived, because the derivation is the slow part.
     * Anyone may publish on a public topic, so whatever does not open is ignored, not an error.
     */
    fun find(messages: List<Posted>, rendezvous: Rendezvous, relayNowSec: Long): PairingPayload? =
        messages
            .filter { isFresh(it.timeSec, relayNowSec) }
            .sortedByDescending { it.timeSec }
            .firstNotNullOfOrNull { openWith(it.text, rendezvous.key) }
}
