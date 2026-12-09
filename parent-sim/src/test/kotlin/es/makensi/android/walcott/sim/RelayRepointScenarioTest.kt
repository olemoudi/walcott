package es.makensi.android.walcott.sim

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A family whose relay is gone, reaching its child again with the re-connection code.
 *
 * The contingency for the day every relay a child knows has stopped answering — or the family
 * never set up a backup: the parent shows a code, the child scans it from its home, and it starts
 * listening where the parent is now. The instruction to move (`SET_RELAY`) cannot do this, because
 * it travels on the very relay that died. Here the first relay is simply abandoned by the parent,
 * which is what a dead relay looks like from the child's side: nothing more ever arrives on it.
 */
class RelayRepointScenarioTest : DeviceScenario() {

    private lateinit var newRelay: MockRelay
    private var movedParent: ParentSim? = null

    @AfterEach
    fun stopNewRelay() {
        runCatching { movedParent?.stop() }
        runCatching { device.clearReverse(newRelay.port) }
        runCatching { newRelay.stop() }
    }

    @Test
    fun `a scanned re-connection code brings the child to where the parent is now`() {
        newRelay = MockRelay().start()
        device.reversePort(newRelay.port)
        val destination = "http://127.0.0.1:${newRelay.port}"

        parent.pushPolicy(PolicyJson.build(version = 2, restrictions = setOf("installs")))
        awaitDevice("the install block armed") { device.installBlocked() }

        // The parent moved on its own — its relay is the one that died — and publishes there.
        val moved = parent.sameFamilyOn(newRelay.localUrl, newRelay.loopbackUrl).start()
        movedParent = moved
        moved.reEmit()

        // Scanned on the child's home: no PIN, the parent's signature is the authority.
        device.scanRepoint(parent.repointCode(primary = destination, relays = listOf(destination)))

        // Heard there: the child listens on the new relay and publishes on it.
        device.publish()
        val reported = moved.awaitChild(timeoutMs = 90_000) { it.childId == CHILD_ID }
        assertEquals(deviceId, reported.deviceId, "the same phone, now on the relay the parent uses")

        // And it obeys from there: a rule pushed on the new relay reaches the OS.
        moved.pushPolicy(PolicyJson.build(version = 3, restrictions = emptySet()))
        awaitDevice("the install block lifted from the new relay") { !device.installBlocked() }
    }

    @Test
    fun `a code signed by anyone but the parent changes nothing`() {
        newRelay = MockRelay().start()
        device.reversePort(newRelay.port)
        val destination = "http://127.0.0.1:${newRelay.port}"
        // Same topic, different keys: what a stranger who learned the topic could make.
        val stranger = ParentSim(newRelay.localUrl, newRelay.loopbackUrl, topic = parent.topic).start()
        movedParent = stranger
        stranger.reEmit()

        device.scanRepoint(stranger.repointCode(primary = destination, relays = listOf(destination)))

        // Still the family's child on the original relay: a rule from the real parent arrives.
        parent.pushPolicy(PolicyJson.build(version = 2, restrictions = setOf("installs")))
        awaitDevice("the child still obeys its own parent") { device.installBlocked() }
        // And nothing of the child's ever went to the stranger's relay: only its own message is there.
        device.publish()
        Thread.sleep(5_000)
        assertEquals(1, newRelay.published(parent.topic).size, "the child published on the stranger's relay")
    }
}
