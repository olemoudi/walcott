package dev.walcott.sync

import kotlinx.serialization.Serializable

/**
 * Why a relay did not answer, as far as a phone can tell. The difference matters to the people
 * reading it: a relay that refuses the family (it now wants an account, or the day's quota is
 * spent) needs somebody to do something, one that cannot be reached may simply come back, and a
 * phone with no network at all says nothing about the relay.
 */
enum class RelayFailure {
    NONE,

    /** 401/403: the relay wants credentials this family does not have (or has stopped honouring). */
    AUTH,

    /** ntfy's daily message quota (42908): refused until the relay's midnight. */
    QUOTA,

    /** DNS, TLS, a refused connection, a timeout or the relay failing on its own side. */
    UNREACHABLE,

    /** This phone had no working network when it asked: never counted against the relay. */
    NO_NETWORK,
}

/** What became of one request to a relay (see [RelayHealth]). */
object RelayOutcome {

    /**
     * The failure an HTTP answer amounts to, or null when it says nothing about the relay's health:
     * a success, or a burst limit (429 without the daily-quota code), which is a moment's trouble.
     */
    fun ofHttp(code: Int, body: String = ""): RelayFailure? = when {
        code in 200..299 -> null
        code == 401 || code == 403 -> RelayFailure.AUTH
        code == 429 && QUOTA_CODE in body -> RelayFailure.QUOTA
        code == 429 -> null
        else -> RelayFailure.UNREACHABLE
    }

    /**
     * A request that got no HTTP answer at all. With no validated network that is this phone's
     * problem, not the relay's; with one, DNS, TLS and connect failures all mean the same thing to
     * a family — the relay cannot be reached from here.
     */
    fun ofException(networkValidated: Boolean): RelayFailure =
        if (networkValidated) RelayFailure.UNREACHABLE else RelayFailure.NO_NETWORK

    /** Whether [code] is a refusal of the family's credentials (see [RelayFailure.AUTH]). */
    fun isAuth(code: Int): Boolean = code == 401 || code == 403

    /** ntfy's error code for "limit reached: daily message quota reached". */
    const val QUOTA_CODE = "42908"

    private const val HOUR_MS = 60 * 60 * 1000L

    /**
     * How long to wait before asking a relay that refused the family's credentials again, after
     * [refusalsInRow] refusals: an hour, then six. A refusal is not a dropped connection — asking
     * again in three seconds, or five minutes, gets the same answer and spends the battery and the
     * relay's patience on it. A network change or a new plan starts the count again.
     */
    fun authRetryMs(refusalsInRow: Int): Long = if (refusalsInRow <= 1) HOUR_MS else 6 * HOUR_MS
}

/**
 * The persisted health of one relay: when it last showed it is alive, and how it last failed.
 *
 * Proof of life is a valid ntfy answer — a poll body, the socket's `open` event, a publish
 * answered with the relay's `time`. A captive portal answering 200 is not one, which is why every
 * recorder of a proof parses what came back before calling [proven].
 *
 * Proof of life is not the whole story: a relay can keep answering subscriptions and keepalives
 * while refusing every publish — its daily quota spent for the whole home, or writes needing an
 * account. [refusingPublishes] says that, and no keepalive clears it; only a publish taken does.
 */
@Serializable
data class RelayHealth(
    val lastProofMs: Long = 0,
    val lastFailureMs: Long = 0,
    val failure: RelayFailure = RelayFailure.NONE,
    val failuresInRow: Int = 0,
    /** When this phone first had anything to say about this relay. */
    val firstSeenMs: Long = 0,
    /** Refusals of the family's credentials in a row, counted apart from every other failure. */
    val authRefusalsInRow: Int = 0,
    /** The last refusal of the family itself (credentials or quota), whatever request met it. */
    val lastRefusedMs: Long = 0,
    /** The last publish the relay took. */
    val lastPublishedMs: Long = 0,
) {
    /** The relay refused the family more recently than it last took a publish. */
    val refusingPublishes: Boolean get() = lastRefusedMs > lastPublishedMs

    fun proven(nowMs: Long): RelayHealth = copy(
        lastProofMs = nowMs,
        failure = RelayFailure.NONE,
        failuresInRow = 0,
        authRefusalsInRow = 0,
        firstSeenMs = firstSeenMs.takeIf { it > 0 } ?: nowMs,
    )

    /** A publish taken: proof of life, and the end of any refusal. */
    fun published(nowMs: Long): RelayHealth = proven(nowMs).copy(lastPublishedMs = nowMs)

    /** One failure of [kind]. [RelayFailure.NO_NETWORK] is not the relay's, and changes nothing but [firstSeenMs]. */
    fun failed(kind: RelayFailure, nowMs: Long): RelayHealth {
        val seen = firstSeenMs.takeIf { it > 0 } ?: nowMs
        if (kind == RelayFailure.NO_NETWORK || kind == RelayFailure.NONE) return copy(firstSeenMs = seen)
        val refused = kind == RelayFailure.AUTH || kind == RelayFailure.QUOTA
        return copy(
            lastFailureMs = nowMs,
            failure = kind,
            failuresInRow = failuresInRow + 1,
            firstSeenMs = seen,
            authRefusalsInRow = if (kind == RelayFailure.AUTH) authRefusalsInRow + 1 else authRefusalsInRow,
            lastRefusedMs = if (refused) nowMs else lastRefusedMs,
        )
    }
}

/**
 * When a phone stops trusting its primary relay alone, and when it goes back to it.
 *
 * Both sides keep listening to the primary throughout: failover ADDS relays, it never moves the
 * family. Every message is version-gated, commands and answers are applied once by id, so a
 * message arriving twice — once on each relay — changes nothing the second time.
 *
 * Silence is counted only while the phone itself had a working network ([Quiet]): a phone in a
 * tunnel for five hours has not learnt anything about the relay, and one that loses its network
 * for a minute every hour has not learnt that the relay is back either — the count pauses, it does
 * not start again.
 *
 * Pure, with the clock passed in, so the timings are unit-tested.
 */
object RelayFailover {

    private const val HOUR_MS = 60 * 60 * 1000L

    /**
     * How long a relay may go without carrying the family before the next one is tried. Long
     * enough that an evening of a relay's own trouble does not split a family across two relays,
     * short enough that a relay that is gone for good costs a family one afternoon, not a week.
     */
    const val SILENCE_MS = 4 * HOUR_MS

    /** How long the primary has to carry the parent again before a child stops listening to backups. */
    const val PRIMARY_BACK_MS = 24 * HOUR_MS

    /** How recently a family device has to have been heard on a backup for the parent to keep publishing there. */
    const val HEARD_WINDOW_MS = 7 * 24 * HOUR_MS

    /**
     * Online time a relay has gone without showing it works, as counted at the last [tick].
     * [ms] grows only across intervals with no sign of this phone being offline in them.
     */
    @Serializable
    data class Quiet(val ms: Long = 0, val tickMs: Long = 0) {
        val silent: Boolean get() = ms >= SILENCE_MS
    }

    /**
     * [quiet] brought up to [nowMs]: the relay showed it works at [aliveMs] (0 = never), and this
     * phone was last seen offline at [lastOfflineMs]. An interval that saw the phone offline is not
     * counted — paused, not reset; a sign of life resets the count to the time since it. A first
     * tick, or a clock moved back, starts from nothing.
     */
    fun tick(quiet: Quiet, aliveMs: Long, lastOfflineMs: Long, nowMs: Long): Quiet {
        if (quiet.tickMs <= 0 || nowMs < quiet.tickMs) return Quiet(0, nowMs)
        val (base, from) = if (aliveMs > quiet.tickMs) 0L to minOf(aliveMs, nowMs) else quiet.ms to quiet.tickMs
        val counted = if (lastOfflineMs > from) 0L else nowMs - from
        return Quiet(base + counted, nowMs)
    }

    /**
     * A child's failover, persisted between heartbeats. [depth] backups of the plan are switched on
     * (listened to and published on), the first [depth] in the plan's order.
     */
    @Serializable
    data class ChildFailover(
        /** The primary this was measured against; a different one starts the watch again. */
        val primary: String = "",
        /** How long the primary has gone without carrying the parent (see [Quiet]). */
        val primaryQuiet: Quiet = Quiet(),
        val depth: Int = 0,
        /** When the first backup was switched on. */
        val activeSinceMs: Long = 0,
        /** When the latest one was. */
        val depthSinceMs: Long = 0,
        /** The same count for the newest backup switched on. */
        val backupQuiet: Quiet = Quiet(),
        /** When the primary first carried the parent again after [activeSinceMs]; 0 while it has not. */
        val primaryBackSinceMs: Long = 0,
    )

    /**
     * The child's next failover state.
     *
     * A relay counts as working for a child when the PARENT comes through it — not merely when it
     * answers: a relay that keeps the socket alive and refuses every publish (its quota spent, or
     * writes now needing an account) would otherwise never be left. [primaryParentMs] and
     * [backupParentMs] are when each last carried a parent snapshot, [primaryRefusing] whether the
     * primary refuses this phone's own publishes ([RelayHealth.refusingPublishes]), which is
     * silence at once.
     *
     * The first backup is switched on once the primary has been quiet for [SILENCE_MS]; the next
     * once the newest has been quiet for as long, the primary still quiet. All of them are dropped
     * once the primary has carried a parent snapshot for [PRIMARY_BACK_MS] — counted from the
     * first one after failover started, and started again if it goes quiet again.
     */
    fun childNext(
        state: ChildFailover,
        primary: String,
        backupParentMs: List<Long>,
        primaryParentMs: Long,
        primaryRefusing: Boolean,
        lastOfflineMs: Long,
        nowMs: Long,
    ): ChildFailover {
        val watched = if (state.primary != primary) ChildFailover(primary = primary) else state
        val primaryQuiet = tick(watched.primaryQuiet, primaryParentMs, lastOfflineMs, nowMs)
        val primarySilent = primaryRefusing || primaryQuiet.silent
        val ticked = watched.copy(primaryQuiet = primaryQuiet)
        val backups = backupParentMs.size
        if (backups == 0) return ChildFailover(primary = primary, primaryQuiet = primaryQuiet)
        val depth = ticked.depth.coerceIn(0, backups)
        if (depth == 0) {
            return if (primarySilent) {
                ticked.copy(depth = 1, activeSinceMs = nowMs, depthSinceMs = nowMs, primaryBackSinceMs = 0, backupQuiet = Quiet(0, nowMs))
            } else {
                ChildFailover(primary = primary, primaryQuiet = primaryQuiet)
            }
        }
        val back = when {
            primarySilent -> 0L
            ticked.primaryBackSinceMs > 0 -> ticked.primaryBackSinceMs
            primaryParentMs > ticked.activeSinceMs -> primaryParentMs
            else -> 0L
        }
        if (back > 0 && nowMs - back >= PRIMARY_BACK_MS) {
            return ChildFailover(primary = primary, primaryQuiet = primaryQuiet)
        }
        val backupQuiet = tick(ticked.backupQuiet, backupParentMs[depth - 1], lastOfflineMs, nowMs)
        return if (primarySilent && depth < backups && backupQuiet.silent) {
            ticked.copy(depth = depth + 1, depthSinceMs = nowMs, primaryBackSinceMs = 0, backupQuiet = Quiet(0, nowMs))
        } else {
            ticked.copy(depth = depth, primaryBackSinceMs = back, backupQuiet = backupQuiet)
        }
    }

    /** Every backup switched on at once: a re-connection code was scanned, so the primary is known dead. */
    fun childAllOn(state: ChildFailover, primary: String, backups: Int, nowMs: Long): ChildFailover =
        if (backups == 0) {
            state
        } else {
            ChildFailover(
                primary = primary,
                primaryQuiet = state.primaryQuiet.takeIf { state.primary == primary } ?: Quiet(),
                depth = backups,
                activeSinceMs = nowMs,
                depthSinceMs = nowMs,
                backupQuiet = Quiet(0, nowMs),
            )
        }

    /**
     * Parent: whether its primary is as good as silent — quiet for [SILENCE_MS] while this phone
     * had a network ([quiet], ticked on its catch-up alarm), or refusing its publishes.
     */
    fun parentPrimarySilent(quiet: Quiet, primary: RelayHealth): Boolean = quiet.silent || primary.refusingPublishes

    /**
     * The backups a parent publishes to besides the primary: those where a family device has been
     * heard within [HEARD_WINDOW_MS] — or all of them once the primary itself is silent.
     */
    fun parentTargets(
        backups: List<String>,
        heardAtMs: Map<String, Long>,
        primarySilent: Boolean,
        nowMs: Long,
    ): List<String> =
        if (primarySilent) {
            backups
        } else {
            backups.filter { url -> heardAtMs[url]?.let { nowMs - it in 0..HEARD_WINDOW_MS } == true }
        }
}

/**
 * What to tell people when the relay is the problem, rather than any one phone.
 */
object RelayOutage {

    /** Why the family channel is down, in the terms a person can act on. */
    enum class Reason {
        /** This phone has no network: nothing to say about the relay. */
        NO_NETWORK,

        /** The relay refuses the family: it wants an account, or the day's quota is spent. */
        REFUSED,

        /** The relay cannot be reached. */
        UNREACHABLE,
    }

    /**
     * Why [health]'s relay is not working, or null when nothing says. The phone being offline
     * more recently than the relay last failed or answered takes precedence: a relay that failed
     * yesterday and a phone in airplane mode today is a phone in airplane mode.
     */
    fun reason(health: RelayHealth, lastOfflineMs: Long): Reason? = when {
        lastOfflineMs > 0 && lastOfflineMs >= maxOf(health.lastFailureMs, health.lastProofMs) -> Reason.NO_NETWORK
        health.refusingPublishes -> Reason.REFUSED
        health.lastProofMs >= health.lastFailureMs -> null
        health.failure == RelayFailure.AUTH || health.failure == RelayFailure.QUOTA -> Reason.REFUSED
        health.failure == RelayFailure.UNREACHABLE -> Reason.UNREACHABLE
        else -> null
    }

    /**
     * Parent: whether the family's primary relay is down — refusing the family's publishes, or
     * quiet for [RelayFailover.SILENCE_MS] of this phone's online time and failing as a relay
     * fails rather than as a phone does.
     *
     * When it is, every child is silent for the same reason, and telling the parent each of
     * their phones "may be unprotected" would be the wrong story twelve times over: the phones
     * keep the last rules they received, and the relay is the one thing to look at.
     */
    fun parentVerdict(primary: RelayHealth, quiet: RelayFailover.Quiet, lastOfflineMs: Long): Reason? {
        if (primary.refusingPublishes) return Reason.REFUSED
        if (!quiet.silent) return null
        return reason(primary, lastOfflineMs)?.takeIf { it != Reason.NO_NETWORK }
    }
}
