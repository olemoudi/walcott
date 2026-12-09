package es.makensi.android.walcott.sim

import es.makensi.android.walcott.sync.OtherSpace
import es.makensi.android.walcott.sync.RemoteAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A second user on a child's phone — a phone inside the phone where none of the rules reach — is
 * reported to the parent, and the parent can remove it from a distance.
 *
 * The user is created with adb, which the default scenario policy allows (no restrictions): the
 * point is what Walcott sees and does once one exists, however it came to.
 */
class OtherSpaceScenarioTest : DeviceScenario() {

    @Test
    fun `a second user is reported and removed from the parent's phone`() {
        val created = device.run("shell", "pm", "create-user", "walcott-e2e-space")
        val userId = Regex("""id (\d+)""").find(created)?.groupValues?.get(1)
            ?: throw AssertionError("could not create a user to test with: $created")
        try {
            device.heartbeat()
            val reported = childEventuallyReports { snap -> snap.otherSpaces.any { it.kind == OtherSpace.KIND_USER } }
            val space = reported.otherSpaces.first { it.kind == OtherSpace.KIND_USER }
            assertTrue(space.serial >= 0, "the phone could not name the user it found: $space")

            val commandId = parent.sendCommand(deviceId, RemoteAction.REMOVE_SPACE, space.serial.toString())
            val ack = parent.awaitAck(commandId)
            assertTrue(ack.ok, "the removal should succeed: ${ack.detail}")
            assertEquals(RemoteAction.DETAIL_SPACE_REMOVED, ack.detail)

            awaitDevice("the user gone from the phone", timeoutMs = 60_000) {
                !device.run("shell", "pm", "list", "users").contains("{$userId:")
            }
            childEventuallyReports { snap -> snap.otherSpaces.none { it.serial == space.serial } }
        } finally {
            runCatching { device.run("shell", "pm", "remove-user", userId) }
        }
    }

    @Test
    fun `a removal naming no user on the phone is answered, and removes nothing`() {
        val commandId = parent.sendCommand(deviceId, RemoteAction.REMOVE_SPACE, "987654")
        val ack = parent.awaitAck(commandId)
        assertEquals(false, ack.ok)
        assertEquals(RemoteAction.DETAIL_SPACE_NOT_FOUND, ack.detail)
        assertTrue(device.isDeviceOwner(), "the phone is still managed")
    }
}
