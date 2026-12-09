package es.makensi.android.walcott.setup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.enforcement.AppBlockerService
import es.makensi.android.walcott.enforcement.Enforcer
import es.makensi.android.walcott.enforcement.UsageAccess
import es.makensi.android.walcott.location.LocationPolicy
import kotlinx.coroutines.flow.first

/**
 * Reads the real state of this device for [DeviceSetup], and knows where each answer is changed.
 *
 * The single place any of this is asked. It used to be answered in three — the child's home, the
 * heartbeat's self-check and the parent's home — with three slightly different ideas of what
 * counted, which is how a device ends up looking healthy on one screen and broken on another.
 */
object DeviceSetupProbe {

    /** One pass over the system's answers. Cheap enough for a screen resume. */
    suspend fun read(context: Context): DeviceFacts {
        val app = context.applicationContext as? WalcottApplication
        val identity = app?.identityStore?.current()
        val settings = app?.repository?.settingsFlow?.first()
        val enforcingChild = identity?.enforcesLocally == true
        return DeviceFacts(
            enforcingChild = enforcingChild,
            deviceOwner = runCatching { Enforcer(context).isDeviceOwner() }.getOrDefault(false),
            notificationsEnabled = notificationsEnabled(context),
            // Only meaningful on an enforcing device; reading it elsewhere costs a binder call
            // to answer a question nothing asks.
            usageAccessGranted = !enforcingChild || UsageAccess.granted(context),
            accessibilityEnabled = runCatching { AppBlockerService.isEnabled(context) }.getOrDefault(true),
            locationPermissionGranted = LocationPolicy.hasFineLocation(context),
            locationServiceEnabled = LocationPolicy.locationEnabled(context),
            ignoringBatteryOptimizations = ignoringBatteryOptimizations(context),
            locationWanted = (settings?.trackingIntervalMinutes ?: 0) > 0,
            webFilterWanted = settings?.hasWebFilter() == true,
            // settledDown, not tunnelUp: a process that has just started always has the tunnel
            // down for a few seconds while the service brings it up (see VpnStatus.GRACE_MS).
            webFilterRunning = !es.makensi.android.walcott.net.VpnStatus.settledDown(),
            notificationLogWanted = settings?.notificationLogEnabled == true,
            notificationAccessGranted =
                es.makensi.android.walcott.notifications.NotificationLog.accessGranted(context),
            backgroundRestricted = backgroundRestricted(context),
            ringerGuardWanted = settings?.keepRingerAudible == true,
            dndAccessGranted = dndAccessGranted(context),
            dndLiftable = es.makensi.android.walcott.enforcement.AudioGuard.canLiftDoNotDisturb(Build.VERSION.SDK_INT),
            // The policy stored here is already this member's (see SyncManager: a child saves
            // resolveForChild of what the parent sent), so the rules asked about are theirs.
            assistedWithoutRules = settings != null &&
                settings.isAssistedMember(identity?.childId) &&
                !settings.toFamilyConfig(emptySet()).hasAnyRule,
            parent = identity?.effectiveMode == es.makensi.android.walcott.sync.DeviceMode.PARENT,
            unusedAppPauseOn = unusedAppPauseOn(context),
            unknownAppsAllowed = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(true),
            oemKillsApps = OemPowerSettings.thisPhone() != null,
            oemBackgroundVisited = runCatching { DeviceSetupStore(context).oemBackgroundVisitedAt.first() > 0L }
                .getOrDefault(true),
        )
    }

    /**
     * Whether Android has this app on "Restricted" battery usage.
     *
     * The standby bucket is read only for RESTRICTED, never for RARE: RARE is where Android puts
     * any app that is opened seldom — a parent's, in a quiet week — and a card nobody can act on
     * teaches people to ignore the ones they can.
     */
    fun backgroundRestricted(context: Context): Boolean = runCatching {
        val restrictedByUser = context.getSystemService(android.app.ActivityManager::class.java)
            ?.isBackgroundRestricted == true
        val restrictedBucket = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
            context.getSystemService(android.app.usage.UsageStatsManager::class.java)
                ?.appStandbyBucket == android.app.usage.UsageStatsManager.STANDBY_BUCKET_RESTRICTED
        restrictedByUser || restrictedBucket
    }.getOrDefault(false)

    /**
     * Whether Android will pause this app when it goes unopened for months. Asked of androidx,
     * which also knows the Play-services backport on Android 6-10; false when it cannot say.
     */
    suspend fun unusedAppPauseOn(context: Context): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val status = androidx.core.content.PackageManagerCompat.getUnusedAppRestrictionsStatus(context)
                .get(2, java.util.concurrent.TimeUnit.SECONDS)
            status in UNUSED_PAUSE_ENABLED
        }.getOrDefault(false)
    }

    private val UNUSED_PAUSE_ENABLED = setOf(
        androidx.core.content.UnusedAppRestrictionsConstants.API_30_BACKPORT,
        androidx.core.content.UnusedAppRestrictionsConstants.API_30,
        androidx.core.content.UnusedAppRestrictionsConstants.API_31,
    )

    /** Whether the phone's owner has let Walcott change Do Not Disturb (see AudioGuard.liftDoNotDisturb). */
    fun dndAccessGranted(context: Context): Boolean = runCatching {
        context.getSystemService(android.app.NotificationManager::class.java).isNotificationPolicyAccessGranted
    }.getOrDefault(true)

    fun notificationsEnabled(context: Context): Boolean =
        runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(true)

    /** True when the OS has exempted Walcott from battery optimisation (or can't tell us). */
    fun ignoringBatteryOptimizations(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(true)

    /**
     * Opens the exact system screen that fixes [requirement] — the whole point of the button.
     *
     * "Go to Settings, then Special app access, then Usage access, then find Walcott" is an
     * instruction that does not get followed; a deep link is the difference between a nudge that
     * works and one that is dismissed because acting on it is a chore. Each falls back to this
     * app's own settings page, which every OEM has, rather than failing silently.
     */
    fun openFix(context: Context, requirement: DeviceRequirement) {
        openOrAppPage(context, fixIntent(context, requirement))
    }

    /**
     * Starts [intent], or this app's own settings page when the phone has no screen for it — a
     * settings action an OEM skin left out throws, and an unguarded tap on a button is a crash.
     */
    fun openOrAppPage(context: Context, intent: Intent) {
        if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure) {
            runCatching { context.startActivity(appDetails(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    /** The same destination as [openFix], for callers that need a PendingIntent instead. */
    fun fixIntent(context: Context, requirement: DeviceRequirement): Intent {
        val intent = when (requirement) {
            DeviceRequirement.NOTIFICATIONS ->
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            DeviceRequirement.USAGE_ACCESS -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            // The listener list. There is no per-app deep link for this one on any version, so
            // this is as close as the platform lets anybody get.
            DeviceRequirement.NOTIFICATION_ACCESS -> es.makensi.android.walcott.notifications.NotificationLog.settingsIntent()
            DeviceRequirement.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            DeviceRequirement.LOCATION_SERVICE -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            // The list of apps with Do Not Disturb access; like the listener list, there is no
            // per-app page to link to.
            DeviceRequirement.DND_ACCESS -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            // This app's own switch in "Install unknown apps".
            // androidx's own answer to "where is that switch" on this version (the app's page from
            // Android 12, the permission controller's screen before); it throws where the feature
            // does not exist, which is never a phone this is unmet on, but a throw here is a crash.
            DeviceRequirement.UNUSED_APP_PAUSE -> runCatching {
                androidx.core.content.IntentCompat.createManageUnusedAppRestrictionsIntent(context, context.packageName)
            }.getOrElse { appDetails(context) }
            DeviceRequirement.INSTALL_UNKNOWN_APPS ->
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            DeviceRequirement.BATTERY_OPTIMIZATION ->
                // The list, not the permission-gated direct prompt: no extra permission needed.
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            // No system screen turns a VPN back on — consent is granted by starting it — and the
            // location permission is a runtime prompt the caller handles. Both land on the app's
            // own page, which is where the permission can at least be reviewed.
            DeviceRequirement.WEB_FILTER, DeviceRequirement.LOCATION_PERMISSION -> appDetails(context)
            // The app's own page is where its battery usage is changed, on every OEM.
            DeviceRequirement.BACKGROUND_RESTRICTION -> appDetails(context)
            // The best guess for a PendingIntent; the button itself tries the maker's own screens
            // first (see OemPowerSettings.open).
            DeviceRequirement.OEM_BACKGROUND -> appDetails(context)
        }
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun appDetails(context: Context): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
}
