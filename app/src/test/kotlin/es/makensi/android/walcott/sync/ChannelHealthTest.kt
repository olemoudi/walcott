package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertTrue

class ChannelHealthTest {

    private val now = 10_000_000_000L

    @Test
    fun `healthy while the last message is recent`() {
        assertNull(ChannelHealth.offlineSinceMs(lastOkMs = now - 1, nowMs = now))
        assertNull(ChannelHealth.offlineSinceMs(lastOkMs = now - ChannelHealth.OFFLINE_AFTER_MS + 1, nowMs = now))
    }

    @Test
    fun `offline once the silence exceeds the threshold, reporting since when`() {
        val lastOk = now - ChannelHealth.OFFLINE_AFTER_MS
        assertEquals(lastOk, ChannelHealth.offlineSinceMs(lastOkMs = lastOk, nowMs = now))
    }

    @Test
    fun `never-connected devices show nothing (fresh installs must not alarm)`() {
        assertNull(ChannelHealth.offlineSinceMs(lastOkMs = 0, nowMs = now))
    }

    @Test
    fun `a socket that has delivered recently is left alone`() {
        assertFalse(ChannelHealth.needsReconnect(lastProofMs = now - 1, nowMs = now))
        assertFalse(ChannelHealth.needsReconnect(lastProofMs = now - ChannelHealth.RECONNECT_AFTER_MS + 1, nowMs = now))
    }

    @Test
    fun `a socket silent for an hour is presumed dead and rebuilt`() {
        assertTrue(ChannelHealth.needsReconnect(lastProofMs = now - ChannelHealth.RECONNECT_AFTER_MS, nowMs = now))
    }

    @Test
    fun `a proof from the future means the clock went back, and the socket is rebuilt`() {
        assertTrue(ChannelHealth.needsReconnect(lastProofMs = now + 3 * 60 * 60 * 1000L, nowMs = now))
        // A few seconds of disagreement between two readings is not that.
        assertFalse(ChannelHealth.needsReconnect(lastProofMs = now + 1_000, nowMs = now))
    }

    @Test
    fun `nothing to judge means nothing to reconnect`() {
        // Zero is "no socket and no message ever": the caller passes the connect time once there
        // is one, so this can only be an unpaired device.
        assertFalse(ChannelHealth.needsReconnect(lastProofMs = 0, nowMs = now))
    }

    @Test
    fun `a rebuild is attempted well before anything else gives up on the channel`() {
        // The deadline this must stay inside: the child's own "you are offline" banner. A socket
        // presumed dead deserves a rebuild before anyone is told the family is unreachable.
        //
        // The emergency release used to be the other one, and deliberately is not any more. Its
        // notices are HTTP publishes that a dead socket has no bearing on, and the one moment
        // where a live socket decides something — the last three minutes, where a refusal must be
        // heard — rebuilds unconditionally instead of waiting for this threshold.
        assertTrue(ChannelHealth.RECONNECT_AFTER_MS < ChannelHealth.OFFLINE_AFTER_MS)
    }
}
