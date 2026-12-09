package es.makensi.android.walcott.sync

/**
 * When the child home should admit it has lost contact with the family. The parent already
 * sees staleness from its side; without this, a dead channel on the child looks exactly like
 * a dead app. Every received message (including the echo of this device's own ~30-min
 * heartbeat) stamps [SyncState.lastChannelOkMs], so a healthy channel refreshes it several
 * times an hour. Pure, like [Staleness], so the threshold logic is unit-tested.
 */
object ChannelHealth {

    /** Several missed heartbeat echoes — a real outage, not just Doze breathing. */
    const val OFFLINE_AFTER_MS = 2 * 60 * 60 * 1000L

    /**
     * The wall-clock ms of the last proof the channel worked, when that is long enough ago
     * to say so; null while healthy or before the first message ever (fresh installs must
     * not greet the child with a scary offline banner).
     */
    fun offlineSinceMs(lastOkMs: Long, nowMs: Long): Long? =
        if (lastOkMs > 0 && nowMs - lastOkMs >= OFFLINE_AFTER_MS) lastOkMs else null

    /**
     * How long the socket may go without delivering anything before it is presumed dead and
     * rebuilt. The device publishes at least every ~45 min (see SyncManager.ROUTINE_PUBLISH_MIN_MS)
     * and receives its own echo, so an hour and a half is a couple of missed check-ins: long
     * enough that Doze deferrals and a brief tunnel outage don't churn the connection, short
     * enough to be inside the "you are offline" banner ([OFFLINE_AFTER_MS]).
     *
     * It used to be sized against the emergency release as well, and no longer is: a release
     * notice is an HTTP publish that a dead socket has no bearing on, and the one moment where a
     * live socket really does decide something — the last three minutes, where a refusal has to
     * be heard — rebuilds unconditionally rather than waiting for this to call the socket stale.
     */
    const val RECONNECT_AFTER_MS = 90 * 60 * 1000L

    /**
     * Whether the transport should be torn down and rebuilt. [lastProofMs] is the most recent
     * of "a message arrived" and "this socket was opened" — without the second half a socket
     * that never delivered its first message would never be suspected, which is exactly the
     * shape of the failure this catches (see [es.makensi.android.walcott.net.Http.webSocketClient]).
     *
     * Reconnecting is cheap and self-healing: the new socket replays from the `since=` cursor,
     * so nothing published during the silence is lost.
     *
     * A proof stamped in the future also counts as stale. It means the clock was moved back after
     * it was taken, and without this the silence would have to outlast the jump before anything
     * was rebuilt — hours, for a clock someone moved by hours.
     */
    fun needsReconnect(lastProofMs: Long, nowMs: Long): Boolean =
        lastProofMs > 0 && (nowMs - lastProofMs >= RECONNECT_AFTER_MS || lastProofMs - nowMs > FUTURE_SLACK_MS)

    /** How far ahead of the clock a proof may sit before it is taken for a clock moved back. */
    private const val FUTURE_SLACK_MS = 5 * 60 * 1000L
}
