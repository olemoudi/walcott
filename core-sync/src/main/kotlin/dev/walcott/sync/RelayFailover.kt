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
 */
@Serializable
data class RelayHealth(
    val lastProofMs: Long = 0,
    val lastFailureMs: Long = 0,
    val failure: RelayFailure = RelayFailure.NONE,
    val failuresInRow: Int = 0,
    /** When this phone first had anything to say about this relay: where silence is counted from. */
    val firstSeenMs: Long = 0,
) {
    fun proven(nowMs: Long): RelayHealth =
        RelayHealth(lastProofMs = nowMs, lastFailureMs = lastFailureMs, firstSeenMs = firstSeenMs.takeIf { it > 0 } ?: nowMs)

    /** One failure of [kind]. [RelayFailure.NO_NETWORK] is not the relay's, and changes nothing but [firstSeenMs]. */
    fun failed(kind: RelayFailure, nowMs: Long): RelayHealth {
        val seen = firstSeenMs.takeIf { it > 0 } ?: nowMs
        if (kind == RelayFailure.NO_NETWORK || kind == RelayFailure.NONE) return copy(firstSeenMs = seen)
        return copy(lastFailureMs = nowMs, failure = kind, failuresInRow = failuresInRow + 1, firstSeenMs = seen)
    }
}

/**
 * When a phone stops trusting its primary relay alone, and when it goes back to it.
 *
 * Both sides keep listening to the primary throughout: failover ADDS relays, it never moves the
 * family. Every message is version-gated, commands and answers are applied once by id, so a
 * message arriving twice — once on each relay — changes nothing the second time.
 *
 * Silence is counted only while the phone itself had a working network: from the later of the
 * last proof of life, the last moment the phone was seen offline, and the moment it started
 * watching. A phone in a tunnel for five hours has not learnt anything about the relay.
 *
 * Pure, with the clock passed in, so the timings are unit-tested.
 */
object RelayFailover {

    private const val HOUR_MS = 60 * 60 * 1000L

    /**
     * How long a relay may go without a proof of life before the next one is tried. Long enough
     * that an evening of a relay's own trouble does not split a family across two relays, short
     * enough that a relay that is gone for good costs a family one afternoon, not a week.
     */
    const val SILENCE_MS = 4 * HOUR_MS

    /** How long the primary has to carry the parent again before a child stops listening to backups. */
    const val PRIMARY_BACK_MS = 24 * HOUR_MS

    /** How recently a family device has to have been heard on a backup for the parent to keep publishing there. */
    const val HEARD_WINDOW_MS = 7 * 24 * HOUR_MS

    /** Milliseconds a relay has been silent while this phone had a network, counted from the latest of the three. */
    fun silentMs(lastProofMs: Long, lastOfflineMs: Long, sinceMs: Long, nowMs: Long): Long =
        nowMs - maxOf(lastProofMs, lastOfflineMs, sinceMs)

    fun isSilent(lastProofMs: Long, lastOfflineMs: Long, sinceMs: Long, nowMs: Long): Boolean =
        silentMs(lastProofMs, lastOfflineMs, sinceMs, nowMs) >= SILENCE_MS

    /**
     * A child's failover, persisted between heartbeats. [depth] backups of the plan are switched on
     * (listened to and published on), the first [depth] in the plan's order.
     */
    @Serializable
    data class ChildFailover(
        /** The primary this was measured against; a different one starts the watch again. */
        val primary: String = "",
        val watchSinceMs: Long = 0,
        val depth: Int = 0,
        /** When the first backup was switched on. */
        val activeSinceMs: Long = 0,
        /** When the latest one was. */
        val depthSinceMs: Long = 0,
        /** When the primary first carried the parent again after [activeSinceMs]; 0 while it has not. */
        val primaryBackSinceMs: Long = 0,
    )

    /**
     * The child's next failover state.
     *
     * [backupProofMs] is the last proof of life of each backup in plan order. The first backup is
     * switched on once the primary has been silent for [SILENCE_MS]; the next one once the newest
     * one switched on has been silent for as long, the primary still silent too. All of them are
     * dropped once the primary has carried a parent snapshot for [PRIMARY_BACK_MS] — counted from
     * the first one it carried after failover started, and started again if it goes silent.
     */
    fun childNext(
        state: ChildFailover,
        primary: String,
        backupProofMs: List<Long>,
        primaryProofMs: Long,
        primaryParentMs: Long,
        lastOfflineMs: Long,
        nowMs: Long,
    ): ChildFailover {
        val watched = if (state.primary != primary || state.watchSinceMs <= 0 || state.watchSinceMs > nowMs) {
            ChildFailover(primary = primary, watchSinceMs = nowMs)
        } else {
            state
        }
        val backups = backupProofMs.size
        if (backups == 0) return ChildFailover(primary = primary, watchSinceMs = watched.watchSinceMs)
        val depth = watched.depth.coerceIn(0, backups)
        val primarySilent = isSilent(primaryProofMs, lastOfflineMs, watched.watchSinceMs, nowMs)
        if (depth == 0) {
            return if (primarySilent) {
                watched.copy(depth = 1, activeSinceMs = nowMs, depthSinceMs = nowMs, primaryBackSinceMs = 0)
            } else {
                watched.copy(depth = 0, activeSinceMs = 0, depthSinceMs = 0, primaryBackSinceMs = 0)
            }
        }
        val back = when {
            primarySilent -> 0L
            watched.primaryBackSinceMs > 0 -> watched.primaryBackSinceMs
            primaryParentMs > watched.activeSinceMs -> primaryParentMs
            else -> 0L
        }
        if (back > 0 && nowMs - back >= PRIMARY_BACK_MS) {
            return ChildFailover(primary = primary, watchSinceMs = nowMs)
        }
        val newestSilent = isSilent(backupProofMs[depth - 1], lastOfflineMs, watched.depthSinceMs, nowMs)
        return if (primarySilent && depth < backups && newestSilent) {
            watched.copy(depth = depth + 1, depthSinceMs = nowMs, primaryBackSinceMs = 0)
        } else {
            watched.copy(depth = depth, primaryBackSinceMs = back)
        }
    }

    /** Every backup switched on at once: a re-connection code was scanned, so the primary is known dead. */
    fun childAllOn(state: ChildFailover, primary: String, backups: Int, nowMs: Long): ChildFailover =
        if (backups == 0) {
            state
        } else {
            ChildFailover(
                primary = primary,
                watchSinceMs = state.watchSinceMs.takeIf { state.primary == primary && it > 0 } ?: nowMs,
                depth = backups,
                activeSinceMs = nowMs,
                depthSinceMs = nowMs,
            )
        }

    /**
     * The backups a parent publishes to besides the primary: those where a family device has been
     * heard within [HEARD_WINDOW_MS] — or all of them once the primary itself has been silent.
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
        health.lastProofMs >= health.lastFailureMs -> null
        health.failure == RelayFailure.AUTH || health.failure == RelayFailure.QUOTA -> Reason.REFUSED
        health.failure == RelayFailure.UNREACHABLE -> Reason.UNREACHABLE
        else -> null
    }

    /**
     * Parent: whether the family's primary relay is down — silent for [RelayFailover.SILENCE_MS]
     * while this phone had a network, and failing as a relay fails rather than as a phone does.
     *
     * When it is, every child is silent for the same reason, and telling the parent each of
     * their phones "may be unprotected" would be the wrong story twelve times over: the phones
     * keep the last rules they received, and the relay is the one thing to look at.
     */
    fun parentVerdict(primary: RelayHealth, lastOfflineMs: Long, nowMs: Long): Reason? {
        if (primary.firstSeenMs <= 0) return null
        if (!RelayFailover.isSilent(primary.lastProofMs, lastOfflineMs, primary.firstSeenMs, nowMs)) return null
        return reason(primary, lastOfflineMs)?.takeIf { it != Reason.NO_NETWORK }
    }
}
