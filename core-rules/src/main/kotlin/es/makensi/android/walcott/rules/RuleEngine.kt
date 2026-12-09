package es.makensi.android.walcott.rules

import java.time.Duration
import java.time.LocalDateTime

/**
 * Deterministic, stateless evaluator: it reads no clock or storage — everything comes in
 * as parameters. The enforcement service calls it with real state; tests, with whatever
 * state they want to reproduce.
 *
 * Precedence: essential > bedtime > blocked window > budget. An app nobody has set a rule for
 * answers to the family's default daily budget, and to nothing at all when there isn't one —
 * a newly installed app is never restricted by a rule that predates it.
 */
object RuleEngine {

    fun evaluate(
        config: FamilyConfig,
        packageName: String,
        now: LocalDateTime,
        /** Time used today per app (package -> duration). */
        usageToday: Map<String, Duration> = emptyMap(),
        /** Extra time granted today, keyed by package or [ExtraTime.ALL_APPS]. */
        extraTime: Map<String, Duration> = emptyMap(),
    ): Verdict {
        if (packageName in config.essentialPackages) return Verdict.Allowed

        val dayType = config.calendar.dayTypeOf(now)
        val time = now.toLocalTime()
        // Blocked windows can be restricted to certain weekdays and can step aside on special
        // days; bedtime is per day type and reads the clock alone.
        val specialDay = dayType == DayType.HOLIDAY

        // Above every rule, because it is not one: a parent said "put it down, now", and no
        // standing rule and no granted minute is an answer to that.
        if (config.todayException.pausedAt(now)) return Verdict.Blocked(BlockReason.PAUSED)

        // A bedtime can name exceptions too — the same field, the same meaning. The editor only
        // offers it on screen-free windows today, but the engine has no business knowing which
        // screen a window was written on.
        config.bedtimeAt(now)?.let { window ->
            if (time in window && !window.allows(packageName)) return Verdict.Blocked(BlockReason.BEDTIME)
        }
        // Family-wide screen-free windows: like bedtime, a hard block on every non-essential
        // app — checked before any budget, so an app with no limit is inside them too. Extra
        // time never lifts a window.
        //
        // Unless the window says otherwise about THIS app: a homework window that takes the
        // dictionary away with everything else is a window nobody sets (see
        // TimeWindow.allowedPackages).
        if (config.blockedWindows[dayType].orEmpty()
                .any { it.appliesAt(now, specialDay) && !it.allows(packageName) }
        ) {
            return Verdict.Blocked(BlockReason.BLOCKED_WINDOW)
        }

        val appPolicy = config.perAppPolicies[packageName]
        if (appPolicy?.blockedWindows?.get(dayType).orEmpty().any { it.appliesAt(now, specialDay) }) {
            return Verdict.Blocked(BlockReason.BLOCKED_WINDOW)
        }

        // The phone's own total for the day, which is not about this app at all: every minute
        // spends it and running out shuts everything. Read from the counters that were passed in
        // rather than from a number alongside them, so there is nothing to forget and no second
        // total that can disagree (see ScreenTime).
        //
        // An app marked "never limit this" is outside it, like it is outside every budget: the
        // reason a parent marks the bus timetable or the chat with them is that it has to work,
        // and a total that closed it would be the family's own escape hatch closing itself. Its
        // minutes still COUNT towards the total — time is time — they just cannot be stopped by it.
        val screenLeft = if (appPolicy?.unlimited == true || packageName in config.reachOutPackages) {
            null
        } else {
            config.screenTimeLeftAt(dayType, ScreenTime.of(usageToday), extraTime)
        }
        if (screenLeft != null && screenLeft <= Duration.ZERO) {
            return Verdict.Blocked(BlockReason.SCREEN_BUDGET)
        }

        // The budget plus the extra time that reaches this app: its own grant always, plus any
        // "all apps" grant — but only while the app is on the family default. A budget somebody
        // set for this app on purpose is not something a blanket "everyone gets 30 more minutes"
        // should blow past. Written once, in FamilyConfig, because everything that draws a
        // number for a child reads it and they have to agree (see appStatus, activeBlocks).
        val allowance = config.allowanceFor(packageName, dayType, extraTime)
            ?: return screenLeft?.let { Verdict.AllowedWithBudget(it) } ?: Verdict.Allowed

        val remaining = allowance - (usageToday[packageName] ?: Duration.ZERO)
        return if (remaining > Duration.ZERO) {
            // Whichever runs out first is what "how long have I got" means. The reason behind the
            // number is a separate question, and the screens that need it ask it separately
            // (see StatusLine, CloseWatch): a child told "5 minutes" and then cut off by the
            // phone's total rather than by this app has still been told the truth.
            Verdict.AllowedWithBudget(minOf(remaining, screenLeft ?: remaining))
        } else {
            Verdict.Blocked(BlockReason.BUDGET_EXHAUSTED)
        }
    }

    /**
     * The block that applies to EVERY non-essential app right now (bedtime, or a family-wide
     * screen-free window), or null when nothing device-wide is in force.
     *
     * The same two checks [evaluate] runs before it looks at any app, pulled out so a caller can
     * ask the question once instead of per package: a device that has just entered bedtime has
     * one thing to say, not one thing per installed app.
     */
    fun deviceWideBlock(config: FamilyConfig, now: LocalDateTime): BlockReason? {
        val dayType = config.calendar.dayTypeOf(now)
        if (config.todayException.pausedAt(now)) return BlockReason.PAUSED
        config.bedtimeAt(now)?.let { if (now.toLocalTime() in it) return BlockReason.BEDTIME }
        val specialDay = dayType == DayType.HOLIDAY
        return if (config.blockedWindows[dayType].orEmpty().any { it.appliesAt(now, specialDay) }) {
            BlockReason.BLOCKED_WINDOW
        } else {
            null
        }
    }

    /**
     * Whether the phone's own total for today is spent (see [FamilyConfig.dailyScreenBudget]).
     * False when there is no total.
     */
    fun screenBudgetSpent(
        config: FamilyConfig,
        now: LocalDateTime,
        usageToday: Map<String, Duration>,
        extraTime: Map<String, Duration> = emptyMap(),
    ): Boolean {
        val left = config.screenTimeLeftAt(config.calendar.dayTypeOf(now), ScreenTime.of(usageToday), extraTime)
        return left != null && left <= Duration.ZERO
    }

    /**
     * What shuts the apps this phone does NOT manage right now — the ones that cannot be
     * suspended and lose their network instead (see [Curfew]) — or null when nothing does.
     *
     * Everything [deviceWideBlock] answers, plus a spent day's total. The total is a promise about
     * the whole phone ("every app spends the same clock"), and the apps it was failing on were
     * exactly the ones a day disappears into: a browser or a video app that ships with the phone
     * counts towards the total like any other and, unmanaged, kept working once it was spent.
     * Not part of [deviceWideBlock] itself, which reads the clock alone and is asked by things
     * that have no counters to hand (warnings, the parent's wall, the battery baseline).
     */
    fun shutForUnmanaged(
        config: FamilyConfig,
        now: LocalDateTime,
        usageToday: Map<String, Duration> = emptyMap(),
        extraTime: Map<String, Duration> = emptyMap(),
    ): BlockReason? = deviceWideBlock(config, now)
        ?: BlockReason.SCREEN_BUDGET.takeIf { screenBudgetSpent(config, now, usageToday, extraTime) }

    /**
     * What [shutForUnmanaged] leaves open: what the running window allows, or — when only the
     * day's total is spent — the apps the total never reaches ([AppPolicy.unlimited], the ones
     * the family marked "never limit this") and the phone's [navigation] apps. Essentials and the
     * messaging app are spared by the caller, as they are at bedtime.
     *
     * Navigation only for the total, because the total runs out at any hour: a child finding
     * their way home at six in the evening is not the evening carrying on, and maps that lose
     * their network mid-route is a rule doing harm nobody chose. Bedtime is a decision about the
     * night, and keeps them.
     */
    fun unmanagedExemptions(
        config: FamilyConfig,
        now: LocalDateTime,
        usageToday: Map<String, Duration> = emptyMap(),
        extraTime: Map<String, Duration> = emptyMap(),
        navigation: Set<String> = emptySet(),
    ): Set<String> = when {
        deviceWideBlock(config, now) != null -> windowExemptions(config, now)
        screenBudgetSpent(config, now, usageToday, extraTime) ->
            config.perAppPolicies.filterValues { it.unlimited }.keys + navigation
        else -> emptySet()
    }

    /**
     * The apps a window running at [now] leaves open — what "device-wide" does NOT reach.
     *
     * Its own question because [deviceWideBlock] answers about the PHONE and this is about the
     * exceptions: the DNS filter must not cut off an app the window itself allows, and a screen
     * that says "nothing opens" over a homework window with three apps in it is wrong.
     */
    fun windowExemptions(config: FamilyConfig, now: LocalDateTime): Set<String> {
        val dayType = config.calendar.dayTypeOf(now)
        val specialDay = dayType == DayType.HOLIDAY
        // The INTERSECTION of what each running rule allows, not the union: two rules running at
        // once are two rules, and an app the homework window leaves open is still shut by a
        // bedtime that says nothing about it. A pause allows nothing, which the empty set says.
        val running = mutableListOf<Set<String>>()
        if (config.todayException.pausedAt(now)) running.add(emptySet())
        config.bedtimeAt(now)?.let { if (now.toLocalTime() in it) running.add(it.allowedPackages) }
        config.blockedWindows[dayType].orEmpty()
            .filter { it.appliesAt(now, specialDay) }
            .forEach { running.add(it.allowedPackages) }
        if (running.isEmpty()) return emptySet()
        return running.reduce { a, b -> a intersect b }
    }

    /**
     * Whether this config must fail CLOSED when screen-time counting is unavailable (usage
     * access revoked). Budgets depend on the counter: without it they never run out, so
     * revoking the permission would mean unlimited time — the opposite of what the parent
     * configured. Pure time rules (bedtime, blocked windows) don't need the counter, so a
     * config without budgets can safely keep enforcing as usual.
     */
    fun requiresUsageCounting(config: FamilyConfig): Boolean =
        config.defaultAppBudget.isNotEmpty() ||
            // The day's total is counted off the same counter, so a family that sets ONLY a
            // total must fail closed without it too — otherwise the one rule they wrote is the
            // one revoking a permission turns off.
            config.dailyScreenBudget.isNotEmpty() ||
            // Per-app budgets count down off the same counter. Missing them here was a real
            // bypass: a family that caps only individual apps ("WhatsApp, 30 min") kept
            // enforcing "as usual" with the counter gone, which for a budget means forever.
            config.perAppPolicies.values.any { it.dailyBudget.isNotEmpty() }

    /**
     * Whether this config depends on the device clock being right. Every rule this engine
     * applies is a rule about *when*: bedtime, blocked windows, and budgets that reset at
     * midnight. A config with none of them can't be walked past by moving the clock.
     */
    fun requiresTrustedClock(config: FamilyConfig): Boolean =
        config.bedtime.isNotEmpty() ||
            // A total that resets at midnight is a rule about when, like every other one here.
            config.dailyScreenBudget.isNotEmpty() ||
            config.blockedWindows.values.any { it.isNotEmpty() } ||
            config.defaultAppBudget.isNotEmpty() ||
            config.perAppPolicies.values.any { it.dailyBudget.isNotEmpty() || it.blockedWindows.isNotEmpty() }

    /**
     * The set of [managed] packages that must be suspended right now — the single decision the
     * enforcement loop acts on. Fails CLOSED: when the usage counter is unavailable
     * ([usageCountingAvailable] = false) and the config relies on budgets, every managed app is
     * blocked, so revoking usage access can never buy unlimited time. Pure, so this whole
     * control (including the fail-closed branch) is unit-tested rather than only exercised live.
     */
    fun blockedPackages(
        config: FamilyConfig,
        managed: Set<String>,
        now: LocalDateTime,
        usageToday: Map<String, Duration> = emptyMap(),
        extraTime: Map<String, Duration> = emptyMap(),
        usageCountingAvailable: Boolean = true,
        /**
         * False when the device clock is provably wrong (see [es.makensi.android.walcott.sync.ClockGuard]).
         * Every rule here is a rule about *when*, so a clock moved forward walks straight past
         * bedtime and resets the day's budget — the same shape of bypass as revoking usage
         * access, and answered the same way: fail closed until the clock is right again, which
         * makes moving it self-defeating instead of profitable.
         */
        clockTrusted: Boolean = true,
        /**
         * A rescue code has been typed into this phone and has not run out yet (see
         * `RescueCode`). Everything opens — including the two branches below, which is the whole
         * case it exists for: a phone failing closed with no network has no other way back.
         */
        rescued: Boolean = false,
    ): Set<String> {
        if (rescued) return emptySet()
        // Never the phone and contacts, not even here: a child who cannot call is the one
        // outcome no rule of this app may produce, and a fail-closed that swept them up did —
        // on a phone whose dialer or contacts app is an ordinary installed one, which the
        // managed set includes like any other (see AppInventory.alwaysReachablePackages).
        //
        // Nor the messaging app. It answers to rules written about it by name (see
        // FamilyConfig.reachOutPackages), and failing closed is not one: it can last days, on a
        // permission somebody revoked or a clock somebody moved, and a child who cannot text home
        // for days is not what any family set up.
        if (!usageCountingAvailable && requiresUsageCounting(config)) {
            return managed - config.essentialPackages - config.reachOutPackages
        }
        if (!clockTrusted && requiresTrustedClock(config)) return managed - config.essentialPackages - config.reachOutPackages
        return managed.filterTo(mutableSetOf()) {
            evaluate(config, it, now, usageToday, extraTime) is Verdict.Blocked
        }
    }
}
