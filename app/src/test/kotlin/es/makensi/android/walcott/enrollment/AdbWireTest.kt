package es.makensi.android.walcott.enrollment

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class AdbWireTest {

    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    @Test
    fun `the pairing header is version, type and a big-endian size`() {
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 0, 32), AdbWire.pairingHeader(AdbWire.PAIRING_SPAKE2_MSG, 32))
        assertArrayEquals(byteArrayOf(1, 1, 0, 0, 0x20, 0x10), AdbWire.pairingHeader(AdbWire.PAIRING_PEER_INFO, 8208))
    }

    @Test
    fun `a pairing packet reads back, and the wrong type is refused`() {
        val payload = ByteArray(32) { it.toByte() }
        val wire = AdbWire.pairingHeader(AdbWire.PAIRING_SPAKE2_MSG, 32) + payload
        assertArrayEquals(payload, AdbWire.readPairingPacket(ByteArrayInputStream(wire), AdbWire.PAIRING_SPAKE2_MSG))
        assertThrows(IllegalArgumentException::class.java) {
            AdbWire.readPairingPacket(ByteArrayInputStream(wire), AdbWire.PAIRING_PEER_INFO)
        }
    }

    @Test
    fun `peer info is 8192 bytes, typed as an RSA key`() {
        val info = AdbWire.peerInfo("abc name")
        assertEquals(8192, info.size)
        assertEquals(0.toByte(), info[0])
        assertEquals("abc name", String(info, 1, 8))
        assertEquals(0.toByte(), info[9])
    }

    @Test
    fun `HKDF matches RFC 5869 test case 3`() {
        val okm = AdbWire.hkdfSha256(ByteArray(22) { 0x0b }, ByteArray(0), 42)
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            okm.joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun `the pairing cipher counts messages each way`() {
        val key = ByteArray(64) { it.toByte() }
        val alice = AdbWire.PairingCipher(key)
        val bob = AdbWire.PairingCipher(key)
        val first = alice.encrypt("one".toByteArray())
        val second = alice.encrypt("one".toByteArray())
        assertFalse(first.contentEquals(second), "the nonce must move between messages")
        assertEquals(3 + 16, first.size)
        assertEquals("one", String(bob.decrypt(first)))
        assertEquals("one", String(bob.decrypt(second)))
        // Out of order is a different nonce, and the tag says so.
        val third = alice.encrypt("x".toByteArray())
        val fourth = alice.encrypt("y".toByteArray())
        assertThrows(Exception::class.java) { bob.decrypt(fourth) }
        assertTrue(third.isNotEmpty())
    }

    @Test
    fun `the first message is sealed under nonce zero`() {
        val key = ByteArray(64) { 7 }
        val sealed = AdbWire.PairingCipher(key).encrypt("hi".toByteArray())
        val aes = javax.crypto.spec.SecretKeySpec(
            AdbWire.hkdfSha256(key, "adb pairing_auth aes-128-gcm key".toByteArray(), 16), "AES",
        )
        val plain = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").run {
            init(javax.crypto.Cipher.DECRYPT_MODE, aes, javax.crypto.spec.GCMParameterSpec(128, ByteArray(12)))
            doFinal(sealed)
        }
        assertEquals("hi", String(plain))
    }

    @Test
    fun `a packet round-trips with its magic and checksum`() {
        val packet = AdbWire.Packet(AdbWire.A_OPEN, 1, 0, "shell:id\u0000".toByteArray())
        val wire = AdbWire.encode(packet)
        val header = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbWire.A_OPEN, header.getInt(0))
        assertEquals(9, header.getInt(12))
        assertEquals("shell:id\u0000".toByteArray().sumOf { it.toInt() and 0xff }, header.getInt(16))
        assertEquals(AdbWire.A_OPEN xor -1, header.getInt(20))
        val read = AdbWire.readPacket(ByteArrayInputStream(wire))
        assertEquals(AdbWire.A_OPEN, read.command)
        assertEquals(1, read.arg0)
        assertArrayEquals(packet.payload, read.payload)
    }

    @Test
    fun `a packet with a bad magic is refused`() {
        val wire = AdbWire.encode(AdbWire.Packet(AdbWire.A_OKAY, 1, 2))
        wire[20] = 0
        assertThrows(IllegalArgumentException::class.java) { AdbWire.readPacket(ByteArrayInputStream(wire)) }
    }

    @Test
    fun `the adb public key carries the modulus and Montgomery constants`() {
        val public = keys.public as RSAPublicKey
        val text = AdbWire.adbPublicKey(public, "walcott@phone")
        assertTrue(text.endsWith(" walcott@phone"))
        val struct = ByteBuffer.wrap(Base64.getDecoder().decode(text.substringBefore(' '))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(524, struct.capacity())
        assertEquals(64, struct.int)
        val n0inv = struct.int.toLong() and 0xffffffffL
        val modulus = ByteArray(256).also { struct.get(it) }
        val rr = ByteArray(256).also { struct.get(it) }
        val exponent = struct.int
        val n = Ed25519.fromLittleEndian(modulus)
        assertEquals(public.modulus, n)
        // n0inv = -1/n mod 2^32
        assertEquals(BigInteger.ONE.shiftLeft(32) - BigInteger.ONE, (n * BigInteger.valueOf(n0inv)).mod(BigInteger.ONE.shiftLeft(32)))
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(n), Ed25519.fromLittleEndian(rr))
        assertEquals(65537, exponent)
    }

    @Test
    fun `the certificate parses, is self-signed and carries the key`() {
        val der = AdbWire.selfSignedCertificate(keys, "Walcott")
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        assertEquals(keys.public, cert.publicKey)
        cert.verify(keys.public)
        cert.checkValidity()
        assertEquals(cert.issuerX500Principal, cert.subjectX500Principal)
    }
}
