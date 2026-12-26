package es.makensi.android.walcott

import android.app.Application
import es.makensi.android.walcott.data.AppInventory
import es.makensi.android.walcott.data.ThemeStore
import es.makensi.android.walcott.data.WalcottDatabase
import es.makensi.android.walcott.data.WalcottRepository
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.enforcement.EnforcementService
import es.makensi.android.walcott.enforcement.WatchdogWorker
import es.makensi.android.walcott.net.VpnController
import es.makensi.android.walcott.sync.IdentityStore
import es.makensi.android.walcott.sync.ParentPollWorker
import es.makensi.android.walcott.sync.Role
import es.makensi.android.walcott.sync.StaleChildWorker
import es.makensi.android.walcott.sync.SyncManager
import es.makensi.android.walcott.sync.SyncStore
import es.makensi.android.walcott.update.UpdateWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Process-wide dependency container (manual DI — no frameworks). */
class WalcottApplication : Application(), androidx.work.Configuration.Provider {

    /** The families this device holds, all of them live (see [FamilyHub]). */
    lateinit var hub: FamilyHub
        private set

    /**
     * This device's OWN family — the one it enforces, is gated by, and boots into. Everything
     * device-local (enforcement, watchdog, heartbeat, updates, the panic release) goes through
     * these, and they never move: a device only ever enforces for one family, however many a
     * parent phone happens to manage. The parent UI works on [FamilyHub.active] instead.
     */
    val repository: WalcottRepository get() = hub.own.repository
    val syncManager: SyncManager get() = hub.own.syncManager
    val identityStore: IdentityStore get() = hub.own.identityStore

    /** Exposed for the debug-only test seeder; the app itself goes through [syncManager]. */
    val syncStore: SyncStore get() = hub.own.syncStore

    /** Device-local light/dark preference (see [ThemeStore]). */
    lateinit var themeStore: ThemeStore
        private set

    // With a handler: a coroutine on this scope that throws used to be an uncaught exception, which
    // is a process crash — on the child, the enforcement loop and every suspension going with it.
    private val appScope = CoroutineScope(
        SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
            DebugLog.e(TAG, "a background task on the app scope failed", error)
        },
    )

    /**
     * WorkManager, initialised on demand with a handler for its own start-up failure.
     *
     * Its start-up check opens its database on every process start and, after retrying, throws
     * when it cannot — a full or corrupted phone — unless a handler is set. Without one that throw
     * killed the process each time it started; two crashes inside a minute and Android stops
     * delivering this app its alarms and boot broadcast, which on a child's phone leaves whatever
     * was suspended suspended. The watchdog and the updater are WorkManager jobs, so losing them is
     * a real cost — but it is a cost, and the crash loop was the phone. (The default initializer
     * is removed in the manifest; with it in place this configuration would never be asked for.)
     */
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder()
            .setInitializationExceptionHandler { error ->
                DebugLog.e(TAG, "WorkManager could not start; its jobs will not run this time", error)
            }
            .build()

    /**
     * Memory nobody is looking at, given back. A child's process lives for weeks behind a
     * foreground service; once its screens are gone the decoded app icons are the only sizeable
     * thing it keeps that it does not need (see trimAppIconCache).
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            es.makensi.android.walcott.ui.components.trimAppIconCache()
        }
    }

    override fun onCreate() {
        super.onCreate()
        DebugLog.init(this)
        es.makensi.android.walcott.debug.CrashCounter.init(this)
        // Before the enforcement loop can write it again (see AliveMark).
        es.makensi.android.walcott.setup.AliveMark.init(this)
        es.makensi.android.walcott.sync.PublishLedger.init(this)
        es.makensi.android.walcott.sync.RelayHealthBook.init(this)
        installCrashLogger()
        // Before anything that could be what is crashing (see CrashBreaker): a build that dies at
        // start-up on a child's phone must not be able to leave it frozen in its rules.
        es.makensi.android.walcott.debug.CrashBreaker.onProcessStart(this)
        // Debug builds only: the harness's crash-loop drill (see CrashBreaker.crashDrill).
        if (BuildConfig.DEBUG) es.makensi.android.walcott.debug.CrashBreaker.crashDrill(this)
        // A process that lives this long proves the starts before it were not a loop. delay()
        // stops in deep sleep, which only makes it later — never wrong.
        appScope.launch {
            kotlinx.coroutines.delay(es.makensi.android.walcott.debug.CrashBreakerRules.SURVIVED_MS)
            es.makensi.android.walcott.debug.CrashBreaker.markSurvived()
        }
        if (!es.makensi.android.walcott.debug.CrashBreaker.startsUnsafely) {
            startUp()
            return
        }
        // Starts keep dying (see CrashBreaker.startsUnsafely). What is dying may be anything
        // below, and everything that reaches the updater normally goes through it — so a build
        // that crashed here could never be replaced from the parent's phone. The rest is guarded,
        // a throw from it still counts as an early crash (the breaker must still be able to trip),
        // and an update check that needs none of it runs regardless.
        runCatching { startUp() }.onFailure { error ->
            startedUp = false
            runCatching { DebugLog.crash(TAG, "start-up failed again; carrying on far enough to update", error) }
            es.makensi.android.walcott.debug.CrashBreaker.recordCrash()
        }
        // As a WorkManager job, like every other check: the job is what keeps a process with no
        // foreground service (safe mode stops enforcement) alive through the download. A coroutine
        // here only when WorkManager itself cannot take it.
        val queued = runCatching { UpdateWorker.rescueNow(this) }
            .onFailure { DebugLog.e(TAG, "could not queue the rescue update check", it) }
            .isSuccess
        if (!queued) {
            appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { es.makensi.android.walcott.update.Updater(this@WalcottApplication).checkAndUpdate(rescue = true) }
                    .onFailure { DebugLog.e(TAG, "the rescue update check failed", it) }
            }
        }
    }

    /**
     * False when this process's start-up threw (only ever caught when starts keep dying, see
     * [onCreate]): the family's stores may not exist, and whatever reads them must stand aside.
     */
    @Volatile
    var startedUp: Boolean = true
        private set

    /** Everything start-up does once the crash breaker has had its say (see [onCreate]). */
    private fun startUp() {
        themeStore = ThemeStore(this)
        es.makensi.android.walcott.ui.format.DurationUnits.load(this)
        es.makensi.android.walcott.ui.format.ClockFormat.init(this)
        // The database is opened — and, if it cannot be, thrown away and rebuilt — off the main
        // thread, now, before anything asks for it. `get` is idempotent and serialized, so a
        // reader that arrives first simply does the open itself; what this buys is that the
        // ordinary cold start no longer blocks its first frame on a disk open or a migration.
        appScope.launch(kotlinx.coroutines.Dispatchers.IO) { WalcottDatabase.get(this@WalcottApplication) }
        hub = FamilyHub(
            context = this,
            dbProvider = { WalcottDatabase.get(this) },
            inventory = AppInventory(this),
            scope = appScope,
        )
        // Brings this device's own family online immediately (the child path depends on it) and
        // every other family the parent holds as soon as the registry has been read.
        hub.own
        hub.start()
        observeModeTransitions()
        observeForeground()

        // One-time seeding on the parent (children receive it via sync).
        appScope.launch {
            if (identityStore.current().role == Role.PARENT) {
                // Before the seeding, which edits the rules (see SyncManager.recoverUnreadablePolicy).
                hub.allNow().forEach { family ->
                    runCatching { family.syncManager.recoverUnreadablePolicy() }
                        .onFailure { DebugLog.e("WalcottApp", "could not recover the family's rules", it) }
                }
                repository.seedHardeningIfNeeded()
                // Every family this phone runs, not only its own: an adult who inherits a bedtime
                // is the same mistake whichever family they were added to.
                hub.allNow().forEach { family ->
                    runCatching { family.repository.separateAdultRulesIfNeeded() }
                        .onFailure { DebugLog.w("WalcottApp", "could not take adults off the family's rules", it) }
                }
            }
        }

        // Keep the app up to date: a periodic check plus one now (covers app launch).
        UpdateWorker.schedule(this)
        UpdateWorker.runNow(this)

        // Parent-side watchdog for children that stop checking in (no-op on other modes).
        StaleChildWorker.schedule(this)

        // Parent-side nudge when the family backup is missing or stale (no-op elsewhere).
        es.makensi.android.walcott.sync.BackupReminderWorker.schedule(this)

        // Parent-side nightly copy into shared storage, so an uninstall isn't the end of the
        // family (no-op elsewhere, and until the PIN has been seen once).
        es.makensi.android.walcott.sync.LocalBackupWorker.schedule(this)

        // Parent-side catch-up poll so requests/alerts arrive while the app is closed.
        ParentPollWorker.schedule(this)

        // Child-side watchdog: keep enforcement alive and re-assert Device Owner policies.
        WatchdogWorker.schedule(this)

        // Child-side ~30-min check-in that Doze can't defer for hours (see HeartbeatAlarm), and
        // the parent's mirror image of it: the catch-up poll that fetches a child's request or an
        // emergency-release notice while the app is closed had only WorkManager behind it, which
        // Doze defers for exactly as long as the parent's phone is resting.
        appScope.launch {
            val id = identityStore.current()
            if (id.enforcesLocally) {
                es.makensi.android.walcott.sync.HeartbeatAlarm.schedule(this@WalcottApplication)
                es.makensi.android.walcott.enforcement.AppUpdateWindowAlarm.sync(this@WalcottApplication)
                // Was the phone used while this app was not running? (see setup.Downtime)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { es.makensi.android.walcott.setup.DowntimeCheck.atProcessStart(this@WalcottApplication) }
                        .onFailure { DebugLog.w(TAG, "the downtime check failed", it) }
                }
            }
            if (id.effectiveMode == es.makensi.android.walcott.sync.DeviceMode.PARENT) {
                es.makensi.android.walcott.sync.ParentCheckAlarm.schedule(this@WalcottApplication)
            }
        }

        // A release that stopped halfway leaves a device nobody manages but that is still owned
        // by this app — or still paired to a family that let it go — and no screen offering to
        // retry (see PanicRelease.finishIfInterrupted).
        appScope.launch {
            runCatching { es.makensi.android.walcott.enforcement.PanicRelease.finishIfInterrupted(this@WalcottApplication) }
                .onFailure { DebugLog.e(TAG, "finishing the interrupted release failed", it) }
        }

        // The share-a-backup flow parks the encrypted file in cache (see FamilyBackupCard);
        // deleting it right after sharing would race the receiving app's read, so it is
        // pruned here instead — the next process start, once any share has long finished.
        appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { java.io.File(cacheDir, "backups").deleteRecursively() }
        }
    }

    /**
     * Tells every family's channel whether anyone is looking at the app, which decides how
     * attentive its keepalive should be (see [es.makensi.android.walcott.sync.SyncManager.setInteractive]).
     *
     * Counted from activity callbacks rather than through `lifecycle-process`: this app has one
     * activity, so started-minus-stopped is exact, and it is not worth a dependency. Every family
     * is told, not just this device's own — a parent watching one household's screen is equally
     * waiting on messages from the others, whose alerts land in the same notification shade.
     */
    private fun observeForeground() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0

            // From the moment an activity starts being created until it is destroyed: a crash
            // anywhere in a screen's life — its onCreate included, which runs before it is
            // "started", and which is where an exported screen reads what it was sent — is
            // something the person holding the phone can reach, and must never count towards
            // opening it (see CrashBreaker).
            private var alive = 0

            override fun onActivityPreCreated(activity: android.app.Activity, bundle: android.os.Bundle?) {
                alive++
                es.makensi.android.walcott.debug.CrashBreaker.screenShown = true
            }

            override fun onActivityStarted(activity: android.app.Activity) {
                es.makensi.android.walcott.update.Updater.onScreen = true
                if (started++ == 0) setInteractive(true)
            }

            override fun onActivityStopped(activity: android.app.Activity) {
                if (--started <= 0) {
                    started = 0
                    es.makensi.android.walcott.update.Updater.onScreen = false
                    if (es.makensi.android.walcott.update.Updater.heldForScreen) {
                        UpdateWorker.runAfterLeaving(this@WalcottApplication)
                    }
                    setInteractive(false)
                }
            }

            override fun onActivityCreated(activity: android.app.Activity, bundle: android.os.Bundle?) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, bundle: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) {
                alive = (alive - 1).coerceAtLeast(0)
                es.makensi.android.walcott.debug.CrashBreaker.screenShown = alive > 0
            }
        })
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // The unit suffixes follow the language; nothing else here is cached per locale.
        es.makensi.android.walcott.ui.format.DurationUnits.load(this)
    }

    private fun setInteractive(interactive: Boolean) {
        appScope.launch {
            hub.allNow().forEach { family ->
                runCatching { family.syncManager.setInteractive(interactive) }
                    .onFailure { DebugLog.w(TAG, "keepalive switch failed for ${family.id}", it) }
            }
        }
    }

    /**
     * Gives back everything enforcement was holding, when this device stops enforcing.
     *
     * Stopping the service used to be the whole of it, and that left the phone in the one state
     * this app must never leave behind: apps suspended by a loop that no longer runs and settings
     * locked by a policy nobody applies any more. Nothing would ever undo either — Device Owner
     * suspension survives reboots, and the only code that unsuspends is the loop that was just
     * stopped. A phone taken out of child mode (parent PIN, deliberately) came out of it with its
     * apps still blocked.
     *
     * Not the same thing as the emergency release: Device Owner is deliberately kept, so pairing
     * the device again restores everything without a factory reset. A release that is meant to be
     * total goes through [es.makensi.android.walcott.enforcement.PanicRelease] instead, which does this and then
     * hands back Device Owner too — and is itself the reason this is safe to run unconditionally:
     * by the time it flips the flag it has already done all of this.
     */
    private suspend fun standDown() {
        // An emergency release has already done this, better, and is at that very moment in the
        // middle of giving up Device Owner (it is what flipped the flag this reacts to). Running
        // again here races that: a sweep of every installed package that starts while the phone
        // is still owned and finishes after it is not, reporting a few hundred refusals for work
        // that was already done. See PanicRelease.
        // Two reads, because they can disagree for a few milliseconds: the identity this
        // collector has seen, and the release's own in-memory flag.
        if (syncManager.identity.value.released || es.makensi.android.walcott.enforcement.PanicRelease.inProgress) return
        DebugLog.w(TAG, "this device no longer enforces: giving back apps and settings")
        // The same handback the emergency release uses, and for the same reason: what has to come
        // off is decided by asking the SYSTEM what is still set, not by remembering what this
        // build once set. It asks per installed package rather than trusting a managed set that
        // is derived from a policy nobody is applying any more. Device Owner is deliberately
        // NOT given up here — pairing the device again restores everything without a factory
        // reset — so everything below can simply be re-asserted the moment it is.
        runCatching {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                es.makensi.android.walcott.enforcement.DeviceHandback.run(this@WalcottApplication)
            }
        }.onFailure { DebugLog.e(TAG, "handing the device settings back failed", it) }
    }

    /**
     * Writes the crash to the persisted debug log before the process dies, then lets Android
     * take its normal course (which is what actually kills it — swallowing the throw would leave
     * a half-dead process behind, and this app is not the right place to guess at recovery).
     *
     * The log tail IS this app's diagnostics: it is what a remote DIAGNOSE ships to the parent
     * and what the debug screen shows. Without this, the one failure worth investigating on a
     * child device — the app dying — is the only one that leaves no trace, and the parent sees
     * nothing but a device that went quiet.
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val breakerHandles = runCatching { es.makensi.android.walcott.debug.CrashBreaker.recordCrash() }.getOrDefault(false)
            runCatching { DebugLog.crash(TAG, "uncaught exception on thread ${thread.name}", error) }
            if (breakerHandles) {
                // An early crash the breaker is counting: die without Android's crash handling,
                // whose dialog and "bad process" mark would hold the next start back for minutes
                // or hours (see CrashBreaker.recordCrash). Logged above; nothing else is lost.
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * Emergency release of this device (see [es.makensi.android.walcott.enforcement.PanicRelease]), run on the
     * app scope: it unsuspends apps, drops Device Owner and wipes the local data, and a screen
     * disappearing mid-way — which is exactly what the identity reset causes — must not leave
     * the device half-freed. [onDone] is called on the main thread when it has finished.
     */
    fun releaseDevice(onDone: () -> Unit = {}) {
        appScope.launch {
            runCatching { es.makensi.android.walcott.enforcement.PanicRelease.releaseDevice(this@WalcottApplication) }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { onDone() }
        }
    }

    /**
     * What became of the request behind a notification, asked of every family this phone holds.
     *
     * Cross-family for the same reason the Approve button is
     * ([es.makensi.android.walcott.sync.RequestActionReceiver]): notifications are the one surface a parent
     * sees all their families through, and nothing in the intent names which one a request
     * came from. The first family that recognises the id answers; the rest have never heard
     * of it, and "never heard of it" is not an answer.
     */
    suspend fun requestState(requestId: String): es.makensi.android.walcott.sync.SyncEngine.RequestState {
        val unknown = es.makensi.android.walcott.sync.SyncEngine.RequestState.UNKNOWN
        // A plain loop, not a sequence: reading a family's store suspends, and it also lets the
        // first real answer stop the rest.
        for (family in hub.allNow()) {
            val state = runCatching { family.syncManager.requestState(requestId) }
                .onFailure { DebugLog.w(TAG, "could not read request state for ${family.id}", it) }
                .getOrDefault(unknown)
            if (state != unknown) return state
        }
        return unknown
    }

    /**
     * Pushes an assisted app install to a child from the share-sheet flow. Runs on the app
     * scope (not the launching activity's) so it survives the activity finishing immediately.
     */
    fun pushAppInstall(deviceId: String, pkg: String, label: String = "") {
        appScope.launch {
            // The push has to leave from the family that device belongs to — its topic and its
            // keys — which on a parent holding several is not necessarily the one on screen
            // (the share sheet lists every family's children).
            val family = hub.scopeForDevice(deviceId) ?: hub.active
            family.syncManager.sendCommand(
                deviceId,
                es.makensi.android.walcott.sync.RemoteAction.INSTALL_APP,
                arg = pkg,
                // Read off the Play page being shared: the child can't resolve a name for an
                // app it hasn't installed, and "com.some.package" is not an answer to a child.
                label = label,
            )
        }
    }

    /**
     * Child's side of the share-sheet flow: queues an install request for the parents. Runs on
     * the app scope so it survives the activity finishing; [onResult] is invoked on Main.
     */
    fun requestAppInstall(
        pkg: String,
        label: String,
        onResult: (es.makensi.android.walcott.sync.SyncManager.InstallRequestResult) -> Unit,
    ) {
        appScope.launch {
            val result = runCatching { syncManager.sendInstallRequest(pkg, label) }
                .getOrDefault(es.makensi.android.walcott.sync.SyncManager.InstallRequestResult.SENT)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { onResult(result) }
        }
    }

    /**
     * Starts/stops enforcement when the device mode CHANGES (a foreground, user-driven
     * event, so the foreground-service start is always allowed). The initial start is
     * done by MainActivity / BootReceiver, which run in exempt contexts — reacting to the
     * first emission here could be a background FGS start and get the app killed.
     */
    private companion object {
        const val TAG = "WalcottApp"
    }

    private fun observeModeTransitions() {
        appScope.launch {
            identityStore.identity
                .map { it.enforcesLocally }
                .distinctUntilChanged()
                .drop(1)
                .collect { enforcing ->
                    if (enforcing) {
                        runCatching { EnforcementService.start(this@WalcottApplication) }
                        // Everything that keeps enforcement honest between ticks, re-armed here
                        // rather than only at process start. A device that was released and then
                        // paired again — the obvious thing to do after a release nobody meant —
                        // came back with the alarm cancelled and the workers dropped (the release
                        // cancels all work), and this process does not restart on a child: the
                        // foreground service is what keeps it alive. It would have looked
                        // perfectly healthy while checking in never.
                        runCatching { es.makensi.android.walcott.sync.HeartbeatAlarm.schedule(this@WalcottApplication) }
                        runCatching {
                            es.makensi.android.walcott.enforcement.AppUpdateWindowAlarm.sync(this@WalcottApplication)
                        }
                        WatchdogWorker.schedule(this@WalcottApplication)
                        UpdateWorker.schedule(this@WalcottApplication)
                    } else {
                        // Awaited, not merely told: the handback below takes off what a tick
                        // still in flight would put straight back (see PanicRelease).
                        EnforcementService.stopAndAwait(this@WalcottApplication)
                        VpnController.apply(this@WalcottApplication, false)
                        standDown()
                    }
                }
        }
    }
}
