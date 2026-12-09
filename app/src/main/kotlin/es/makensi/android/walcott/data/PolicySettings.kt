package es.makensi.android.walcott.data

import es.makensi.android.walcott.rules.AppPolicy
import es.makensi.android.walcott.rules.DayType
import es.makensi.android.walcott.rules.DomainAppRule
import es.makensi.android.walcott.rules.FamilyConfig
import es.makensi.android.walcott.rules.IdleEarnConfig
import es.makensi.android.walcott.rules.lengthMinutes
import es.makensi.android.walcott.rules.SchoolCalendar
import es.makensi.android.walcott.rules.SpecialDays
import es.makensi.android.walcott.rules.TimeWindow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime

/**
 * Day-typed map with its string keys resolved to [DayType], SKIPPING any key this build
 * doesn't know. The rules arrive from the parent, which may be running a newer version: a
 * strict `DayType.valueOf` throws there, and it throws inside the enforcement loop — an old
 * child would crash-restart every few seconds, forever, enforcing nothing. Ignoring the
 * unknown slot degrades one rule instead of the whole device, and lets the wire format grow.
 */
internal fun <V> Map<String, V>.byDayType(): Map<DayType, V> =
    mapNotNull { (key, value) -> runCatching { DayType.valueOf(key) }.getOrNull()?.let { it to value } }.toMap()

/**
 * Minute-of-day to a [LocalTime], dropping anything out of range. Same reasoning as
 * [byDayType]: the rules arrive from another device, and a bad value here would throw inside
 * the enforcement loop rather than at a parse boundary.
 */
internal fun Int?.toTimeOfDayOrNull(): LocalTime? =
    this?.takeIf { it in 0 until 24 * 60 }?.let { LocalTime.ofSecondOfDay(it * 60L) }

/** Persistable time window: minutes since midnight. */
@Serializable
data class WindowDto(
    val startMinute: Int,
    val endMinute: Int,
    /**
     * ISO day numbers (1 = Monday … 7 = Sunday) this window applies on; empty = every day.
     * Empty is also what a child running a build older than this field will see, so an old
     * device over-blocks (the window fires every day) rather than silently stopping.
     */
    val days: List<Int> = emptyList(),
    /** Whether the window stands down on calendar special days ([SpecialDays.NEVER]). */
    val skipSpecialDays: Boolean = false,
    /**
     * Whether the window applies ONLY on calendar special days ([SpecialDays.ONLY]).
     *
     * Additive, and kept beside [skipSpecialDays] rather than replacing it with one field: a
     * child on an older build decodes the policy with `ignoreUnknownKeys` and simply does not
     * see this, so such a window fires every day instead of only on special ones. That is the
     * strict direction — more blocking than the parent asked for, never less — and it lasts
     * until that device takes the update, which it does silently and by itself.
     *
     * The pair is written from [SpecialDays] and read back through [specialDays], so the
     * impossible combination (both true) can only arrive from hand-written JSON; it is resolved
     * there rather than trusted.
     */
    val onlySpecialDays: Boolean = false,
    /**
     * Packages this window leaves open (see [es.makensi.android.walcott.rules.TimeWindow.allowedPackages]);
     * empty closes everything, which is what every window written before this field meant.
     *
     * Additive in the strict direction, like [onlySpecialDays]: a child on an older build never
     * sees it and closes the allowed apps too — more blocking than the parent asked for, never
     * less, and only until that phone takes the update.
     */
    val allowedPackages: List<String> = emptyList(),
) {
    /** The three-state rule these two flags encode (see [SpecialDays]). */
    val specialDays: SpecialDays
        get() = when {
            // "Only" wins a contradiction: it is the newer, more specific intent, and the pair
            // is only ever contradictory in JSON nobody's editor wrote.
            onlySpecialDays -> SpecialDays.ONLY
            skipSpecialDays -> SpecialDays.NEVER
            else -> SpecialDays.ALWAYS
        }

    /**
     * This window as the engine wants it, or null when either end isn't a minute of any day.
     * Nullable on purpose: this conversion happens inside the enforcement loop, where an
     * exception is not a broken rule but a device that crash-restarts every few seconds with
     * its apps frozen and no way to say why. A malformed window is dropped instead — the same
     * bargain [byDayType] strikes for a day-type key it doesn't know.
     */
    fun toTimeWindowOrNull(): TimeWindow? {
        val start = startMinute.toTimeOfDayOrNull() ?: return null
        val end = endMinute.toTimeOfDayOrNull() ?: return null
        return TimeWindow(
            start,
            end,
            // Unparseable day numbers are dropped rather than thrown — this runs inside the
            // enforcement loop, same reasoning as [byDayType].
            days = days.mapNotNullTo(mutableSetOf()) { runCatching { DayOfWeek.of(it) }.getOrNull() },
            specialDays = specialDays,
            allowedPackages = allowedPackages.toSet(),
        )
    }

    companion object {
        /** A window carrying [rule], with the flag pair the wire expects written consistently. */
        fun withSpecialDays(window: WindowDto, rule: SpecialDays): WindowDto = window.copy(
            skipSpecialDays = rule == SpecialDays.NEVER,
            onlySpecialDays = rule == SpecialDays.ONLY,
        )
    }
}

/**
 * Pre-0.35 earn-time rule ("X min of category A unlocks Y min of category B"). Kept only so an
 * old stored policy still decodes; [migratedFromCategories] drops them, and nothing reads one.
 */
@Serializable
data class EarnRuleDto(
    val sourceCategoryId: String = "",
    val targetCategoryId: String = "",
    val sourceMinutesPerReward: Int = 0,
    val rewardMinutes: Int = 0,
    val dailyCapMinutes: Int = 0,
)

/** Persistable vacation range (inclusive), as epoch days. */
@Serializable
data class VacationDto(val startEpochDay: Long, val endEpochDay: Long)

/**
 * Today's one-off change to a phone's rules (see [es.makensi.android.walcott.rules.TodayException]): the pause
 * a parent starts from their own phone, and tonight's bedtime moved back or lifted.
 *
 * Everything here expires by itself, so it is written once and never cleaned up: a pause when its
 * instant passes, a bedtime change when its night does. That is why it can ride in the policy at
 * all — a field that had to be undone by hand would eventually be a rule nobody meant.
 *
 * [pauseUntilMs] is an instant, not a time of day, so a child in another timezone is paused for
 * the thirty minutes their parent meant rather than until some hour on their own clock.
 */
@Serializable
data class TodayExceptionDto(
    /** Everything non-essential closed until this epoch-ms instant; 0 = no pause. */
    val pauseUntilMs: Long = 0,
    /** The night (epoch day) the bedtime change belongs to; 0 = tonight's bedtime is the rule's. */
    val bedtimeNightEpochDay: Long = 0,
    /** Minutes bedtime starts later on that night. */
    val bedtimeDelayMinutes: Int = 0,
    /** No bedtime at all on that night. */
    val bedtimeOff: Boolean = false,
) {
    val isEmpty: Boolean get() = pauseUntilMs <= 0 && bedtimeNightEpochDay <= 0

    /**
     * The same exception with everything already spent dropped, so the policy stops carrying it
     * and the parent's screens stop drawing it. [todayEpochDay] is the parent's own day.
     *
     * A night survives into the day AFTER it: bedtime runs past midnight, so an exception dropped
     * at 00:00 would hand the small hours back to the rule it was lifting — which is the one hour
     * of the night the child would notice. The engine ignores a night that is not the one being
     * read ([es.makensi.android.walcott.rules.FamilyConfig.bedtimeAt]), so the extra day costs nothing but bytes.
     */
    fun prunedAt(nowMs: Long, todayEpochDay: Long): TodayExceptionDto {
        val nightLives = bedtimeNightEpochDay >= todayEpochDay - 1
        return copy(
            pauseUntilMs = pauseUntilMs.takeIf { it > nowMs } ?: 0,
            bedtimeNightEpochDay = if (nightLives) bedtimeNightEpochDay else 0,
            bedtimeDelayMinutes = if (nightLives) bedtimeDelayMinutes else 0,
            bedtimeOff = bedtimeOff && nightLives,
        )
    }

    fun toDomain(): es.makensi.android.walcott.rules.TodayException = es.makensi.android.walcott.rules.TodayException(
        pauseUntil = pauseUntilMs.takeIf { it > 0 }?.let {
            java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
        },
        bedtimeNight = bedtimeNightEpochDay.takeIf { it > 0 }?.let(LocalDate::ofEpochDay),
        bedtimeDelayMinutes = bedtimeDelayMinutes,
        bedtimeOff = bedtimeOff,
    )
}

/**
 * Idle-earn configuration (see [es.makensi.android.walcott.rules.IdleEarnConfig]): banking idle time into
 * extra minutes for every app, with a rolling-window and a weekly cap, earning only inside
 * [earnWindows] (dayType name -> windows; empty = all day). Null = feature off.
 */
@Serializable
data class IdleEarnDto(
    /** Pre-0.35: which category the minutes went to. Ignored — they now go to every app. */
    val targetCategoryId: String = "",
    val minutesIdlePerReward: Int,
    val rewardMinutes: Int,
    val windowHours: Int,
    val windowCapMinutes: Int,
    val weeklyCapMinutes: Int,
    val earnWindows: Map<String, List<WindowDto>> = emptyMap(),
) {
    fun toConfig() = IdleEarnConfig(
        minutesIdlePerReward = minutesIdlePerReward,
        rewardMinutes = rewardMinutes,
        windowHours = windowHours,
        windowCapMinutes = windowCapMinutes,
        weeklyCapMinutes = weeklyCapMinutes,
        earnWindows = earnWindows.byDayType()
            .mapValues { entry -> entry.value.mapNotNull { it.toTimeWindowOrNull() } },
    )
}

/**
 * What was set for one app: its own daily budget, its own blocked windows, or an explicit
 * exemption from the family default. Day-type keys are [DayType] names; budgets are minutes.
 */
@Serializable
data class AppPolicyDto(
    val budgets: Map<String, Int> = emptyMap(),
    val blockedWindows: Map<String, List<WindowDto>> = emptyMap(),
    /**
     * This app answers to no daily limit, not even the family default. Distinct from an empty
     * [budgets] map, which means "nothing set here, use the family default" — the two have to
     * stay distinguishable or a parent could only cap everything or nothing.
     */
    val unlimited: Boolean = false,
    /**
     * Manage this app even though it came with the phone (see
     * [es.makensi.android.walcott.rules.AppPolicy.manageSystemApp]). Ignored for an app the family installed.
     */
    val manageSystemApp: Boolean = false,
    /**
     * No rule ever touches this app — not bedtime, not a screen-free window, not a pause, not a
     * phone failing closed — exactly like the phone and contacts (it joins
     * [es.makensi.android.walcott.rules.FamilyConfig.essentialPackages]).
     *
     * For the apps a family cannot have go quiet: a glucose monitor, a seizure alert, a carer's
     * app. There was no way to say so, and a Device Owner's suspension stops an app ringing — so
     * the alarm a child's night depended on was the one bedtime silenced.
     */
    val alwaysAvailable: Boolean = false,
) {
    val isEmpty: Boolean
        get() = budgets.isEmpty() && blockedWindows.isEmpty() && !unlimited && !manageSystemApp && !alwaysAvailable
}

/** Persistable per-app domain rule (see [DomainAppRule]). */
@Serializable
data class DomainAppRuleDto(
    val domain: String,
    val packageName: String,
    val allowOnlyFromApp: Boolean,
) {
    fun toDomainAppRule() = DomainAppRule(domain, packageName, allowOnlyFromApp)
}

/**
 * A day-typed budget map with [dayTypeName] set to [minutes]; null clears that day. Shared by
 * the family editor and the per-child override editor.
 */
fun Map<String, Int>.withBudget(dayTypeName: String, minutes: Int?): Map<String, Int> =
    if (minutes == null) this - dayTypeName else this + (dayTypeName to minutes)

/** This day-typed map with the HOLIDAY slot mirroring WEEKEND (copied, or removed when absent). */
private fun <V> Map<String, V>.mirrorHoliday(mirror: Boolean = true): Map<String, V> {
    if (!mirror) return this
    val weekend = this[DayType.WEEKEND.name]
    return if (weekend == null) this - DayType.HOLIDAY.name else this + (DayType.HOLIDAY.name to weekend)
}

/**
 * Collapses the school/holiday distinction the UI no longer offers: every day-typed map gets
 * its HOLIDAY slot rewritten to mirror WEEKEND. The HOLIDAY key itself must keep travelling —
 * already-deployed children resolve calendar special days to it (and their `toFamilyConfig`
 * throws on unknown day-type keys), so the wire format is frozen; only the meaning changes:
 * a special day now simply behaves like a weekend. Applied on every parent policy write.
 *
 * [PolicySettings.specialDaysOwnRules] lifts the mirror off **every** time-based rule at once,
 * not just budgets. One switch for the whole dimension is what keeps the editors honest: a
 * family that has claimed special days finds the extra row in the same place on every screen,
 * and one that hasn't sees it greyed out everywhere rather than present here and absent there.
 */
fun PolicySettings.withHolidayMirroringWeekend(): PolicySettings {
    val mirror = !specialDaysOwnRules
    return copy(
        defaultAppBudget = defaultAppBudget.mirrorHoliday(mirror),
        dailyScreenBudget = dailyScreenBudget.mirrorHoliday(mirror),
        bedtime = bedtime.mirrorHoliday(mirror),
        allAppsBlockedWindows = allAppsBlockedWindows.mirrorHoliday(mirror),
        appPolicies = appPolicies
            .mapValues { (_, dto) ->
                dto.copy(
                    budgets = dto.budgets.mirrorHoliday(mirror),
                    blockedWindows = dto.blockedWindows.mirrorHoliday(mirror),
                )
            }
            .filterValues { !it.isEmpty },
        idleEarn = idleEarn?.let { it.copy(earnWindows = it.earnWindows.mirrorHoliday(mirror)) },
        children = children.map { child ->
            child.copy(
                overrides = child.overrides.copy(
                    defaultAppBudget = child.overrides.defaultAppBudget?.mirrorHoliday(mirror),
                    dailyScreenBudget = child.overrides.dailyScreenBudget?.mirrorHoliday(mirror),
                    bedtime = child.overrides.bedtime?.mirrorHoliday(mirror),
                    appPolicies = child.overrides.appPolicies
                        ?.mapValues { (_, dto) ->
                            dto.copy(
                                budgets = dto.budgets.mirrorHoliday(mirror),
                                blockedWindows = dto.blockedWindows.mirrorHoliday(mirror),
                            )
                        }
                        ?.filterValues { !it.isEmpty },
                    allAppsBlockedWindows = child.overrides.allAppsBlockedWindows?.mirrorHoliday(mirror),
                ),
            )
        },
    )
}

/**
 * Turns the special-day row on or off across every time-based rule.
 *
 * Switching ON seeds every HOLIDAY slot — budgets, bedtime, blocked windows, earn windows — from
 * the WEEKEND value it was mirroring, so the rules are byte-identical at the instant the parent
 * takes control and nothing changes until they move a number. Without that, dropping the mirror
 * would leave special days with no budget and no bedtime at all, which reads as unlimited: the one
 * direction a parental control must never move by accident. Switching OFF only clears the flag —
 * the mirror pass that runs on every write re-collapses the row by itself.
 */
fun PolicySettings.withSpecialDaysOwnRules(on: Boolean): PolicySettings =
    if (on) copy(specialDaysOwnRules = false).withHolidayMirroringWeekend().copy(specialDaysOwnRules = true)
    else copy(specialDaysOwnRules = false)

/** The category every unassigned app used to fall into, before categories were removed. */
private const val LEGACY_GENERAL_CATEGORY = "other"

/**
 * A policy written when limits were per category, expressed in the per-app model that replaced
 * them. Idempotent, and a no-op for anything written since — it keys off the legacy fields being
 * non-empty, and it empties them.
 *
 * The conversion, chosen with the parent in the room rather than for tidiness:
 *  - the General budget — the one every unclassified app already shared — becomes the default
 *    every app gets when nothing was set for it;
 *  - every other category's budget and windows become the rules of each app that was IN it, so
 *    a family that capped "games" keeps a cap on each of their games rather than losing it;
 *  - earn rules (category to category) are dropped: they cannot be said any more.
 *
 * This deliberately LOOSENS one thing, and it is worth saying out loud: four games that shared
 * 45 minutes end up with 45 minutes each. The alternative — dividing the budget between them —
 * would invent a rule the parent never wrote. Splitting it would also be silently stricter for a
 * family that only ever used one app in a category, which is the common case.
 *
 * Runs at the store's read path, so every screen and the engine see the new shape from the first
 * launch after the update, whether or not anything has been written since.
 */
fun PolicySettings.migratedFromCategories(): PolicySettings {
    val familyLegacy = budgets.isNotEmpty() || blockedWindows.isNotEmpty() ||
        assignments.isNotEmpty() || earnRules.isNotEmpty()
    val childLegacy = children.any {
        it.overrides.budgets != null || it.overrides.blockedWindows != null || it.overrides.earnRules != null
    }
    if (!familyLegacy && !childLegacy) return this

    fun convert(
        legacyBudgets: Map<String, Map<String, Int>>,
        legacyWindows: Map<String, Map<String, List<WindowDto>>>,
        currentDefault: Map<String, Int>,
        currentApps: Map<String, AppPolicyDto>,
    ): Pair<Map<String, Int>, Map<String, AppPolicyDto>> {
        // Anything already written in the new model wins: the migration only fills gaps, so
        // running it twice (or after the parent has edited something) can never overwrite.
        val default = currentDefault.ifEmpty { legacyBudgets[LEGACY_GENERAL_CATEGORY].orEmpty() }
        val apps = currentApps.toMutableMap()
        for ((pkg, categoryId) in assignments) {
            if (categoryId == LEGACY_GENERAL_CATEGORY) continue
            val budget = legacyBudgets[categoryId].orEmpty()
            val windows = legacyWindows[categoryId].orEmpty()
            if (budget.isEmpty() && windows.isEmpty()) continue
            val existing = apps[pkg] ?: AppPolicyDto()
            apps[pkg] = existing.copy(
                budgets = existing.budgets.ifEmpty { budget },
                blockedWindows = existing.blockedWindows.ifEmpty { windows },
            )
        }
        return default to apps.filterValues { !it.isEmpty }
    }

    val (familyDefault, familyApps) = convert(budgets, blockedWindows, defaultAppBudget, appPolicies)
    return copy(
        defaultAppBudget = familyDefault,
        appPolicies = familyApps,
        budgets = emptyMap(),
        blockedWindows = emptyMap(),
        assignments = emptyMap(),
        earnRules = emptyList(),
        children = children.map { child ->
            val overrides = child.overrides
            if (overrides.budgets == null && overrides.blockedWindows == null && overrides.earnRules == null) {
                child
            } else {
                // A child who overrode the family budgets keeps overriding, in the new shape:
                // their General budget is their default, their category caps become their apps.
                val (childDefault, childApps) = convert(
                    overrides.budgets.orEmpty(),
                    overrides.blockedWindows.orEmpty(),
                    overrides.defaultAppBudget.orEmpty(),
                    overrides.appPolicies.orEmpty(),
                )
                child.copy(
                    overrides = overrides.copy(
                        defaultAppBudget = overrides.defaultAppBudget
                            ?: childDefault.takeIf { overrides.budgets != null },
                        appPolicies = overrides.appPolicies ?: childApps.takeIf { overrides.budgets != null },
                        budgets = null,
                        blockedWindows = null,
                        earnRules = null,
                    ),
                )
            }
        },
    )
}

/**
 * The domains in [domains] added to the family's web filter.
 *
 * [scopeToApp] null blocks them for every app (the global blocklist); a package keeps them to the
 * app that resolved them, which is the precise answer the domain monitor makes possible.
 */
fun PolicySettings.withFamilyDomainRules(domains: List<String>, scopeToApp: String?): PolicySettings =
    if (scopeToApp == null) copy(blockedDomains = blockedDomains + domains)
    else copy(domainAppRules = domainAppRules.plusAppRules(domains, scopeToApp))

/**
 * The same rules for one child only.
 *
 * A per-child override replaces the family value wholesale, so it has to be seeded from what that
 * child currently lives under: starting from an empty set would turn "also block this for Ana"
 * into "block only this for Ana", quietly dropping every rule she inherited.
 *
 * An unknown [childId] (a legacy device with no registry entry, which can hold no overrides) falls
 * back to the family scope. It is the wider of the two, and for a parental control a block that
 * reaches too far is recoverable in a way that a button doing nothing at all is not.
 */
fun PolicySettings.withChildDomainRules(childId: String, domains: List<String>, scopeToApp: String?): PolicySettings {
    if (children.none { it.childId == childId }) return withFamilyDomainRules(domains, scopeToApp)
    return copy(
        children = children.map { child ->
            if (child.childId != childId) {
                child
            } else {
                child.copy(
                    overrides = if (scopeToApp == null) {
                        child.overrides.copy(
                            blockedDomains = (child.overrides.blockedDomains ?: blockedDomains) + domains,
                        )
                    } else {
                        child.overrides.copy(
                            domainAppRules = (child.overrides.domainAppRules ?: domainAppRules)
                                .plusAppRules(domains, scopeToApp),
                        )
                    },
                )
            }
        },
    )
}

/** These rules plus one per domain not already covered for [packageName] (adding twice is a no-op). */
private fun List<DomainAppRuleDto>.plusAppRules(domains: List<String>, packageName: String): List<DomainAppRuleDto> {
    val covered = filter { it.packageName == packageName }.map { it.domain }.toSet()
    return this + domains.filterNot { it in covered }
        .map { DomainAppRuleDto(domain = it, packageName = packageName, allowOnlyFromApp = false) }
}

/**
 * Per-child policy overrides. A null field inherits the family value; a non-null field
 * replaces it wholesale (no deep merge, so "no limit for this child" is expressible).
 */
@Serializable
data class ChildOverrides(
    /** This child's own default per-app budget (dayType -> minutes); empty map = no default. */
    val defaultAppBudget: Map<String, Int>? = null,
    /** This child's own daily screen total (dayType -> minutes); empty map = no total at all. */
    val dailyScreenBudget: Map<String, Int>? = null,
    /** Pre-0.35 per-child category budgets. Migration input only (see [migratedFromCategories]). */
    val budgets: Map<String, Map<String, Int>>? = null,
    /** Pre-0.35 per-child category windows. Migration input only. */
    val blockedWindows: Map<String, Map<String, List<WindowDto>>>? = null,
    /** Pre-0.35 per-child earn rules. Dropped by the migration. */
    val earnRules: List<EarnRuleDto>? = null,
    val bedtime: Map<String, WindowDto>? = null,
    val blockedDomains: Set<String>? = null,
    /** Per-app domain rules for this child alone. Null inherits the family list. */
    val domainAppRules: List<DomainAppRuleDto>? = null,
    val deviceRestrictions: Set<String>? = null,
    /** Periodic location-tracking interval in minutes (0 = off). Null inherits the family value. */
    val trackingIntervalMinutes: Int? = null,
    /** Whether this child reports a 48h trail rather than just its current position. */
    val locationHistoryEnabled: Boolean? = null,
    /** Restrict this child's self-update to Wi-Fi. Null inherits the family value. */
    val updateWifiOnly: Boolean? = null,
    /** Per-app limits (package -> policy) for this child alone. Null inherits the family map. */
    val appPolicies: Map<String, AppPolicyDto>? = null,
    /**
     * Family-wide screen-free windows (dayType -> windows) for this child alone — empty map =
     * none at all, the laxer-sibling case. Null inherits the family's.
     */
    val allAppsBlockedWindows: Map<String, List<WindowDto>>? = null,
    /**
     * Keep this device's ringer audible: silent/vibrate put back to normal and the ring volume
     * raised to [PolicySettings.minRingVolumePercent] whenever they drop (see `AudioGuard`).
     *
     * Null inherits the family value, which is off. The reason it exists at all is the phone that
     * nobody can reach: a ringer switched to silent by accident is invisible to its owner and
     * indistinguishable, from the other end, from a phone that is off, lost, or worse.
     */
    val keepRingerAudible: Boolean? = null,
    /**
     * Keep a local log of the notifications this device receives, for the person supporting it to
     * ask for (see `NotificationLog`). Null inherits the family value, which is off.
     *
     * Off by default and never implicit: it records titles and text, which is the most intrusive
     * thing this app can do, and it only makes sense where the phone's owner knows about it.
     */
    val notificationLogEnabled: Boolean? = null,
    /**
     * Today's one-off change to THIS phone: a pause, or tonight's bedtime moved (see
     * [TodayExceptionDto]). Null — the ordinary state — inherits the family's, which is empty.
     *
     * Deliberately outside [isEmpty] and [customRuleCount]: those describe how far this child's
     * RULES have been pulled away from the family's, and an exception is not a rule. Counting a
     * pause as a customized rule would tell a parent they had personalised something, an hour
     * before the thing counted expired on its own.
     */
    val todayException: TodayExceptionDto? = null,
) {
    val isEmpty: Boolean
        get() = defaultAppBudget == null && dailyScreenBudget == null && bedtime == null &&
            blockedDomains == null && domainAppRules == null &&
            deviceRestrictions == null &&
            trackingIntervalMinutes == null && locationHistoryEnabled == null &&
            updateWifiOnly == null && appPolicies == null && allAppsBlockedWindows == null &&
            keepRingerAudible == null && notificationLogEnabled == null

    /**
     * How many of the SIX rules the child's rules section owns are this child's own rather than
     * inherited — what its "N rules customized" line counts.
     *
     * Location and updates are deliberately outside it: they have their own rows elsewhere on
     * that screen, and counting them there would report a number the section cannot explain.
     * [budgets] is outside it too, and used to be inside: it is the pre-0.35 category map, blanked
     * by the migration and null on every install since, so the count silently ignored the one
     * rule most likely to be customized — this child's own daily limit.
     */
    val customRuleCount: Int
        get() = listOfNotNull(
            bedtime, allAppsBlockedWindows, defaultAppBudget, dailyScreenBudget,
            appPolicies, blockedDomains, deviceRestrictions,
        ).size

    /**
     * These overrides with every rule this member has not been given replaced by "none" rather than
     * "the family's" — what an adult being helped starts with (see [MemberKind]).
     *
     * Field by field, so a rule somebody did set for this member stays: only a null, which means
     * "inherit", is turned into an empty rule. Location, updates and the support switches are not
     * rules and are left as they are.
     */
    /**
     * How many of the family's rules this member is inheriting right now — exactly what
     * [withoutFamilyRules] would take away.
     *
     * For the one screen that can turn somebody into an adult long after they were enrolled. The
     * kind deliberately does not re-apply the other kind's defaults (a phone already configured by
     * hand must not change under somebody), but saying nothing had the same result the enrollment
     * bug had until 0.114: a grandparent on the family's bedtime, with nothing on their own phone
     * to explain why an app stopped opening. So the screen offers it, with this number in the
     * question, and the parent decides.
     *
     * Counted field by field against the family's own rules: a rule the family does not have is
     * not something this member is inheriting, and a rule they have set for themselves is not
     * inherited either.
     */
    fun inheritedFamilyRuleCount(family: PolicySettings): Int = listOf(
        bedtime == null && family.bedtime.isNotEmpty(),
        allAppsBlockedWindows == null && family.allAppsBlockedWindows.isNotEmpty(),
        defaultAppBudget == null && family.defaultAppBudget.isNotEmpty(),
        dailyScreenBudget == null && family.dailyScreenBudget.isNotEmpty(),
        appPolicies == null && family.appPolicies.isNotEmpty(),
        blockedDomains == null && family.blockedDomains.isNotEmpty(),
        domainAppRules == null && family.domainAppRules.isNotEmpty(),
    ).count { it }

    fun withoutFamilyRules(): ChildOverrides = copy(
        bedtime = bedtime ?: emptyMap(),
        allAppsBlockedWindows = allAppsBlockedWindows ?: emptyMap(),
        defaultAppBudget = defaultAppBudget ?: emptyMap(),
        dailyScreenBudget = dailyScreenBudget ?: emptyMap(),
        appPolicies = appPolicies ?: emptyMap(),
        blockedDomains = blockedDomains ?: emptySet(),
        domainAppRules = domainAppRules ?: emptyList(),
    )
}

/** A child the parent registered; the per-child enrollment QR enrolls a device as this child. */
@Serializable
data class ChildEntry(
    val childId: String,
    val name: String,
    val overrides: ChildOverrides = ChildOverrides(),
    /** When this child was registered (epoch ms); 0 for legacy entries. Used to alert on a child that never checked in. */
    val addedAtMs: Long = 0,
    /**
     * Who this device belongs to: a child, or an adult being helped (see [MemberKind]).
     *
     * Additive, and every install predating it reads [MemberKind.CHILD] — which is what they all
     * were. The kind changes NOTHING about what a parent can switch on: it changes the defaults a
     * member starts with and the questions their setup asks. An adult phone does not need a
     * bedtime, and a child phone may well want the ringer kept audible.
     *
     * The wire keeps saying `children`, because renaming the key would make every not-yet-updated
     * device lose the whole registry — the meaning widened, the key cannot.
     */
    val kind: String = MemberKind.CHILD,
) {
    val isAdult: Boolean get() = kind == MemberKind.ADULT
}

/**
 * The two kinds of person whose phone this app looks after.
 *
 * [CHILD] is what the app was built for: limits, schedules, a budget that runs out. [ADULT] is
 * the other job it turns out to do — a phone belonging to someone who does not want to be
 * limited and does need to be helped: a parent, a grandparent, anybody who changes a setting by
 * accident and cannot find their way back. Ringer silenced and nobody can reach them; the
 * language switched to one they cannot read; the screen brightness at zero; the PIN forgotten.
 *
 * Unknown kinds read as [CHILD] rather than crashing, so a member created by a newer build
 * degrades into the stricter, more familiar shape on an older phone.
 */
object MemberKind {
    const val CHILD = "child"
    const val ADULT = "adult"

    fun of(value: String): String = if (value == ADULT) ADULT else CHILD
}

/**
 * Parent-editable configuration, serialized as JSON in DataStore. Holds everything that is
 * NOT app assignments (those live in Room because there are many and they are reactive).
 * Day-type keys are [DayType] names; budgets are minutes.
 */
@Serializable
data class PolicySettings(
    val version: Long = 1,
    /**
     * The daily budget (dayType -> minutes) an app gets when nothing was set for it. Empty —
     * the default — means an app nobody has touched has no limit at all, so a newly installed
     * app never arrives already restricted. Each app spends it on its own counter.
     */
    val defaultAppBudget: Map<String, Int> = emptyMap(),
    /**
     * How long the phone may be used for IN TOTAL per kind of day (dayType -> minutes); empty =
     * no total (see [es.makensi.android.walcott.rules.FamilyConfig.dailyScreenBudget]).
     */
    val dailyScreenBudget: Map<String, Int> = emptyMap(),
    /**
     * Pre-0.35 category budgets (categoryId -> dayType -> minutes). Read once by
     * [migratedFromCategories] and blanked; nothing else looks at them. Kept only so a policy
     * written before categories were removed can still be converted — delete once no install
     * that old can reach this code.
     */
    val budgets: Map<String, Map<String, Int>> = emptyMap(),
    /** Pre-0.35 category blocked windows. Migration input only, like [budgets]. */
    val blockedWindows: Map<String, Map<String, List<WindowDto>>> = emptyMap(),
    /** dayType -> bedtime window. */
    val bedtime: Map<String, WindowDto> = emptyMap(),
    /** dayType -> family-wide screen-free windows (block ALL apps, like bedtime). */
    val allAppsBlockedWindows: Map<String, List<WindowDto>> = emptyMap(),
    /** One-off special days that apply to every child (epochDay). */
    val holidays: Set<Long> = emptySet(),
    /** Periods (inclusive) that apply to every child. */
    val vacations: List<VacationDto> = emptyList(),
    /**
     * Special days for one child only — a birthday is theirs, not the family's. childId -> days.
     *
     * A separate map rather than a scope field on [holidays], because that set is `Set<Long>` on
     * the wire: changing its shape would make every not-yet-updated child fail to parse the policy
     * and quietly stop adopting rules altogether. Additive, so an old child simply sees the
     * family-wide days — fewer special days, which is the strict direction, never the lax one.
     */
    val childHolidays: Map<String, Set<Long>> = emptyMap(),
    /** Periods for one child only (a camp, a trip). childId -> ranges. Same reasoning as above. */
    val childVacations: Map<String, List<VacationDto>> = emptyMap(),
    /**
     * Whether the calendar's special days get their own time rules instead of following the
     * weekend's — budgets, bedtime, screen-free windows, per-app windows and earn windows alike.
     * Off — the default, and what every install before this field did — keeps every HOLIDAY slot
     * a mirror of WEEKEND (see [withHolidayMirroringWeekend]).
     *
     * Kept on the wire under its original name: it shipped governing budgets only, and renaming
     * the field would have every not-yet-updated device silently drop the family's opt-in and
     * collapse special days back onto the weekend. The meaning widened; the key cannot.
     */
    @SerialName("specialDaysOwnBudget")
    val specialDaysOwnRules: Boolean = false,
    /**
     * Friday minute-of-day from which the weekend rules already apply (e.g. 840 = 14:00).
     * Null — the default — starts the weekend at Saturday 00:00, which is what every install
     * predating this field does: children on an older build simply ignore the key.
     */
    val weekendStartsFridayAtMinute: Int? = null,
    /** Sunday minute-of-day from which the weekday rules return. Null runs the weekend to Monday 00:00. */
    val weekendEndsSundayAtMinute: Int? = null,
    /**
     * Pre-0.35 earn-time rules ("X min of category A unlocks Y min of category B"). They had no
     * meaning left once categories went, so the migration drops them; the field stays only to
     * decode an old policy without losing everything beside it.
     */
    val earnRules: List<EarnRuleDto> = emptyList(),
    /** Domains blocked at DNS level (suffix match). */
    val blockedDomains: Set<String> = emptySet(),
    /**
     * Built-in blocklists switched on for this family, by id (see [es.makensi.android.walcott.rules.Blocklists]).
     * Ids rather than their domains, because this policy is published in one ~4 KB message and
     * the lists are hundreds of domains long; both sides expand them locally.
     *
     * Family-wide: a child can still have its own [blockedDomains], but the lists are one
     * decision for the household.
     */
    val enabledBlocklists: Set<String> = emptySet(),
    /**
     * Apps the blocklists do NOT apply to.
     *
     * The escape hatch for the failure this feature has and cannot design away: a list of half a
     * million domains occasionally carries one that an app needs, the app then breaks in a way
     * that looks nothing like a filter, and nobody can find which of the entries did it. Naming
     * the app is the fix that does not require finding the domain.
     *
     * Deliberately NOT a waiver of the whole filter: the domains the family typed still apply to
     * an exempt app, because those are rules somebody chose on purpose and a switch that silently
     * dropped them would be a way to lose a rule without noticing. Family-wide for the same
     * reason [enabledBlocklists] is — an app that breaks, breaks on every phone that has it.
     *
     * An exemption only works on a lookup the filter could attribute to an app, which is
     * best-effort; an unattributed one is judged by the lists as usual (see `DomainFilter`).
     */
    val blocklistExemptApps: Set<String> = emptySet(),
    /**
     * Names the family reaches whatever the lists behind [enabledBlocklists] say about them.
     *
     * The other escape hatch, for the other half of the same failure: [blocklistExemptApps] is
     * for the app that breaks when nobody can tell which domain did it, and this is for the day
     * the domain IS known — a sports daily on the betting list, a video-link host on the adult
     * one — and switching the whole list off to reach it would be the wrong answer. Suffix-matched
     * like every domain here, family-wide like the lists, and answering to the lists alone: the
     * domains the family typed as blocked, per-app rules and the curfew still apply (see
     * `DomainFilter.isBlocked`).
     */
    val allowedDomains: Set<String> = emptySet(),
    /**
     * How often a child re-downloads the public lists behind [enabledBlocklists], in hours.
     *
     * A family decision like the lists themselves, and one with a real trade-off: the sources are
     * rebuilt as often as hourly, so a day-old copy is a day behind whatever appeared yesterday —
     * against which every refresh is a few MB of the child's data and a wake-up. Daily is the
     * default; weekly is the right answer on a phone with a small data plan.
     *
     * Every install predating this field decodes it as 24, which is what they already did.
     */
    val blocklistRefreshHours: Int = es.makensi.android.walcott.rules.Blocklists.DEFAULT_REFRESH_HOURS,
    /** Advanced per-app domain rules. */
    val domainAppRules: List<DomainAppRuleDto> = emptyList(),
    val pinHash: String? = null,
    val pinSalt: String? = null,
    /** Enabled device-protection features (keys from DeviceRestrictions; Device Owner only). */
    val deviceRestrictions: Set<String> = emptySet(),
    /**
     * True when this is NOT a policy anybody wrote: the stored one would not decode and nothing
     * better was in memory (see [SettingsStore]). Never serialized — the next decode of a good
     * blob is a real policy again — and read by exactly one thing: [restrictionKeysToApply],
     * which refuses to answer, because "apply an empty set" would strip every device restriction
     * off a child over a broken file.
     */
    @kotlinx.serialization.Transient
    val fallback: Boolean = false,
    /**
     * How the "no unapproved apps" rule is enforced (see [es.makensi.android.walcott.enforcement.AppUpdates]).
     *
     * A string rather than an enum because it travels: a child on an older build decodes an
     * unknown value as the strict mode it already implements, which is the safe direction, and a
     * mode added later cannot make an old phone drop its restriction.
     *
     * The DEFAULT here is deliberately the strict one even though a new family is set up guarded
     * (see [seedRestrictions]), and for the same reason: this default is what a policy WITHOUT
     * the field decodes to, and such a policy comes from a parent on a build older than the
     * field. Defaulting that to guarded would let an old parent's phone quietly drop a
     * restriction its owner believes is set.
     */
    val installMode: String = es.makensi.android.walcott.enforcement.AppUpdates.MODE_STRICT,
    /**
     * The window in which the install block lifts so Play can update what is installed, for the
     * families that block installs at all.
     *
     * ON by default, and deliberately: to Android an update IS an install, so every family that
     * had ever armed the block was quietly running phones that could no longer take security
     * fixes. A default of "off" would have left them there until they went looking for a setting
     * they had no reason to suspect existed.
     */
    val updateWindowEnabled: Boolean = true,
    /**
     * Whether that window is the family's own sleeping hours (see [bedtime]) rather than the
     * hour below.
     *
     * The default, because the hour below is a guess at when Play will do its work and the
     * night is not: nobody outside Google can make Play update inside a window of our choosing —
     * it runs its daily pass when it finds the phone charging, idle and on Wi-Fi — so a
     * one-hour window is a bet that costs the phone a whole night whenever it loses. The cost of
     * the wider window is small in a way that is worth writing down: during their sleeping hours
     * the child's own bedtime rules are already closing Play's screen.
     */
    val updateWindowFollowsBedtime: Boolean = true,
    /** Where the window starts when it does NOT follow bedtime — or when the family has none. */
    val updateWindowHour: Int = es.makensi.android.walcott.enforcement.AppUpdates.DEFAULT_HOUR,
    val updateWindowMinutes: Int = es.makensi.android.walcott.enforcement.AppUpdates.DEFAULT_MINUTES,
    /** Family display name, shown on parent and enrolled child devices. */
    val familyName: String = "",
    /** Children registered by the parent, each with optional per-child overrides. */
    val children: List<ChildEntry> = emptyList(),
    /**
     * Today's one-off change, as the device reading this policy should apply it.
     *
     * A pause and a moved bedtime are decisions about ONE phone ("come to the table", "you can
     * watch the end of the film"), so they are written per member in
     * [ChildOverrides.todayException] and folded in here by [resolveForChild] — this field is
     * where the engine finds them, and stays null family-wide.
     *
     * Nullable rather than an empty object because this policy is serialized with
     * `encodeDefaults = true` and has to fit inside one relay message (see `ParentFit`): a null
     * costs a quarter of what four zeroed fields cost, on every publish, for ever.
     */
    val todayException: TodayExceptionDto? = null,
    /** Pre-0.35 app -> categoryId assignments. Migration input only, like [budgets]. */
    val assignments: Map<String, String> = emptyMap(),
    /** Family-default periodic location-tracking interval in minutes (0 = off). */
    val trackingIntervalMinutes: Int = 0,
    /**
     * Family default for keeping a 48h location trail. Off means a child reports only its
     * current position, so history is something the parent opts into per family or per child.
     */
    val locationHistoryEnabled: Boolean = false,
    /** True once recommended anti-tamper defaults were seeded (so we only seed once). */
    val hardeningSeeded: Boolean = false,
    /** True once the defaults 0.107 added were seeded (see [seedRestrictionsV2]). */
    val hardeningSeededV2: Boolean = false,
    /**
     * True once the adults already in the registry were taken off the family's rules (see
     * [separateAdultRules]). Once only: a parent who then puts an adult back on the family's rules
     * on purpose is not overruled at the next start.
     */
    val adultRulesSeparated: Boolean = false,
    /**
     * Family default for keeping a device's ringer audible (see [ChildOverrides.keepRingerAudible]).
     * Off: a family of teenagers has not asked for their phones to un-silence themselves.
     */
    val keepRingerAudible: Boolean = false,
    /**
     * How loud "audible" is, as a percentage of the ring stream's maximum.
     *
     * 80 rather than 100 on purpose: the point is a ring heard across a room, and a phone pinned
     * at maximum sounds broken enough that its owner goes hunting for the volume control — which
     * is the loop this whole feature exists to end.
     */
    val minRingVolumePercent: Int = DEFAULT_RING_VOLUME_PERCENT,
    /** Family default for the notification log (see [ChildOverrides.notificationLogEnabled]). */
    val notificationLogEnabled: Boolean = false,
    /**
     * Restrict the child's background downloads to unmetered (Wi-Fi) connections: its own
     * self-update, and the public blocklists behind [enabledBlocklists].
     *
     * Kept under its original name, which said "update" only: it is the same question either way
     * ("may we spend the child's data on this?"), and a second setting asking it again would be a
     * worse answer than one widened one. The user-facing copy says both.
     *
     * Off here and ON for every family created from 0.112 (see `SyncManager.becomeParent`). The
     * default of a stored field is what an old policy without it decodes to, so changing it here
     * would flip families that never chose; a new family has nothing to flip. On for them because
     * a release is a full APK of tens of megabytes, some days bring several, and on a child's data
     * plan somebody else is paying.
     */
    val updateWifiOnly: Boolean = false,
    /**
     * Notify the parent when a child installs a new app. Most useful when installs aren't
     * blocked (with the install block on, a new app can't appear without the parent's tap
     * anyway). Defaults on so a family that never opens the setting still gets warned.
     */
    val newAppAlerts: Boolean = true,
    /** package -> what was set for that app (budget, windows, or exempt). Family-wide. */
    val appPolicies: Map<String, AppPolicyDto> = emptyMap(),
    /** Idle-earn config (token-window model). Null = children earn no extra time from idle. */
    val idleEarn: IdleEarnDto? = null,
) {
    /**
     * One-time seeding of recommended anti-tamper [defaults] into [deviceRestrictions]. Idempotent
     * and respects a parent later removing any of them (only runs while [hardeningSeeded] is false).
     *
     * The install mode is seeded here rather than defaulted in the field above, and the
     * difference matters: this runs once, for a family being set up now, while the field's
     * default is also what a policy from an OLDER PARENT decodes to. A new family starts
     * guarded — Play open, everything that appears judged — and a family that already exists
     * keeps whatever it chose, including a strict block nobody has asked to loosen.
     */
    fun seedRestrictions(defaults: Set<String>): PolicySettings =
        if (hardeningSeeded) this
        else copy(
            deviceRestrictions = deviceRestrictions + defaults,
            installMode = es.makensi.android.walcott.enforcement.AppUpdates.MODE_GUARDED,
            hardeningSeeded = true,
        )

    /**
     * The same, once more, for the defaults that arrived later
     * ([es.makensi.android.walcott.enforcement.DeviceRestrictions.RECOMMENDED_SINCE_107]): a family that
     * existed before them gets them once, and a parent who then turns one off is not
     * overruled again. Members with restrictions of their own (an adult being helped) keep
     * theirs — an override replaces the family set rather than adding to it.
     */
    fun seedRestrictionsV2(defaults: Set<String>): PolicySettings =
        if (hardeningSeededV2) this
        else copy(deviceRestrictions = deviceRestrictions + defaults, hardeningSeededV2 = true)

    /**
     * The registry with somebody new in it, who starts with what their [kind] gives them.
     *
     * The kind decides what a member STARTS with, never what they can have (see [MemberKind]):
     *
     *  - A **child** gets location tracking every [trackingMinutes], because that is what a parent
     *    expects from enrolling one, and otherwise the family's rules and protections.
     *  - An **adult** gets none of the family's rules ([ChildOverrides.withoutFamilyRules]): a
     *    grandparent enrolled into a family with a bedtime must not get the bedtime. They get the
     *    accident-proofing instead, on top of the family's anti-tamper locks
     *    ([es.makensi.android.walcott.enforcement.DeviceRestrictions.RECOMMENDED_FOR_ADULT]), a ringer that stays
     *    audible, and NO location tracking — an adult's whereabouts is not something to switch on
     *    for them by default.
     */
    fun withMember(
        childId: String,
        name: String,
        kind: String,
        addedAtMs: Long,
        trackingMinutes: Int,
    ): PolicySettings {
        val resolvedKind = MemberKind.of(kind)
        val overrides = if (resolvedKind == MemberKind.ADULT) {
            ChildOverrides(
                trackingIntervalMinutes = 0,
                deviceRestrictions = deviceRestrictions +
                    es.makensi.android.walcott.enforcement.DeviceRestrictions.RECOMMENDED_FOR_ADULT,
                keepRingerAudible = true,
            ).withoutFamilyRules()
        } else {
            ChildOverrides(trackingIntervalMinutes = trackingMinutes)
        }
        return copy(children = children + ChildEntry(childId, name, overrides, addedAtMs, resolvedKind))
    }

    /**
     * Adults already in the registry, taken off the family's rules, once.
     *
     * Until 0.114 an adult was created with three overrides and nothing else, so every other rule
     * was null — which means "inherit" — and an adult enrolled into a family with a bedtime, a
     * screen-free afternoon or a daily limit got all of them, from a screen that had just promised
     * "no bedtime and no limits". Nothing on their own phone said why an app had stopped opening.
     * A rule somebody did give an adult stays (see [ChildOverrides.withoutFamilyRules]).
     */
    fun separateAdultRules(): PolicySettings =
        if (adultRulesSeparated) this
        else copy(
            children = children.map { entry ->
                if (entry.isAdult) entry.copy(overrides = entry.overrides.withoutFamilyRules()) else entry
            },
            adultRulesSeparated = true,
        )

    /** Whether [childId] is an adult being helped (see [MemberKind]); false for anybody unknown. */
    fun isAssistedMember(childId: String?): Boolean =
        children.firstOrNull { it.childId == childId }?.isAdult == true
    /**
     * Family policy with [childId]'s overrides applied (null override field = inherit).
     * Blank/unknown ids return the family policy unchanged, so legacy children degrade cleanly.
     */
    fun resolveForChild(childId: String?): PolicySettings {
        val overrides = children.firstOrNull { it.childId == childId }?.overrides ?: return this
        return copy(
            defaultAppBudget = overrides.defaultAppBudget ?: defaultAppBudget,
            dailyScreenBudget = overrides.dailyScreenBudget ?: dailyScreenBudget,
            bedtime = overrides.bedtime ?: bedtime,
            blockedDomains = overrides.blockedDomains ?: blockedDomains,
            domainAppRules = overrides.domainAppRules ?: domainAppRules,
            deviceRestrictions = overrides.deviceRestrictions ?: deviceRestrictions,
            trackingIntervalMinutes = overrides.trackingIntervalMinutes ?: trackingIntervalMinutes,
            locationHistoryEnabled = overrides.locationHistoryEnabled ?: locationHistoryEnabled,
            updateWifiOnly = overrides.updateWifiOnly ?: updateWifiOnly,
            appPolicies = overrides.appPolicies ?: appPolicies,
            allAppsBlockedWindows = overrides.allAppsBlockedWindows ?: allAppsBlockedWindows,
            keepRingerAudible = overrides.keepRingerAudible ?: keepRingerAudible,
            notificationLogEnabled = overrides.notificationLogEnabled ?: notificationLogEnabled,
            todayException = overrides.todayException ?: todayException,
            // This child's own special days on top of the family's; the others' never travel here.
            holidays = holidays + childHolidays[childId].orEmpty(),
            vacations = vacations + childVacations[childId].orEmpty(),
        )
    }

    /** Every special day this policy knows about, family-wide and per child, for the parent's UI. */
    fun allHolidays(): Set<Long> = holidays + childHolidays.values.flatten()

    /** Same for periods. */
    fun allVacations(): List<VacationDto> = vacations + childVacations.values.flatten()

    /** Which children [day] applies to; empty = the whole family. */
    fun holidayScope(day: Long): Set<String> =
        if (day in holidays) emptySet() else childHolidays.filterValues { day in it }.keys

    /** Which children [period] applies to; empty = the whole family. */
    fun vacationScope(period: VacationDto): Set<String> =
        if (period in vacations) emptySet() else childVacations.filterValues { period in it }.keys

    /**
     * [day] scoped to [childIds] — empty meaning the whole family. Written as "remove it everywhere,
     * then add it where it belongs" so a day can be moved between scopes without ever existing in
     * two places at once.
     */
    fun withHolidayScope(day: Long, childIds: Set<String>): PolicySettings {
        val cleared = copy(
            holidays = holidays - day,
            childHolidays = childHolidays.mapValues { it.value - day }.filterValues { it.isNotEmpty() },
        )
        if (childIds.isEmpty()) return cleared.copy(holidays = cleared.holidays + day)
        return cleared.copy(
            childHolidays = childIds.fold(cleared.childHolidays) { acc, id ->
                acc + (id to acc[id].orEmpty() + day)
            },
        )
    }

    /** Same for a period. */
    fun withVacationScope(period: VacationDto, childIds: Set<String>): PolicySettings {
        val cleared = copy(
            vacations = vacations - period,
            childVacations = childVacations.mapValues { it.value - period }.filterValues { it.isNotEmpty() },
        )
        if (childIds.isEmpty()) return cleared.copy(vacations = cleared.vacations + period)
        return cleared.copy(
            childVacations = childIds.fold(cleared.childVacations) { acc, id ->
                acc + (id to acc[id].orEmpty() + period)
            },
        )
    }

    /** [day] gone, whoever it belonged to. */
    fun withoutHoliday(day: Long): PolicySettings = copy(
        holidays = holidays - day,
        childHolidays = childHolidays.mapValues { it.value - day }.filterValues { it.isNotEmpty() },
    )

    /** [period] gone, whoever it belonged to. */
    fun withoutVacation(period: VacationDto): PolicySettings = copy(
        vacations = vacations - period,
        childVacations = childVacations.mapValues { it.value - period }.filterValues { it.isNotEmpty() },
    )

    fun toDomainAppRules(): List<DomainAppRule> = domainAppRules.map { it.toDomainAppRule() }

    /** True when any DNS filtering is configured (drives whether the VPN runs). */
    fun hasWebFilter(): Boolean =
        blockedDomains.isNotEmpty() || domainAppRules.isNotEmpty() || enabledBlocklists.isNotEmpty()

    /** Everything the DNS filter blocks by name: the family's own domains plus its lists. */
    fun blockedDomainsResolved(): Set<String> =
        blockedDomains + es.makensi.android.walcott.rules.Blocklists.domains(enabledBlocklists)

    /**
     * The domains that come from the LISTS alone, kept apart from the ones a person typed.
     *
     * Matched separately because an app can be exempted from the lists and never from the
     * family's own rules (see [blocklistExemptApps]). This is the bundled half of them; the
     * downloaded half the filter streams straight off disk.
     */
    fun blocklistDomains(): Set<String> = es.makensi.android.walcott.rules.Blocklists.domains(enabledBlocklists)

    /**
     * The window in which this family lets Play update what is already installed, at [now].
     *
     * One function so the phone that opens the window and the screen that describes it can never
     * disagree — the parent reading "from 21:30 to 07:30" is reading the same arithmetic the
     * child's alarm will run tonight (see [es.makensi.android.walcott.enforcement.AppUpdateWindowAlarm]).
     *
     * The bedtime taken is the one the RULES have for [now], not tonight's after any one-off
     * change: a bedtime pushed back half an hour for one evening is a decision about that
     * evening, not about when the phone may patch itself.
     */
    fun updateWindowAt(now: java.time.LocalDateTime): es.makensi.android.walcott.enforcement.AppUpdates.Window {
        val bedtime = if (updateWindowFollowsBedtime) {
            runCatching { toFamilyConfig(emptySet()).scheduledBedtimeAt(now) }.getOrNull()
        } else {
            null
        }
        return es.makensi.android.walcott.enforcement.AppUpdates.window(
            bedtime?.let {
                es.makensi.android.walcott.enforcement.AppUpdates.Window(it.start.toSecondOfDay() / 60, it.lengthMinutes().toInt())
            },
            updateWindowHour,
            updateWindowMinutes,
        )
    }

    /**
     * The restriction keys to hand the platform, which are NOT always the ones the family set.
     *
     * In the guarded mode the install block is a policy this app enforces itself rather than a
     * user restriction: the key stays in [deviceRestrictions] — the family still means "no new
     * apps", and the install guard reads it there to know it must judge arrivals — while the
     * platform is never told, so Play keeps working. Everything else applies as written.
     */
    fun restrictionKeysToApply(): Set<String>? {
        // Null, not empty: an empty set is an instruction to CLEAR every restriction, and a
        // policy that stands in for one that could not be read is not an instruction at all.
        if (fallback) return null
        return if (es.makensi.android.walcott.enforcement.AppUpdates.modeOf(installMode) == es.makensi.android.walcott.enforcement.AppUpdates.MODE_GUARDED) {
            deviceRestrictions - es.makensi.android.walcott.enforcement.DeviceRestrictions.KEY_INSTALLS
        } else {
            deviceRestrictions
        }
    }

    /**
     * Builds the engine's [FamilyConfig] from these rules.
     *
     * [reachOut] is the apps a child contacts somebody with (see
     * [es.makensi.android.walcott.rules.FamilyConfig.reachOutPackages]); empty on the parent's own screens for
     * a member whose phone has not said which its are.
     */
    fun toFamilyConfig(essentials: Set<String>, reachOut: Set<String> = emptySet()): FamilyConfig {
        val perApp = appPolicies
            .mapValues { (_, dto) ->
                AppPolicy(
                    dailyBudget = dto.budgets
                        .byDayType()
                        .mapValues { Duration.ofMinutes(it.value.toLong()) },
                    blockedWindows = dto.blockedWindows
                        .byDayType()
                        .mapValues { entry -> entry.value.mapNotNull { it.toTimeWindowOrNull() } },
                    unlimited = dto.unlimited,
                    manageSystemApp = dto.manageSystemApp,
                )
            }
        return FamilyConfig(
            version = version,
            defaultAppBudget = defaultAppBudget.byDayType().mapValues { Duration.ofMinutes(it.value.toLong()) },
            dailyScreenBudget = dailyScreenBudget.byDayType().mapValues { Duration.ofMinutes(it.value.toLong()) },
            perAppPolicies = perApp,
            bedtime = bedtime.byDayType()
                .mapNotNull { (dayType, window) -> window.toTimeWindowOrNull()?.let { dayType to it } }
                .toMap(),
            blockedWindows = allAppsBlockedWindows
                .byDayType()
                .mapValues { entry -> entry.value.mapNotNull { it.toTimeWindowOrNull() } },
            essentialPackages = essentials + appPolicies.filterValues { it.alwaysAvailable }.keys,
            reachOutPackages = reachOut,
            calendar = SchoolCalendar(
                holidays = holidays.map(LocalDate::ofEpochDay).toSet(),
                vacations = vacations.map { LocalDate.ofEpochDay(it.startEpochDay)..LocalDate.ofEpochDay(it.endEpochDay) },
                weekendStartsFriday = weekendStartsFridayAtMinute.toTimeOfDayOrNull(),
                weekendEndsSunday = weekendEndsSundayAtMinute.toTimeOfDayOrNull(),
            ),
            todayException = todayException?.toDomain() ?: es.makensi.android.walcott.rules.TodayException(),
        )
    }

    companion object {
        /** See [minRingVolumePercent]. */
        const val DEFAULT_RING_VOLUME_PERCENT = 80
    }
}
