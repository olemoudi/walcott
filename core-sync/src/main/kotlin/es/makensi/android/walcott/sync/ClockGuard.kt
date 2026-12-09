package es.makensi.android.walcott.sync

import kotlin.math.abs

/**
 * Clock-tamper detection from the sync server's message timestamps. If the parent didn't
 * enable the date/time device restriction, a child can move the device clock and walk past
 * bedtime and daily budgets; every ntfy message already carries the server's clock, so the
 * child can notice the skew for free and report it.
 *
 * The subtlety is replay: after a reconnect the transport re-delivers messages published
 * while the socket was down, and those carry OLD server timestamps — a large positive skew
 * (local ahead of server) on an arbitrary message is indistinguishable from replay. Hence
 * [measuredSkew]'s asymmetry: a negative skew is replay-proof in ANY message (the server
 * already saw a later time than the local clock shows, so the clock was moved back), while a
 * positive skew is only ever read off an echo of one of OUR publishes, PAIRED with it by
 * nonce (see [skewFromOwnEcho]).
 *
 * The pairing is the whole guard, and it was learned the hard way: "this snapshot carries my
 * device id" is not the same as "this is the publish I just made". A device that spends 21
 * minutes off the socket (Doze, a tunnel, a dead Wi-Fi) keeps publishing over HTTP, and on
 * reconnect the server hands its own 21-minute-old message back — same device id, timestamp
 * from before the outage. Read as skew, that is "the clock is 21 minutes ahead": a false
 * tamper alert to the parent AND, because the rules fail closed on an untrusted clock, every
 * app on the child's phone locked over a network outage.
 *
 * Pure, so the decision — especially the alert hysteresis — is unit-tested.
 */
object ClockGuard {

    /** Skew beyond this is tampering (or a badly broken clock) — far past NTP drift or network lag. */
    const val TAMPER_THRESHOLD_MS = 15 * 60 * 1000L

    /** Only clear a standing alert once the skew is back under this (hysteresis, like HealthAlerts). */
    const val CLEAR_THRESHOLD_MS = 5 * 60 * 1000L

    /** Local clock minus server clock, in ms. Positive = local ahead. */
    fun skewMs(localNowMs: Long, serverTimeSec: Long): Long = localNowMs - serverTimeSec * 1000

    /**
     * The skew worth recording from a message that is NOT one of our own publishes coming
     * back, or null when it proves nothing. Only a clock moved BACKWARDS can be read off such
     * a message: replay can only ever make the skew look more positive, never more negative.
     */
    fun measuredSkew(skewMs: Long): Long? = skewMs.takeIf { it <= -TAMPER_THRESHOLD_MS }

    /**
     * The skew proven by an echo of our own publish, or null when this echo is not the publish
     * we are waiting for (an older one of ours, replayed after a reconnect) or comes from a
     * build that doesn't stamp its publishes.
     *
     * Measured against the local clock as it read AT THE MOMENT OF THAT PUBLISH, not on
     * arrival. Pairing already rules out replay, and reading the clock at publish time also
     * takes delivery latency out of the answer: a message that took two minutes to come back
     * says nothing about the clock, and this way it doesn't pretend to.
     */
    fun skewFromOwnEcho(
        awaitedNonce: Long,
        publishedAtLocalMs: Long,
        echoNonce: Long,
        serverTimeSec: Long,
    ): Long? = if (echoNonce != 0L && echoNonce == awaitedNonce) {
        skewMs(publishedAtLocalMs, serverTimeSec)
    } else {
        null
    }

    fun isTampered(skewMs: Long): Boolean = abs(skewMs) >= TAMPER_THRESHOLD_MS

    /** True once the skew is small enough to clear a standing alert. */
    fun clears(skewMs: Long): Boolean = abs(skewMs) <= CLEAR_THRESHOLD_MS

    /** One-shot: alert on entering the tampered state, not on every snapshot while it lasts. */
    fun shouldAlert(skewMs: Long, alreadyAlerted: Boolean): Boolean =
        isTampered(skewMs) && !alreadyAlerted

    // --- The phone watching its own clock, with no network ---

    /**
     * A moment the wall clock and the monotonic clock were read together.
     *
     * Everything above needs a message from the relay, which is what a child who wants to move
     * the clock takes away first: airplane mode at half past nine, the clock to seven tomorrow,
     * a fresh day with no bedtime in it — and no message ever arrives to measure anything by.
     * The monotonic clock cannot be set by anybody and keeps counting through deep sleep, so
     * the wall clock drifting away from it is the move itself, seen on the phone.
     *
     * [verified] when the anchor was taken while a message from the relay had just shown the wall
     * clock right; a wall clock verified that way can only be nudged by the phone's own time sync
     * by less than [CLEAR_THRESHOLD_MS], so any bigger move afterwards is somebody's hand.
     */
    data class Anchor(val wallMs: Long, val elapsedMs: Long, val bootCount: Int, val verified: Boolean)

    /**
     * How far the wall clock moved relative to the monotonic one since [anchor], positive when
     * forwards. Null when there is nothing to compare: no anchor yet, or a different boot, whose
     * monotonic clock started again from zero.
     */
    fun localJumpMs(anchor: Anchor?, nowWallMs: Long, nowElapsedMs: Long, bootCount: Int): Long? {
        if (anchor == null || anchor.wallMs <= 0 || bootCount < 0 || anchor.bootCount != bootCount) return null
        return (nowWallMs - anchor.wallMs) - (nowElapsedMs - anchor.elapsedMs)
    }

    /**
     * Whether a jump is a person moving the clock rather than the phone correcting it.
     *
     * A big jump from an UNVERIFIED anchor is ambiguous: a phone whose clock was wrong when the
     * anchor was taken is put right by network time, and that is a jump too. Network time only
     * moves a clock while automatic time is on, and a person can only move one by hand while it
     * is off — so with automatic time on, a jump from an unverified anchor is given the benefit
     * of the doubt. Getting this wrong the other way closes every limited app on a child's phone
     * for the crime of its clock being fixed.
     */
    fun jumpIsTampering(jumpMs: Long, anchorVerified: Boolean, autoTimeOn: Boolean): Boolean =
        abs(jumpMs) >= TAMPER_THRESHOLD_MS && (anchorVerified || !autoTimeOn)

    // --- The time zone, which moves the local clock without moving the wall clock ---

    /**
     * How far moving from [anchorZone] to [currentZone] moved the LOCAL clock at [atMs], in ms,
     * positive when forwards. Null when either zone is unknown or unreadable.
     *
     * Everything above watches the wall clock, which is UTC, and every rule here is read on the
     * local one. A time zone changed by hand moves the second and not the first: Madrid to
     * Kiritimati is thirteen hours forward, a morning with no bedtime in it, and nothing above
     * saw a thing. Measured at one instant in both zones, so a summer-time change — the same zone,
     * a different offset — is no move at all.
     */
    fun zoneShiftMs(anchorZone: String, currentZone: String, atMs: Long): Long? {
        if (anchorZone.isBlank() || currentZone.isBlank()) return null
        if (anchorZone == currentZone) return 0L
        return runCatching {
            val instant = java.time.Instant.ofEpochMilli(atMs)
            val from = java.time.ZoneId.of(anchorZone).rules.getOffset(instant).totalSeconds
            val to = java.time.ZoneId.of(currentZone).rules.getOffset(instant).totalSeconds
            (to - from) * 1000L
        }.getOrNull()
    }

    /** What the phone believes about its time zone after one look (see [judgeZone]). */
    data class ZoneVerdict(
        /** The zone the local clock was last known right in. */
        val anchorZone: String,
        /** The zone seen on this look, so the next can tell a change from a standstill. */
        val lastZone: String,
        /** How far a hand-picked zone has moved the local clock from the anchor; 0 when it has not. */
        val shiftMs: Long,
    )

    /**
     * One look at the time zone: is the local clock where the phone last knew it was right?
     *
     * The anchor moves only when the zone CHANGES while the network sets it ([zoneFromNetwork]
     * on, and [currentZone] differs from [lastZone]) — that is the phone travelling. Automatic
     * time zone merely being on proves nothing: turned on in airplane mode, on a tablet with no
     * SIM, it changes nothing, and taking the hand-picked zone in hand as right would clear the
     * very move it was picked for. Nor does a zone picked by hand ever become the anchor, even
     * one whose offset happens to match today — its summer-time rules can differ, and the move
     * would then appear on a date nobody is watching. Coming back to the anchor clears it; so
     * does the parent's PIN, which re-anchors elsewhere (SyncManager.clearClockVerdict).
     *
     * A move under [TAMPER_THRESHOLD_MS] is recorded as none.
     */
    fun judgeZone(
        anchorZone: String,
        lastZone: String,
        currentZone: String,
        zoneFromNetwork: Boolean,
        atMs: Long,
    ): ZoneVerdict {
        if (anchorZone.isBlank()) return ZoneVerdict(currentZone, currentZone, 0)
        val travelled = zoneFromNetwork && lastZone.isNotBlank() && currentZone != lastZone
        val anchor = if (travelled) currentZone else anchorZone
        val shift = zoneShiftMs(anchor, currentZone, atMs) ?: 0L
        return ZoneVerdict(anchor, currentZone, if (abs(shift) >= TAMPER_THRESHOLD_MS) shift else 0L)
    }

    /**
     * The skew the rules should believe: the larger of the one measured against the relay and
     * the one the phone saw on its own, sign kept, so it can also correct a clock by subtraction.
     */
    fun effectiveSkew(relaySkewMs: Long, localDriftMs: Long): Long =
        if (abs(localDriftMs) > abs(relaySkewMs)) localDriftMs else relaySkewMs
}
