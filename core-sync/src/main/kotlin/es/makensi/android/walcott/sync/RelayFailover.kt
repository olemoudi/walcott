package es.makensi.android.walcott.sync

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
    /** The first refusal since the relay last took a publish; 0 while it takes them. */
    val refusingSinceMs: Long = 0,
    /** How many refusals since the relay last took a publish. */
    val refusalsSincePublish: Int = 0,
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
    fun published(nowMs: Long): RelayHealth =
        proven(nowMs).copy(lastPublishedMs = nowMs, refusingSinceMs = 0, refusalsSincePublish = 0)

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
            refusingSinceMs = if (refused && !refusingPublishes) nowMs else refusingSinceMs,
            refusalsSincePublish = if (refused) refusalsSincePublish + 1 else refusalsSincePublish,
        )
    }
}

/**
 * How long a relay has gone without showing it works, counted only while this phone itself had a
 * working network ([Quiet]): a phone in a tunnel for five hours has learnt nothing about the relay,
 * and one that loses its network for a minute every hour has not learnt that the relay is back
 * either — the count pauses, it does not start again.
 *
 * What the count drives lives elsewhere: a child hunting for the parent's switch order
 * ([RelayHunt]), the parent being asked to choose another relay ([RelaySwitchPrompt]), and what
 * the parent is told about an outage ([RelayOutage]).
 *
 * Pure, with the clock passed in, so the timings are unit-tested.
 */
object RelayFailover {

    private const val HOUR_MS = 60 * 60 * 1000L

    /** How long the parent's primary may be quiet before its outage is the relay's, not a phone's. */
    const val SILENCE_MS = 4 * HOUR_MS

    /** How recently another parent phone has to have been heard for its build to count. */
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
