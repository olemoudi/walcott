package es.makensi.android.walcott.sync

import java.security.PrivateKey
import java.security.PublicKey
import javax.crypto.SecretKey

/**
 * A signature and the bytes it covers, sealed together under the family key.
 *
 * The plaintext inside the AES-GCM box is `[1-byte format][1-byte signature length][signature]
 * [body]`, the signature being ECDSA over `context + body`. Decrypting comes first — AES-GCM
 * authenticates, so only a holder of the family key can have produced the box — and only then is
 * the body read for the facts that pick the key to verify it with. The [context] keeps a
 * signature made for one use from being replayed as another (an envelope as a re-connection
 * code, say).
 *
 * Shared by the envelope that hides its metadata from the relay ([SyncProtocol]) and the
 * re-connection code ([RepointCode]).
 */
internal object Sealed {

    private const val FORMAT: Byte = 1

    fun seal(familyKey: SecretKey, body: ByteArray, signingKey: PrivateKey?, context: ByteArray): ByteArray {
        val signature = signingKey?.let { FamilyCrypto.sign(it, context + body) } ?: ByteArray(0)
        require(signature.size <= 255) { "signature too long" }
        val plaintext = byteArrayOf(FORMAT, signature.size.toByte()) + signature + body
        return FamilyCrypto.encrypt(familyKey, plaintext)
    }

    /** The opened box: its body, and the signature over it (empty when unsigned). */
    class Opened(val body: ByteArray, val signature: ByteArray) {
        fun verifiedBy(key: PublicKey, context: ByteArray): Boolean =
            signature.isNotEmpty() && FamilyCrypto.verify(key, context + body, signature)
    }

    /** Null for anything that is not a box sealed with [familyKey] in a format this build reads. */
    fun open(familyKey: SecretKey, blob: ByteArray): Opened? {
        val plaintext = runCatching { FamilyCrypto.decrypt(familyKey, blob) }.getOrNull() ?: return null
        if (plaintext.size < 2 || plaintext[0] != FORMAT) return null
        val sigLen = plaintext[1].toInt() and 0xff
        if (plaintext.size < 2 + sigLen) return null
        return Opened(
            body = plaintext.copyOfRange(2 + sigLen, plaintext.size),
            signature = plaintext.copyOfRange(2, 2 + sigLen),
        )
    }
}
