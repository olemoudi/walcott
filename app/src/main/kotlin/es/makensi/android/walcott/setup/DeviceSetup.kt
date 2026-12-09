package es.makensi.android.walcott.setup

import es.makensi.android.walcott.R

/**
 * One thing this device needs switched on for Walcott to do its job, and what it costs when it
 * isn't.
 *
 * [critical] is not about whether it can be dismissed — everything can (see [DeviceSetup]) — but
 * about how loudly it is put: a critical requirement means part of the app is not working at all
 * right now, not that it works less well.
 */
enum class DeviceRequirement(
    val critical: Boolean,
    val titleRes: Int,
    val bodyRes: Int,
) {
    /**
     * First, always. Everything else in this list repairs itself by TELLING someone, and on a
     * phone that can't post a notification there is nobody to tell — including about the missing
     * permission itself. It is the only requirement whose absence hides the others.
     */
    NOTIFICATIONS(
        critical = true,
        titleRes = R.string.req_notifications_title,
        bodyRes = R.string.req_notifications_body,
    ),

    /** Child: without it budgets never count down, and the rules fail closed. */
    USAGE_ACCESS(
        critical = true,
        titleRes = R.string.req_usage_access_title,
        bodyRes = R.string.req_usage_access_body,
    ),

    /** Child without Device Owner: the only thing that blocks anything at all. */
    ACCESSIBILITY(
        critical = true,
        titleRes = R.string.req_accessibility_title,
        bodyRes = R.string.req_accessibility_body,
    ),

    /** Child: the rules ask for a DNS filter and the tunnel isn't up. */
    WEB_FILTER(
        critical = true,
        titleRes = R.string.req_web_filter_title,
        bodyRes = R.string.req_web_filter_body,
    ),

    /**
     * Child: reading notifications, when the family asked this phone to keep a log of them.
     *
     * Critical because the feature is entirely dead without it, and because it is the ONE
     * permission a Device Owner cannot grant itself — a notification listener is enabled by a
     * human in Settings, full stop. So the family can switch the log on, see nothing arrive, and
     * have no way to tell "a quiet day" from "this was never allowed" unless it is asked for here.
     */
    NOTIFICATION_ACCESS(
        critical = true,
        titleRes = R.string.req_notification_access_title,
        bodyRes = R.string.req_notification_access_body,
    ),

    /** Child: location permission, when the family asked to be able to find the phone. */
    LOCATION_PERMISSION(
        critical = false,
        titleRes = R.string.req_location_permission_title,
        bodyRes = R.string.req_location_permission_body,
    ),

    /** Child: system location switched off entirely. */
    LOCATION_SERVICE(
        critical = false,
        titleRes = R.string.req_location_service_title,
        bodyRes = R.string.req_location_service_body,
    ),

    /**
     * Child: Do Not Disturb access, when the family asked this phone to keep its ringer audible.
     *
     * The ringer guard undoes silent and vibrate by itself; Do Not Disturb is the one way a phone
     * stays unreachable that it cannot undo without this, because switching DND off belongs to apps
     * the phone's owner has let in and a Device Owner cannot let itself in. Until it was asked for
     * here, the guard's "lift DND" step could never run on any phone. Not critical: the guard works
     * without it until the day somebody turns DND on.
     *
     * Not asked from Android 15 (see [DeviceFacts.dndLiftable]): there the access no longer lets an
     * app switch off a mode the person turned on, and a card promising that would be untrue.
     */
    DND_ACCESS(
        critical = false,
        titleRes = R.string.req_dnd_access_title,
        bodyRes = R.string.req_dnd_access_body,
    ),

    /**
     * Child without Device Owner: "Install unknown apps" for Walcott, which is how its own
     * updates get onto the phone. A Device Owner installs silently and needs nothing; anywhere
     * else, without it, every update stopped at a settings screen nobody had been told about,
     * and the phone quietly stayed on the build it was enrolled with.
     */
    INSTALL_UNKNOWN_APPS(
        critical = false,
        titleRes = R.string.req_install_unknown_title,
        bodyRes = R.string.req_install_unknown_body,
    ),

    /**
     * Both: "Restricted" in the app's own battery settings — one tap, on the screen that just
     * told somebody how much battery Walcott uses.
     *
     * Not the same switch as [BATTERY_OPTIMIZATION], and far stronger: no background starts, no
     * jobs, and alarms held to about one a day. On a parent phone that is everything — the
     * catch-up poll, the stale-child check, and the alert a child's emergency release depends on
     * being heard — while the home screen goes on showing a green shield. Critical, because what
     * it breaks is not a nicety.
     */
    BACKGROUND_RESTRICTION(
        critical = true,
        titleRes = R.string.req_background_title,
        bodyRes = R.string.req_background_body,
    ),

    /** Both: what defers the check-in and the catch-up poll by hours while the app is closed. */
    BATTERY_OPTIMIZATION(
        critical = false,
        titleRes = R.string.req_battery_title,
        bodyRes = R.string.req_battery_body,
    ),

    /**
     * Parent: Android's "pause app activity if unused" (Android 11+, and backported through Play
     * services). A parent who goes a few months without opening the app has its permissions
     * taken and its alarms cut — and with them every alert this phone exists to raise: a call
     * for help, an install request, an emergency release. Not critical: nothing is lost today.
     */
    UNUSED_APP_PAUSE(
        critical = false,
        titleRes = R.string.req_unused_pause_title,
        bodyRes = R.string.req_unused_pause_body,
    ),

    /**
     * Both, on the makers that kill apps on their own (see OemPowerSettings): the "autostart" and
     * battery switches that live outside Android's own settings.
     *
     * The one requirement nothing can read back, so it is met by having been visited, and it is
     * never nagged about from outside the screen it is on: no notification, and not reported to
     * the parent as setup left undone (see ChildHealthCheck and the child snapshot's setupUnmet)
     * — a reminder about something no code can confirm would never go away.
     */
    OEM_BACKGROUND(
        critical = false,
        titleRes = R.string.req_oem_background_title,
        bodyRes = R.string.req_oem_background_body,
    ),
    ;

    /** Stable key for persistence, so reordering or renaming the enum can't lose a dismissal. */
    val key: String get() = name.lowercase()

    companion object {
        /**
         * The requirement a stored or reported [key] names, or null when this build has never
         * heard of it — a parent reading a newer child's list (ChildSnapshot.setupUnmet) skips
         * what it cannot name rather than showing a blank row.
         */
        fun byKey(key: String): DeviceRequirement? = entries.firstOrNull { it.key == key }
    }
}

/**
 * What this device currently is and has, as read from the system in one pass.
 *
 * A plain snapshot of facts rather than a set of judgements, so [DeviceSetup.unmet] — which is
 * where all the "does this even apply here" reasoning lives — can be tested without Android.
 */
data class DeviceFacts(
    val enforcingChild: Boolean,
    val deviceOwner: Boolean,
    val notificationsEnabled: Boolean,
    val usageAccessGranted: Boolean,
    val accessibilityEnabled: Boolean,
    val locationPermissionGranted: Boolean,
    val locationServiceEnabled: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    /** The family asked this device to be locatable (tracking interval > 0). */
    val locationWanted: Boolean,
    /** The rules ask this device for a DNS filter. */
    val webFilterWanted: Boolean,
    /** The DNS filter tunnel is actually established. */
    val webFilterRunning: Boolean,
    /** The rules ask this device to keep a notification log (see NotificationLog). */
    val notificationLogWanted: Boolean = false,
    /** The phone's owner has let Walcott read notifications. */
    val notificationAccessGranted: Boolean = true,
    /** The app has been put on "Restricted" battery usage (see [DeviceRequirement.BACKGROUND_RESTRICTION]). */
    val backgroundRestricted: Boolean = false,
    /** The rules ask this device to keep its ringer audible (see AudioGuard). */
    val ringerGuardWanted: Boolean = false,
    /** The phone's owner has let Walcott change Do Not Disturb. */
    val dndAccessGranted: Boolean = true,
    /**
     * An app with Do Not Disturb access can switch off what the person turned on: below Android
     * 15. From Android 15 an app targeting it that sets the filter only changes its own implicit
     * mode, never the user's, so the access buys the ringer guard nothing (see AudioGuard).
     */
    val dndLiftable: Boolean = true,
    /**
     * This phone belongs to an adult being helped ([es.makensi.android.walcott.data.MemberKind.ADULT]) and no
     * rule on it can block an app (see [es.makensi.android.walcott.rules.FamilyConfig.hasAnyRule]).
     *
     * Its own fact rather than "is an adult", because the kind decides defaults and never
     * availability: an adult the family HAS given a bedtime needs the blocker like anybody else.
     */
    val assistedWithoutRules: Boolean = false,
    /** This phone is a parent's: it raises the family's alerts. */
    val parent: Boolean = false,
    /** Android will pause this app if it goes unopened for months (see [DeviceRequirement.UNUSED_APP_PAUSE]). */
    val unusedAppPauseOn: Boolean = false,
    /** Android lets Walcott install its own updates here (`canRequestPackageInstalls`). */
    val unknownAppsAllowed: Boolean = true,
    /** This phone's maker runs its own app killer (see OemPowerSettings). */
    val oemKillsApps: Boolean = false,
    /** Someone has opened that maker's settings for Walcott from here (see DeviceSetupStore). */
    val oemBackgroundVisited: Boolean = false,
)

/**
 * Which requirements this device is currently failing, and which of those are worth putting in
 * front of someone.
 *
 * Pure on purpose. The whole value of this list is that it is honest in both directions: a
 * requirement shown on a device it does not apply to trains people to dismiss the ones that do,
 * and one silently skipped is a phone that quietly stops enforcing anything. Neither is
 * checkable by looking at a screen.
 */
object DeviceSetup {

    /**
     * Everything this device is supposed to have, satisfied or not, most serious first.
     *
     * Applicability is as important as the check itself:
     * - usage access and the accessibility blocker mean nothing on a parent phone, which
     *   enforces no rules;
     * - the accessibility blocker is the fallback for devices that are NOT Device Owner — on one
     *   that is, suspension does the blocking and the service is redundant — and it is not asked
     *   for at all on an assisted phone with no rules to enforce ([DeviceFacts.assistedWithoutRules]);
     * - location is only asked for by a family that turned tracking on;
     * - the web filter only exists where the rules define one;
     * - battery optimisation cannot be changed on a Device Owner, so it is not asked for there.
     *
     * Separate from [unmet] because the guided setup has to show what is ALREADY fine as well as
     * what is missing: a summary that lists only the failures cannot tell "this phone is ready"
     * from "this phone was never checked".
     */
    fun applicable(facts: DeviceFacts): List<DeviceRequirement> {
        val applicable = mutableListOf(DeviceRequirement.NOTIFICATIONS)
        if (facts.enforcingChild) {
            // Usage access stays even on a phone with no rules: it is what the family's screens
            // read to say whether this phone is being used at all, which on an assisted phone is
            // sometimes the whole question.
            applicable += DeviceRequirement.USAGE_ACCESS
            // The blocker is not. It is the most invasive thing this app ever asks a person to
            // switch on — a service that can read every screen — and on a phone with nothing to
            // block it would sit there doing precisely nothing. Asking anyway is how a list like
            // this teaches people that the items on it are noise. It comes back by itself the
            // day somebody gives this phone a rule.
            if (!facts.deviceOwner && !facts.assistedWithoutRules) {
                applicable += DeviceRequirement.ACCESSIBILITY
            }
            if (facts.webFilterWanted) applicable += DeviceRequirement.WEB_FILTER
            // Only where a log was actually asked for. A family that never turned it on must
            // never be shown a card offering to let this app read their messages.
            if (facts.notificationLogWanted) applicable += DeviceRequirement.NOTIFICATION_ACCESS
            // Likewise only where the ringer guard is on: it is the guard's permission, not the phone's.
            if (facts.ringerGuardWanted && facts.dndLiftable) applicable += DeviceRequirement.DND_ACCESS
            if (facts.locationWanted) {
                // A Device Owner force-grants the permission (see LocationPolicy), so asking the
                // child for it there would be a card nobody can act on and nobody needs to.
                if (!facts.deviceOwner) applicable += DeviceRequirement.LOCATION_PERMISSION
                applicable += DeviceRequirement.LOCATION_SERVICE
            }
            // A Device Owner updates itself silently; anywhere else the update needs this.
            if (!facts.deviceOwner) applicable += DeviceRequirement.INSTALL_UNKNOWN_APPS
        }
        // Battery optimisation is the system's to decide on a fully managed device: Settings
        // lists Walcott as "Battery optimization not available" and offers no switch, because
        // the OS reserves that call for the app that owns the device. Asking anyway sent the
        // child to a screen where the one thing they had been told to do could not be done —
        // the exact failure this list exists to avoid, and worse than saying nothing, because
        // an instruction that visibly cannot be followed teaches that the others are noise too.
        if (!facts.deviceOwner) applicable += DeviceRequirement.BATTERY_OPTIMIZATION
        // Everywhere: nothing on this list is worth anything to a process Android lets run once
        // a day, and a phone that is managed may still offer the switch.
        applicable += DeviceRequirement.BACKGROUND_RESTRICTION
        // The parent's alerts are this phone's whole job, and the parent is who opens it least.
        if (facts.parent) applicable += DeviceRequirement.UNUSED_APP_PAUSE
        // Device Owner or not: a maker's own killer answers to neither (see OemPowerSettings).
        if (facts.oemKillsApps) applicable += DeviceRequirement.OEM_BACKGROUND
        return applicable.sortedByDescending { it.critical }
    }

    /** Whether this device currently meets [requirement], with no view on whether it applies. */
    fun satisfied(facts: DeviceFacts, requirement: DeviceRequirement): Boolean = when (requirement) {
        DeviceRequirement.NOTIFICATIONS -> facts.notificationsEnabled
        DeviceRequirement.USAGE_ACCESS -> facts.usageAccessGranted
        DeviceRequirement.ACCESSIBILITY -> facts.accessibilityEnabled
        DeviceRequirement.WEB_FILTER -> facts.webFilterRunning
        DeviceRequirement.NOTIFICATION_ACCESS -> facts.notificationAccessGranted
        DeviceRequirement.LOCATION_PERMISSION -> facts.locationPermissionGranted
        DeviceRequirement.LOCATION_SERVICE -> facts.locationServiceEnabled
        DeviceRequirement.DND_ACCESS -> facts.dndAccessGranted
        DeviceRequirement.INSTALL_UNKNOWN_APPS -> facts.unknownAppsAllowed
        DeviceRequirement.UNUSED_APP_PAUSE -> !facts.unusedAppPauseOn
        DeviceRequirement.BATTERY_OPTIMIZATION -> facts.ignoringBatteryOptimizations
        DeviceRequirement.BACKGROUND_RESTRICTION -> !facts.backgroundRestricted
        DeviceRequirement.OEM_BACKGROUND -> facts.oemBackgroundVisited
    }

    /** Everything currently not satisfied that applies to this device, most serious first. */
    fun unmet(facts: DeviceFacts): List<DeviceRequirement> =
        applicable(facts).filterNot { satisfied(facts, it) }

    /**
     * [unmet] minus what is only ever asked for on the screen itself: the maker's own background
     * switches, which nothing can read back (see [DeviceRequirement.OEM_BACKGROUND]). What goes
     * into a notification, a reply to the parent's "ask to fix", or the parent's list of setup
     * left undone — each of which would otherwise repeat for ever about something no code can
     * see being done.
     */
    fun reportable(unmet: List<DeviceRequirement>): List<DeviceRequirement> =
        unmet.filterNot { it == DeviceRequirement.OEM_BACKGROUND }

    /**
     * What the home screen should nag about: the unmet requirements minus the ones dismissed.
     *
     * Dismissals live per requirement and are dropped as soon as it is satisfied
     * ([survivingDismissals]), so hiding "location is off" today does not hide it for ever — it
     * hides *this* outage. The next one is a new problem and gets asked again.
     */
    fun toNag(unmet: List<DeviceRequirement>, dismissed: Set<String>): List<DeviceRequirement> =
        unmet.filterNot { it.key in dismissed }

    /**
     * The dismissals still worth keeping: only those whose requirement is STILL unmet.
     *
     * Without this, a requirement that was dismissed, fixed, and later broken again would stay
     * silently hidden — which is precisely the case where the person has forgotten it exists.
     */
    fun survivingDismissals(unmet: List<DeviceRequirement>, dismissed: Set<String>): Set<String> {
        val unmetKeys = unmet.map { it.key }.toSet()
        return dismissed.filterTo(mutableSetOf()) { it in unmetKeys }
    }
}
