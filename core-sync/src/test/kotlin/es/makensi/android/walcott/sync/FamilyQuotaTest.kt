package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** One relay allowance for every phone behind a home connection. */
class FamilyQuotaTest {

    private val minute = 60_000L
    private val base = 45 * minute

    private fun child(id: String, sent: Int = 0, day: Long = 0, quotaUntil: Long = 0) = ChildSnapshot(
        deviceId = id, displayName = id, version = 1, epochDay = 1,
        publishesToday = sent, publishesUtcDay = day, relayQuotaUntilMs = quotaUntil,
    )

    @Test
    fun `a small family keeps the base floor`() {
        assertEquals(base, FamilyQuota.routineFloorMs(base, 0))
        assertEquals(base, FamilyQuota.routineFloorMs(base, 1))
        assertEquals(base, FamilyQuota.routineFloorMs(base, 3))
    }

    @Test
    fun `a bigger family slows in step, up to the ceiling`() {
        assertEquals(60 * minute, FamilyQuota.routineFloorMs(base, 4))
        assertEquals(75 * minute, FamilyQuota.routineFloorMs(base, 5))
        assertEquals(75 * minute, FamilyQuota.routineFloorMs(base, 6))
        // Plus a half-hourly alarm, still clearly under the two hours a row calls "resting".
        assertTrue(FamilyQuota.MAX_ROUTINE_FLOOR_MS + 30 * minute < 2 * 60 * minute)
        // Four children with two devices each and two parents.
        assertEquals(FamilyQuota.MAX_ROUTINE_FLOOR_MS, FamilyQuota.routineFloorMs(base, 10))
    }

    @Test
    fun `the family's count sums today's reports only`() {
        val children = listOf(child("a", sent = 40, day = 7), child("b", sent = 30, day = 7), child("c", sent = 99, day = 6))
        assertEquals(80, FamilyQuota.familySentToday(10, children, utcDay = 7))
    }

    @Test
    fun `the warning is at eighty percent of the allowance`() {
        assertFalse(FamilyQuota.nearLimit(199))
        assertTrue(FamilyQuota.nearLimit(200))
    }

    @Test
    fun `a refusal still running is reported, an old one is not`() {
        val children = listOf(child("a", quotaUntil = 500), child("b", quotaUntil = 900), child("c"))
        assertEquals(900L, FamilyQuota.refusedUntil(children, nowMs = 600))
        assertEquals(0L, FamilyQuota.refusedUntil(children, nowMs = 900))
        assertEquals(0L, FamilyQuota.refusedUntil(emptyList(), nowMs = 1))
    }

    @Test
    fun `the family's phones are those heard this week, and this one`() {
        val now = 100L * FamilyQuota.DEVICE_COUNTED_MS
        val children = listOf(child("a"), child("b"), child("never"))
        val seen = mapOf("a" to now - minute, "b" to now - FamilyQuota.DEVICE_COUNTED_MS - 1)
        assertEquals(2, FamilyQuota.familyDevices(children, seen, now))
    }

    @Test
    fun `only the hosted relay's allowance is shared`() {
        assertTrue(FamilyQuota.sharesAllowance("https://ntfy.sh"))
        assertFalse(FamilyQuota.sharesAllowance("https://ntfy.example.org"))
    }
}
