package dev.walcott.sync

import kotlinx.serialization.Serializable

/**
 * What a child does when its primary relay stops carrying the parent: it goes looking for the
 * parent's order to switch, and nothing else.
 *
 * It never settles on a relay by itself. The candidates — the family's configured backups, then
 * the public mirrors ([RelayServer.PUBLIC_MIRRORS]) — are only where it LOOKS: one poll each,
 * every [ROUND_EVERY_MS], for a parent snapshot whose signed plan names a new primary. That
 * snapshot is the parent's switch order, and it goes through the same gates as any other (the
 * family key, the parent's signature, the replay gate), so a mirror that serves something else
 * changes nothing. The channel is irrelevant to the crypto: same topic, same keys everywhere.
 *
 * Until hunting starts, the mirrors get nothing from this family. Pure, with the clock passed in.
 */
object RelayHunt {

    private const val MINUTE_MS = 60 * 1000L

    /** Online time without any answer from the primary before a child starts looking for an order. */
    const val HUNT_AFTER_MS = 60 * MINUTE_MS

    /**
     * Online time without a parent snapshot on the primary, the primary still answering, before a
     * child looks all the same: a relay that keeps sockets alive and refuses the parent's publishes
     * looks alive to a child. Longer than [HUNT_AFTER_MS] because the parent publishes about once
     * an hour, and a parent's phone that is simply off for the evening must not send every child
     * round the mirrors.
     */
    const val HUNT_WITHOUT_PARENT_MS = 3 * 60 * MINUTE_MS

    /** How often a hunting child polls the candidates. */
    const val ROUND_EVERY_MS = 15 * MINUTE_MS

    /** How far back a poll of a candidate reads: the start of the outage, at most this. */
    const val MAX_LOOKBACK_MS = 12 * 60 * MINUTE_MS

    /** A child's watch over its primary, persisted between checks. */
    @Serializable
    data class Hunt(
        /** The primary this was measured against; a different one starts the watch again. */
        val primary: String = "",
        /** How long the primary has gone without answering at all (see [RelayFailover.Quiet]). */
        val answerQuiet: RelayFailover.Quiet = RelayFailover.Quiet(),
        /** How long it has gone without carrying a parent snapshot. */
        val parentQuiet: RelayFailover.Quiet = RelayFailover.Quiet(),
        /** When hunting started; 0 while the primary carries the parent. */
        val sinceMs: Long = 0,
        /** When the primary last carried the parent before the outage: where polls read from. */
        val outageFromMs: Long = 0,
        /** When the last round of polls went out. */
        val lastRoundMs: Long = 0,
    ) {
        val hunting: Boolean get() = sinceMs > 0
    }

    /**
     * The watch brought up to [nowMs]. [primaryProofMs] is the primary's last proof of life,
     * [primaryParentMs] when it last carried a parent snapshot. Hunting starts after
     * [HUNT_AFTER_MS] of online time without an answer, or [HUNT_WITHOUT_PARENT_MS] without the
     * parent, and stops the moment the primary carries the parent again.
     */
    fun next(state: Hunt, primary: String, primaryProofMs: Long, primaryParentMs: Long, lastOfflineMs: Long, nowMs: Long): Hunt {
        val watched = if (state.primary != primary) Hunt(primary = primary) else state
        val answerQuiet = RelayFailover.tick(watched.answerQuiet, maxOf(primaryProofMs, primaryParentMs), lastOfflineMs, nowMs)
        val parentQuiet = RelayFailover.tick(watched.parentQuiet, primaryParentMs, lastOfflineMs, nowMs)
        val ticked = watched.copy(answerQuiet = answerQuiet, parentQuiet = parentQuiet)
        if (ticked.hunting) {
            return if (primaryParentMs > ticked.sinceMs) Hunt(primary = primary, answerQuiet = answerQuiet, parentQuiet = parentQuiet) else ticked
        }
        val start = answerQuiet.ms >= HUNT_AFTER_MS || parentQuiet.ms >= HUNT_WITHOUT_PARENT_MS
        return if (start) ticked.copy(sinceMs = nowMs, outageFromMs = primaryParentMs, lastRoundMs = 0) else ticked
    }

    /** Whether a round of polls is due: hunting, and [ROUND_EVERY_MS] since the last one (or a clock moved back). */
    fun roundDue(state: Hunt, nowMs: Long): Boolean =
        state.hunting && (state.lastRoundMs <= 0 || nowMs - state.lastRoundMs >= ROUND_EVERY_MS || nowMs < state.lastRoundMs)

    /** The `since=` of a candidate poll, in unix seconds: the outage's start, never more than [MAX_LOOKBACK_MS] back. */
    fun sinceSec(state: Hunt, nowMs: Long): Long =
        maxOf(state.outageFromMs, nowMs - MAX_LOOKBACK_MS).coerceAtMost(nowMs) / 1000

    /**
     * Where a child looks: the family's configured backups first, in the plan's order, then the
     * public mirrors — each once, never the relay it is already on.
     */
    fun candidates(plan: RelayPlan, primary: String, mirrors: List<RelaySpec> = RelayServer.PUBLIC_MIRRORS): List<RelaySpec> =
        (plan.backups(primary) + mirrors).filter { it.url != primary }.distinctBy { it.url }

    /** A parent snapshot found on a candidate relay. */
    data class Found(val relay: String, val snapshot: ParentSnapshot)

    /**
     * The parent's switch order among what a round found — the newest snapshot whose signed plan
     * names a primary other than [currentPrimary] — or null. Every snapshot here has already been
     * opened with the family key and verified against the parent's key; [live] is the replay gate
     * (see [SyncEngine.commandsLive]), so an old order out of a relay's backlog is not followed.
     */
    fun pickOrder(found: List<Found>, currentPrimary: String, live: (ParentSnapshot) -> Boolean): Found? =
        found
            .filter { it.snapshot.relayPlan?.primary?.let { p -> p.isNotBlank() && p != currentPrimary } == true }
            .filter { live(it.snapshot) }
            .maxByOrNull { it.snapshot.version }
}

/**
 * When the parent is told to pick another relay.
 */
object RelaySwitchPrompt {

    private const val MINUTE_MS = 60 * 1000L

    /** How long the primary has to have failed, with this phone online, before the parent is asked. */
    const val FAILED_FOR_MS = 30 * MINUTE_MS

    /** How long every child has to have been silent, the primary looking fine, to say so on the card. */
    const val CHILDREN_SILENT_MS = 2 * 60 * MINUTE_MS

    enum class Level {
        NONE,

        /** The primary is failing: an urgent notice that opens the switch screen. */
        URGENT,

        /** The primary looks fine but no child has been heard for a while: a line on the relay card. */
        CHILDREN_SILENT,
    }

    /**
     * [quiet] is the primary's online silence ticked on the parent's alarm; [childrenLastSeen] the
     * last time each current child was heard (empty when there are none).
     */
    fun level(primary: RelayHealth, quiet: RelayFailover.Quiet, childrenLastSeen: List<Long>, nowMs: Long): Level {
        val refusedFor = if (primary.refusingPublishes) nowMs - maxOf(primary.lastPublishedMs, primary.firstSeenMs) else 0L
        if (quiet.ms >= FAILED_FOR_MS || refusedFor >= FAILED_FOR_MS) return Level.URGENT
        if (childrenLastSeen.isNotEmpty() && childrenLastSeen.all { nowMs - it >= CHILDREN_SILENT_MS }) return Level.CHILDREN_SILENT
        return Level.NONE
    }
}
