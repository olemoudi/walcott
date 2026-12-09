package es.makensi.android.walcott.sim

import es.makensi.android.walcott.sync.RemoteAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A family with more than one phone on each side: what the child spends of the relay's daily
 * allowance, and whose clock its commands are judged by.
 */
class MultiDeviceScenarioTest : DeviceScenario() {

    @Test
    fun `an action that leaves the rules alone is not echoed, a rule change is`() {
        parent.stampsPolicy = true
        val rules = parent.pushPolicy(PolicyJson.build(version = 2))
        childReports { it.appliedPolicyVersion >= rules.version }

        // A command for a phone that is not this one bumps the counter and nothing else: before
        // 170 every child of the family adopted the same rules again and echoed it.
        parent.sendCommand("some-other-phone", RemoteAction.DIAGNOSE)
        parent.assertNoChild(windowMs = 10_000) { it.appliedPolicyVersion > rules.version }

        // A real rule change is still confirmed at once.
        val edited = parent.pushPolicy(PolicyJson.build(version = 3))
        val confirmed = childReports { it.appliedPolicyVersion >= edited.version }
        assertEquals(edited.version, confirmed.appliedPolicyVersion)
    }

    @Test
    fun `a second parent phone with a slower clock still reaches the phone`() {
        // Mum's diagnosis runs; Dad's phone, ten minutes behind, sends one stamped earlier. One
        // mark for both phones dropped Dad's in silence; per phone, it runs.
        parent.instanceId = "mum"
        val mums = parent.sendCommand(deviceId, RemoteAction.DIAGNOSE)
        assertTrue(parent.awaitAck(mums).ok)

        parent.instanceId = "dad"
        val dads = parent.sendCommand(deviceId, RemoteAction.DIAGNOSE, issuedAtMs = System.currentTimeMillis() - 10 * 60_000L)
        assertTrue(parent.awaitAck(dads).ok, "the second parent phone's command was dropped")
    }

    @Test
    fun `a command older than one already run from the same phone is answered, not left pending`() {
        parent.instanceId = "mum"
        val newer = parent.sendCommand(deviceId, RemoteAction.DIAGNOSE)
        assertTrue(parent.awaitAck(newer).ok)
        val older = parent.sendCommand(deviceId, RemoteAction.DIAGNOSE, issuedAtMs = System.currentTimeMillis() - 60_000L)
        val ack = parent.awaitAck(older)
        assertFalse(ack.ok)
        assertEquals(RemoteAction.DETAIL_EXPIRED, ack.detail)
    }
}
