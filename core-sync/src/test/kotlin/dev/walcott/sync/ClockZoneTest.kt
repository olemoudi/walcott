package dev.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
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

    @Test
    fun `a zone picked by hand past the threshold is tampering`() {
        assertTrue(ClockGuard.zoneChangeIsTampering(13 * hour, zoneFromNetwork = false))
        assertTrue(ClockGuard.zoneChangeIsTampering(-hour, zoneFromNetwork = false))
    }

    @Test
    fun `a phone that travelled with automatic time zone is not`() {
        assertFalse(ClockGuard.zoneChangeIsTampering(13 * hour, zoneFromNetwork = true))
    }

    @Test
    fun `a move under the threshold is not`() {
        assertFalse(ClockGuard.zoneChangeIsTampering(0, zoneFromNetwork = false))
        assertFalse(ClockGuard.zoneChangeIsTampering(10 * 60 * 1000L, zoneFromNetwork = false))
    }
}
