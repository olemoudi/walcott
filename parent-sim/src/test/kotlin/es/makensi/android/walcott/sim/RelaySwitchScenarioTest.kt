package es.makensi.android.walcott.sim

import es.makensi.android.walcott.sync.RelayPlan
import es.makensi.android.walcott.sync.RelaySpec
import es.makensi.android.walcott.sync.RemoteAction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A family whose relay dies, and a child that finds the parent's order to switch on its own.
 *
 * The child cannot be told on the relay that died; the parent publishes the order — a signed plan
 * naming the new primary, and SET_RELAY for the phone — on the relay it chose. The child, hearing
 * nothing on its own, hunts: it polls the relays it knows (here the family's configured backup)
 * for that order, follows it, and answers on the new relay. Hunting would start after an hour of
 * silence; the scenario starts it at once with the debug hook.
 */
class RelaySwitchScenarioTest : DeviceScenario() {

    private lateinit var newRelay: MockRelay
    private var movedParent: ParentSim? = null

    @AfterEach
    fun stopNewRelay() {
        runCatching { movedParent?.stop() }
        runCatching { device.clearReverse(newRelay.port) }
        runCatching { newRelay.stop() }
    }

    @Test
    fun `a child whose relay died finds the parent's switch order and follows it`() {
        newRelay = MockRelay().start()
        device.reversePort(newRelay.port)
        val destination = "http://127.0.0.1:${newRelay.port}"

        // The family's backup, known to the child while its relay still worked.
        // Plan versions are the parent's clock: an order older than a move's window is not followed.
        val planAt = System.currentTimeMillis()
        parent.setRelayPlan(RelayPlan(version = planAt, relays = listOf(RelaySpec(destination))))
        parent.pushPolicy(PolicyJson.build(version = 2, restrictions = setOf("installs")))
        awaitDevice("the install block armed") { device.installBlocked() }

        // The first relay dies for this family: the parent says nothing more there. It moves and
        // publishes the order on the relay it chose.
        val moved = parent.sameFamilyOn(newRelay.localUrl, newRelay.loopbackUrl).start()
        movedParent = moved
        moved.setRelayPlan(RelayPlan(version = planAt + 1, relays = listOf(RelaySpec(destination)), primary = destination))
        val commandId = moved.sendCommand(deviceId, RemoteAction.SET_RELAY, arg = destination)

        // The child looks for it — on its backup, the mirrors, everywhere it knows — and follows.
        device.huntNow()
        val ack = moved.awaitAck(commandId, timeoutMs = 120_000)
        assertTrue(ack.ok, "the move should be accepted: ${ack.detail}")
        assertEquals(RemoteAction.DETAIL_RELAY_MOVED, ack.detail)

        // And it obeys from there.
        moved.pushPolicy(PolicyJson.build(version = 3, restrictions = emptySet()))
        awaitDevice("the install block lifted from the new relay") { !device.installBlocked() }
    }
}
