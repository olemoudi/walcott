package es.makensi.android.walcott.enrollment

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The bytes adb puts on the wire, as AOSP's packages/modules/adb writes them (Apache-2.0). Pure,
 * so every piece is checked on the JVM; the sockets live in [AdbSelfClient].
 */
internal object AdbWire {

    // --- Pairing (pairing_connection.cpp, pairing.proto) ---

    const val PAIRING_VERSION: Byte = 1
    const val PAIRING_SPAKE2_MSG: Byte = 0
    const val PAIRING_PEER_INFO: Byte = 1
    const val PEER_INFO_SIZE = 8192
    const val PEER_RSA_PUB_KEY: Byte = 0

    /** SPAKE2 identities: sizeof() of the C string literals, so the trailing NUL is part of each. */
    val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
    val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)

    /** The TLS exporter label: sizeof("adb-label") = 10, NUL included. */
    const val EXPORTED_KEY_LABEL = "adb-label\u0000"
    const val EXPORTED_KEY_SIZE = 64

    /** version(1) type(1) payload size(4, big-endian). */
    fun pairingHeader(type: Byte, payloadSize: Int): ByteArray =
        ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN).put(PAIRING_VERSION).put(type).putInt(payloadSize).array()

    /** Reads one pairing packet of [expectedType]; throws on anything else. */
    fun readPairingPacket(input: InputStream, expectedType: Byte): ByteArray {
        val data = DataInputStream(input)
        val version = data.readByte()
        val type = data.readByte()
        val size = data.readInt()
        require(version == PAIRING_VERSION) { "pairing version $version" }
        require(type == expectedType) { "pairing packet type $type, expected $expectedType" }
        require(size in 1..PEER_INFO_SIZE * 2) { "pairing payload of $size bytes" }
        return ByteArray(size).also(data::readFully)
    }

    /** PeerInfo { uint8 type; uint8 data[8191]; } carrying this client's adb public key. */
    fun peerInfo(publicKey: String): ByteArray {
        val key = publicKey.toByteArray(Charsets.UTF_8)
        require(key.size < PEER_INFO_SIZE - 1)
        return ByteArray(PEER_INFO_SIZE).also {
            it[0] = PEER_RSA_PUB_KEY
            key.copyInto(it, destinationOffset = 1)
        }
    }

    /**
     * aes_128_gcm.cpp: key = HKDF-SHA256(SPAKE2 key, no salt, "adb pairing_auth aes-128-gcm key",
     * 16 bytes); nonce = the 64-bit message counter, little-endian, in the first 8 of 12 zero
     * bytes; separate counters each way; 16-byte tag appended; no AAD.
     */
    class PairingCipher(spakeKey: ByteArray) {
        private val key = SecretKeySpec(hkdfSha256(spakeKey, "adb pairing_auth aes-128-gcm key".toByteArray(), 16), "AES")
        private var encSequence = 0L
        private var decSequence = 0L

        fun encrypt(plain: ByteArray): ByteArray = run(Cipher.ENCRYPT_MODE, encSequence++, plain)

        fun decrypt(sealed: ByteArray): ByteArray = run(Cipher.DECRYPT_MODE, decSequence++, sealed)

        private fun run(mode: Int, sequence: Long, input: ByteArray): ByteArray {
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(sequence).array()
            return Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, key, GCMParameterSpec(128, nonce))
                doFinal(input)
            }
        }
    }

    /** RFC 5869 with an empty salt (which HKDF reads as HashLen zero bytes). */
    fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArrayOutputStream()
        var block = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()
            out.write(block)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    // --- The adb protocol (types.h, adb.h, transport.cpp) ---

    const val A_CNXN = 0x4e584e43
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_STLS = 0x534c5453
    const val A_VERSION = 0x01000001
    const val A_STLS_VERSION = 0x01000000
    const val MAX_PAYLOAD = 1024 * 1024

    class Packet(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray = ByteArray(0))

    /**
     * amessage: six little-endian uint32 (command, arg0, arg1, length, checksum, magic) then the
     * payload. The checksum is the byte sum; peers past A_VERSION_SKIP_CHECKSUM ignore it, and
     * older ones need it, so it is always filled in.
     */
    fun encode(packet: Packet): ByteArray =
        ByteBuffer.allocate(24 + packet.payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(packet.command).putInt(packet.arg0).putInt(packet.arg1)
            .putInt(packet.payload.size)
            .putInt(packet.payload.sumOf { it.toInt() and 0xff })
            .putInt(packet.command xor -1)
            .put(packet.payload)
            .array()

    fun readPacket(input: InputStream): Packet {
        val header = ByteArray(24).also(DataInputStream(input)::readFully)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val length = buffer.int
        buffer.int // checksum
        val magic = buffer.int
        require(magic == command xor -1) { "bad packet magic" }
        require(length in 0..MAX_PAYLOAD) { "packet of $length bytes" }
        return Packet(command, arg0, arg1, ByteArray(length).also(DataInputStream(input)::readFully))
    }

    // --- Keys (libcrypto_utils android_pubkey.cpp, adb's x509_generator.cpp) ---

    /**
     * The public key the way adbkey.pub holds it: base64 of struct RSAPublicKey { uint32
     * modulus_size_words; uint32 n0inv; uint8 modulus[256]; uint8 rr[256]; uint32 exponent; },
     * all little-endian, then a space and a name.
     */
    fun adbPublicKey(key: RSAPublicKey, name: String): String {
        val words = 64
        val n = key.modulus
        require(n.bitLength() == 2048) { "adb keys are RSA-2048" }
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32)
        val rr = BigInteger.ONE.shiftLeft(4096).mod(n)
        val struct = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(words)
            .putInt(n0inv.toInt())
            .put(Ed25519.littleEndian(n, 256))
            .put(Ed25519.littleEndian(rr, 256))
            .putInt(key.publicExponent.toInt())
            .array()
        return Base64.getEncoder().encodeToString(struct) + " " + name
    }

    /**
     * A self-signed X.509 v1 certificate for [keys], which is all adbd looks at: it compares the
     * certificate's public key with the paired one and accepts any chain.
     */
    fun selfSignedCertificate(keys: KeyPair, commonName: String, now: ZonedDateTime = ZonedDateTime.now(ZoneOffset.UTC)): ByteArray {
        val sha256WithRsa = seq(oid(byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b)), byteArrayOf(0x05, 0x00))
        val name = seq(set(seq(oid(byteArrayOf(0x55, 0x04, 0x03)), tlv(0x0c, commonName.toByteArray(Charsets.UTF_8)))))
        val utc = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'")
        val validity = seq(
            tlv(0x17, now.minusDays(1).format(utc).toByteArray()),
            tlv(0x17, now.plusYears(10).format(utc).toByteArray()),
        )
        val tbs = seq(tlv(0x02, byteArrayOf(1)), sha256WithRsa, name, validity, name, keys.public.encoded)
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(keys.private)
            update(tbs)
            sign()
        }
        return seq(tbs, sha256WithRsa, tlv(0x03, byteArrayOf(0) + signature))
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.reduce { a, b -> a + b })
    private fun set(vararg parts: ByteArray) = tlv(0x31, parts.reduce { a, b -> a + b })
    private fun oid(body: ByteArray) = tlv(0x06, body)

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val length = when {
            body.size < 0x80 -> byteArrayOf(body.size.toByte())
            body.size < 0x100 -> byteArrayOf(0x81.toByte(), body.size.toByte())
            else -> byteArrayOf(0x82.toByte(), (body.size shr 8).toByte(), body.size.toByte())
        }
        return byteArrayOf(tag.toByte()) + length + body
    }
}
