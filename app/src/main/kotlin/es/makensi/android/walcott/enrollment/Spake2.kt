package es.makensi.android.walcott.enrollment

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * BoringSSL's SPAKE2 over edwards25519 (crypto/curve25519/spake25519.cc, Apache-2.0), which is
 * what Android's wireless debugging pairs with: the six digits in Settings plus the TLS channel's
 * exported keying material are the password, and both sides end up with the same 64-byte key only
 * if they typed the same digits.
 *
 * Ported to match byte for byte, quirks included: the private scalar is a multiple of eight, the
 * password scalar is raised by multiples of the group order until it is one too (BoringSSL's fix
 * for an old copy-paste bug, kept on by default and harmless to peers without it), and the key is
 * SHA-512 over length-prefixed names, messages, shared point and password hash, in Alice/Bob order.
 * adb's host is Alice ("adb pair client"), the device Bob ("adb pair server").
 */
internal class Spake2(
    private val role: Role,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    private val passwordScalarHack: Boolean = true,
    private val random: SecureRandom = SecureRandom(),
) {
    enum class Role { ALICE, BOB }

    private var privateKey: BigInteger? = null
    private var passwordScalar: BigInteger = BigInteger.ZERO
    private var passwordHash: ByteArray = ByteArray(0)
    private var myMessage: ByteArray = ByteArray(0)

    /** This side's 32-byte message. Once per instance. */
    fun generateMessage(password: ByteArray): ByteArray {
        check(privateKey == null) { "message already generated" }
        val seed = ByteArray(64).also(random::nextBytes)
        val private = Ed25519.fromLittleEndian(seed).mod(Ed25519.L).shiftLeft(3)
        privateKey = private

        passwordHash = MessageDigest.getInstance("SHA-512").digest(password)
        var scalar = Ed25519.fromLittleEndian(passwordHash).mod(Ed25519.L)
        if (passwordScalarHack) {
            // Each step reads the value the previous one left, as BoringSSL does.
            if (scalar.testBit(0)) scalar += Ed25519.L
            if (scalar.testBit(1)) scalar += Ed25519.L.shiftLeft(1)
            if (scalar.testBit(2)) scalar += Ed25519.L.shiftLeft(2)
        }
        passwordScalar = scalar

        val mask = Ed25519.multiply(scalar, if (role == Role.ALICE) M else N)
        myMessage = Ed25519.encode(Ed25519.add(Ed25519.multiply(private, Ed25519.B), mask))
        return myMessage.copyOf()
    }

    /** The shared 64-byte key from the peer's message, or null when it is not a point. */
    fun processMessage(theirMessage: ByteArray): ByteArray? {
        val private = checkNotNull(privateKey) { "generate this side's message first" }
        if (theirMessage.size != 32) return null
        val qStar = Ed25519.decode(theirMessage) ?: return null
        val peersMask = Ed25519.multiply(passwordScalar, if (role == Role.ALICE) N else M)
        val shared = Ed25519.encode(Ed25519.multiply(private, Ed25519.subtract(qStar, peersMask)))

        val sha = MessageDigest.getInstance("SHA-512")
        fun update(data: ByteArray) {
            sha.update(Ed25519.littleEndian(BigInteger.valueOf(data.size.toLong()), 8))
            sha.update(data)
        }
        if (role == Role.ALICE) {
            update(myName); update(theirName); update(myMessage); update(theirMessage)
        } else {
            update(theirName); update(myName); update(theirMessage); update(myMessage)
        }
        update(shared)
        update(passwordHash)
        return sha.digest()
    }

    companion object {
        /** BoringSSL's M and N, as documented in spake25519.cc (checked against their seeds in the tests). */
        val M: Ed25519.Point = Ed25519.decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!
        val N: Ed25519.Point = Ed25519.decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!

        private fun hex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
