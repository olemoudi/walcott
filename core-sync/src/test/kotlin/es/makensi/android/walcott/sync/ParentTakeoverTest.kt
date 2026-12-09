package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Two parent phones on one family.
 *
 * Restoring a family's backup on a second phone is how a household tries to give a second parent
 * a phone, and until this was noticed it silently ended the first phone's ability to change a
 * rule for ever. These pin the rule that notices it (and, as much as anything, the cases that
 * must NOT be read as a takeover — a false positive tells a parent their own edits are worthless).
 */
class ParentTakeoverTest {

    private fun snapshot(version: Long, instance: String) =
        ParentSnapshot(version = version, policyJson = "{}", parentInstanceId = instance)

    @Test
    fun `a restore on another phone is a takeover`() {
        val incoming = snapshot(40 + SyncEngine.RESTORE_VERSION_LEAP, "other")
        assertTrue(SyncEngine.parentSuperseded(ownVersion = 40, ownInstanceId = "mine", incoming = incoming))
    }

    @Test
    fun `our own snapshot coming back off the relay is not a takeover`() {
        // Even at an absurd version: it is ours, and a parent that restored its own backup
        // hears exactly this a second later.
        val mine = snapshot(40 + SyncEngine.RESTORE_VERSION_LEAP * 3, "mine")
        assertFalse(SyncEngine.parentSuperseded(ownVersion = 40, ownInstanceId = "mine", incoming = mine))
    }

    @Test
    fun `our own older snapshots replayed out of the backlog are not a takeover`() {
        // The backlog replay after a reconnect carries snapshots published before this build
        // existed, so they have no instance id at all. Only the version rule saves us here.
        val legacy = snapshot(38, "")
        assertFalse(SyncEngine.parentSuperseded(ownVersion = 40, ownInstanceId = "mine", incoming = legacy))
    }

    @Test
    fun `an ordinary edit by another phone is not a takeover`() {
        // Nothing but a restore moves the counter by a leap, so anything smaller is noise,
        // a stale replay, or a bug — and none of those may silence a working parent.
        assertFalse(SyncEngine.parentSuperseded(40, "mine", snapshot(41, "other")))
        assertFalse(SyncEngine.parentSuperseded(40, "mine", snapshot(40 + SyncEngine.RESTORE_VERSION_LEAP - 1, "other")))
    }

    @Test
    fun `a scope that has never published under this build still detects a takeover`() {
        // ownInstanceId is blank until the first publish on a build that has the field.
        assertTrue(SyncEngine.parentSuperseded(40, "", snapshot(40 + SyncEngine.RESTORE_VERSION_LEAP, "other")))
    }

    @Test
    fun `taking it back outranks the phone that took it`() {
        val seen = 40 + SyncEngine.RESTORE_VERSION_LEAP
        val version = SyncEngine.takeoverVersion(ownVersion = 40, seenVersion = seen)
        assertEquals(seen + SyncEngine.RESTORE_VERSION_LEAP, version)
        // And the children adopt it: it is strictly newer than what they last applied.
        assertTrue(SyncEngine.adoptsPolicy(version, appliedVersion = seen, rotationAdopted = false))
    }

    @Test
    fun `the other phone sees the take-back as a takeover of its own`() {
        // Which is the point: two phones cannot silently disagree about who is in charge.
        val takenBack = SyncEngine.takeoverVersion(40, 40 + SyncEngine.RESTORE_VERSION_LEAP)
        val theirView = snapshot(takenBack, "mine")
        assertTrue(
            SyncEngine.parentSuperseded(
                ownVersion = 40 + SyncEngine.RESTORE_VERSION_LEAP,
                ownInstanceId = "other",
                incoming = theirView,
            ),
        )
    }

    @Test
    fun `a child on rules newer than this phone ever sent is ahead of it`() {
        // This phone's store was lost and its counter restarted, or a backup was restored over an
        // empty one: the children refuse every edit until the counter climbs past them.
        assertTrue(SyncEngine.childAhead(parentVersion = 0, appliedVersion = 37))
        assertTrue(SyncEngine.childAhead(parentVersion = 12, appliedVersion = 12 + SyncEngine.RESTORE_VERSION_LEAP))
    }

    @Test
    fun `a child at or behind this phone is not ahead`() {
        assertFalse(SyncEngine.childAhead(parentVersion = 12, appliedVersion = 12))
        assertFalse(SyncEngine.childAhead(parentVersion = 12, appliedVersion = 3))
    }

    @Test
    fun `a claim too far ahead to be honest is not believed`() {
        // Child messages are not signed; a forged "I applied Long.MAX_VALUE" must not send this
        // phone's counter leaping into an overflow.
        assertFalse(SyncEngine.childAhead(parentVersion = 12, appliedVersion = Long.MAX_VALUE))
        assertFalse(SyncEngine.childAhead(parentVersion = 0, appliedVersion = SyncEngine.MAX_CHILD_AHEAD + 1))
    }

    @Test
    fun `taking it back from the children puts this phone above them`() {
        val applied = 1_000_037L
        val version = SyncEngine.takeoverVersion(ownVersion = 0, seenVersion = applied)
        assertTrue(SyncEngine.adoptsPolicy(version, appliedVersion = applied, rotationAdopted = false))
    }

    @Test
    fun `the phone that took over editing its rules is not a new takeover`() {
        val leap = SyncEngine.RESTORE_VERSION_LEAP
        // Each edit on the other phone moves its counter; the alert must not come back for it.
        assertFalse(SyncEngine.newTakeover(supersededAtMs = 5, supersededBy = "other", supersededVersion = leap + 40, incoming = snapshot(leap + 90, "other")))
        // A third phone is.
        assertTrue(SyncEngine.newTakeover(supersededAtMs = 5, supersededBy = "other", supersededVersion = leap + 40, incoming = snapshot(leap + 41, "third")))
        // Nothing said yet: anything that supersedes is news.
        assertTrue(SyncEngine.newTakeover(supersededAtMs = 0, supersededBy = "", supersededVersion = 0, incoming = snapshot(leap + 1, "other")))
    }

    @Test
    fun `without ids only another restore's leap is a new takeover`() {
        val leap = SyncEngine.RESTORE_VERSION_LEAP
        // Learned from a child running newer rules: the phone itself is heard later, same takeover.
        assertFalse(SyncEngine.newTakeover(supersededAtMs = 5, supersededBy = "", supersededVersion = leap + 40, incoming = snapshot(leap + 60, "other")))
        assertTrue(SyncEngine.newTakeover(supersededAtMs = 5, supersededBy = "", supersededVersion = leap + 40, incoming = snapshot(2 * leap + 40, "")))
    }
}
