package es.makensi.android.walcott.enforcement

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import es.makensi.android.walcott.R
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.rules.FamilyConfig
import es.makensi.android.walcott.rules.RuleEngine
import es.makensi.android.walcott.rules.Verdict
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.LocalDateTime

/**
 * Fallback enforcement for devices that are NOT Device Owner: detects the foreground app via
 * accessibility events and kicks the child out of blocked apps ([GLOBAL_ACTION_HOME] + a
 * heads-up notification). On Device Owner devices the stronger `setPackagesSuspended` path in
 * [EnforcementService] blocks apps and this coexists harmlessly. Usage accrual stays in
 * [EnforcementService]'s loop to avoid double counting; this service only blocks.
 */
class AppBlockerService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var app: WalcottApplication

    @Volatile private var config: FamilyConfig? = null
    @Volatile private var managed: Set<String> = emptySet()

    /**
     * When [config] was last worked out. It used to be only when the policy changed — and the
     * essentials inside it (the home screen, the keyboards, the dialer) are asked of the PHONE,
     * which changes without the policy noticing: a keyboard enabled after the last rule edit was
     * judged as an ordinary app, and at bedtime every text field sent the phone home — the 0.116
     * bug, back through a stale copy. Refreshed now and then from the events themselves.
     */
    @Volatile private var configReadAt = 0L
    /**
     * Whether this device enforces at all. A parent phone — and a device freed by an emergency
     * release ([PanicRelease]) — must never be kicked out of apps.
     */
    @Volatile private var enforcing: Boolean = true
    /** False once the clock is provably wrong (see [es.makensi.android.walcott.sync.ClockGuard]). */
    @Volatile private var clockTrusted: Boolean = true
    @Volatile private var usage: Map<String, Duration> = emptyMap()
    @Volatile private var extra: Map<String, Duration> = emptyMap()
    /** Apps quarantined by the install guard: blocked whatever the rules say about them. */
    @Volatile private var quarantined: Set<String> = emptySet()
    /** The two deadlines of a running rescue code, wall and monotonic (see RescueCode.isRunning). */
    @Volatile private var rescueDeadlines: Pair<Long, Long> = 0L to 0L

    private var lastNotifiedPkg: String? = null
    private var lastNotifiedAt = 0L

    /**
     * Cached answer to "is usage access still granted", with the moment it was read.
     *
     * The query is an AppOps lookup — a binder round trip — and this service runs on every
     * window change, which on a busy phone is many per second. The Device Owner loop caches it
     * the same way; this path simply never did. A few seconds of staleness costs nothing: it
     * only decides whether to fail closed, and the revocation itself is noticed within the
     * window either way.
     */
    @Volatile private var usageAccessOk = true
    @Volatile private var usageAccessReadAt = 0L

    // The config does not change when an app is installed, so without this the managed set goes
    // stale and a new app is outside every rule — including the windows and the day's total — until
    // the next policy edit. (It is not blocked for being new: that is the install guard's job.)
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            app.repository.inventory.invalidate()
            scope.launch { runCatching { managed = app.repository.managedPackagesNow() } }
            refreshConfig()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        app = application as WalcottApplication
        INSTANCE = this
        scope.launch {
            app.repository.familyConfigFlow.collectLatest {
                config = it
                managed = app.repository.managedPackagesNow()
            }
        }
        scope.launch { app.identityStore.identity.collectLatest { enforcing = it.enforcesLocally } }
        scope.launch {
            app.syncManager.state.collectLatest {
                clockTrusted = !it.clockTampered
            }
        }
        scope.launch { app.syncManager.quarantined.collectLatest { quarantined = it } }
        scope.launch { app.syncManager.rescueDeadlines.collectLatest { rescueDeadlines = it } }
        // ALL the counters, packages included. The stripped flow this used to read filters out
        // every key containing a dot — every package name — so `usage` never held anything the
        // rules could count against, `used` was always zero, and on a child WITHOUT Device Owner
        // a daily budget never ran down and never blocked. Bedtime and screen-free windows read
        // the clock, so they kept working, which is what made it survive: the one backend that
        // could not enforce a budget looked like it was enforcing everything else.
        // Yesterday's numbers count as none: for the first minute of a new day these can still be
        // yesterday's (see WalcottRepository.usageByDayFlow), and a new day starts from zero.
        scope.launch {
            app.repository.usageByDayFlow.collectLatest { (day, u) ->
                usage = if (day == java.time.LocalDate.now().toEpochDay()) u else emptyMap()
            }
        }
        scope.launch {
            app.repository.extraByDayFlow.collectLatest { (day, e) ->
                extra = if (day == java.time.LocalDate.now().toEpochDay()) e else emptyMap()
            }
        }
        ContextCompat.registerReceiver(
            this,
            packageReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onDestroy() {
        INSTANCE = null
        runCatching { unregisterReceiver(packageReceiver) }
        scope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        // In safe mode nothing is blocked (see CrashBreaker): this service is enforcement too.
        if (!enforcing || es.makensi.android.walcott.debug.CrashBreaker.active) return
        val pkg = event.packageName?.toString() ?: return
        val cfg = config ?: return
        if (android.os.SystemClock.elapsedRealtime() - configReadAt > CONFIG_TTL_MS) refreshConfig()
        // Quarantined first, and before the managed check: an app that appeared without approval
        // answers to no rule, so nothing below would ever block it. Suspension is the real
        // mechanism (this only runs on a Device Owner device); this is what still stands between
        // the child and the app on the one path that matters — the OS refusing to suspend it.
        if (pkg != packageName && pkg in quarantined) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            notifyBlocked(pkg)
            return
        }
        if (pkg == packageName || pkg !in managed) return
        // The phone and contacts answer to nothing, the fail-closed below included: the engine
        // spares them on its first line and so must this, its only other judge.
        if (pkg in cfg.essentialPackages) return
        // A rescue code typed into this phone opens everything for as long as it was worth, and
        // on a device without Device Owner this service IS the enforcement — a rescue it did not
        // honour was a screen saying "open" over apps that kept bouncing to the launcher.
        val (rescueWall, rescueElapsed) = rescueDeadlines
        if (es.makensi.android.walcott.sync.RescueCode.isRunning(
                rescueWall, rescueElapsed, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime(),
            )
        ) {
            return
        }
        // Mirror the Device Owner path's fail-closed rules: without the usage counter or with a
        // clock we can't trust, every managed app is blocked (see RuleEngine.blockedPackages).
        val failClosed = (!usageAccessGranted() && RuleEngine.requiresUsageCounting(cfg)) ||
            (!clockTrusted && RuleEngine.requiresTrustedClock(cfg))
        val verdict = if (failClosed) {
            // As on the Device Owner path, the messaging app is not failed closed: that can last
            // days, and it is how a child says they are running late.
            if (pkg in cfg.reachOutPackages) Verdict.Allowed else Verdict.Blocked(es.makensi.android.walcott.rules.BlockReason.FAIL_CLOSED)
        } else {
            RuleEngine.evaluate(cfg, pkg, LocalDateTime.now(), usage, extra)
        }
        if (verdict is Verdict.Blocked) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            notifyBlocked(pkg)
        }
    }

    /** Works the config out again, essentials included, off the event thread (see [configReadAt]). */
    private fun refreshConfig() {
        configReadAt = android.os.SystemClock.elapsedRealtime()
        scope.launch { runCatching { config = app.repository.configNow() } }
    }

    /** Usage access, re-read at most every [USAGE_ACCESS_TTL_MS] (see [usageAccessOk]). */
    private fun usageAccessGranted(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - usageAccessReadAt > USAGE_ACCESS_TTL_MS) {
            usageAccessOk = UsageAccess.grantedForEnforcement(this)
            usageAccessReadAt = now
        }
        return usageAccessOk
    }

    private fun notifyBlocked(pkg: String) {
        val now = System.currentTimeMillis()
        if (pkg == lastNotifiedPkg && now - lastNotifiedAt < NOTIFY_THROTTLE_MS) return
        lastNotifiedPkg = pkg
        lastNotifiedAt = now
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.block_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        nm.notify(
            NOTIF_ID,
            Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle(getString(R.string.block_notif_title))
                .setContentText(getString(R.string.block_notif_text))
                .setAutoCancel(true)
                .build(),
        )
    }

    companion object {
        @Volatile private var INSTANCE: AppBlockerService? = null
        private const val CHANNEL = "walcott_block"
        private const val NOTIF_ID = 42
        private const val NOTIFY_THROTTLE_MS = 30_000L
        /** How long the cached usage-access answer is trusted (see [usageAccessOk]). */
        private const val USAGE_ACCESS_TTL_MS = 10_000L

        /** How long the blocker trusts the essentials it worked out (see [configReadAt]). */
        private const val CONFIG_TTL_MS = 60_000L

        /** True while the accessibility blocker is connected. */
        fun isConnected(): Boolean = INSTANCE != null

        /**
         * Sends [pkg] off the screen, if the blocker is running: for the enforcement loop, on a
         * phone without Device Owner, where nothing is suspended and this service is the only
         * thing that closes an app. It judges an app as its window opens, so a game or a video
         * already open when bedtime began, its time ran out or the parent paused the phone was
         * never judged again — while the loop told the child it was closing. False when it is not
         * running, or in safe mode (see CrashBreaker), where nothing is closed.
         */
        fun closeIfConnected(pkg: String): Boolean {
            val service = INSTANCE ?: return false
            if (es.makensi.android.walcott.debug.CrashBreaker.active) return false
            service.performGlobalAction(GLOBAL_ACTION_HOME)
            service.notifyBlocked(pkg)
            return true
        }

        /**
         * True if the user has enabled Walcott's accessibility service in system settings.
         *
         * Compared as components, not as text: the setting may hold the short form
         * (`es.makensi.android.walcott/.enforcement.AppBlockerService`), which a string match on the full class
         * name read as "off" (see NotificationLog.accessGranted, which already did this).
         */
        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val ours = android.content.ComponentName(context, AppBlockerService::class.java)
            return enabled.split(':').any { android.content.ComponentName.unflattenFromString(it.trim()) == ours }
        }

        /**
         * Whether the blocker is not only switched on but running — what the parent is told.
         *
         * Switched on is a line in a settings string, and some phones leave that line in place
         * while the service is not running at all (the "not working" state several OEMs show
         * under accessibility). This runs in the process the service lives in, so "on and not
         * connected" means exactly that — apart from the first moments after a start, before the
         * system has bound it, which are given the benefit of the doubt.
         */
        fun isWorking(context: Context): Boolean {
            if (!isEnabled(context)) return false
            if (isConnected()) return true
            val sinceStart = android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
            return sinceStart < BIND_GRACE_MS
        }

        private const val BIND_GRACE_MS = 30_000L
    }
}
