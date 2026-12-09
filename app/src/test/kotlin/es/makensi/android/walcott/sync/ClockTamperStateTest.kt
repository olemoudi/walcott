package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The rules fail closed on a moved wall clock and on a time zone picked by hand alike. */
class ClockTamperStateTest {

    private val hour = 60 * 60 * 1000L

    @Test
    fun `a zone picked by hand makes the clock untrusted`() {
        val state = SyncState(zoneShiftMs = 13 * hour)
        assertTrue(state.clockTampered)
        assertEquals(13 * hour, state.reportedClockSkewMs, "and the parent is told how far it moved")
        assertEquals(0L, state.effectiveClockSkewMs, "without touching the wall-clock correction")
    }

    @Test
    fun `a moved wall clock still does`() {
        assertTrue(SyncState(localClockDriftMs = 2 * hour).clockTampered)
    }

    @Test
    fun `nothing moved, nothing untrusted`() {
        assertFalse(SyncState().clockTampered)
        assertFalse(SyncState(zoneShiftMs = 0).clockTampered)
    }
}
