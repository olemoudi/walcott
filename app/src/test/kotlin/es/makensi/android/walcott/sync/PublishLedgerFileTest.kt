package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The ledger file, now one relay per line, and the single line every phone already has on disk. */
class PublishLedgerFileTest {

    @Test
    fun `a file from before relays were counted apart is the hosted relay's`() {
        val days = PublishLedger.parseFile("20500 12 1 0 1771200000000")
        assertEquals(mapOf(RelayServer.DEFAULT to LedgerDay(20500, 12, 1, 0, 1771200000000)), days)
    }

    @Test
    fun `each relay keeps its own day`() {
        val days = PublishLedger.parseFile(
            "https://ntfy.sh 20500 240 3 1771286400000 1771200000000\nhttps://relay.example.org 20500 7 0 0 1771200000000\n",
        )
        assertEquals(240, days.getValue("https://ntfy.sh").sent)
        assertEquals(1771286400000, days.getValue("https://ntfy.sh").quotaUntilMs)
        assertEquals(7, days.getValue("https://relay.example.org").sent)
    }

    @Test
    fun `anything unreadable is a fresh count, not a crash`() {
        assertEquals(emptyMap<String, LedgerDay>(), PublishLedger.parseFile(null))
        assertEquals(emptyMap<String, LedgerDay>(), PublishLedger.parseFile("garbage"))
        assertEquals(emptyMap<String, LedgerDay>(), PublishLedger.parseFile("https://x.example 1 2"))
    }
}
