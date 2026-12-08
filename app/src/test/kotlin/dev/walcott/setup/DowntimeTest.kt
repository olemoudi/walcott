package dev.walcott.setup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The screen-on time Walcott was not running for (see [Downtime]). */
class DowntimeTest {

    private val min = 60_000L

    @Test
    fun `the window opens after the boot's grace, or when the last process ended`() {
        assertEquals(1_000L + Downtime.BOOT_GRACE_MS, Downtime.windowStart(bootWallMs = 1_000L, lastExitMs = 0))
        // Killed in the middle of the day: the window opens at the kill.
        assertEquals(50 * min, Downtime.windowStart(bootWallMs = 0, lastExitMs = 50 * min))
        // A death from before this boot does not reach back past it.
        assertEquals(100 * min + Downtime.BOOT_GRACE_MS, Downtime.windowStart(100 * min, lastExitMs = 10 * min))
        // Installed (or updated) mid-day: a phone in use all morning has nothing to report.
        assertEquals(
            300 * min + Downtime.BOOT_GRACE_MS,
            Downtime.windowStart(bootWallMs = 0, lastExitMs = 0, installedAtMs = 300 * min),
        )
    }

    @Test
    fun `screen-on time is summed between transitions`() {
        val events = listOf(
            ScreenEvent(10 * min, interactive = true),
            ScreenEvent(25 * min, interactive = false),
            ScreenEvent(40 * min, interactive = true),
        )
        // 15 minutes, then on again from 40 until now at 50.
        assertEquals(25 * min, Downtime.interactiveMs(events, fromMs = 0, toMs = 50 * min))
    }

    @Test
    fun `a window that opens with the screen on counts from its start`() {
        val events = listOf(ScreenEvent(20 * min, interactive = false))
        assertEquals(10 * min, Downtime.interactiveMs(events, fromMs = 10 * min, toMs = 30 * min))
    }

    @Test
    fun `no transitions at all is taken as off, never as a phone in use`() {
        assertEquals(0L, Downtime.interactiveMs(emptyList(), fromMs = 0, toMs = 60 * min))
        assertEquals(0L, Downtime.interactiveMs(listOf(ScreenEvent(5, true)), fromMs = 10, toMs = 5))
    }

    @Test
    fun `transitions outside the window are ignored`() {
        val events = listOf(ScreenEvent(1 * min, true), ScreenEvent(70 * min, false))
        assertEquals(0L, Downtime.interactiveMs(events, fromMs = 10 * min, toMs = 60 * min))
    }

    @Test
    fun `a few minutes of use are not worth a report`() {
        assertNull(Downtime.reportableMinutes(4 * min))
        assertEquals(5, Downtime.reportableMinutes(5 * min))
        assertEquals(42, Downtime.reportableMinutes(42 * min + 30_000))
    }

    @Test
    fun `a report is shown for a week`() {
        assertTrue(Downtime.shown(atMs = 1_000, nowMs = 1_000 + Downtime.SHOWN_FOR_MS - 1))
        assertFalse(Downtime.shown(atMs = 1_000, nowMs = 1_000 + Downtime.SHOWN_FOR_MS))
        assertFalse(Downtime.shown(atMs = 0, nowMs = 5))
    }
}
