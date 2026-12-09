package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Every device of the family has to be able to read what the parent sends, and none may drain it. */
class MultiDeviceReachTest {

    private val day = 24 * 60 * 60 * 1000L
    private val now = 1_000L * day

    private fun device(id: String, build: Int, childId: String = "ana") = ChildSnapshot(
        deviceId = id, displayName = "Ana", version = 1, epochDay = 1, childId = childId, appVersionCode = build,
    )

    @Test
    fun `an older second device heard this week holds the ceiling down`() {
        val phone = device("phone", 170)
        val tablet = device("tablet", 160)
        val seen = mapOf("phone" to now, "tablet" to now - 3 * day)
        val readers = ParentFit.readers(listOf(phone, tablet), seen, now)
        assertEquals(listOf("phone", "tablet"), readers.map { it.deviceId })
        assertEquals(SnapshotFit.MAX_BYTES, ParentFit.messageCeiling(true, readers.map { it.appVersionCode }))
        assertEquals(listOf("tablet"), ParentFit.holdouts(readers).map { it.deviceId })
    }

    @Test
    fun `a device silent for over a week no longer counts`() {
        val phone = device("phone", 170)
        val gone = device("gone", 160)
        val seen = mapOf("phone" to now, "gone" to now - 8 * day)
        val readers = ParentFit.readers(listOf(phone, gone), seen, now)
        assertEquals(ParentFit.LARGE_MESSAGE_MAX_BYTES, ParentFit.messageCeiling(true, readers.map { it.appVersionCode }))
        assertTrue(ParentFit.holdouts(readers).isEmpty())
    }

    @Test
    fun `a child stuck behind is published for a few times, then left alone`() {
        val interval = 30 * 60 * 1000L
        var tracked: SyncEngine.Behind? = null
        var published = 0
        var t = now
        repeat(20) {
            val (go, next) = SyncEngine.republishFor(tracked, applied = 5, rules = 9, nowMs = t, minIntervalMs = interval)
            if (go) published++
            tracked = next
            t += interval
        }
        assertEquals(SyncEngine.MAX_BEHIND_REPUBLISHES, published)
        // It moved: a fresh start.
        assertTrue(SyncEngine.republishFor(tracked, applied = 6, rules = 9, nowMs = t, minIntervalMs = interval).first)
        // New rules: a fresh start too.
        assertTrue(SyncEngine.republishFor(tracked, applied = 5, rules = 10, nowMs = t, minIntervalMs = interval).first)
    }

    @Test
    fun `not behind is nothing to track, and the interval is kept`() {
        val (go, next) = SyncEngine.republishFor(null, applied = 9, rules = 9, nowMs = now, minIntervalMs = 1_000)
        assertFalse(go)
        assertNull(next)
        val (first, tracked) = SyncEngine.republishFor(null, applied = 5, rules = 9, nowMs = now, minIntervalMs = 1_000)
        assertTrue(first)
        assertFalse(SyncEngine.republishFor(tracked, applied = 5, rules = 9, nowMs = now + 500, minIntervalMs = 1_000).first)
    }
}
