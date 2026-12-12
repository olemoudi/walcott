package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.SecureRandom

class PairingCodeTest {

    private val payload = PairingPayload(
        topic = "walcott-abc",
        familyKeyB64 = FamilyCrypto.toB64(FamilyCrypto.generateFamilyKey().encoded),
        parentPublicKeyB64 = FamilyCrypto.toB64(FamilyCrypto.generateSigningKeyPair().public.encoded),
        childId = "c1",
        childName = "Ana",
        familyName = "Moudis",
    )

    @Test
    fun `a generated code is twelve symbols of the alphabet and passes its own check`() {
        repeat(200) {
            val code = PairingCode.generate()
            assertEquals(PairingCode.LENGTH, code.length)
            assertTrue(code.all { it in PairingCode.ALPHABET }, code)
            assertEquals(PairingCode.Entry.Valid(code), PairingCode.read(code))
        }
    }

    @Test
    fun `display groups the code in fours and reading it back ignores the dashes`() {
        val code = PairingCode.generate()
        val shown = PairingCode.display(code)
        assertEquals(14, shown.length)
        assertEquals('-', shown[4])
        assertEquals('-', shown[9])
        assertEquals(PairingCode.Entry.Valid(code), PairingCode.read(shown))
    }

    @Test
    fun `reading forgives case, spaces and the letters that look like digits`() {
        val code = codeWith("0011ABCDEFG")
        val typed = code.lowercase().replace('0', 'o').replace("1", "l").chunked(3).joinToString(" ")
        assertEquals(PairingCode.Entry.Valid(code), PairingCode.read(typed))
        assertEquals(PairingCode.Entry.Valid(code), PairingCode.read(code.replace('1', 'I')))
    }

    @Test
    fun `a short entry is incomplete, not wrong`() {
        assertEquals(PairingCode.Entry.Incomplete, PairingCode.read(""))
        assertEquals(PairingCode.Entry.Incomplete, PairingCode.read("ABCD-EFGH"))
    }

    @Test
    fun `a symbol outside the alphabet is a typo`() {
        assertEquals(PairingCode.Entry.Typo, PairingCode.read("ABCD-EFGH-JKU0"))
        assertEquals(PairingCode.Entry.Typo, PairingCode.read("ABCD-EFGH-JK*0"))
    }

    @Test
    fun `an entry longer than a code is a typo`() {
        val code = PairingCode.generate()
        assertEquals(PairingCode.Entry.Typo, PairingCode.read(code + "0"))
    }

    @Test
    fun `every single wrong symbol is caught before going to the network`() {
        val random = SecureRandom()
        repeat(50) {
            val code = PairingCode.generate(random)
            for (position in code.indices) {
                for (symbol in PairingCode.ALPHABET) {
                    if (symbol == code[position]) continue
                    val typo = code.substring(0, position) + symbol + code.substring(position + 1)
                    assertEquals(PairingCode.Entry.Typo, PairingCode.read(typo), "$code -> $typo")
                }
            }
        }
    }

    @Test
    fun `swapping two neighbouring symbols is caught`() {
        val random = SecureRandom()
        var swaps = 0
        var caught = 0
        repeat(200) {
            val code = PairingCode.generate(random)
            for (position in 0 until code.length - 1) {
                if (code[position] == code[position + 1]) continue
                val swapped = code.substring(0, position) + code[position + 1] + code[position] + code.substring(position + 2)
                swaps++
                if (PairingCode.read(swapped) == PairingCode.Entry.Typo) caught++
            }
        }
        // Luhn mod N misses exactly one pair of symbols per position (see PairingCode.checkSymbol).
        assertTrue(caught >= swaps * 99 / 100, "caught $caught of $swaps swaps")
    }

    @Test
    fun `the rendezvous is deterministic per code and differs between codes`() {
        val code = PairingCode.generate()
        val first = PairingCode.rendezvous(code)
        val again = PairingCode.rendezvous(code)
        assertEquals(first.topic, again.topic)
        assertTrue(first.key.encoded.contentEquals(again.key.encoded))
        assertNotEquals(first.topic, PairingCode.rendezvous(PairingCode.generate()).topic)
    }

    @Test
    fun `the topic is one ntfy accepts and says nothing about the family`() {
        val topic = PairingCode.rendezvous(PairingCode.generate()).topic
        assertTrue(topic.length <= 64, topic)
        assertTrue(topic.all { it.isLetterOrDigit() || it == '-' || it == '_' }, topic)
        assertFalse(topic.contains("walcott-abc"))
    }

    @Test
    fun `the topic is not the key`() {
        val rendezvous = PairingCode.rendezvous(PairingCode.generate())
        assertFalse(rendezvous.topic.contains(FamilyCrypto.toB64(rendezvous.key.encoded)))
    }

    @Test
    fun `a sealed payload opens with its code`() {
        val code = PairingCode.generate()
        val sealed = PairingCode.seal(payload, code)
        assertEquals(payload, open(sealed, code))
    }

    @Test
    fun `the sealed text does not carry the payload in the clear`() {
        val code = PairingCode.generate()
        val sealed = PairingCode.seal(payload, code)
        assertFalse(sealed.contains("Ana"))
        assertFalse(sealed.contains(payload.familyKeyB64))
        assertFalse(sealed.contains(PairingPayload.decode(payload.encode())!!.topic))
    }

    @Test
    fun `another code cannot open it`() {
        val sealed = PairingCode.seal(payload, PairingCode.generate())
        assertNull(open(sealed, PairingCode.generate()))
    }

    @Test
    fun `a tampered envelope does not open`() {
        val code = PairingCode.generate()
        val sealed = PairingCode.seal(payload, code)
        val last = sealed.last()
        val tampered = sealed.dropLast(1) + (if (last == 'A') 'B' else 'A')
        assertNull(open(tampered, code))
    }

    @Test
    fun `text that is not an envelope does not open`() {
        val code = PairingCode.generate()
        assertNull(open("hello", code))
        assertNull(open(payload.encode(), code))
        assertNull(open("walcottjoin1:not-base64!!", code))
    }

    @Test
    fun `freshness is judged on the relay's clock`() {
        val published = 1_800_000_000L
        assertTrue(PairingCode.isFresh(publishedAtSec = published, relayNowSec = published))
        assertTrue(PairingCode.isFresh(published, published + PairingCode.VALID_FOR_SEC))
        assertFalse(PairingCode.isFresh(published, published + PairingCode.VALID_FOR_SEC + 1))
        // A relay whose clock is a little behind its own stamp is not "from the future".
        assertTrue(PairingCode.isFresh(published, published - 30))
        assertFalse(PairingCode.isFresh(published, published - 3_600))
    }

    @Test
    fun `the newest fresh envelope wins`() {
        val code = PairingCode.generate()
        val older = payload.copy(childName = "Old")
        val messages = listOf(
            PairingCode.Posted(PairingCode.seal(older, code), timeSec = 1_000),
            PairingCode.Posted("noise", timeSec = 1_100),
            PairingCode.Posted(PairingCode.seal(payload, code), timeSec = 1_200),
        )
        assertEquals(payload, PairingCode.find(messages, PairingCode.rendezvous(code), relayNowSec = 1_300))
    }

    @Test
    fun `an expired envelope is not found`() {
        val code = PairingCode.generate()
        val messages = listOf(PairingCode.Posted(PairingCode.seal(payload, code), timeSec = 1_000))
        assertNull(PairingCode.find(messages, PairingCode.rendezvous(code), relayNowSec = 1_000 + PairingCode.VALID_FOR_SEC + 1))
    }

    /** What a phone that typed [code] makes of [sealed], found on the relay a moment after it was left. */
    private fun open(sealed: String, code: String): PairingPayload? =
        PairingCode.find(listOf(PairingCode.Posted(sealed, timeSec = 1_000)), PairingCode.rendezvous(code), relayNowSec = 1_000)

    /** [data] (11 symbols) completed with its check symbol. */
    private fun codeWith(data: String): String = data + PairingCode.checkSymbol(data)
}
