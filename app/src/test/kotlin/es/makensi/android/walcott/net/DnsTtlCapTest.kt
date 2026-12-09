package es.makensi.android.walcott.net

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

/**
 * Lowering the lifetimes of a forwarded answer, so the phone's shared cache cannot hand one app
 * what this filter decided per app (see DnsMessage.capTtls). Built on wire-format answers of the
 * shapes resolvers really send: compressed names, a CNAME chain into A and AAAA records, an EDNS
 * OPT record, and an NXDOMAIN carrying its SOA.
 */
class DnsTtlCapTest {

    private class Wire {
        private val out = ByteArrayOutputStream()
        val size get() = out.size()
        fun u8(v: Int) = apply { out.write(v and 0xFF) }
        fun u16(v: Int) = apply { u8(v shr 8); u8(v) }
        fun u32(v: Long) = apply { u16((v shr 16).toInt()); u16(v.toInt()) }
        fun name(vararg labels: String) = apply {
            labels.forEach { u8(it.length); it.forEach { c -> u8(c.code) } }
            u8(0)
        }
        fun labelsThenPointer(pointer: Int, vararg labels: String) = apply {
            labels.forEach { u8(it.length); it.forEach { c -> u8(c.code) } }
            u16(0xC000 or pointer)
        }
        fun pointer(at: Int) = apply { u16(0xC000 or at) }
        fun bytes(): ByteArray = out.toByteArray()
    }

    /** "www.youtube.com" → CNAME youtube-ui.l.google.com → A + AAAA, with an OPT; TTLs 300/300/3600. */
    private fun youtubeAnswer(): Pair<ByteArray, List<Int>> {
        val w = Wire()
        w.u16(0xBEEF).u16(0x8180).u16(1).u16(3).u16(0).u16(1)
        val qname = w.size // 12
        w.name("www", "youtube", "com").u16(1).u16(1)
        val ttlOffsets = mutableListOf<Int>()
        // CNAME, owner compressed to the question.
        w.pointer(qname).u16(5).u16(1)
        ttlOffsets += w.size
        w.u32(300)
        val rdStart = w.size + 2
        val target = Wire().labelsThenPointer(0, "youtube-ui", "l", "google").bytes()
        // The target ends in a pointer to "com" inside the question: 12 + 4 ("www") + 8 ("youtube").
        target[target.size - 1] = (qname + 4 + 8).toByte()
        w.u16(target.size)
        target.forEach { w.u8(it.toInt()) }
        // A, owner compressed to the CNAME target.
        w.pointer(rdStart).u16(1).u16(1)
        ttlOffsets += w.size
        w.u32(300).u16(4).u8(142).u8(250).u8(184).u8(14)
        // AAAA, same owner.
        w.pointer(rdStart).u16(28).u16(1)
        ttlOffsets += w.size
        w.u32(3600).u16(16)
        repeat(16) { w.u8(it) }
        // OPT: root owner, UDP size 1232, the DO bit in the "TTL".
        w.u8(0).u16(41).u16(1232).u32(0x00008000).u16(0)
        return w.bytes() to ttlOffsets
    }

    private fun ttlAt(message: ByteArray, at: Int): Long =
        ((message[at].toLong() and 0xFF) shl 24) or ((message[at + 1].toLong() and 0xFF) shl 16) or
            ((message[at + 2].toLong() and 0xFF) shl 8) or (message[at + 3].toLong() and 0xFF)

    @Test
    fun `every record's lifetime is capped, through compressed names, for A and AAAA alike`() {
        val (answer, ttls) = youtubeAnswer()
        val capped = DnsMessage.capTtls(answer, 5)
        ttls.forEach { assertEquals(5L, ttlAt(capped, it)) }
        assertEquals(answer.size, capped.size, "the same length, so a TCP length prefix still holds")
    }

    @Test
    fun `nothing but the lifetimes changes, and the OPT record is left alone`() {
        val (answer, ttls) = youtubeAnswer()
        val capped = DnsMessage.capTtls(answer, 5)
        val untouched = answer.indices.filter { i -> ttls.none { i in it until it + 4 } }
        untouched.forEach { assertEquals(answer[it], capped[it], "byte $it changed") }
        // The OPT's flags (the DO bit) sit in its TTL field; they must survive.
        assertEquals(0x00008000L, ttlAt(capped, answer.size - 6))
    }

    @Test
    fun `a lifetime already short is kept as it is`() {
        val w = Wire()
        w.u16(1).u16(0x8180).u16(1).u16(1).u16(0).u16(0)
        w.name("a", "example").u16(1).u16(1)
        w.pointer(12).u16(1).u16(1).u32(2).u16(4).u32(0x01020304)
        val answer = w.bytes()
        assertSame(answer, DnsMessage.capTtls(answer, 5), "nothing to do, nothing copied")
    }

    @Test
    fun `an NXDOMAIN's negative lifetime is capped through its SOA`() {
        val w = Wire()
        w.u16(7).u16(0x8183).u16(1).u16(0).u16(1).u16(0)
        w.name("nope", "example", "com").u16(1).u16(1)
        // SOA for example.com, compressed into the question.
        w.pointer(12 + 5).u16(6).u16(1)
        val soaTtl = w.size
        w.u32(900)
        val rdata = Wire().name("ns", "example", "com").name("admin", "example", "com")
            .u32(1).u32(7200).u32(3600).u32(1209600).u32(900).bytes()
        w.u16(rdata.size)
        rdata.forEach { w.u8(it.toInt()) }
        val capped = DnsMessage.capTtls(w.bytes(), 5)
        assertEquals(5L, ttlAt(capped, soaTtl))
    }

    @Test
    fun `an answer that cannot be walked is relayed exactly as it came`() {
        val (answer, _) = youtubeAnswer()
        // Cut through the AAAA record: the records before it may be capped, nothing is mangled.
        val cut = answer.copyOf(answer.size - 30)
        val capped = DnsMessage.capTtls(cut, 5)
        assertEquals(cut.size, capped.size)
        // A header claiming records that are not there.
        val liar = byteArrayOf(0, 1, 0x81.toByte(), 0x80.toByte(), 0, 0, 0, 5, 0, 0, 0, 0)
        assertSame(liar, DnsMessage.capTtls(liar, 5))
        // A label type nobody uses.
        val odd = liar.copyOf().also { it[7] = 1 } + byteArrayOf(0x40, 0, 0)
        assertSame(odd, DnsMessage.capTtls(odd, 5))
    }

    @Test
    fun `framed for TCP it is the same message behind the same prefix`() {
        val (answer, _) = youtubeAnswer()
        val framed = byteArrayOf((answer.size shr 8).toByte(), answer.size.toByte()) + answer
        val capped = DnsMessage.capTtls(framed.copyOfRange(2, framed.size), 5)
        val reframed = byteArrayOf((capped.size shr 8).toByte(), capped.size.toByte()) + capped
        assertArrayEquals(framed.copyOfRange(0, 2), reframed.copyOfRange(0, 2))
    }
}
