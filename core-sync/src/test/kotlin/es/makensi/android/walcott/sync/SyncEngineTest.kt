package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncEngineTest {

    private fun child(id: String, version: Long) = ChildSnapshot(id, "phone", version, 20_000)

    @Test
    fun `mergeChild inserts a new device`() {
        val merged = SyncEngine.mergeChild(emptyMap(), child("a", 1))
        assertEquals(1L, merged.getValue("a").version)
    }

    @Test
    fun `mergeChild keeps the higher version and ignores stale ones`() {
        var state = SyncEngine.mergeChild(emptyMap(), child("a", 5))
        state = SyncEngine.mergeChild(state, child("a", 3)) // stale, ignored
        assertEquals(5L, state.getValue("a").version)
        state = SyncEngine.mergeChild(state, child("a", 6)) // newer, applied
        assertEquals(6L, state.getValue("a").version)
    }

    @Test
    fun `mergeChild refuses a version nobody could have reached`() {
        // Child messages are unsigned, so anyone holding the family key can publish as any
        // deviceId. One snapshot at Long.MAX_VALUE would make every genuine one stale for ever.
        var state = SyncEngine.mergeChild(emptyMap(), child("a", 40))
        state = SyncEngine.mergeChild(state, child("a", Long.MAX_VALUE))
        assertEquals(40L, state.getValue("a").version)
        // And the phone's next honest publish still lands.
        state = SyncEngine.mergeChild(state, child("a", 41))
        assertEquals(41L, state.getValue("a").version)
    }

    @Test
    fun `mergeChild takes a big jump after a long silence`() {
        // The PARENT was off for a month while the child went on publishing: a jump far past
        // the no-time bound, and a true one. Refusing it would freeze a real child's row.
        val month = 30L * 24 * 60 * 60 * 1000
        var state = SyncEngine.mergeChild(emptyMap(), child("a", 40))
        state = SyncEngine.mergeChild(state, child("a", 40 + 30L * 2_000), sinceLastHeardMs = month)
        assertEquals(40 + 30L * 2_000, state.getValue("a").version)
    }

    @Test
    fun `mergeChild refuses the same jump with no silence to explain it`() {
        var state = SyncEngine.mergeChild(emptyMap(), child("a", 40))
        state = SyncEngine.mergeChild(state, child("a", 40 + 30L * 2_000), sinceLastHeardMs = 0)
        assertEquals(40L, state.getValue("a").version)
    }

    @Test
    fun `mergeChild never overflows on a row a forgery already pinned`() {
        // Rows written before the bound existed can already sit at Long.MAX_VALUE.
        var state = mapOf("a" to child("a", Long.MAX_VALUE))
        state = SyncEngine.mergeChild(state, child("a", 5), sinceLastHeardMs = Long.MAX_VALUE / 2)
        assertEquals(Long.MAX_VALUE, state.getValue("a").version)
    }

    @Test
    fun `mergeChild tracks devices independently`() {
        var state = SyncEngine.mergeChild(emptyMap(), child("a", 1))
        state = SyncEngine.mergeChild(state, child("b", 1))
        assertEquals(setOf("a", "b"), state.keys)
    }

    @Test
    fun `mergeParent keeps the newest snapshot`() {
        val v1 = ParentSnapshot(1, "{}")
        val v2 = ParentSnapshot(2, "{}")
        assertEquals(2L, SyncEngine.mergeParent(null, v2).version)
        assertEquals(2L, SyncEngine.mergeParent(v2, v1).version) // stale ignored
        assertEquals(3L, SyncEngine.mergeParent(v2, ParentSnapshot(3, "{}")).version)
    }

    @Test
    fun `newResolutions returns only unapplied resolutions for pending requests`() {
        val parent = ParentSnapshot(
            version = 1,
            policyJson = "{}",
            resolutions = listOf(
                Resolution("r1", approved = true, grantedMinutes = 15, resolvedAtEpochMs = 1),
                Resolution("r2", approved = false, grantedMinutes = 0, resolvedAtEpochMs = 1),
                Resolution("r3", approved = true, grantedMinutes = 30, resolvedAtEpochMs = 1), // not pending here
            ),
        )
        val fresh = SyncEngine.newResolutions(parent, pendingRequestIds = setOf("r1", "r2"), alreadyApplied = setOf("r2"))
        assertEquals(listOf("r1"), fresh.map { it.requestId })
    }

    @Test
    fun `freshLocationRequest returns a newer request for this device only`() {
        val parent = ParentSnapshot(
            version = 1,
            policyJson = "{}",
            locationRequests = listOf(LocationRequest("a", 2000), LocationRequest("b", 5000)),
        )
        assertEquals(2000L, SyncEngine.freshLocationRequest(parent, "a", appliedAtMs = 1000)?.requestedAtMs)
        assertNull(SyncEngine.freshLocationRequest(parent, "a", appliedAtMs = 2000)) // already answered
        assertNull(SyncEngine.freshLocationRequest(parent, "c", appliedAtMs = 0)) // not addressed to us
    }

    @Test
    fun `withLocationRequest keeps at most one entry per device`() {
        val first = SyncEngine.withLocationRequest(emptyList(), "a", 1000)
        val second = SyncEngine.withLocationRequest(first, "a", 2000)
        assertEquals(1, second.size)
        assertEquals(2000L, second.single().requestedAtMs)
        val twoDevices = SyncEngine.withLocationRequest(second, "b", 3000)
        assertEquals(setOf("a", "b"), twoDevices.map { it.deviceId }.toSet())
    }

    @Test
    fun `an empty parent map merge from null then a snapshot works`() {
        assertNull(null as ParentSnapshot?)
        assertTrue(SyncEngine.mergeParent(null, ParentSnapshot(1, "{}")).version == 1L)
    }
}
