package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The rules' own version, apart from the counter every action moves.
 *
 * A ring used to bump the version every child compares against, so every child adopted the same
 * rules again and echoed: N + 1 messages for one tap, on a relay that counts them per day.
 */
class PolicyVersionTest {

    @Test
    fun `the stamp moves only when the rules do`() {
        // First publish of a build that stamps: nothing on file, so the counter.
        assertEquals(10L, SyncEngine.policyVersionAt(stamp = 0, parentVersion = 10, contentChanged = false))
        // A ring at 11, the same rules: the stamp stays.
        assertEquals(10L, SyncEngine.policyVersionAt(stamp = 10, parentVersion = 11, contentChanged = false))
        // A rule edit at 12.
        assertEquals(12L, SyncEngine.policyVersionAt(stamp = 10, parentVersion = 12, contentChanged = true))
    }

    @Test
    fun `a stamp above the counter is stamped afresh`() {
        // A counter reset by a lost store, or a stamp from before a takeover's leap was cleared.
        assertEquals(5L, SyncEngine.policyVersionAt(stamp = 90, parentVersion = 5, contentChanged = false))
    }

    @Test
    fun `a child is up to date once it adopted the rules, not every ring after them`() {
        val rules = SyncEngine.rulesVersion(parentVersion = 15, policyVersion = 12)
        assertEquals(12L, rules)
        assertTrue(SyncEngine.rulesConfirmed(appliedVersion = 12, rulesVersion = rules, parentVersion = 15))
        assertFalse(SyncEngine.rulesConfirmed(appliedVersion = 11, rulesVersion = rules, parentVersion = 15))
        // A parent with no stamp falls back to its counter, as before.
        assertEquals(15L, SyncEngine.rulesVersion(parentVersion = 15, policyVersion = 0))
    }

    @Test
    fun `a child ahead of this phone is not confirming this phone's rules`() {
        // It runs another phone's rules: the leap of a restore on that phone.
        val ahead = 15 + SyncEngine.RESTORE_VERSION_LEAP
        assertFalse(SyncEngine.rulesConfirmed(appliedVersion = ahead, rulesVersion = 12, parentVersion = 15))
    }

    @Test
    fun `a child echoes an adoption only when the rules changed`() {
        assertFalse(SyncEngine.echoesAdoption(incomingStamp = 12, appliedStamp = 12))
        assertTrue(SyncEngine.echoesAdoption(incomingStamp = 14, appliedStamp = 12))
        // The other parent phone's rules, stamped on its own counter.
        assertTrue(SyncEngine.echoesAdoption(incomingStamp = 1_000_012, appliedStamp = 12))
        // A parent too old to stamp compares against its counter: it needs every echo.
        assertTrue(SyncEngine.echoesAdoption(incomingStamp = 0, appliedStamp = 0))
        assertTrue(SyncEngine.echoesAdoption(incomingStamp = 0, appliedStamp = 12))
    }

    @Test
    fun `the stamp survives the wire and an old parent's snapshot reads as unstamped`() {
        val pair = FamilyCrypto.generateSigningKeyPair()
        val key = FamilyCrypto.familyKeyFromBytes(ByteArray(32) { it.toByte() })
        val wire = SyncProtocol.encodeParent(ParentSnapshot(version = 15, policyJson = "{}", policyVersion = 12), key, pair.private)
        assertEquals(12L, (SyncProtocol.decode(wire, key, pair.public) as IncomingMessage.FromParent).snapshot.policyVersion)
        val legacy = SyncProtocol.encodeParent(ParentSnapshot(version = 15, policyJson = "{}"), key, pair.private)
        assertEquals(0L, (SyncProtocol.decode(legacy, key, pair.public) as IncomingMessage.FromParent).snapshot.policyVersion)
    }

    /** The parent's stamping, publish by publish, against the rules last put on the wire. */
    private class Stamper {
        var stamp = 0L
        var print = ""
        fun publish(version: Long, rules: String): Long {
            val now = SyncEngine.policyFingerprint(rules)
            stamp = SyncEngine.policyVersionAt(stamp, version, contentChanged = now != print)
            print = now
            return stamp
        }
    }

    @Test
    fun `an edit that rides out on a ring while held is stamped, and so is its revert`() {
        val parent = Stamper()
        assertEquals(10L, parent.publish(10, "A"))
        // Edit A -> B is held; a ring bumps the counter and carries B, which a child adopts at 11.
        assertEquals(11L, parent.publish(11, "B"))
        // The edit is reverted to A before the hold ends: the push at 12 is a change again. With
        // the old stamp (10) a child still on B at 11 read as up to date.
        val stamp = parent.publish(12, "A")
        assertEquals(12L, stamp)
        assertFalse(SyncEngine.rulesConfirmed(appliedVersion = 11, rulesVersion = stamp, parentVersion = 12))
    }

    @Test
    fun `the same rules published again keep their stamp`() {
        val parent = Stamper()
        parent.publish(10, "A")
        assertEquals(10L, parent.publish(11, "A"))
        assertEquals(SyncEngine.policyFingerprint("A"), SyncEngine.policyFingerprint("A"))
        assertTrue(SyncEngine.policyFingerprint("A") != SyncEngine.policyFingerprint("B"))
    }
}
