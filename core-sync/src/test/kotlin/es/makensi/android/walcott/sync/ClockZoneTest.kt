package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.ZonedDateTime
import java.time.ZoneId

/** A time zone picked by hand moves the local clock the rules are read on, and the wall clock not at all. */
class ClockZoneTest {

    private val hour = 60 * 60 * 1000L

    /** A winter evening in Madrid (UTC+1). */
    private val winter = ZonedDateTime.of(2026, 1, 15, 21, 0, 0, 0, ZoneId.of("Europe/Madrid")).toInstant().toEpochMilli()

    @Test
    fun `madrid to kiritimati is thirteen hours forward`() {
        assertEquals(13 * hour, ClockGuard.zoneShiftMs("Europe/Madrid", "Pacific/Kiritimati", winter))
    }

    @Test
    fun `and back is backwards`() {
        assertEquals(-13 * hour, ClockGuard.zoneShiftMs("Pacific/Kiritimati", "Europe/Madrid", winter))
    }

    @Test
    fun `the same zone is no move, whatever summer time does`() {
        val summer = ZonedDateTime.of(2026, 7, 15, 21, 0, 0, 0, ZoneId.of("Europe/Madrid")).toInstant().toEpochMilli()
        assertEquals(0L, ClockGuard.zoneShiftMs("Europe/Madrid", "Europe/Madrid", summer))
        assertEquals(0L, ClockGuard.zoneShiftMs("Europe/Madrid", "Europe/Paris", summer), "a neighbour with the same clock")
    }

    @Test
    fun `an unknown zone measures nothing`() {
        assertNull(ClockGuard.zoneShiftMs("", "Europe/Madrid", winter))
        assertNull(ClockGuard.zoneShiftMs("Europe/Madrid", "Not/AZone", winter))
    }

    private val madrid = "Europe/Madrid"
    private val kiritimati = "Pacific/Kiritimati"

    @Test
    fun `a zone picked by hand past the threshold is tampering`() {
        val v = ClockGuard.judgeZone(madrid, madrid, kiritimati, zoneFromNetwork = false, atMs = winter)
        assertEquals(13 * hour, v.shiftMs)
        assertEquals(madrid, v.anchorZone, "a hand-picked zone never becomes the reference")
    }

    @Test
    fun `turning automatic zone on without the zone changing keeps the verdict`() {
        // Airplane mode, no SIM: automatic zone on and nothing to set it from.
        val v = ClockGuard.judgeZone(madrid, kiritimati, kiritimati, zoneFromNetwork = true, atMs = winter)
        assertEquals(13 * hour, v.shiftMs)
        assertEquals(madrid, v.anchorZone)
    }

    @Test
    fun `a zone the network changes is travel, and becomes the reference`() {
        val v = ClockGuard.judgeZone(madrid, madrid, kiritimati, zoneFromNetwork = true, atMs = winter)
        assertEquals(0L, v.shiftMs)
        assertEquals(kiritimati, v.anchorZone)
        // And from a standing verdict: the network putting the phone where it really is clears it.
        val back = ClockGuard.judgeZone(madrid, kiritimati, "America/New_York", zoneFromNetwork = true, atMs = winter)
        assertEquals(0L, back.shiftMs)
        assertEquals("America/New_York", back.anchorZone)
    }

    @Test
    fun `putting the zone back clears it`() {
        val v = ClockGuard.judgeZone(madrid, kiritimati, madrid, zoneFromNetwork = false, atMs = winter)
        assertEquals(0L, v.shiftMs)
    }

    @Test
    fun `a hand-picked neighbour with the same clock today is not adopted`() {
        // Same offset in winter, different summer-time rules: no move now, and no new reference.
        val v = ClockGuard.judgeZone(madrid, madrid, "Africa/Lagos", zoneFromNetwork = false, atMs = winter)
        assertEquals(0L, v.shiftMs)
        assertEquals(madrid, v.anchorZone)
        val summer = ZonedDateTime.of(2026, 7, 15, 21, 0, 0, 0, ZoneId.of(madrid)).toInstant().toEpochMilli()
        val later = ClockGuard.judgeZone(v.anchorZone, v.lastZone, "Africa/Lagos", zoneFromNetwork = false, atMs = summer)
        assertEquals(-hour, later.shiftMs, "in summer the hand-picked zone is an hour behind, and that is a move")
    }

    @Test
    fun `the first look takes the zone in hand`() {
        val v = ClockGuard.judgeZone("", "", kiritimati, zoneFromNetwork = false, atMs = winter)
        assertEquals(kiritimati, v.anchorZone)
        assertEquals(0L, v.shiftMs)
    }

    @Test
    fun `a quarter of an hour is the line`() {
        // Kathmandu (+5:45) against Kolkata (+5:30): exactly the threshold, so it counts.
        val v = ClockGuard.judgeZone("Asia/Kolkata", "Asia/Kolkata", "Asia/Kathmandu", zoneFromNetwork = false, atMs = winter)
        assertEquals(15 * 60 * 1000L, v.shiftMs)
        // Under it — two zones on the same clock — is none.
        val same = ClockGuard.judgeZone("Europe/Madrid", "Europe/Madrid", "Europe/Paris", zoneFromNetwork = false, atMs = winter)
        assertEquals(0L, same.shiftMs)
    }
}
