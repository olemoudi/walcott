package es.makensi.android.walcott.rules

import java.time.Duration
import java.time.LocalDateTime

/** Something the rules are about to close, and how long is left of it. */
data class ClosingSoon(
    val reason: BlockReason,
    /** The app this is about; empty when it is the whole device (bedtime, screen-free time). */
    val packageName: String,
    val left: Duration,
)

/**
 * How long until the rules close what the child is using, so they can be told beforehand
 * instead of the screen dying mid-game. Pure and stateless like the rest of the engine: it
 * reads no clock, and what to do with the answer (warn once, warn twice, stay quiet) is the
 * caller's business.
 *
 * Time rules are read by walking the clock forward a minute at a time and asking [RuleEngine]
 * what it would say. Deliberately naive: bedtime, family screen-free windows and an app's own
 * windows each have their own rules about day types, weekday filters and special days, and
 * restating any of that here to work out "when does the next one start" is how a warning and
 * the block it warns about end up disagreeing.
 */
object CloseWatch {

    /**
     * How long before a close the child hears about it.
     *
     * Three rungs, descending: the half hour is a heads-up, the five minutes are "find a save
     * point", and the last minute is the one that stops the screen dying mid-sentence. The last
     * one matters most and was the one missing — five minutes of warning is plenty of time to
     * forget you were warned, and the complaint it answers is never "nobody told me half an hour
     * ago", it is "it just closed".
     *
     * Each rung is announced at most once per countdown ([es.makensi.android.walcott.enforcement.TimeWarnings]),
     * and the enforcement loop samples every two seconds while a limited app is in the
     * foreground, so a one-minute rung is comfortably inside what it can see.
     */
    val WARN_MINUTES = listOf(30, 5, 1)

    /**
     * How little has to be left before Walcott starts saying anything about it at all.
     *
     * The top rung, named: under half an hour the warnings engage — the timed ones as the app is
     * used ([WARN_MINUTES]), and the one shown on opening it ([worthAnnouncingOnOpen]). Above
     * this the app says nothing, because "nine hours left" is not news and a phone that reports
     * numbers nobody needed teaches its owner to stop reading them.
     */
    val WARN_FROM: Duration = Duration.ofMinutes(WARN_MINUTES.max().toLong())

    private val HORIZON: Duration = WARN_FROM

    /**
     * What will close [packageName] first — its own time running out, or a rule about the
     * clock — within the warning horizon. Null when nothing does, or when it is closed already.
     */
    fun nextClose(
        config: FamilyConfig,
        packageName: String,
        now: LocalDateTime,
        usageToday: Map<String, Duration> = emptyMap(),
        extraTime: Map<String, Duration> = emptyMap(),
    ): ClosingSoon? {
        // Already closed: there is nothing to warn about, and the child can see it.
        val verdict = RuleEngine.evaluate(config, packageName, now, usageToday, extraTime)
        if (verdict is Verdict.Blocked) return null

        // This app's OWN time, worked out here rather than read off the verdict: the verdict
        // reports whichever limit ends first, so once the day has a total of its own it can be
        // the phone's number that comes back — and announcing that as "5 minutes left in Roblox"
        // sends a child looking for the app that ran out when every app has.
        val appLeft = config.allowanceFor(packageName, config.calendar.dayTypeOf(now), extraTime)
            ?.minus(usageToday[packageName] ?: Duration.ZERO)
        val budget = appLeft
            ?.takeIf { it > Duration.ZERO && it <= HORIZON }
            ?.let { ClosingSoon(BlockReason.BUDGET_EXHAUSTED, packageName, it) }

        // Asked with no usage on purpose: the budget's countdown is the arithmetic above, and
        // letting it answer here too would report every app as closing the minute it runs out.
        val timed = firstMinute(now) { at ->
            (RuleEngine.evaluate(config, packageName, at, emptyMap(), emptyMap()) as? Verdict.Blocked)
                ?.reason
                ?.takeIf { it == BlockReason.BEDTIME || it == BlockReason.BLOCKED_WINDOW }
        }?.let { (reason, left) ->
            // Bedtime and the family's screen-free hours are ONE event for the whole phone, and
            // reporting them under whichever app the child happens to be holding made them look
            // like a different countdown in each: the caller remembers what it has already said
            // by reason AND package (see TimeWarnings), so leaving a game for the home screen
            // earned the same bedtime a second warning and a second notification beside the
            // first. An app's OWN window stays the app's — that one really is per-app.
            val deviceWide = RuleEngine.deviceWideBlock(config, now.plusMinutes(left.toMinutes())) != null
            ClosingSoon(reason, if (deviceWide) "" else packageName, left)
        }

        // The day's total, which closes this app as surely as its own budget does and is not
        // about this app at all — so it is reported with no package, like bedtime, and the
        // caller remembers it once for the phone rather than once per app the child passes
        // through (see TimeWarnings).
        val screen = screenClose(config, now, usageToday, extraTime)

        return listOfNotNull(budget, timed, screen).minByOrNull { it.left }
    }

    /**
     * The day's total running out, if it is close enough to be worth saying — the phone-wide
     * countdown, told as one event however many apps the child moves through.
     */
    private fun screenClose(
        config: FamilyConfig,
        now: LocalDateTime,
        usageToday: Map<String, Duration>,
        extraTime: Map<String, Duration>,
    ): ClosingSoon? {
        val left = config.screenTimeLeftAt(
            config.calendar.dayTypeOf(now),
            ScreenTime.of(usageToday),
            extraTime,
        ) ?: return null
        if (left <= Duration.ZERO || left > HORIZON) return null
        return ClosingSoon(BlockReason.SCREEN_BUDGET, "", left)
    }

    /**
     * When the whole device closes next (bedtime or a family screen-free window), for a child
     * using something Walcott doesn't limit: their app isn't going anywhere, but the phone is.
     */
    fun nextDeviceWideClose(
        config: FamilyConfig,
        now: LocalDateTime,
        usageToday: Map<String, Duration> = emptyMap(),
        extraTime: Map<String, Duration> = emptyMap(),
    ): ClosingSoon? {
        if (RuleEngine.deviceWideBlock(config, now) != null) return null
        val timed = firstMinute(now) { at -> RuleEngine.deviceWideBlock(config, at) }
            ?.let { (reason, left) -> ClosingSoon(reason, "", left) }
        // The total cannot be found by walking the clock — it is spent by using the phone, not
        // by time passing — so it is asked for directly and then raced against whatever the
        // clock is about to do.
        val screen = screenClose(config, now, usageToday, extraTime)
        return listOfNotNull(timed, screen).minByOrNull { it.left }
    }

    /**
     * The first minute after [now] at which any of [blocked] would be allowed again, or null when
     * nothing is blocked.
     *
     * For a phone whose screen is off. The enforcement loop parks while nobody is looking, which
     * is right for closing things — an app that cannot be seen being used needs no closing — and
     * was wrong for opening them: bedtime ended, the phone stayed in a pocket, and every app it had
     * suspended stayed suspended until somebody happened to turn the screen on. A suspended app
     * cannot ring, so the parent's call on a messaging app went unanswered on a phone whose rules
     * said it should be ringing. This is when to wake up and give them back.
     *
     * Walked a minute at a time against [RuleEngine], like [nextClose], for the same reason: every
     * window has its own rules about day types and special days, and restating them here is how
     * two answers about one clock come to disagree. The walk stops at midnight, which is itself an
     * answer when something is still blocked: the day's counters start again, the day type can
     * change, and the caller asks afresh then. Counted against today's [usageToday], which cannot
     * go down before then.
     */
    fun nextOpening(
        config: FamilyConfig,
        blocked: Set<String>,
        now: LocalDateTime,
        usageToday: Map<String, Duration> = emptyMap(),
        extraTime: Map<String, Duration> = emptyMap(),
    ): LocalDateTime? {
        if (blocked.isEmpty()) return null
        val start = now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES)
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay()
        var at = start.plusMinutes(1)
        while (at.isBefore(midnight)) {
            val opens = blocked.any { pkg ->
                RuleEngine.evaluate(config, pkg, at, usageToday, extraTime) !is Verdict.Blocked
            }
            if (opens) return at
            at = at.plusMinutes(1)
        }
        return midnight
    }

    /**
     * The first minute after [now] at which any of [open] would be closed by the rules, or null
     * when nothing is open to close.
     *
     * The other half of [nextOpening], for the same parked loop. Closing was thought safe to leave
     * until the screen came on — nobody is using an app that cannot be seen — and it is not: music,
     * a video's sound or a voice chat started before bedtime plays on in a pocket, and an app that
     * is not suspended at nine is an app whose sound goes on past nine. Waiting for the half-hourly
     * heartbeat to close it was most of an hour of bedtime.
     *
     * Walked a minute at a time against [RuleEngine] for the reason [nextOpening] is. Only the
     * clock can close anything here: with the screen off the counters do not move. When nothing
     * closes before midnight, midnight itself is the answer — the day type and its rules change
     * then, and the loop asks again from there rather than sleeping through tomorrow's bedtime.
     */
    fun nextClosing(
        config: FamilyConfig,
        open: Set<String>,
        now: LocalDateTime,
        usageToday: Map<String, Duration> = emptyMap(),
        extraTime: Map<String, Duration> = emptyMap(),
    ): LocalDateTime? {
        if (open.isEmpty()) return null
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay()
        for (at in changeMinutes(config, now, midnight)) {
            val closes = open.any { pkg ->
                RuleEngine.evaluate(config, pkg, at, usageToday, extraTime) is Verdict.Blocked
            }
            if (closes) return at
        }
        return midnight
    }

    /**
     * The minutes after [now] and before [until] (same day) at which any verdict COULD change,
     * in order: the first minute, and the minute every boundary the rules know of falls in or
     * after — a window's start or end (bedtime, its one-off moved start, a screen-free window,
     * an app's own window), a weekend edge, a pause's end.
     *
     * Between two of these nothing the engine reads changes: with the screen off the counters
     * stand still, and every rule about the clock compares it with one of these times. So asking
     * only here gives the walk a minute at a time's answer (tested against it) for a few dozen
     * evaluations instead of a thousand per app.
     */
    internal fun changeMinutes(config: FamilyConfig, now: LocalDateTime, until: LocalDateTime): List<LocalDateTime> {
        val times = mutableSetOf<java.time.LocalTime>()
        fun add(window: TimeWindow) {
            times += window.start
            times += window.end
        }
        val delay = config.todayException.bedtimeDelayMinutes.toLong()
        config.bedtime.values.forEach { window ->
            add(window)
            if (delay != 0L) times += window.start.plusMinutes(delay)
        }
        config.blockedWindows.values.forEach { it.forEach(::add) }
        config.perAppPolicies.values.forEach { policy -> policy.blockedWindows.values.forEach { it.forEach(::add) } }
        config.calendar.weekendStartsFriday?.let(times::add)
        config.calendar.weekendEndsSunday?.let(times::add)
        config.todayException.pauseUntil?.let { times += it.toLocalTime() }

        val first = now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES).plusMinutes(1)
        val minutes = sortedSetOf(first)
        val day = now.toLocalDate()
        for (time in times) {
            // The minute a boundary falls in, and the next: a verdict asked on the minute
            // changes at the first minute at or after the boundary.
            val inMinute = day.atTime(time).truncatedTo(java.time.temporal.ChronoUnit.MINUTES)
            for (at in listOf(inMinute, inMinute.plusMinutes(1))) {
                if (at.isAfter(first) && at.isBefore(until)) minutes += at
            }
        }
        return minutes.filter { it.isBefore(until) }
    }

    /** The warning [left] has earned — the smallest threshold it has reached — or null. */
    fun thresholdFor(left: Duration): Int? =
        WARN_MINUTES.filter { left <= Duration.ofMinutes(it.toLong()) }.minOrNull()

    /**
     * Whether opening an app is worth telling the child what is left in it.
     *
     * The same threshold as every other warning, so a child meets one rule rather than several:
     * under half an hour Walcott speaks, above it stays quiet. Null means the app has no limit —
     * nothing to report — and a blocked app cannot be opened to be told anything.
     */
    fun worthAnnouncingOnOpen(remaining: Duration?): Boolean =
        remaining != null && remaining <= WARN_FROM

    /**
     * How little has to be left of an app's time before it is worth the child's attention.
     *
     * One threshold, doing two jobs that must not disagree: which apps earn a place on the
     * child's home, and which cards offer the shortcut to ask for more. Two numbers would put a
     * card on screen that says "running out" and offers nothing to do about it, which is the
     * exact shape of the problem this replaced.
     *
     * Comfortably above the five-minute warning rung, so by the time the banner fires the card
     * the child reaches for is already there.
     */
    val RUNNING_LOW_BELOW: Duration = Duration.ofMinutes(10)

    /**
     * Whether an app is close enough to the end to be shown, and offered more time. [remaining]
     * is null once the app is blocked, which is the clearest possible yes.
     *
     * The shortcut used to appear only after the app had already closed, which put the one
     * moment a child most wants it — watching the last minute tick away — in a dead zone: the
     * card read "1m left" and offered nothing, and the only way through was to go back into the
     * app, be shut out of it, and come back. Asking BEFORE the screen dies is the entire point
     * of knowing it is about to.
     */
    fun runningLow(remaining: Duration?, blocked: Boolean): Boolean =
        blocked || (remaining != null && remaining <= RUNNING_LOW_BELOW)

    /** The first minute after [now], within the horizon, where [test] answers something. */
    private inline fun <T : Any> firstMinute(
        now: LocalDateTime,
        test: (LocalDateTime) -> T?,
    ): Pair<T, Duration>? {
        for (minute in 1..HORIZON.toMinutes()) {
            val found = test(now.plusMinutes(minute)) ?: continue
            return found to Duration.ofMinutes(minute)
        }
        return null
    }
}
