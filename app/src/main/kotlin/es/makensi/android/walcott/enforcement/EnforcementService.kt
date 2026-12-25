package es.makensi.android.walcott.enforcement

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import es.makensi.android.walcott.MainActivity
import es.makensi.android.walcott.R
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.location.LocationAlarm
import es.makensi.android.walcott.location.LocationPolicy
import es.makensi.android.walcott.location.LocationSampler
import es.makensi.android.walcott.net.VpnController
import es.makensi.android.walcott.rules.RuleEngine
import es.makensi.android.walcott.sync.LastGasp
import es.makensi.android.walcott.sync.LiveTracking
import es.makensi.android.walcott.ui.format.hhmm
import es.makensi.android.walcott.ui.format.humanize
import es.makensi.android.walcott.update.Updater
import es.makensi.android.walcott.update.reportedUpdateError
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime

/**
 * Persistent service running the enforcement loop: samples the foreground app, accumulates
 * per-category usage, evaluates the rule engine, and suspends/unsuspends apps. All work
 * happens off the UI thread.
 */
class EnforcementService : LifecycleService() {

    private lateinit var enforcer: Enforcer
    private lateinit var sampler: UsageSampler
    private lateinit var power: PowerManager

    /** Tracks the screen so the loop can sleep with zero wakeups while it's off. */
    private val screenOn = MutableStateFlow(true)
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> screenOn.value = true
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn.value = false
                    // Checkpoint publish as the phone goes to rest: the parent's "last
                    // signal" then matches the moment usage stopped, not up to a re-emit
                    // interval earlier. Throttled so screen toggling doesn't spam.
                    val app = application as WalcottApplication
                    lifecycleScope.launch {
                        runCatching { app.syncManager.publishHeartbeatIfStale(SCREEN_OFF_PUBLISH_MIN_MS) }
                    }
                }
            }
        }
    }

    /**
     * Today's counters, followed rather than polled.
     *
     * The loop needs both on every tick, and reading them was two SQLite queries every two
     * seconds. Room already knows when they change — the loop's own writes are what change the
     * usage half — so it pushes, and the tick just reads memory. Seeded from the database at
     * start-up so the first ticks aren't decided on an empty map.
     */
    @Volatile private var usageToday: Map<String, java.time.Duration> = emptyMap()

    /** Screen time credited by the loop and not yet written (see UsageBatch). */
    private val usageBatch = UsageBatch()
    @Volatile private var extraToday: Map<String, java.time.Duration> = emptyMap()

    /** Set when a package is (un)installed, so the managed-set cache refreshes immediately. */
    @Volatile private var inventoryDirty = true

    /**
     * Set when a package is installed, so the next tick applies — with a full sweep — whatever it
     * decides, even if the decision looks unchanged. A fresh install is never suspended, and an
     * app removed and put back between two ticks left both sets exactly as they were: the loop,
     * comparing them, and the enforcer, remembering what it had done, both took the new copy for
     * the suspended old one, and it stayed open until the five-minute sweep.
     */
    @Volatile private var packageAdded = false
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            inventoryDirty = true
            if (intent?.action == Intent.ACTION_PACKAGE_ADDED) packageAdded = true
            val app = application as WalcottApplication
            // The app list itself is cached now, and this is the event it is cached against.
            app.repository.inventory.invalidate()
            val realChange = intent?.action in
                setOf(Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED) &&
                intent?.getBooleanExtra(Intent.EXTRA_REPLACING, false) == false
            if (realChange) {
                // A genuinely NEW install (not an app self-update) closes any pushed-install
                // window and is then judged against what was approved: the approved app is
                // acknowledged, anything else is quarantined (see SyncManager.reconcileInstalls).
                // A removal is reconciled too — it is how a quarantine case closes.
                val added = if (intent?.action == Intent.ACTION_PACKAGE_ADDED) {
                    intent.data?.schemeSpecificPart
                } else {
                    null
                }
                lifecycleScope.launch {
                    runCatching { app.syncManager.onPackageChanged(added) }
                    // The parent's app list should follow reality in seconds, not at the next
                    // heartbeat: a new (or removed) app publishes now, throttled so a batch of
                    // installs during an open window costs one message a minute, not one each.
                    runCatching { app.syncManager.publishHeartbeatIfStale(PACKAGE_PUBLISH_MIN_MS) }
                }
            }
        }
    }

    /**
     * The phone's last word (see [LastGasp]): the battery reaching the system's low mark, its
     * recovery, and a shutdown in progress. None of the three is on the manifest-receiver
     * exemption list, so they are caught here, by the one process a managed phone always has.
     */
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val app = application as WalcottApplication
            when (intent?.action) {
                Intent.ACTION_BATTERY_LOW -> lifecycleScope.launch {
                    runCatching { app.syncManager.recordLastGasp(LastGasp.KIND_BATTERY, freshFix = true) }
                        .onFailure { DebugLog.e(TAG, "could not record the low-battery word", it) }
                }
                Intent.ACTION_BATTERY_OKAY -> lifecycleScope.launch {
                    runCatching { app.syncManager.clearLastGasp(LastGasp.KIND_BATTERY) }
                }
                Intent.ACTION_SHUTDOWN -> {
                    // Seconds at most before the power goes: no new fix, just the newest recorded
                    // position and the fact, and the receiver held open for as long as that takes.
                    val pending = goAsync()
                    lifecycleScope.launch {
                        try {
                            withTimeoutOrNull(SHUTDOWN_WORD_BUDGET_MILLIS) {
                                runCatching { app.syncManager.recordLastGasp(LastGasp.KIND_SHUTDOWN, freshFix = false) }
                                    .onFailure { DebugLog.e(TAG, "could not record the shutdown word", it) }
                            }
                        } finally {
                            pending.finish()
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // A start-up that failed (see WalcottApplication.startedUp) left the family's stores
        // unbuilt, and everything below reads them. Crashing here took the process down within
        // milliseconds, before the rescue update it was kept alive for could finish. The
        // foreground promise startForegroundService made is kept, then the service goes.
        if (!(application as WalcottApplication).startedUp) {
            DebugLog.w(TAG, "start-up did not complete: not starting enforcement")
            runCatching { startForegroundCompat() }
            stopSelf()
            return
        }
        enforcer = Enforcer(this)
        sampler = UsageSampler(this)
        power = getSystemService(PowerManager::class.java)
        screenOn.value = power.isInteractive
        // Explicit NOT_EXPORTED keeps registration valid under the Android 14 receiver-flag rule.
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Package changes invalidate the managed-set cache (see runLoop). System broadcast,
        // so NOT_EXPORTED is fine under the Android 14 receiver-flag rule.
        ContextCompat.registerReceiver(
            this,
            packageReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // System broadcasts again (see powerReceiver); NOT_EXPORTED is fine for those.
        ContextCompat.registerReceiver(
            this,
            powerReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_OKAY)
                addAction(Intent.ACTION_SHUTDOWN)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Grant location before startForeground so the service can claim the location FGS type.
        LocationPolicy.ensureEnforced(this)
        // Same idea, for the permission every warning and every answer has to pass through:
        // a child device should not be able to end up enforcing rules it cannot explain.
        NotificationPolicy.ensureGranted(this)
        startForegroundCompat()
        // A start dispatched just before a release raised its flag lands here; the loop it would
        // run is the one thing the release has to be sure is not running (see PanicRelease).
        if (PanicRelease.inProgress) {
            DebugLog.w(TAG, "a release is in progress: not starting the enforcement loop")
            stopSelf()
            return
        }
        if (es.makensi.android.walcott.debug.CrashBreaker.active) {
            DebugLog.w(TAG, "in safe mode: not starting the enforcement loop")
            stopSelf()
            return
        }
        observeCounters()
        observeChangesThatGiveBack()
        // Off the main thread: every tick makes binder calls (usage events, package queries, the
        // device policy calls that suspend apps), and the child's own screens share this process's
        // main thread. Run there, a slow phone stuttered on every tick and could freeze long enough
        // for an ANR — which kills the process and is not counted as a crash by anything.
        loopJob = lifecycleScope.launch(kotlinx.coroutines.Dispatchers.Default) { runLoopResilient() }
        // Counted together with the loop it stands for (see onDestroy).
        running.value = liveLoops.incrementAndGet() > 0
        observeWebFilter()
        observeBlocklists()
        observeAssistance()
        observeDeviceRestrictions()
        observeSupportMessages()
        scheduleUpdateChecks()
        scheduleLocationSampling()
        observeLiveTracking()
        observeLostMode()
        observeRinging()
        observeUpdateWindow()
        // Catch up on whatever happened while this service wasn't running. The package receiver
        // lives in this process, so a device that was off — or a service an OEM battery saver
        // killed — witnesses no install at all; without this pass, that is exactly when an app
        // could arrive unseen.
        lifecycleScope.launch {
            runCatching { (application as WalcottApplication).syncManager.reconcileInstalls() }
        }
    }

    override fun onDestroy() {
        // Stopped means the loop has FINISHED, not that it was told to. It runs off the main thread,
        // so a tick can be half-way through suspending apps when this is called — and whoever waits
        // on [running] (the hand-back, see stopAndAwait) is about to take off exactly what that tick
        // would then put back. Cancellation lands at the tick's next suspension point.
        //
        // Counted, not set: an instance's loop can finish after the next instance has started,
        // and a plain false from the old one would tell a hand-back waiting on it that nothing is
        // running while the new loop ticks.
        val loop = loopJob
        if (loop != null) loop.invokeOnCompletion { running.value = liveLoops.decrementAndGet() > 0 }
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { unregisterReceiver(packageReceiver) }
        runCatching { unregisterReceiver(powerReceiver) }
        ringerGuard?.let { runCatching { unregisterReceiver(it) } }
        super.onDestroy()
    }

    /**
     * Runs the update check from this always-on foreground service, so on the child device the
     * process is guaranteed to be alive to download and (silently) install a new version.
     */
    private fun scheduleUpdateChecks() {
        val app = application as WalcottApplication
        lifecycleScope.launch {
            while (currentCoroutineContext().isActive) {
                // Report the outcome to the parent: a child silently stuck on an old build
                // is otherwise only diagnosable by picking the device up.
                // Both halves inside the guard: a throw from the report would leave this launch,
                // and an uncaught throw from a service coroutine takes the child's process down.
                runCatching {
                    val outcome = Updater(applicationContext).checkAndUpdate()
                    // Waiting for the canary or for Wi-Fi is not a failure, but the parent should
                    // see WHY the child is behind; and a refusal the installer reported outlives
                    // the quieter checks after it (see reportedUpdateError).
                    app.syncManager.recordUpdateError { previous -> reportedUpdateError(outcome, previous) }
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    DebugLog.e(TAG, "update check failed", it)
                }
                delay(UPDATE_CHECK_MILLIS)
            }
        }
    }

    /**
     * Periodic GPS sampling driven by the child's resolved tracking interval (0 = off).
     *
     * All this does now is arm an alarm. The sampling itself used to be a `delay()` loop in this
     * service, on the belief that an always-on FGS gives near-exact cadence at any interval; it
     * does not, and [LocationAlarm] documents exactly why. A timer that stops counting whenever
     * the phone is in somebody's pocket is a timer that fails in the one situation the whole
     * feature exists for.
     */
    private fun scheduleLocationSampling() {
        val app = application as WalcottApplication
        lifecycleScope.launch {
            app.repository.settingsFlow
                .map { it.trackingIntervalMinutes }
                .distinctUntilChanged()
                .collect { minutes ->
                    DebugLog.i(LOC_TAG, "tracking interval resolved: $minutes min")
                    // The permission may only have landed after startForeground ran, and without
                    // the location FGS type nothing below can get a fix at all.
                    claimLocationType()
                    if (minutes <= 0) {
                        LocationAlarm.cancel(this@EnforcementService)
                    } else {
                        // Soon rather than in a full period: a phone that has just booted, or
                        // whose family has just changed the interval, should say where it is
                        // while somebody is still looking. The cycle arms the real interval.
                        LocationAlarm.schedule(this@EnforcementService, FIRST_FIX_DELAY_MILLIS)
                    }
                }
        }
    }

    /**
     * Close tracking: while the parent's session runs, hold the CPU awake and take a fix a
     * minute (see [LiveTracking]).
     *
     * A wakelock rather than an alarm chain, and this is the one place in the app that takes one.
     * At a fix a minute the alarm approach would be sixty wakeups an hour fighting Doze for
     * permission to fire, and the whole point of this mode is that the cadence is guaranteed
     * rather than best-effort. The cost is real, which is why nothing here is open-ended: the
     * session is bounded by the parent's deadline, by the battery floor, and by the wakelock's
     * own timeout, and the parent was told what it costs before it started.
     */
    private fun observeLiveTracking() {
        val app = application as WalcottApplication
        lifecycleScope.launch {
            app.syncManager.liveTrackingUntilElapsed
                .collectLatest { untilElapsed ->
                    if (!LiveTracking.isRunning(untilElapsed, SystemClock.elapsedRealtime())) return@collectLatest
                    runLiveSession(untilElapsed)
                }
        }
    }

    private suspend fun runLiveSession(untilElapsedMs: Long) {
        val app = application as WalcottApplication
        val sampler = LocationSampler(this)
        // Bounded by what is actually left, plus a little slack for the fix in flight when the
        // deadline passes. A wakelock without a timeout is how a phone dies overnight.
        val budget = LiveTracking.remainingMs(untilElapsedMs, SystemClock.elapsedRealtime()) +
            LIVE_WAKELOCK_SLACK_MILLIS
        val lock = runCatching {
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "walcott:live-tracking")
                .apply { setReferenceCounted(false); acquire(budget) }
        }.getOrNull()
        DebugLog.w(LOC_TAG, "close tracking started, ${budget / 60_000} min of wakelock")
        setLiveTrackingBanner(true)
        var lastPublishAt = 0L
        var stoppedForBattery = false
        try {
            while (currentCoroutineContext().isActive &&
                LiveTracking.isRunning(untilElapsedMs, SystemClock.elapsedRealtime())
            ) {
                // The failure this prevents is the one that matters: a session that flattens the
                // phone leaves the parent with NO location at all, which is the opposite of what
                // they switched it on for.
                val battery = batteryPercent()
                val charging = batteryCharging()
                // The floor does not apply to a LOST phone: it exists so a session does not kill a
                // phone the family will see again tonight, and a lost phone that dies with its
                // last fix unsent is lost for good. Below the floor the interval is already at its
                // slowest (see LiveTracking.sampleIntervalMs), which is as gentle as still reporting
                // gets.
                if (!app.syncManager.lostMode.value && LiveTracking.batteryTooLow(battery, charging)) {
                    DebugLog.w(LOC_TAG, "close tracking stopping: battery below the floor")
                    // One last fix on the way out: "it stopped here" is worth more to the parent
                    // than the percent it costs, and the session was bought to answer exactly that.
                    runCatching {
                        sampler.currentFix(maxCacheAgeMs = LIVE_CACHE_MAX_AGE_MILLIS)?.let { app.repository.recordLocation(it) }
                        app.syncManager.publishLocationUpdate()
                    }.onFailure { DebugLog.e(LOC_TAG, "the last fix before the floor failed", it) }
                    stoppedForBattery = true
                    break
                }
                // Re-read every cycle, so a session that started on a full battery slows down by
                // itself as it drains rather than running flat out into the floor.
                val sampleEvery = LiveTracking.sampleIntervalMs(battery, charging)
                runCatching {
                    val fix = sampler.currentFix(maxCacheAgeMs = LIVE_CACHE_MAX_AGE_MILLIS)
                    if (fix != null) app.repository.recordLocation(fix)
                    // Publishing is deliberately coarser than sampling: each publish is a whole
                    // snapshot over the relay, and one per fix would be sixty messages an hour.
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastPublishAt >= LiveTracking.publishIntervalMs(sampleEvery)) {
                        lastPublishAt = now
                        app.syncManager.publishLocationUpdate()
                    }
                }.onFailure { DebugLog.e(LOC_TAG, "close tracking cycle failed", it) }
                delay(sampleEvery)
            }
        } finally {
            runCatching { lock?.release() }
            setLiveTrackingBanner(false)
            DebugLog.w(LOC_TAG, "close tracking ended (battery=$stoppedForBattery)")
            // Outside the cancellable body: a session ending because the rules changed under it
            // must still tidy up and tell the parent where the phone finished.
            withContext(NonCancellable) {
                // Scoped to THIS session: a parent who extended it wrote a new deadline, which
                // is what cancelled this loop, and clearing that would undo their own tap.
                runCatching { app.syncManager.endLiveTracking(stoppedForBattery, untilElapsedMs) }
            }
        }
    }

    private fun batteryPercent(): Int = runCatching {
        getSystemService(android.os.BatteryManager::class.java)
            ?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    }.getOrDefault(-1)

    private fun batteryCharging(): Boolean = runCatching {
        getSystemService(android.os.BatteryManager::class.java)?.isCharging ?: false
    }.getOrDefault(false)

    /** Keeps [usageToday] / [extraToday] current, so the tick never has to query for them. */
    private fun observeCounters() {
        val repo = (application as WalcottApplication).repository
        lifecycleScope.launch {
            // Seeded before the flows have emitted, so the very first ticks decide on real
            // numbers rather than on "nothing has been used today".
            runCatching { usageToday = repo.usageNow() }
            runCatching { extraToday = repo.effectiveExtraNow() }
        }
        // Yesterday's numbers are dropped, not applied: for the first minute after midnight these
        // still watch yesterday (see WalcottRepository.usageByDayFlow), and the loop reads today's
        // straight from the database the first tick of a new day.
        lifecycleScope.launch {
            repo.usageByDayFlow.collect { (day, usage) -> if (day == java.time.LocalDate.now().toEpochDay()) usageToday = usage }
        }
        lifecycleScope.launch {
            repo.extraByDayFlow.collect { (day, extra) -> if (day == java.time.LocalDate.now().toEpochDay()) extraToday = extra }
        }
    }

    /** Starts/stops the DNS filter VPN as web-filter rules appear or disappear. */
    /**
     * Pokes the parked loop when the parent changes something that can hand an app back with the
     * screen off — a rule edited, a pause ended, minutes granted. The clock's own openings are on
     * an alarm (see [armWakeForAppsDueBack]); these are the ones no clock can predict.
     */
    private fun observeChangesThatGiveBack() {
        val repo = (application as WalcottApplication).repository
        lifecycleScope.launch { repo.settingsFlow.drop(1).collect { EnforcementWakeAlarm.poke() } }
        lifecycleScope.launch { repo.effectiveExtraTodayFlow.drop(1).collect { EnforcementWakeAlarm.poke() } }
    }

    private fun observeWebFilter() {
        val repo = (application as WalcottApplication).repository
        lifecycleScope.launch {
            // Any of three reasons keeps the tunnel up: rules to enforce, a parent watching which
            // domains an app resolves, or a phone that is supposed to be shut with something on it
            // that cannot be suspended (see Curfew). Each drops back by itself — the session
            // expires, the window closes — so nothing here has to be turned off by hand.
            kotlinx.coroutines.flow.combine(
                repo.settingsFlow,
                es.makensi.android.walcott.net.DomainMonitor.state,
                es.makensi.android.walcott.net.NetworkCurfew.packages,
            ) { settings, monitor, curfew ->
                // Rules that cannot be read say nothing about the filter: it stays as it is until
                // they can (see PolicySettings.fallback), rather than going down with them.
                if (settings.fallback) null else VpnController.wanted(settings, monitor.isActive(System.currentTimeMillis()), curfew)
            }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { enabled -> VpnController.apply(this@EnforcementService, enabled) }
        }
    }

    /**
     * Keeps this device's copy of the public blocklists in step with the rules.
     *
     * Fires on the rules changing rather than on a timer, because a parent who has just switched
     * "Adult content" on is standing there looking at the phone: a filter whose 494 000 domains
     * arrive tomorrow reads as a filter that does not work. The periodic pass behind it exists for
     * the other 99% of the time, on the interval the family chose.
     */
    private fun observeBlocklists() {
        val repo = (application as WalcottApplication).repository
        lifecycleScope.launch {
            repo.settingsFlow
                .map { Triple(it.enabledBlocklists, it.blocklistRefreshHours, it.updateWifiOnly) }
                .distinctUntilChanged()
                .collect { (_, hours, wifiOnly) ->
                    es.makensi.android.walcott.net.BlocklistWorker.schedule(this@EnforcementService, hours, wifiOnly)
                    // Unconditionally, including when the family has just switched their last
                    // list off: the filter stops enforcing it immediately either way (it is read
                    // from the rules, not from the cache), but this is also what deletes the
                    // cached file and stops the child reporting domains it no longer uses.
                    es.makensi.android.walcott.net.BlocklistWorker.runNow(this@EnforcementService)
                }
        }
    }

    /** The ringer-mode receiver while the rules ask for it (see [AudioGuard]); null otherwise. */
    private var ringerGuard: BroadcastReceiver? = null

    /** The volume floor the receiver reads — it outlives any single policy emission. */
    @Volatile private var ringerFloor: Int = es.makensi.android.walcott.data.PolicySettings.DEFAULT_RING_VOLUME_PERCENT

    /**
     * The three things this device does for a person being helped rather than limited: keep the
     * ringer audible, keep the lock-screen escape hatch armed, and keep a notification log only
     * while the rules ask for one.
     *
     * All three are driven from the rules and all three are re-derived on every change, because the
     * one that matters most is the negative: a family switching the notification log OFF has to
     * mean the rows go away, and a family switching the ringer guard off has to mean this device
     * stops fighting its owner over the volume.
     */
    private fun observeAssistance() {
        val app = application as WalcottApplication
        lifecycleScope.launch {
            app.repository.settingsFlow
                .map {
                    Triple(it.keepRingerAudible, it.minRingVolumePercent, it.notificationLogEnabled)
                }
                .distinctUntilChanged()
                .collect { (keepAudible, minPercent, logEnabled) ->
                    ringerFloor = minPercent
                    ringerGuard = registerRingerGuard(keepAudible, ringerGuard)
                    if (keepAudible) {
                        AudioGuard.liftDoNotDisturb(this@EnforcementService)
                        if (AudioGuard.enforce(this@EnforcementService, minPercent)) {
                            // A count for the parent, and a disk write: a failed one must cost the
                            // count, not the process this collector runs in.
                            runCatching { app.syncManager.recordRingerRestore() }
                                .onFailure { DebugLog.w(TAG, "could not count a ringer restore", it) }
                        }
                    }
                    // Armed here rather than at enrollment: a device that becomes Device Owner
                    // later, or one whose token the platform forgot, gets another chance on every
                    // rule change instead of only ever having had one.
                    runCatching { app.syncManager.armLockReset() }
                    if (!logEnabled) {
                        es.makensi.android.walcott.notifications.NotificationLog.forget(app.repository.notifications)
                    }
                }
        }
    }

    /** Registers or drops the ringer-mode receiver, returning what is registered now. */
    private fun registerRingerGuard(wanted: Boolean, current: BroadcastReceiver?): BroadcastReceiver? {
        if (wanted == (current != null)) return current
        if (!wanted) {
            runCatching { unregisterReceiver(current) }
            return null
        }
        val app = application as WalcottApplication
        val receiver = AudioGuard.RingerReceiver(
            minPercent = { ringerFloor },
            onRestored = {
                lifecycleScope.launch {
                    // lifecycleScope has no exception handler: a throw here is a process crash.
                    runCatching { app.syncManager.recordRingerRestore() }
                        .onFailure { DebugLog.w(TAG, "could not count a ringer restore", it) }
                }
            },
        )
        return runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                AudioGuard.RingerReceiver.FILTER,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiver
        }.getOrNull()
    }

    /**
     * Keeps the nightly update window's alarm in step with the policy.
     *
     * Here rather than at each place a policy can change, because there are several — a parent's
     * edit, a restore, the setup wizard — and an alarm that quietly stopped matching the rules
     * is the kind of thing nobody notices until a phone has gone a month without updates.
     */
    private fun observeUpdateWindow() {
        val app = application as WalcottApplication
        lifecycleScope.launch {
            app.repository.settingsFlow
                .map {
                    listOf(
                        it.installMode,
                        it.updateWindowEnabled.toString(),
                        it.updateWindowFollowsBedtime.toString(),
                        it.updateWindowHour.toString(),
                        it.updateWindowMinutes.toString(),
                        (DeviceRestrictions.KEY_INSTALLS in it.deviceRestrictions).toString(),
                        // The bedtime too, because the window follows it by default: a family that
                        // moves bedtime an hour later has moved the window with it, and an alarm
                        // still armed for the old hour would open the block while they are up.
                        it.bedtime.toString(),
                    )
                }
                .distinctUntilChanged()
                .collectLatest { AppUpdateWindowAlarm.sync(this@EnforcementService) }
        }
    }

    /**
     * Keeps what Android says on this phone's behalf matched to whose phone it is (see
     * [DeviceRestrictions.applySupportMessages]): the kind is corrected on the parent's phone and
     * arrives here with the next policy.
     */
    private fun observeSupportMessages() {
        val app = application as WalcottApplication
        lifecycleScope.launch {
            app.repository.settingsFlow
                .map { it.isAssistedMember(app.identityStore.current().childId) }
                .distinctUntilChanged()
                .collect { assisted ->
                    runCatching { DeviceRestrictions.applySupportMessages(this@EnforcementService, assisted) }
                        .onFailure { DebugLog.w(TAG, "could not set the support messages", it) }
                }
        }
    }

    /** Keeps the Device Owner user restrictions in sync with the policy. */
    private fun observeDeviceRestrictions() {
        val app = application as WalcottApplication
        lifecycleScope.launch {
            combine(
                app.repository.settingsFlow.map { it.restrictionKeysToApply() },
                app.syncManager.installExemption,
            ) { keys, exemptUntil -> keys to exemptUntil }
                .distinctUntilChanged()
                .collectLatest { (keys, exemptUntil) ->
                    if (keys == null) {
                        // The stored policy cannot be read (see PolicySettings.fallback): the
                        // restrictions in force stay exactly as they are until a real one lands.
                        DebugLog.w(TAG, "policy unreadable: leaving the device restrictions as they are")
                        return@collectLatest
                    }
                    // Guarded like the loop itself (see runLoopResilient): a throw here would
                    // end this collector for the life of the service, and the restrictions
                    // would never be applied from here again while the service reported healthy.
                    try {
                        val refused = DeviceRestrictions.apply(this@EnforcementService, keys, exemptUntil)
                        runCatching { app.syncManager.recordRestrictionGaps(refused) }
                        // Re-arm the install block when the exemption window closes. Two ways to
                        // notice, because neither is enough on its own: an alarm, which is the only
                        // clock that ticks on a sleeping phone (the nightly update window ends on
                        // one by design), and this countdown, which is the precise one while the
                        // phone is awake — an inexact alarm may run minutes late, and a ten-minute
                        // window that becomes fourteen is a promise broken to whoever typed the PIN.
                        val untilExpiry = exemptUntil - System.currentTimeMillis()
                        if (untilExpiry > 0 && DeviceRestrictions.KEY_INSTALLS in keys) {
                            InstallBlockAlarm.arm(this@EnforcementService, exemptUntil)
                            delay(untilExpiry + 1_000)
                            app.syncManager.rearmInstallBlock()
                        } else {
                            InstallBlockAlarm.cancel(this@EnforcementService)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        DebugLog.e(TAG, "applying the device restrictions failed", t)
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // Anything that has just repaired this device's permissions can ask for the location
        // type to be claimed again, without needing a handle on the running service.
        if (intent?.action == ACTION_RECHECK) claimLocationType()
        return START_STICKY
    }

    /**
     * Keeps [runLoop] alive across unexpected exceptions. A throw from any tick — an OEM
     * PackageManager quirk, a DataStore read error — would otherwise kill the loop coroutine
     * for good: the service stays "running", so the watchdog's start() is a no-op and nothing
     * ever revives it, leaving the child unprotected until the process is killed. Restarting
     * the loop (losing only the tiny in-memory tick state, which is recomputed) is the fix.
     */
    private suspend fun runLoopResilient() {
        while (currentCoroutineContext().isActive) {
            try {
                runLoop()
                // A normal return is the loop deciding it has nothing left to enforce (below);
                // going round again would spin on that decision until the service dies.
                return
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                DebugLog.e(TAG, "enforcement loop crashed; restarting", t)
                // A loop that fails on every tick never crashes the process and never applies the
                // rules either, so whatever it last suspended stays suspended. Counted, and past a
                // few in a row the phone is opened like a crash loop's would be (see CrashBreaker).
                if (es.makensi.android.walcott.debug.CrashBreaker.recordLoopFailure(this)) {
                    stopSelf()
                    return
                }
                delay(TICK_IDLE_MILLIS)
            }
        }
    }

    private suspend fun runLoop() {
        val app = application as WalcottApplication
        val repo = app.repository
        // The apps that reach a person, resolved once at start-up and logged: they are exempt
        // from every rule, so "why is this one never blocked" has to be answerable from the
        // child's own debug log rather than by guessing at the OEM's packaging.
        DebugLog.i(
            TAG,
            "never limited: phone and contacts ${repo.inventory.alwaysReachablePackages()}, " +
                "home, keyboards and alarm clocks ${repo.inventory.infrastructurePackages()}",
        )
        var lastTick = SystemClock.elapsedRealtime()
        var lastForeground: String? = null
        // Everything that was on screen last tick (see VisibleApps): time is credited to what was
        // seen on two consecutive ticks, the app in front and any other window showing alike.
        var lastVisible: Set<String> = emptySet()
        // The milliseconds a tick's credit left over, so a tick of 2.9 s is not counted as 2 s for
        // an evening (see creditSeconds below).
        var creditRemainderMs = 0L
        // Tracks how long the child has been away from each app, so opening one after a real
        // gap can be told apart from switching between two (see AppOpeningBanner).
        val openingBanner = AppOpeningBanner()
        var lastUsageAccess: Boolean? = null
        var lastClockTrusted: Boolean? = null
        // Usage access, re-read at most every USAGE_ACCESS_TTL_MILLIS (an AppOps binder call).
        var usageAccessCached = true
        var usageAccessCheckedAt = 0L
        // Last direct database read of the counters (see the resync below), and the day it read.
        var lastCounterResyncAt = 0L
        var countersDay = java.time.LocalDate.now().toEpochDay()
        // Last time what the filter and the rules blocked was written down (see BlockCounters).
        var lastBlockFlushAt = 0L
        // Last time the credited screen time was written down (see UsageBatch).
        var lastUsageFlushAt = SystemClock.elapsedRealtime()
        // Last time a write of the credited screen time failed (a full phone, say); see flushUsage.
        var lastUsageFlushFailedAt = -USAGE_FLUSH_MILLIS
        // Written, then read straight back, so the next decision stands on the database again
        // rather than on an overlay that has just been emptied.
        //
        // A credit the database refuses goes back into the batch rather than being dropped. Dropped,
        // it was a fail-OPEN: on a phone whose storage was full every minute of use vanished, no
        // limit ever ran out, and a child who filled the storage had found unlimited time. Back in
        // the batch it still counts through the overlay, and the next flush tries again — not on
        // the next tick, though (see lastUsageFlushFailedAt), and never for days long gone.
        suspend fun flushUsage() {
            val today = java.time.LocalDate.now().toEpochDay()
            var failed = false
            for (credit in usageBatch.drain()) {
                runCatching { repo.addUsageSeconds(credit.pkg, credit.epochDay, credit.seconds) }
                    .onFailure {
                        DebugLog.w(TAG, "could not write ${credit.seconds}s for ${credit.pkg}; keeping it", it)
                        failed = true
                        if (credit.epochDay >= today - 1) usageBatch.credit(credit.pkg, credit.epochDay, credit.seconds)
                    }
            }
            if (failed) lastUsageFlushFailedAt = SystemClock.elapsedRealtime()
            runCatching { usageToday = repo.usageNow() }
        }
        // Managed-set cache: enumerating PackageManager (launchable apps + labels) on every
        // 2s tick was pure binder churn — the set only changes on (un)installs and
        // classification edits, both of which invalidate it explicitly below.
        var managed: Set<String> = emptySet()
        // Preinstalled apps outside the managed set, reconciled so they can never stay shut.
        var reclaimable: Set<String> = emptySet()
        // What screen time is COUNTED for: wider than `managed`, which is what may be blocked.
        var tracked: Set<String> = emptySet()
        var managedFetchedAt = 0L
        // Suspension is only re-asserted when the target state changes (or periodically as
        // a self-heal), instead of N isPackageSuspended binder calls per tick.
        var lastAppliedBlocked: Set<String>? = null
        // What was blocking the whole device last tick, so entering bedtime is one line on the
        // parent's wall instead of one per app. Null until the first tick has been seen: a
        // service that restarts mid-bedtime must not announce it again.
        var lastDeviceBlock: es.makensi.android.walcott.rules.BlockReason? = null
        var deviceBlockSeen = false
        // What the child has already been warned about, so a 2-second loop says each thing once.
        val warnings = TimeWarnings()
        var lastAppliedManaged: Set<String>? = null
        // Apps quarantined by the install guard: suspended regardless of what the rules say,
        // because they are not supposed to be on this phone at all.
        var lastAppliedQuarantine: Set<String>? = null
        var lastApplyAt = 0L
        var lastFullSweepAt = 0L
        // Idle-earn: idle seconds are batched locally and flushed to the store ~once a minute,
        // so a child idling all evening doesn't hammer DataStore. Screen-off counts as idle.
        var idleAccumSeconds = 0L
        var lastEarnFlushAt = SystemClock.elapsedRealtime()
        // The apps this device cannot suspend but can silence (see Curfew): every browser on the
        // phone, and how long each app has outstayed its welcome inside the current window.
        var browsers: Set<String> = emptySet()
        var lingerSeconds: Map<String, Long> = emptyMap()
        // Null until the first tick, for the same reason lastDeviceBlock is: a service restarting
        // mid-bedtime must not announce a curfew it merely re-derived.
        var lastCutOff: Set<String>? = null
        // When the filter was last dragged back up from under a running window, and whether that
        // outage has already been written down (see below).
        var lastVpnHealAt = 0L
        var healingFilter = false
        // Whether the last pass was failing closed, which no minute on the clock ends (see below).
        var lastFailingClosed = false
        // What shut the whole phone for the unmanaged apps last pass (see shutForUnmanaged), so a
        // closing can be told to be the whole phone shutting (see PlaybackStop).
        var lastShutForAll: es.makensi.android.walcott.rules.BlockReason? = null
        // The last app the loop closed itself, and when (see AppBlockerService.closeIfConnected).
        var lastClosedPkg: String? = null
        var lastClosedAt = 0L
        // Whether the last pass found the rules unreadable (see policyUnreadable), to log the change once.
        var holdingUnreadable = false
        // The first pass runs whatever the screen is doing: a service started with the screen off
        // — after a reboot, by an alarm — must still put the rules in force once, and that first
        // apply is what tells the crash breaker this build starts (see CrashBreaker).
        var firstPass = true

        while (currentCoroutineContext().isActive) {
            // A device that stopped enforcing — left child mode, was released — is handing its
            // apps and settings back at this very moment. The stop that follows that transition
            // is awaited, but a service the system has just restarted (START_STICKY) or a tick
            // that outran the wait must not re-assert into the middle of the handback.
            // Safe mode began under this loop (see CrashBreaker.recordLoopFailure).
            if (es.makensi.android.walcott.debug.CrashBreaker.active) {
                DebugLog.w(TAG, "in safe mode: leaving the enforcement loop")
                stopSelf()
                return
            }
            if (!app.syncManager.identity.value.enforcesLocally) {
                if (!usageBatch.isEmpty) flushUsage()
                DebugLog.w(TAG, "this device no longer enforces: leaving the enforcement loop")
                stopSelf()
                return
            }
            val config = repo.configNow()
            // The rules could not be read (a damaged file, a policy this build cannot decode): the
            // config above is an empty stand-in, and applying it would open every app at any hour.
            // What was suspended stays suspended until the parent's next snapshot puts real rules
            // back (see SettingsStore.decode, which makes that snapshot adopted whatever its version).
            val policyUnreadable = repo.policyUnreadable()
            val idleCfg = repo.idleEarnConfigNow()
            val nowForEarn = LocalDateTime.now()
            val earningNow = idleCfg != null &&
                es.makensi.android.walcott.rules.IdleEarnEngine.isEarningTime(
                    idleCfg, config.calendar.dayTypeOf(nowForEarn), nowForEarn,
                )

            // Screen off: blocked apps stay suspended. With idle-earn off we park with zero
            // wakeups; with it on we wake every few minutes so "putting the phone down" earns
            // (screen off = not using managed apps = idle).
            if (!screenOn.value && !firstPass) {
                // Written down before parking: the loop may sleep for hours from here, and
                // everything else that reads the counters — the parent, the child's home — reads
                // the database, not this loop's memory.
                if (!usageBatch.isEmpty) {
                    flushUsage()
                    lastUsageFlushAt = SystemClock.elapsedRealtime()
                }
                lastForeground = null
                lastVisible = emptySet()
                creditRemainderMs = 0L
                // Read before anything is decided, so a poke that lands while the alarm is being
                // armed still ends the park (see EnforcementWakeAlarm.pokeCount).
                val pokedBefore = EnforcementWakeAlarm.pokeCount.value
                armWakeForAppsDueBack(
                    config, lastAppliedBlocked.orEmpty(), managed, lastFailingClosed,
                    rescueEndsAtMs = app.syncManager.rescueDeadlines.value.first.takeIf { app.syncManager.rescueOpenNow() },
                )
                val parkStart = SystemClock.elapsedRealtime()
                // Parked until the screen comes on, or until something is due back: the alarm at
                // the minute the rules open an app, or a rule, a pause or a grant changing.
                val woken: suspend () -> Unit = {
                    kotlinx.coroutines.flow.merge(
                        screenOn.filter { it }.map { },
                        EnforcementWakeAlarm.pokeCount.filter { it != pokedBefore }.map { },
                    ).first()
                }
                // Only wake periodically to accrue idle when earning is actually possible now
                // (feature on AND inside an earn window); otherwise park with zero wakeups.
                if (idleCfg == null || !earningNow) {
                    woken()
                } else {
                    kotlinx.coroutines.withTimeoutOrNull(IDLE_STEP_MILLIS) { woken() }
                }
                val offSeconds = (SystemClock.elapsedRealtime() - parkStart) / 1000
                if (earningNow && offSeconds > 0) idleAccumSeconds += offSeconds.coerceAtMost(MAX_IDLE_STEP_SECONDS)
                lastTick = SystemClock.elapsedRealtime()
                if (idleCfg != null && idleAccumSeconds > 0 &&
                    SystemClock.elapsedRealtime() - lastEarnFlushAt >= EARN_FLUSH_MILLIS
                ) {
                    app.syncManager.accrueAndConvertIdle(idleAccumSeconds, idleCfg)
                    idleAccumSeconds = 0
                    lastEarnFlushAt = SystemClock.elapsedRealtime()
                }
                // Still off: keep accruing in the next step — unless something is due back, in
                // which case this pass runs with the screen off and hands it back. The pass is an
                // ordinary one; with the foreground forgotten above it credits no time to anyone.
                val poked = EnforcementWakeAlarm.pokeCount.value != pokedBefore
                if (!screenOn.value && !poked) continue
                if (!screenOn.value) DebugLog.i(TAG, "screen off: one pass to give back what the rules allow now")
            }

            val nowClock = SystemClock.elapsedRealtime()
            val deltaMs = nowClock - lastTick
            val deltaSeconds = deltaMs / 1000
            lastTick = nowClock

            // Nobody is using an app with the screen off: the sampler would answer with the last one
            // that was in front, and a pass run for apps due back (see EnforcementWakeAlarm) must
            // not warn about that app's time or count down on it.
            //
            // Nor while the screen is on and nobody can be using an app on it: behind the lock
            // screen (the last app used to be charged for every minute the phone sat on it), or
            // with the display switched off by the proximity sensor during a call — which sends no
            // SCREEN_OFF, so a call held to the ear was screen time for whatever app placed it.
            // Asked of the display rather than of the call: it covers every app that calls (the
            // dialer, WhatsApp, Meet) with no phone-state permission, and the dialer with its
            // screen lit on speaker is a screen somebody is looking at.
            val sample = if (screenOn.value) sampler.sample() else UsageSampler.Sample.NOTHING
            val onScreen = if (screenOn.value && displayOn() && !keyguardLocked()) sample else UsageSampler.Sample.NOTHING
            val foreground = onScreen.primary
            // Fresh clock for rule evaluation: a screen-off park above can span minutes.
            val now = LocalDateTime.now()

            // Read from memory, kept current by observeCounters(), with the seconds credited but
            // not yet written laid on top (see UsageBatch) — so the rules see every second the
            // moment it is credited, exactly as they did when each one was written at once.
            //
            // Re-read straight from the database once a minute anyway. Everything else in this
            // loop fails closed; this is the one place where a subscription that quietly stopped
            // delivering would fail OPEN — frozen counters mean budgets that never run out, which
            // is the failure a child would least mind and most notice. One query a minute against
            // thirty is still the whole saving, and it makes the freeze self-correcting.
            //
            // And at once on the first tick of a new day, which is when what the subscription last
            // pushed is yesterday's (see observeCounters).
            val countersToday = java.time.LocalDate.now().toEpochDay()
            if (nowClock - lastCounterResyncAt > COUNTER_RESYNC_MILLIS || countersToday != countersDay) {
                usageToday = repo.usageNow()
                extraToday = repo.effectiveExtraNow()
                lastCounterResyncAt = nowClock
                countersDay = countersToday
            }
            val usage = usageBatch.overlay(usageToday, java.time.LocalDate.now().toEpochDay())
            val extra = extraToday // manually granted + idle-earned
            if (inventoryDirty || nowClock - managedFetchedAt > INVENTORY_TTL_MILLIS) {
                // Cleared BEFORE the read, not after: an install landing while it runs sets it
                // again and is picked up on the next tick, where clearing afterwards lost it.
                inventoryDirty = false
                managed = repo.managedPackagesNow()
                tracked = repo.trackedPackagesNow()
                // The preinstalled apps this phone is NOT managing, so a withdrawn opt-in gives
                // the app back without depending on this process remembering that it once did.
                reclaimable = repo.inventory.systemLaunchablePackages() - managed
                // Read on the same event as the rest: a browser arrives and leaves by being
                // installed and uninstalled, which is exactly what invalidates this block.
                browsers = repo.inventory.browserPackages()
                managedFetchedAt = nowClock
            }

            // Credit time only on consecutive sightings of the same app, so the slow idle tick
            // can't attribute time actually spent elsewhere — of each app on screen, not only the
            // one in front: a video in picture-in-picture spends its own time while a game is
            // being played under it, and the game its own (see VisibleApps).
            //
            // Against `tracked`, not `managed`: counting is not enforcing. The managed set is
            // non-system apps only, so on a phone whose browser and video app ship as system apps
            // — most of them — the hours that actually went somewhere were the ones the parent
            // could not see. A parent decides to set a limit BECAUSE they saw the time; making
            // the limit a precondition for seeing it had that backwards.
            val credited = onScreen.visible.filterTo(mutableSetOf()) { it in lastVisible && it in tracked }
            val creditedUsage = credited.isNotEmpty() && deltaMs > 0
            // Whole seconds, with what is left over carried into the next tick: truncating every
            // tick lost up to a second each time, a third of a two-second tick. Capped at twice
            // the slow tick, so a pass that ran late is still counted rather than dropped whole
            // (a 16-second pass used to count nothing at all against a 15-second cap), and a loop
            // that stalled for minutes is not taken as minutes of use.
            val creditMs = if (creditedUsage) creditRemainderMs + deltaMs.coerceAtMost(MAX_CREDIT_MILLIS) else 0L
            val creditSeconds = creditMs / 1000
            creditRemainderMs = creditMs % 1000
            // One counter per app, always: every limit is now an app's own, and an app with no
            // limit today may be given one tomorrow — a counter that only started then would
            // hand back a day the child already spent.
            val todayEpoch = java.time.LocalDate.now().toEpochDay()
            if (creditSeconds > 0) {
                credited.forEach { usageBatch.credit(it, todayEpoch, creditSeconds) }
                // The phone was used once, however many apps it showed: the seconds counted more
                // than once come off the day's total (see ScreenTime.OVERLAP).
                if (credited.size > 1) {
                    usageBatch.credit(es.makensi.android.walcott.rules.ScreenTime.OVERLAP, todayEpoch, creditSeconds * (credited.size - 1))
                }
            }
            // Written down once a minute, when the app in front changes, and at midnight.
            if (!usageBatch.isEmpty && nowClock - lastUsageFlushFailedAt > USAGE_FLUSH_MILLIS && (
                    foreground != lastForeground ||
                        nowClock - lastUsageFlushAt > USAGE_FLUSH_MILLIS ||
                        usageBatch.holdsDayBefore(todayEpoch)
                    )
            ) {
                flushUsage()
                lastUsageFlushAt = nowClock
            }
            // Idle-earn: screen on but not on a managed app, inside an earning window.
            if (idleCfg != null && earningNow && !creditedUsage && deltaSeconds in 1..MAX_IDLE_STEP_SECONDS) {
                idleAccumSeconds += deltaSeconds
            }
            // Which app, if any, the child has just come back to after a real gap. Decided
            // here because this is where the foreground transition is known; acted on further
            // down, where the verdict and the fail-closed state are.
            val justOpened: String? = when {
                foreground == null -> null
                foreground != lastForeground -> foreground.takeIf { openingBanner.opened(it, nowClock) }
                else -> null.also { openingBanner.stillOpen(foreground, nowClock) }
            }
            lastForeground = foreground
            lastVisible = onScreen.visible

            // Fail CLOSED when the config needs the usage counter but usage access is revoked:
            // without it budgets never count down, so a child could disable the toggle for
            // unlimited time. Suspending everything managed makes revoking it self-defeating —
            // the apps come back the moment the permission does. A Device Owner can't grant or
            // pin usage access (it's an AppOp, out of setPermissionGrantState's reach), so this
            // is the strongest enforcement available.
            //
            // Cached for a few seconds: it is an AppOps binder round trip, and this loop runs
            // every two seconds while a child is using a limited app. (The accessibility backend
            // was given this same cache in 0.37 on the belief that this loop already had one — it
            // did not.) Staleness costs nothing here: a revocation is still caught within the
            // window, and the periodic re-assert applies the consequence either way.
            if (nowClock - usageAccessCheckedAt > USAGE_ACCESS_TTL_MILLIS) {
                usageAccessCached = UsageAccess.grantedForEnforcement(this)
                usageAccessCheckedAt = nowClock
            }

            // Block counting is a map increment on two hot paths (the DNS loop and this one);
            // this is where it reaches disk. A minute of counts is what a process death costs,
            // which for statistics is cheaper than a write per blocked lookup.
            if (nowClock - lastBlockFlushAt > BLOCK_FLUSH_MILLIS && !es.makensi.android.walcott.data.BlockCounters.isEmpty()) {
                lastBlockFlushAt = nowClock
                lifecycleScope.launch { runCatching { repo.flushBlockCounters() } }
            }
            val usageAccessOk = usageAccessCached
            if (usageAccessOk != lastUsageAccess) {
                if (lastUsageAccess != null) {
                    DebugLog.w(TAG, "usage access changed: granted=$usageAccessOk")
                    // Tell the parent right away instead of waiting for the next re-emit.
                    lifecycleScope.launch { runCatching { app.syncManager.publishHealthUpdate() } }
                }
                lastUsageAccess = usageAccessOk
            }

            // Every rule here is a rule about *when*, so a clock the child moved is as good as
            // no rules at all. ClockGuard measures the drift against the sync server's stamps;
            // beyond its threshold the engine fails closed, exactly like a revoked usage access.
            // Also watched on the phone itself, which is what still works in airplane mode.
            runCatching { app.syncManager.checkLocalClock() }
            val clockTrusted = !app.syncManager.state.value.clockTampered
            if (clockTrusted != lastClockTrusted) {
                if (lastClockTrusted != null) DebugLog.w(TAG, "clock trusted=$clockTrusted")
                lastClockTrusted = clockTrusted
            }
            // The single control decision (fail-closed included) lives in the tested rule engine.
            // A rescue code typed into this phone opens everything for as long as it was worth,
            // and it outranks the fail-closed branches below — the phone that has nothing else
            // left is the case it exists for (see RescueCode).
            val rescued = app.syncManager.rescueOpenNow()
            val blocked = RuleEngine.blockedPackages(
                config, managed, now, usage, extra,
                usageCountingAvailable = usageAccessOk,
                clockTrusted = clockTrusted,
                rescued = rescued,
            )
            // What the rules just did, for the parent's activity wall. Skipped entirely while
            // failing closed: that already has its own alert, and it would otherwise report
            // every managed app as having run out of time at the same instant.
            val failingClosed = !rescued &&
                ((!usageAccessOk && RuleEngine.requiresUsageCounting(config)) ||
                    (!clockTrusted && RuleEngine.requiresTrustedClock(config)))
            lastFailingClosed = failingClosed

            // --- What the suspension cannot reach (see Curfew) ---
            //
            // Bedtime suspends the managed apps, and the managed set is the non-system ones, so
            // the browser that ships with the phone was never in it. The window closes everything
            // the child installed and leaves open the one thing that was already there — plus
            // whatever else holds a WebView. Those keep their icons and lose their DNS.
            //
            // Deliberately NOT extended to the fail-closed state above. That one suspends every
            // managed app too, but it can last for days on a revoked permission, and a browser
            // that resolves nothing for days — with no rule on any screen that would explain it —
            // is a worse failure than the one it would be covering.
            val deviceBlock = RuleEngine.deviceWideBlock(config, now)
            // A spent day's total shuts what cannot be suspended too, like bedtime (see
            // RuleEngine.shutForUnmanaged); the parent's screen promises every app spends one clock.
            // No window while a rescue runs: it opens everything, browsers included.
            val shutForAll = if (rescued) null else RuleEngine.shutForUnmanaged(config, now, usage, extra)
            val curfewWindow = shutForAll != null
            // The same guard the usage counters use: consecutive sightings only, so the slow tick
            // cannot charge one app for time spent in another. `creditedUsage` also carries
            // `in tracked`, which is what keeps the launcher and Walcott itself out of this.
            lingerSeconds = if (credited.isEmpty() || creditSeconds == 0L) {
                es.makensi.android.walcott.rules.Curfew.accrue(lingerSeconds, null, 0, windowOpen = curfewWindow)
            } else {
                credited.fold(lingerSeconds) { acc, pkg ->
                    es.makensi.android.walcott.rules.Curfew.accrue(acc, pkg, creditSeconds, windowOpen = curfewWindow)
                }
            }
            val lingering = es.makensi.android.walcott.rules.Curfew.lingering(lingerSeconds)
            val cutOff = es.makensi.android.walcott.rules.Curfew.cutOff(
                windowOpen = curfewWindow,
                browsers = browsers,
                lingering = lingering,
                // Never the phone and contacts: reaching a person is the one promise that
                // outranks every rule here, and half of reaching them is resolving a name. Nor
                // the messaging app, nor what the running window itself leaves open — the same
                // set Curfew.standing spares, which this list had drifted from: a dictionary a
                // homework window allowed lost its DNS after two minutes of being used.
                spared = es.makensi.android.walcott.rules.Curfew.spared(
                    config,
                    if (curfewWindow) {
                        RuleEngine.unmanagedExemptions(config, now, usage, extra, repo.inventory.navigationPackages())
                    } else {
                        emptySet()
                    },
                ),
            )
            if (cutOff != lastCutOff) {
                es.makensi.android.walcott.net.NetworkCurfew.set(cutOff)
                // Only the lingering ones are news. A browser losing its DNS at bedtime is the
                // rule working as written; an app that kept going for two minutes inside a phone
                // that is supposed to be shut is the thing this watch exists to notice, and the
                // parent is the one who can decide whether it is a limit they want to set.
                val noticed = (cutOff - lastCutOff.orEmpty()).filter { it in lingering && it !in browsers }
                if (noticed.isNotEmpty()) {
                    DebugLog.w(TAG, "still going inside a closed window: ${noticed.joinToString()}")
                    val stampedAt = System.currentTimeMillis()
                    app.syncManager.recordRuleEvents(
                        noticed.sorted().map { pkg ->
                            es.makensi.android.walcott.sync.ChildEvent(
                                id = java.util.UUID.randomUUID().toString(),
                                atMs = stampedAt,
                                kind = es.makensi.android.walcott.sync.ChildEvent.KIND_CURFEW_CUT,
                                pkg = pkg,
                                label = repo.inventory.label(pkg) ?: pkg,
                            )
                        },
                    )
                }
                lastCutOff = cutOff
            }

            // A tunnel can die with nobody asking it to: another VPN app takes it, the system
            // revokes it, the read end returns end-of-stream. Nothing in this service noticed —
            // the collector in observeWebFilter reacts to the REASONS to be up changing, and they
            // have not changed — so the only thing that brought the filter back was the watchdog,
            // on its fifteen-minute period, inside the very hours this curfew exists for. Here it
            // is a couple of minutes instead, and only while the screen is on, which is the only
            // time a filter that is down costs anything.
            //
            // settledDown() rather than tunnelUp: every process start has the tunnel down and the
            // service still on its way up, and re-asserting into that would be a policy call per
            // tick for the first minute and a half of every boot.
            val filterDown = cutOff.isNotEmpty() && es.makensi.android.walcott.net.VpnStatus.settledDown()
            if (!filterDown) {
                healingFilter = false
            } else if (nowClock - lastVpnHealAt > VPN_HEAL_MILLIS) {
                lastVpnHealAt = nowClock
                // Said once per outage rather than once per attempt. On a phone that simply has
                // no VPN consent — not a Device Owner, an enrolment nobody finished — this is a
                // state that lasts, and a line a minute through a bedtime would push everything
                // else out of the log that would explain why.
                if (!healingFilter) {
                    healingFilter = true
                    DebugLog.w(TAG, "the filter is down inside a closed window; bringing it back")
                }
                VpnController.apply(this@EnforcementService, true)
            }

            if (!failingClosed) {
                // On the first tick there is no "before", so nothing is new.
                val newlyBlocked = blocked - (lastAppliedBlocked ?: blocked)
                val budgetOut = newlyBlocked.filter {
                    val verdict = RuleEngine.evaluate(config, it, now, usage, extra)
                    (verdict as? es.makensi.android.walcott.rules.Verdict.Blocked)?.reason ==
                        es.makensi.android.walcott.rules.BlockReason.BUDGET_EXHAUSTED
                }
                val kinds = if (deviceBlockSeen) {
                    RuleEvents.kindsFor(lastDeviceBlock, deviceBlock, budgetOut)
                } else {
                    emptyList()
                }
                lastDeviceBlock = deviceBlock
                deviceBlockSeen = true
                if (kinds.isNotEmpty()) {
                    val stampedAt = System.currentTimeMillis()
                    // The same transitions, counted. A device-wide block is counted under its own
                    // key rather than against every app it closed, for the reason RuleEvents
                    // collapses it in the first place: one thing happened, not forty.
                    kinds.forEach { (kind, pkg) ->
                        es.makensi.android.walcott.data.BlockCounters.recordRuleBlock(
                            when (kind) {
                                es.makensi.android.walcott.sync.ChildEvent.KIND_BEDTIME -> es.makensi.android.walcott.data.BlockKinds.DEVICE_BEDTIME
                                es.makensi.android.walcott.sync.ChildEvent.KIND_SCREEN_FREE ->
                                    es.makensi.android.walcott.data.BlockKinds.DEVICE_SCREEN_FREE
                                else -> pkg
                            },
                        )
                    }
                    app.syncManager.recordRuleEvents(
                        kinds.map { (kind, pkg) ->
                            es.makensi.android.walcott.sync.ChildEvent(
                                id = java.util.UUID.randomUUID().toString(),
                                atMs = stampedAt,
                                kind = kind,
                                pkg = pkg,
                                // Named here, where the app is installed: the parent may never
                                // have heard of the package.
                                label = if (pkg.isEmpty()) "" else repo.inventory.label(pkg) ?: pkg,
                            )
                        },
                    )
                }
            }

            // "12m left", as the app opens rather than as it runs out. The closing warnings
            // below arrive when it is too late to plan around them; this is the moment the
            // number is worth something. Only for an app that has a limit AND time left on it:
            // a blocked one cannot be opened, and an unlimited one has nothing to say.
            // `in managed` for the same reason the closing warnings below check it: screen time
            // is counted for a wider set than this device can block, so an app outside it has a
            // budget that is only ever bookkeeping. Announcing "12m left" over one of them
            // promised a wall that was never going to arrive.
            if (justOpened != null && justOpened in managed && !failingClosed) {
                val left = (RuleEngine.evaluate(config, justOpened, now, usage, extra)
                    as? es.makensi.android.walcott.rules.Verdict.AllowedWithBudget)?.remaining
                // Only once the app is inside the warning horizon. "9h 54m left" is not news,
                // and a banner that fires on every opening regardless is one a child learns to
                // look past — including on the openings where it mattered.
                if (es.makensi.android.walcott.rules.CloseWatch.worthAnnouncingOnOpen(left)) {
                    runCatching {
                        TimeWarningNotifications.notifyOnOpen(
                            this, justOpened, repo.inventory.label(justOpened) ?: justOpened, left!!,
                        )
                    }.onFailure { DebugLog.w(TAG, "opening banner failed", it) }
                }
            }

            // Heads-up before the door closes, and only while the phone is being used: a warning
            // nobody is there to read is just a notification waiting to confuse them later.
            // Skipped while failing closed, where "when does this end" has no honest answer.
            if (!failingClosed && foreground != null && foreground != packageName) {
                val closing = runCatching {
                    if (foreground in managed) {
                        es.makensi.android.walcott.rules.CloseWatch.nextClose(config, foreground, now, usage, extra)
                    } else {
                        // Nothing Walcott limits, so only the rules that close the whole phone apply
                        // — the day's total among them, which now cuts these apps off too.
                        es.makensi.android.walcott.rules.CloseWatch.nextDeviceWideClose(config, now, usage, extra)
                    }
                }.onFailure { DebugLog.w(TAG, "could not work out the next close", it) }.getOrNull()
                warnings.due(closing, System.currentTimeMillis() / 60_000)?.let {
                    // Guarded, like the opening banner above: a heads-up that fails must not stop
                    // the apply below. Unguarded, a warning that threw every tick (a malformed
                    // translation is enough) left the rules unapplied, and five of those in a row
                    // were taken for a broken loop and opened the phone (see CrashBreaker).
                    runCatching {
                        TimeWarningNotifications.notify(
                            this, closing!!,
                            // What is actually left, rounded up — not the threshold that triggered
                            // it. A child who picks the phone up 22 minutes before bedtime crosses
                            // the 30-minute mark on the first look, and "in 30 minutes" would be
                            // a lie the clock disproves.
                            minutes = ((closing.left.seconds + 59) / 60).toInt().coerceAtLeast(1),
                            appLabel = repo.inventory.label(closing.packageName) ?: closing.packageName,
                        )
                    }.onFailure { DebugLog.w(TAG, "closing warning failed", it) }
                }
            }

            // Re-assert on change, plus periodically so external state drift self-heals.
            //
            // The quarantine rides along on both sides of the call: on the managed side so a
            // package without a launcher icon is still reachable by the reconciliation, and on
            // the blocked side because no rule will ever ask for it — an app nobody approved
            // has no policy, only a verdict.
            val quarantined = app.syncManager.quarantined.value
            // Read and cleared before the apply, so an install landing during it is not lost.
            val freshInstall = packageAdded.also { if (it) packageAdded = false }
            if (policyUnreadable != holdingUnreadable) {
                DebugLog.w(TAG, if (policyUnreadable) "the rules cannot be read: holding every app as it is" else "the rules are back")
                holdingUnreadable = policyUnreadable
            }
            if (!policyUnreadable && (blocked != lastAppliedBlocked || managed != lastAppliedManaged ||
                quarantined != lastAppliedQuarantine || nowClock - lastApplyAt > REASSERT_MILLIS ||
                freshInstall)
            ) {
                // An app that LEAVES the managed set while suspended would stay suspended for
                // ever: the reconciliation only ever looks at what is managed now, and nothing
                // else on the device unsuspends anything. It is a narrow case — an update that
                // drops an app's launcher activity, a package the system stops listing — but its
                // failure mode is an app blocked with no rule to explain it and no way back.
                val leftManaged = (lastAppliedManaged.orEmpty() + lastAppliedQuarantine.orEmpty()) -
                    managed - quarantined
                if (leftManaged.isNotEmpty()) {
                    DebugLog.i(TAG, "no longer managed, giving back: ${leftManaged.joinToString()}")
                    enforcer.release(leftManaged.toList())
                }
                // And a full sweep after an install: the enforcer remembers what it left each app
                // as, and a new copy of an app it suspended is not suspended (see packageAdded).
                val fullSweep = nowClock - lastFullSweepAt > FULL_SWEEP_MILLIS || freshInstall
                // What closes now without being on screen: an app still playing in the background
                // — music, a video's sound — whose suspension does not stop it by itself.
                val shutBehind = lastAppliedBlocked?.let { blocked - it - onScreen.visible }.orEmpty()
                enforcer.apply(managed + quarantined, blocked + quarantined, giveBack = reclaimable, fullSweep = fullSweep)
                if (shutBehind.isNotEmpty() && !failingClosed) {
                    // What the closing leaves open, for the blunt fallback: the window's own
                    // exceptions or the never-limit apps, and whatever the parent marked always
                    // available (the essentials minus what the phone itself runs on).
                    val leftOpen = RuleEngine.unmanagedExemptions(config, now, usage, extra, repo.inventory.navigationPackages()) +
                        (config.essentialPackages - packageName - repo.inventory.alwaysReachablePackages() -
                            repo.inventory.infrastructurePackages())
                    val phoneWide = shutForAll != null && lastShutForAll == null
                    if (PlaybackStop.pauseClosed(this@EnforcementService, shutBehind, phoneWide, leftOpen)) {
                        DebugLog.i(TAG, "paused the media playing as ${shutBehind.joinToString()} closed")
                    }
                }
                es.makensi.android.walcott.debug.CrashBreaker.markEnforced()
                firstPass = false
                if (fullSweep) lastFullSweepAt = nowClock
                lastAppliedBlocked = blocked
                lastAppliedManaged = managed
                lastAppliedQuarantine = quarantined
                lastApplyAt = nowClock
            }
            lastShutForAll = shutForAll
            // Without Device Owner nothing above suspended anything: the accessibility blocker is
            // the enforcement, and it only judges an app as its window opens. An app already in
            // front when it became blocked is closed from here, on the tick that blocked it.
            if (foreground != null && foreground != packageName && foreground in blocked + quarantined &&
                !enforcer.isDeviceOwner() &&
                (foreground != lastClosedPkg || nowClock - lastClosedAt > CLOSE_AGAIN_MILLIS) &&
                AppBlockerService.closeIfConnected(foreground)
            ) {
                DebugLog.i(TAG, "closed $foreground, open when it was blocked (no Device Owner)")
                lastClosedPkg = foreground
                lastClosedAt = nowClock
            }
            // The decision for this moment is on the phone: whoever woke it for this can let it sleep.
            EnforcementWakeAlarm.passDone()
            // Seen running (see AliveMark): what the downtime check measures from.
            es.makensi.android.walcott.setup.AliveMark.touch()

            // Flush accrued idle into earned time about once a minute (batched to spare DataStore).
            if (idleCfg != null && idleAccumSeconds > 0 &&
                nowClock - lastEarnFlushAt >= EARN_FLUSH_MILLIS
            ) {
                app.syncManager.accrueAndConvertIdle(idleAccumSeconds, idleCfg)
                idleAccumSeconds = 0
                lastEarnFlushAt = nowClock
            }

            // The permanent notification, kept honest. Everything it needs was computed above,
            // so this costs a string comparison per tick — and it is re-posted only when what it
            // SAYS changes, which for a countdown printed in minutes is once a minute.
            runCatching {
                val status = StatusLine.of(
                    config, foreground, managed, now, usage, extra,
                    failClosed = failingClosed,
                    rescuedUntil = if (rescued) {
                        java.time.Instant.ofEpochMilli(app.syncManager.rescueDeadlines.value.first)
                            .atZone(java.time.ZoneId.systemDefault()).toLocalTime()
                    } else {
                        null
                    },
                )
                updateStatusNotification(status) { repo.inventory.label(it) }
            }.onFailure { DebugLog.w(TAG, "status notification failed", it) }

            // Tight cadence only while a managed app is actually in use (budget countdown
            // needs it); blocked apps are already suspended, so idling can tick slowly. With a
            // day's total, any counted app is spending it, and its last minute has to be caught
            // as closely as an app's own.
            val countingDown = onScreen.visible.any { it in managed } ||
                (config.dailyScreenBudget.isNotEmpty() && onScreen.visible.any { it in tracked })
            delay(if (countingDown) TICK_ACTIVE_MILLIS else TICK_IDLE_MILLIS)
        }
    }

    /**
     * Arms the alarm for the next minute anything in [blocked] is due back, or anything else in
     * [managed] is due to close — whichever comes first (see [EnforcementWakeAlarm]) — or cancels
     * it when neither is.
     *
     * Closing too, not only opening: an app playing music or a voice chat in a pocket is being
     * used, and bedtime has to reach it at bedtime (see CloseWatch.nextClosing).
     *
     * Not while failing closed: a revoked permission or a moved clock ends when it is put right,
     * not at a minute on the clock, and the rules alone would answer "the next minute" for ever —
     * a wake-up a minute all night for a pass that changes nothing. Walked off the main thread:
     * a long bedtime with many apps is tens of thousands of rule evaluations.
     */
    private suspend fun armWakeForAppsDueBack(
        config: es.makensi.android.walcott.rules.FamilyConfig,
        blocked: Set<String>,
        managed: Set<String>,
        failingClosed: Boolean,
        /**
         * When a rescue code running now runs out (wall clock), or null. While it runs nothing
         * closes, whatever the rules would say — walking them would find "the next minute" for
         * the whole hour — so the one moment worth waking for is its end.
         */
        rescueEndsAtMs: Long? = null,
    ) {
        if (rescueEndsAtMs != null) {
            EnforcementWakeAlarm.arm(this, rescueEndsAtMs)
            return
        }
        val due = if (failingClosed) {
            null
        } else {
            runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val now = LocalDateTime.now()
                    val opening = es.makensi.android.walcott.rules.CloseWatch.nextOpening(config, blocked, now, usageToday, extraToday)
                    val closing = es.makensi.android.walcott.rules.CloseWatch.nextClosing(config, managed - blocked, now, usageToday, extraToday)
                    listOfNotNull(opening, closing).minOrNull()
                }
            }.onFailure { DebugLog.w(TAG, "could not work out when apps are due back or due to close", it) }.getOrNull()
        }
        EnforcementWakeAlarm.arm(
            this,
            due?.atZone(java.time.ZoneId.systemDefault())?.toInstant()?.toEpochMilli(),
        )
    }

    /**
     * Whether any screen of the phone is actually lit. Not the same as [screenOn]: the proximity
     * sensor darkens the main one during a call without any SCREEN_OFF broadcast. ANY screen,
     * because a foldable runs apps on its cover screen with the main one off (Z Flip); a private
     * virtual display (a recording, a cast) is nobody looking. True when the platform will not
     * say, which is how the loop behaved before it asked.
     */
    private fun displayOn(): Boolean = runCatching {
        val displays = getSystemService(android.hardware.display.DisplayManager::class.java)?.displays
        if (displays.isNullOrEmpty()) return@runCatching true
        displays.any { display ->
            display.flags and android.view.Display.FLAG_PRIVATE == 0 &&
                (display.state == android.view.Display.STATE_ON || display.state == android.view.Display.STATE_VR)
        }
    }.getOrDefault(true)

    /** Whether the lock screen is up — nobody is using an app behind it. False when unknown. */
    private fun keyguardLocked(): Boolean = runCatching {
        getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true
    }.getOrDefault(false)

    /** What the ongoing notification currently says, so it is only re-posted when that changes. */
    @Volatile private var statusText: String? = null

    /** The enforcement loop of this instance, so stopping can wait for it (see onDestroy). */
    private var loopJob: kotlinx.coroutines.Job? = null

    /**
     * Re-posts the ongoing notification when [status] reads differently from what is on screen.
     *
     * Same id, same channel, same builder as [startForegroundCompat]: this is the service's own
     * notification being edited, not a second one. IMPORTANCE_MIN means an edit is silent and
     * does not re-surface the row.
     */
    private fun updateStatusNotification(status: PhoneStatus, appLabel: (String) -> String?) {
        val text = statusTextOf(status, appLabel)
        postStatus(text, onlyIfChanged = true)
    }

    /**
     * The one place the ongoing notification's line is written. The loop runs off the main thread
     * and the lost-mode and close-tracking banners on it, so the check and the post are taken
     * together, or one could post over the other with a line that was already out of date.
     */
    private fun postStatus(text: String, onlyIfChanged: Boolean = false) = synchronized(statusLock) {
        if (onlyIfChanged && text == statusText) return@synchronized
        statusText = text
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildStatusNotification(text))
        }
    }

    private val statusLock = Any()

    /**
     * Whether a close-tracking session is running, which the ongoing notification says outright.
     *
     * Deliberately not hidden. Android shows its own location indicator regardless, and a mode
     * that reports where this phone is every minute for hours is a different thing from a
     * half-hourly check-in — a family app that quietly blurred the two would be teaching the
     * wrong lesson about what supervision is.
     */
    @Volatile private var liveTrackingActive = false

    @Volatile private var lostModeActive = false

    /**
     * Lost mode on the child's own notification: the one line a finder who pulls the shade down
     * reads, beside the one on the lock screen (see LostMode). Followed from the sync state so a
     * restart shows it without waiting for anything to happen.
     */
    private fun observeLostMode() {
        val app = application as WalcottApplication
        lifecycleScope.launch {
            app.syncManager.lostMode.collect { lost ->
                lostModeActive = lost
                val text = when {
                    lost -> getString(R.string.status_lost_mode)
                    liveTrackingActive -> getString(R.string.status_live_tracking)
                    else -> getString(R.string.service_notif_text)
                }
                postStatus(text)
            }
        }
    }

    /** Puts the close-tracking sentence on the ongoing notification, or takes it back off. */
    private fun setLiveTrackingBanner(active: Boolean) {
        liveTrackingActive = active
        val text = when {
            lostModeActive -> getString(R.string.status_lost_mode)
            active -> getString(R.string.status_live_tracking)
            else -> getString(R.string.service_notif_text)
        }
        postStatus(text)
    }

    /**
     * Tells the parent the moment this phone starts and stops ringing.
     *
     * Published rather than left to the next heartbeat, because the whole window is at most two
     * minutes: a "stop" button that turned up after the noise had ended, or not at all, would be
     * the parent looking for the phone anyway. The stop half matters just as much — a ring that
     * ended on its own must take the button with it.
     */
    private fun observeRinging() {
        val app = application as WalcottApplication
        lifecycleScope.launch {
            Ringer.ringingUntilMs
                .map { it > 0L }
                .distinctUntilChanged()
                // Skips the state it starts in: a service starting up is not news about a ring.
                .drop(1)
                .collect { runCatching { app.syncManager.publishRingingChange() } }
        }
    }

    /** The sentence for [status], in the phone's own language. */
    private fun statusTextOf(status: PhoneStatus, appLabel: (String) -> String?): String = when {
        // A lost phone says so before anything else, to whoever is holding it.
        lostModeActive -> getString(R.string.status_lost_mode)
        // Outranks everything else: for as long as it is running it is the most surprising
        // thing this phone is doing, and the one its user is most entitled to be told about.
        liveTrackingActive -> getString(R.string.status_live_tracking)
        else -> plainStatusTextOf(status, appLabel)
    }

    private fun plainStatusTextOf(status: PhoneStatus, appLabel: (String) -> String?): String = when (status) {
        is PhoneStatus.Paused -> getString(R.string.status_paused, status.until.hhmm())
        is PhoneStatus.Bedtime -> getString(R.string.status_bedtime, status.until.hhmm())
        is PhoneStatus.ScreenFree -> getString(R.string.status_screen_free, status.until.hhmm())
        is PhoneStatus.AppRemaining -> getString(
            R.string.status_app_left,
            appLabel(status.packageName) ?: status.packageName,
            status.left.humanize(),
        )
        is PhoneStatus.ScreenRemaining -> getString(R.string.status_screen_left, status.left.humanize())
        PhoneStatus.ScreenSpent -> getString(R.string.status_screen_spent)
        is PhoneStatus.Rescued -> getString(R.string.status_rescued, status.until.hhmm())
        PhoneStatus.FailClosed -> getString(R.string.status_fail_closed)
        PhoneStatus.Quiet -> getString(R.string.service_notif_text)
    }

    private fun buildStatusNotification(text: String): Notification {
        val tapIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, STATUS_CHANNEL_ID)
            .setContentTitle(getString(R.string.service_notif_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_shield)
            .setOngoing(true)
            .setContentIntent(tapIntent)
            .build()
    }

    private fun startForegroundCompat() {
        // IMPORTANCE_MIN: the mandatory FGS notification stays out of the status bar and sits
        // collapsed in the silent section, rather than a permanent row at the top of the child's
        // phone — which matters more now that it carries a line that changes (see StatusLine).
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.deleteNotificationChannel("walcott_enforcement")
            nm.createNotificationChannel(
                NotificationChannel(
                    STATUS_CHANNEL_ID,
                    getString(R.string.service_channel_name),
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = getString(R.string.service_channel_desc)
                },
            )
        }
        // Whatever the loop last said, so a service restarted mid-evening does not flash the
        // generic line before its first tick.
        val notification: Notification =
            buildStatusNotification(statusText ?: getString(R.string.service_notif_text))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Claim the location type only when the permission is held. Degrade to special-use
            // if the richer type is refused, so enforcement never dies at startup.
            val special = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            val wantsLocation = LocationPolicy.hasFineLocation(this)
            val withLocation =
                if (wantsLocation) special or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else special
            // Tried richest first, and every refusal is said out loud: the old shape swallowed
            // a refusal of the plain special-use type, and a service that never entered the
            // foreground is killed by the system a few seconds later with nothing in the log —
            // then restarted into the same silence, START_STICKY, for ever.
            val candidates = if (withLocation != special) listOf(withLocation, special) else listOf(special)
            val claimed = candidates.firstOrNull { type ->
                runCatching { startForeground(NOTIF_ID, notification, type) }
                    .onFailure { DebugLog.w(TAG, "startForeground refused for type $type", it) }
                    .isSuccess
            }
            if (claimed == null) {
                DebugLog.e(TAG, "could not enter the foreground at all; stopping rather than being killed")
                locationTypeHeld = false
                stopSelf()
                return
            }
            locationTypeHeld = claimed != special
        } else {
            startForeground(NOTIF_ID, notification)
            // Android 11-13 grant while-in-use location to a foreground service only when it is
            // started with the app in front, or by a device owner (exempt). Started from the
            // background — boot, an alarm, the watchdog — on a phone without Device Owner, the
            // manifest's type is there and location is not; counted as held, nothing ever claimed
            // it again and the child never reported a position. Unproven, the recheck claims it
            // again — and the one that runs when the app is opened (MainActivity) succeeds.
            locationTypeHeld = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                Enforcer(this).isDeviceOwner() || appInFront()
        }
    }

    /** Whether one of this app's screens is in front right now (process importance FOREGROUND). */
    private fun appInFront(): Boolean = runCatching {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(false)

    /**
     * Whether this service actually holds the `location` foreground-service type.
     *
     * It is the whole basis of the child's background location access — the background permission
     * is deliberately denied (see [LocationPolicy]) — and the claim can fail: at start-up the
     * permission grant may not have landed yet, and the degrade to plain special-use was
     * permanent. A service that lost that race then ran for its entire life unable to get a fix,
     * silently, and the parent's only symptom was a child that never reported a position.
     */
    @Volatile private var locationTypeHeld = false

    /** Re-runs the claim when the permission is there and the type isn't. Cheap and idempotent. */
    private fun claimLocationType() {
        if (locationTypeHeld || !LocationPolicy.hasFineLocation(this)) return
        DebugLog.w(LOC_TAG, "re-claiming the location foreground-service type")
        runCatching { startForegroundCompat() }
            .onFailure { DebugLog.e(LOC_TAG, "could not re-claim the location FGS type", it) }
    }

    companion object {
        private const val NOTIF_ID = 1

        /**
         * Its own channel id because channel importance is immutable once created: the original
         * LOW channel is deleted at start-up so installs that upgrade actually quiet down.
         */
        private const val STATUS_CHANNEL_ID = "walcott_enforcement_quiet"

        /** How often at most the filter is dragged back up from under a running window. */
        private const val VPN_HEAL_MILLIS = 60_000L

        private const val TICK_ACTIVE_MILLIS = 2000L
        /** How long credited screen time may sit in memory before it is written (see UsageBatch). */
        private const val USAGE_FLUSH_MILLIS = 60_000L
        /**
         * How often the suspension reconciliation asks the system about EVERY app rather than only
         * the ones whose state should have changed (see Enforcer.apply). The periodic re-assert
         * exists to catch state moved behind this app's back; five minutes is how long such a
         * change can now stand, against thirty seconds before and a hundred binder calls each time.
         */
        private const val FULL_SWEEP_MILLIS = 5 * 60_000L
        private const val TICK_IDLE_MILLIS = 15_000L
        /** The most one tick may credit (see creditSeconds in runLoop): twice the slow tick. */
        private const val MAX_CREDIT_MILLIS = 2 * TICK_IDLE_MILLIS
        private const val UPDATE_CHECK_MILLIS = 6 * 60 * 60 * 1000L
        /** Managed-set cache TTL; the package receiver invalidates it instantly anyway. */
        private const val INVENTORY_TTL_MILLIS = 60_000L
        /** Periodic full re-assert of suspension state, catching any external drift. */
        private const val REASSERT_MILLIS = 30_000L

        /**
         * How soon the loop sends the same app home again: the usage sample can still name it a tick
         * after it has gone, and a second press of Home on the launcher is a phone fighting its child.
         */
        private const val CLOSE_AGAIN_MILLIS = 5_000L

        /** How long the cached usage-access answer is trusted (an AppOps binder call). */
        private const val USAGE_ACCESS_TTL_MILLIS = 10_000L
        private const val BLOCK_FLUSH_MILLIS = 60_000L

        /** Safety net against a counter subscription that stops delivering (see the loop). */
        private const val COUNTER_RESYNC_MILLIS = 60_000L
        // Idle-earn cadence, kept coarse so screen-off earning costs few wakeups/writes: the
        // child wakes ~every 5 min while the screen is off to accrue idle, and batched idle is
        // flushed into earned time on the same period. Earned time needs no finer precision.
        private const val EARN_FLUSH_MILLIS = 5 * 60_000L
        private const val IDLE_STEP_MILLIS = 5 * 60_000L
        /** Cap on idle credited per accrual, so a long screen-off park can't dump hours at once. */
        private const val MAX_IDLE_STEP_SECONDS = 360L
        /**
         * How soon after start-up (or an interval change) the first fix is taken, rather than
         * waiting out a whole period on a phone that has just come back.
         */
        private const val FIRST_FIX_DELAY_MILLIS = 30_000L

        /** Slack on the live-tracking wakelock, for the fix still in flight at the deadline. */
        private const val LIVE_WAKELOCK_SLACK_MILLIS = 2 * 60_000L

        /**
         * How stale a fix may be during close tracking. Short: the parent is watching this move,
         * so somebody else's minute-old fix is worth taking and nothing older is.
         */
        private const val LIVE_CACHE_MAX_AGE_MILLIS = 20_000L

        /** How long a shutdown in progress is held open for the last word to go out. */
        private const val SHUTDOWN_WORD_BUDGET_MILLIS = 3_000L
        /** Screen-off checkpoint publish, skipped if anything published this recently. */
        private const val SCREEN_OFF_PUBLISH_MIN_MS = es.makensi.android.walcott.sync.SyncManager.ROUTINE_PUBLISH_MIN_MS

        /** Publish throttle for package add/remove — prompt, but one message a minute at most. */
        private const val PACKAGE_PUBLISH_MIN_MS = 60_000L
        private const val LOC_TAG = "WalcottLocation"
        private const val TAG = "WalcottEnforce"

        /** Asks a running service to re-check what it holds (see [ACTION_RECHECK]). */
        private const val ACTION_RECHECK = "es.makensi.android.walcott.RECHECK"

        /**
         * Whether the service is up: true once onCreate has launched its loops, false again from
         * onDestroy. What a release waits on, because stopService returns before either happens.
         */
        val running = MutableStateFlow(false)

        /** Instances whose loop has started and not yet finished (see onDestroy). */
        private val liveLoops = java.util.concurrent.atomic.AtomicInteger(0)

        fun start(context: Context, recheck: Boolean = false) {
            // Eight callers, not all of them gated on the device's identity (a remote "re-apply
            // policy", a locate request, the location alarm). One check here covers them all: a
            // release in progress must not have the loop it just stopped brought back under it.
            if (PanicRelease.inProgress) {
                DebugLog.w(TAG, "a release is in progress: not starting enforcement")
                return
            }
            // Safe mode (see CrashBreaker): this service is the likeliest thing to be dying, and
            // the phone has been opened precisely so that it does not have to run.
            if (es.makensi.android.walcott.debug.CrashBreaker.active) {
                DebugLog.w(TAG, "in safe mode: not starting enforcement")
                return
            }
            val intent = Intent(context, EnforcementService::class.java)
                .apply { if (recheck) action = ACTION_RECHECK }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, EnforcementService::class.java))
        }

        /**
         * Stops the service and waits for it to be DEAD rather than merely told to stop.
         *
         * `stopService` returns at once, and a tick already in flight keeps writing Device Owner
         * state until the loop's scope is cancelled. Anything that is about to take that state
         * off — the emergency release, a device leaving child mode — has to wait here first, or
         * a re-assert lands in the middle of the handback and outlives it (see PanicRelease).
         */
        suspend fun stopAndAwait(context: Context) {
            stop(context)
            val stopped = withTimeoutOrNull(STOP_TIMEOUT_MS) { running.first { !it } } != null
            if (!stopped) DebugLog.w(TAG, "the enforcement service did not confirm stopping; going on")
        }

        /** How long [stopAndAwait] waits for the service to confirm it has died. */
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}
