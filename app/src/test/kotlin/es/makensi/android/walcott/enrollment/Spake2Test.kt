package es.makensi.android.walcott.enrollment

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.security.MessageDigest

class Spake2Test {

    private val alice = "adb pair client\u0000".toByteArray()
    private val bob = "adb pair server\u0000".toByteArray()
    private val password = "123456".toByteArray() + ByteArray(64) { it.toByte() }

    private fun exchange(
        alicePassword: ByteArray = password,
        bobPassword: ByteArray = password,
        bobSeesAliceAs: ByteArray = alice,
        aliceHack: Boolean = true,
        bobHack: Boolean = true,
    ): Pair<ByteArray?, ByteArray?> {
        val a = Spake2(Spake2.Role.ALICE, alice, bob, passwordScalarHack = aliceHack)
        val b = Spake2(Spake2.Role.BOB, bob, bobSeesAliceAs, passwordScalarHack = bobHack)
        val aMsg = a.generateMessage(alicePassword)
        val bMsg = b.generateMessage(bobPassword)
        return a.processMessage(bMsg) to b.processMessage(aMsg)
    }

    @Test
    fun `both sides derive the same key from the same password`() {
        val (a, b) = exchange()
        assertNotNull(a)
        assertEquals(64, a!!.size)
        assertArrayEquals(a, b)
    }

    @Test
    fun `a wrong password gives different keys`() {
        val (a, b) = exchange(bobPassword = "654321".toByteArray())
        assertFalse(a!!.contentEquals(b))
    }

    @Test
    fun `wrong names give different keys`() {
        val (a, b) = exchange(bobSeesAliceAs = "someone else".toByteArray())
        assertFalse(a!!.contentEquals(b))
    }

    @Test
    fun `the password scalar hack interoperates with peers without it, as in BoringSSL`() {
        // BoringSSL's OldAlice/OldBob tests: the hack only adds multiples of the group order.
        val (a1, b1) = exchange(aliceHack = false)
        assertArrayEquals(a1, b1)
        val (a2, b2) = exchange(bobHack = false)
        assertArrayEquals(a2, b2)
    }

    @Test
    fun `a message that is not a point is refused`() {
        val a = Spake2(Spake2.Role.ALICE, alice, bob)
        a.generateMessage(password)
        // y = 2 has no x on the curve.
        val notAPoint = ByteArray(32).also { it[0] = 2 }
        assertNull(a.processMessage(notAPoint))
        assertNull(Spake2(Spake2.Role.ALICE, alice, bob).also { it.generateMessage(password) }.processMessage(ByteArray(31)))
    }

    @Test
    fun `M and N are the points BoringSSL documents`() {
        // spake25519.cc's comment gives both coordinates and the encoding.
        val n = Ed25519.decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!
        assertEquals(BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"), n.x)
        assertEquals(BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"), n.y)
        val m = Ed25519.decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!
        assertEquals(BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"), m.x)
        assertEquals(BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"), m.y)
        assertEquals(n, Spake2.N)
        assertEquals(m, Spake2.M)
    }

    @Test
    fun `M and N come from their seeds the way BoringSSL generated them`() {
        assertArrayEquals(Ed25519.encode(Spake2.N), genpoint("edwards25519 point generation seed (N)"))
        assertArrayEquals(Ed25519.encode(Spake2.M), genpoint("edwards25519 point generation seed (M)"))
    }

    @Test
    fun `the base point has the documented order`() {
        assertEquals(Ed25519.IDENTITY, Ed25519.multiply(Ed25519.L, Ed25519.B))
        // And encodes to the standard Ed25519 base point.
        assertArrayEquals(hex("5866666666666666666666666666666666666666666666666666666666666666"), Ed25519.encode(Ed25519.B))
    }

    @Test
    fun `encoding round-trips`() {
        val point = Ed25519.multiply(BigInteger.valueOf(123456789), Ed25519.B)
        assertEquals(point, Ed25519.decode(Ed25519.encode(point)))
    }

    /** BoringSSL's genpoint: hash the seed, re-hash until it decodes; the encoding of that point. */
    private fun genpoint(seed: String): ByteArray {
        var v = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
        while (true) {
            Ed25519.decode(v)?.let { return Ed25519.encode(it) }
            v = MessageDigest.getInstance("SHA-256").digest(v)
        }
    }

    private fun hex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
