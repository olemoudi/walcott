package es.makensi.android.walcott.enrollment

import java.math.BigInteger

/**
 * The edwards25519 group, just enough of it for [Spake2]: affine points, the complete addition
 * law, double-and-add, and the standard 32-byte encoding.
 *
 * Deliberately the naive version: BigInteger arithmetic with a modular inverse per addition. It
 * runs a handful of scalar multiplications once, while a phone is being enrolled, so a few tens of
 * milliseconds are irrelevant and being obviously right is not. Not constant-time either, which is
 * acceptable for the same reason: the secrets live for one pairing on the device itself.
 */
internal object Ed25519 {

    /** BigInteger.TWO is API 33. */
    private val TWO: BigInteger = BigInteger.valueOf(2)

    val P: BigInteger = TWO.pow(255) - BigInteger.valueOf(19)

    /** Order of the prime-order subgroup. */
    val L: BigInteger = TWO.pow(252) + BigInteger("27742317777372353535851937790883648493")

    private val D: BigInteger = BigInteger.valueOf(-121665).mod(P) * BigInteger.valueOf(121666).modInverse(P) % P

    /** A square root of -1 mod P. */
    private val SQRT_M1: BigInteger = TWO.modPow((P - BigInteger.ONE) / BigInteger.valueOf(4), P)

    data class Point(val x: BigInteger, val y: BigInteger)

    val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE)

    /** The standard base point: y = 4/5, x even. */
    val B: Point = run {
        val y = BigInteger.valueOf(4) * BigInteger.valueOf(5).modInverse(P) % P
        Point(recoverX(y, sign = 0)!!, y)
    }

    fun add(a: Point, b: Point): Point {
        val xx = a.x * b.x % P
        val yy = a.y * b.y % P
        val dxy = D * xx % P * yy % P
        val x = (a.x * b.y + b.x * a.y) % P * (BigInteger.ONE + dxy).modInverse(P) % P
        val y = (yy + xx) % P * (BigInteger.ONE - dxy).mod(P).modInverse(P) % P
        return Point(x, y)
    }

    fun negate(a: Point): Point = Point((P - a.x).mod(P), a.y)

    fun subtract(a: Point, b: Point): Point = add(a, negate(b))

    /** [k]·[point] for any non-negative k, not reduced mod [L]: the cofactor matters to [Spake2]. */
    fun multiply(k: BigInteger, point: Point): Point {
        require(k.signum() >= 0)
        var result = IDENTITY
        for (bit in k.bitLength() - 1 downTo 0) {
            result = add(result, result)
            if (k.testBit(bit)) result = add(result, point)
        }
        return result
    }

    /** y little-endian, with the low bit of x in the top bit. */
    fun encode(point: Point): ByteArray {
        val bytes = littleEndian(point.y, 32)
        if (point.x.testBit(0)) bytes[31] = (bytes[31].toInt() or 0x80).toByte()
        return bytes
    }

    /** The point [bytes] encodes, or null when there is none (x² is not a square). */
    fun decode(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val sign = (bytes[31].toInt() shr 7) and 1
        val yBytes = bytes.copyOf().also { it[31] = (it[31].toInt() and 0x7f).toByte() }
        val y = fromLittleEndian(yBytes).mod(P)
        val x = recoverX(y, sign) ?: return null
        return Point(x, y)
    }

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        val yy = y * y % P
        val xx = (yy - BigInteger.ONE).mod(P) * (D * yy + BigInteger.ONE).modInverse(P) % P
        var x = xx.modPow((P + BigInteger.valueOf(3)) / BigInteger.valueOf(8), P)
        if ((x * x - xx).mod(P).signum() != 0) x = x * SQRT_M1 % P
        if ((x * x - xx).mod(P).signum() != 0) return null
        if (x.testBit(0) != (sign == 1)) x = (P - x).mod(P)
        return x
    }

    fun littleEndian(value: BigInteger, size: Int): ByteArray {
        val bigEndian = value.toByteArray().dropWhile { it == 0.toByte() }
        require(bigEndian.size <= size)
        return ByteArray(size).also { out -> bigEndian.reversed().forEachIndexed { i, b -> out[i] = b } }
    }

    fun fromLittleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())
}
