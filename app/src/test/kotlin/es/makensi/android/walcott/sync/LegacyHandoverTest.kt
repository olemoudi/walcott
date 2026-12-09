package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** "Leave it with them", chosen on a build that answered it by forgetting the takeover. */
class LegacyHandoverTest {

    private val leap = SyncEngine.RESTORE_VERSION_LEAP

    @Test
    fun `a handover from an older build is read as one`() {
        val old = SyncState(parentVersion = 40, supersededAtMs = 0, supersededVersion = leap + 40)
        val read = old.withLegacyHandover()
        assertTrue(read.supersededAtMs > 0 && read.handedOverAtMs > 0)
        // And so the other phone's next edit is not a new takeover.
        val next = ParentSnapshot(version = leap + 41, policyJson = "{}", parentInstanceId = "other")
        assertFalse(SyncEngine.newTakeover(read.supersededAtMs, read.supersededByInstanceId, read.supersededVersion, next))
    }

    @Test
    fun `a phone never taken over, or taken back, is left alone`() {
        val fresh = SyncState(parentVersion = 40)
        assertEquals(fresh, fresh.withLegacyHandover())
        val takenOver = SyncState(supersededAtMs = 5, supersededVersion = leap)
        assertEquals(takenOver, takenOver.withLegacyHandover())
    }
}
