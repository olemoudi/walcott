package es.makensi.android.walcott.data

import es.makensi.android.walcott.rules.ExtraTime
import es.makensi.android.walcott.rules.FamilyConfig
import java.time.Duration
import java.time.LocalDateTime

/**
 * Parent-side dashboard math over a child's reported usage and its resolved policy. Pure so
 * it's unit-tested on the JVM.
 */
object ChildStats {

    /** Widest offset java.time will accept (±18h); anything else is a broken or hostile child. */
    private val OFFSET_MINUTES = -18 * 60..18 * 60

    /**
     * The clock to read a child by: its own when it reported a UTC offset, the parent's when it
     * didn't. Everything the child publishes — `epochDay`, the usage and extra counters, the day
     * type its budget depends on — is keyed to the child's calendar day, so dating it with the
     * parent's clock is only right while both share a timezone. When they don't (either one on a
     * plane), the parent's day and the child's differ and the usage reads as zero.
     *
     * [tzOffsetMinutes] comes off the wire, so an out-of-range value is treated as unreported
     * rather than thrown: a corrupt snapshot must degrade to the old behaviour, not crash the
     * parent's home screen.
     */
    fun localNow(tzOffsetMinutes: Int?, nowMs: Long, parentNow: LocalDateTime): LocalDateTime {
        if (tzOffsetMinutes == null || tzOffsetMinutes !in OFFSET_MINUTES) return parentNow
        return LocalDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(nowMs),
            java.time.ZoneOffset.ofTotalSeconds(tzOffsetMinutes * 60),
        )
    }

    /**
     * Whether [epochDay] — the day a child stamped its counters with — is still that child's
     * current day, and so whether those counters may be shown as "today". False for a device
     * that hasn't published since yesterday: its numbers are real but they are not today's.
     */
    fun reportsCurrentDay(
        epochDay: Long,
        tzOffsetMinutes: Int?,
        nowMs: Long,
        parentNow: LocalDateTime,
    ): Boolean = epochDay == localNow(tzOffsetMinutes, nowMs, parentNow).toLocalDate().toEpochDay()

    /**
     * The limit an app gets today unless something was set for it, or null when the family has
     * no default. What replaced "time left today": with a per-app allowance there is no single
     * number left to show — an unused app still has its full hour, so summing them would report
     * a day's worth of screen time per installed app. The number a parent can actually act on is
     * the allowance itself, and the child's own screen shows what is left app by app.
     */
    fun defaultBudgetToday(config: FamilyConfig, now: LocalDateTime): Duration? =
        config.defaultAppBudget[config.calendar.dayTypeOf(now)]

    /**
     * How long the child has already spent today on whatever a request is asking for — the one
     * fact that decides the answer, and the one the parent otherwise has to leave the request
     * and go dig for.
     *
     * Null when the counters on file are not today's: a device that hasn't checked in since
     * yesterday still reports real numbers, and showing them as "today" would be worse than
     * showing nothing. An app with no entry has genuinely spent nothing, which is zero, not null.
     */
    fun usedTodayOn(
        target: String,
        usage: List<es.makensi.android.walcott.sync.UsageEntry>,
        epochDay: Long,
        tzOffsetMinutes: Int?,
        nowMs: Long,
        parentNow: LocalDateTime,
        /**
         * The phone's own count of today (see ChildSnapshot.screenTimeTodaySeconds), which "all
         * apps" means when the phone said it; -1 sums [usage] as older phones need.
         */
        screenTotalSeconds: Long = -1,
    ): Duration? {
        if (!reportsCurrentDay(epochDay, tzOffsetMinutes, nowMs, parentNow)) return null
        val seconds = if (target == ExtraTime.ALL_APPS) {
            if (screenTotalSeconds >= 0) screenTotalSeconds else usage.sumOf { it.seconds }
        } else {
            usage.firstOrNull { it.categoryId == target }?.seconds ?: 0L
        }
        return Duration.ofSeconds(seconds)
    }

    /**
     * The allowance that target answers to today, so "already 1h 20m" can be read against
     * something. Null when there is no single number to quote: "all apps" is a request against
     * every per-app allowance at once, and an app can be set free of limits entirely.
     */
    fun limitTodayOn(config: FamilyConfig, target: String, now: LocalDateTime): Duration? =
        if (target == ExtraTime.ALL_APPS) null else config.budgetFor(target, config.calendar.dayTypeOf(now))

    /**
     * Today's counters as the parent's rule screens should read them: the apps as reported, plus
     * the correction that makes their total the phone's own ([screenTotalSeconds], see
     * ChildSnapshot.screenTimeTodaySeconds) — so a day's total judged here agrees with the one the
     * phone enforces, picture-in-picture and capped lists included. Unchanged for a phone that
     * does not say (-1).
     */
    fun usageForRules(usage: Map<String, Duration>, screenTotalSeconds: Long): Map<String, Duration> {
        if (screenTotalSeconds < 0) return usage
        val counted = usage.values.sumOf { it.seconds }
        if (counted == screenTotalSeconds) return usage
        return usage + (es.makensi.android.walcott.rules.ScreenTime.OVERLAP to Duration.ofSeconds(counted - screenTotalSeconds))
    }

    /**
     * A device's screen time today as the parent should show it: the phone's own count when it
     * sends one (see ChildSnapshot.screenTimeTodaySeconds — two apps sharing the screen counted
     * once), else the sum of its apps, as phones before 170 were always read.
     */
    fun screenTodaySeconds(usageSeconds: List<Long>, screenTotalSeconds: Long): Long =
        if (screenTotalSeconds >= 0) screenTotalSeconds else usageSeconds.sum()

    /** Below this much use in a week, a preinstalled app is not worth a line (see [unmanagedPreinstalled]). */
    const val UNMANAGED_HINT_MIN_SECONDS = 10 * 60L

    /** At most this many lines in the hint: the apps a week actually went into, not an inventory. */
    const val UNMANAGED_HINT_MAX_APPS = 5

    /**
     * The apps that came with [apps]' phone, were used this week, and that phone does NOT manage —
     * the ones a bedtime or a spent day cannot close, only cut off from the network (see
     * `es.makensi.android.walcott.rules.Curfew`). Most used first, with their seconds this week.
     *
     * Leaves out what could not be managed if the parent asked: the apps a person is reached
     * with ([es.makensi.android.walcott.sync.InstalledAppInfo.reachOut]), what the phone runs on
     * ([es.makensi.android.walcott.sync.InstalledAppInfo.alwaysAvailable]) and [never] (Play, Settings…). A
     * button that the child's phone would quietly ignore is worse than no button.
     */
    fun unmanagedPreinstalled(
        apps: List<es.makensi.android.walcott.sync.InstalledAppInfo>,
        config: FamilyConfig,
        secondsThisWeek: Map<String, Long>,
        never: Set<String>,
    ): List<Pair<es.makensi.android.walcott.sync.InstalledAppInfo, Long>> {
        val optedIn = config.managedSystemPackages()
        return apps.asSequence()
            .filter { it.system && !it.reachOut && !it.alwaysAvailable }
            .filter { it.packageName !in optedIn && it.packageName !in never }
            .filter { it.packageName !in config.essentialPackages }
            .map { it to (secondsThisWeek[it.packageName] ?: 0L) }
            .filter { it.second >= UNMANAGED_HINT_MIN_SECONDS }
            .sortedByDescending { it.second }
            .take(UNMANAGED_HINT_MAX_APPS)
            .toList()
    }
}
