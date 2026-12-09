package es.makensi.android.walcott.data

import es.makensi.android.walcott.enforcement.DeviceRestrictions
import es.makensi.android.walcott.rules.DayType

/**
 * The guided-setup wizards' policy transforms, kept pure (PolicySettings in, PolicySettings
 * out) so the wizard UI stays thin and this logic is unit-testable on the JVM. The wizard
 * teaches; this object writes.
 */
object SetupPresets {

    /** The wizard's bedtime starting point: 21:30–07:30, every day type. */
    fun defaultBedtime(): Map<String, WindowDto> =
        DayType.entries.associate { it.name to WindowDto(21 * 60 + 30, 7 * 60 + 30) }

    /**
     * Sets [minutes] as the daily limit every app gets unless something was set for it, on all
     * day types (null clears it). The wizard's one budget question — and the only place the
     * default is offered, because a family that never answers it has no limits by default.
     */
    fun withDefaultBudget(settings: PolicySettings, minutes: Int?): PolicySettings =
        withDefaultBudget(settings, minutes, DayType.entries)

    /** Weekday-only variant, for a family that caps the weekend differently. */
    fun withWeekdayDefaultBudget(settings: PolicySettings, minutes: Int?): PolicySettings =
        withDefaultBudget(settings, minutes, listOf(DayType.SCHOOL))

    /**
     * Weekend-only variant. HOLIDAY is deliberately left alone: every parent write mirrors
     * WEEKEND into it (see [withHolidayMirroringWeekend]), so special days follow by themselves.
     */
    fun withWeekendDefaultBudget(settings: PolicySettings, minutes: Int?): PolicySettings =
        withDefaultBudget(settings, minutes, listOf(DayType.WEEKEND))

    private fun withDefaultBudget(
        settings: PolicySettings,
        minutes: Int?,
        days: List<DayType>,
    ): PolicySettings {
        var budget = settings.defaultAppBudget
        for (day in days) budget = budget.withBudget(day.name, minutes)
        return settings.copy(defaultAppBudget = budget)
    }

    /** The default cap the wizard reads back for [dayType] (null = no cap that day). */
    fun defaultBudget(settings: PolicySettings, dayType: DayType): Int? =
        settings.defaultAppBudget[dayType.name]

    /**
     * Whether this policy already treats the weekend as its own thing — a different leisure cap,
     * or a weekend edge moved off midnight. The wizard derives its "different at the weekend?"
     * switch from this, so re-entering it shows what is configured instead of a default.
     */
    fun hasWeekendDistinction(settings: PolicySettings): Boolean =
        defaultBudget(settings, DayType.WEEKEND) != defaultBudget(settings, DayType.SCHOOL) ||
            settings.weekendStartsFridayAtMinute != null ||
            settings.weekendEndsSundayAtMinute != null

    /**
     * Drops the distinction in one move: the weekend inherits the weekday cap and both edges go
     * back to midnight. Clearing the edges is the point rather than a side effect — with the
     * same rules on both sides, moving the boundary into Friday afternoon changes nothing, so
     * leaving it set would only mislead the next parent who reads the calendar screen.
     */
    fun withoutWeekendDistinction(settings: PolicySettings): PolicySettings =
        withDefaultBudget(settings, defaultBudget(settings, DayType.SCHOOL))
            .copy(weekendStartsFridayAtMinute = null, weekendEndsSundayAtMinute = null)

    /**
     * Turns on the recommended anti-tamper set and applies the parent's choice about new apps.
     * Restrictions outside this preset's scope are preserved either way.
     *
     * [watchInstalls] rather than "block": the key it sets is what makes the install guard judge
     * arrivals, and how that is enforced — Play refused at the door, or Play left alone and what
     * turns up suspended — is the mode, which lives on the Protection screen beside the window it
     * needs. A family set up today gets the watching one (see [PolicySettings.seedRestrictions]).
     */
    fun withProtection(settings: PolicySettings, watchInstalls: Boolean): PolicySettings {
        val base = settings.deviceRestrictions + DeviceRestrictions.RECOMMENDED_DEFAULTS
        return settings.copy(
            deviceRestrictions = if (watchInstalls) {
                base + DeviceRestrictions.KEY_INSTALLS
            } else {
                base - DeviceRestrictions.KEY_INSTALLS
            },
        )
    }

    /** Balanced earned-time starter: 10 min off the phone earn 5 min of screen time, capped. */
    fun defaultIdleEarn() = IdleEarnDto(
        minutesIdlePerReward = 10,
        rewardMinutes = 5,
        windowHours = 4,
        windowCapMinutes = 20,
        weeklyCapMinutes = 120,
    )
}
