package es.makensi.android.walcott.enforcement

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.sync.IdentityStore
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Belt-and-suspenders on enforcing devices: periodically make sure the enforcement service is
 * running and re-assert the Device Owner restrictions. Recovers from system/low-memory kills;
 * a manual force-stop still can't be recovered from a worker (the package is left "stopped"),
 * which is why [DeviceRestrictions.KEY_APPS_CONTROL] is on by default to grey out force-stop.
 */
class WatchdogWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as WalcottApplication
        if (IdentityStore(applicationContext).current().enforcesLocally) {
            // Failures here mean enforcement may be down while looking healthy — keep them visible.
            runCatching { EnforcementService.start(applicationContext) }
                .onFailure { DebugLog.e(TAG, "enforcement restart failed", it) }
            // Location is granted-but-not-held (see LocationPolicy): if the child revoked
            // it from Settings, this re-grants within one watchdog period.
            runCatching { es.makensi.android.walcott.location.LocationPolicy.ensureEnforced(applicationContext) }
            runCatching {
                val settings = app.repository.settingsFlow.first()
                // Null while the stored policy cannot be read: nothing to apply, and above all
                // nothing to clear (see PolicySettings.fallback).
                settings.restrictionKeysToApply()?.let { keys ->
                    val refused = DeviceRestrictions.apply(applicationContext, keys, app.syncManager.installExemption.value)
                    runCatching { app.syncManager.recordRestrictionGaps(refused) }
                    DeviceRestrictions.applySupportMessages(
                        applicationContext,
                        settings.isAssistedMember(IdentityStore(applicationContext).current().childId),
                    )
                }
                // The DNS filter can be torn down without us: another VPN app takes the tun,
                // or the system revokes it. Nothing else notices — the enforcement service only
                // reacts to rule *changes* — so re-assert it here like every other policy.
                //
                // The curfew is computed here rather than read from the enforcement loop, and
                // that is the point: this worker runs precisely when the loop is the thing that
                // is missing (a reboot, an OEM kill). Taking the loop's answer would have this
                // pass conclude that nothing is cut off and switch the filter off mid-bedtime.
                //
                // And with the rescue asked the same way the loop and the filter ask it: a pass
                // that left it out saw a window a rescue code had opened, and raised the tunnel
                // for a curfew nobody is under.
                val curfew = es.makensi.android.walcott.net.NetworkCurfew.cutOffNow(
                    app.repository, rescued = app.syncManager.rescueOpenNow(),
                )
                es.makensi.android.walcott.net.VpnController.apply(
                    applicationContext,
                    // A live monitoring session counts as a reason to be up, or the watchdog
                    // would pull the tunnel out from under the parent mid-look.
                    es.makensi.android.walcott.net.VpnController.wanted(
                        settings, es.makensi.android.walcott.net.DomainMonitor.isActive(), curfew,
                    ),
                )
                // Same reasoning for the ringer: the broadcast that normally catches a phone being
                // silenced arrives while the process is alive, and a process the OS killed missed
                // every one of them. This is the pass that notices the phone has been on silent
                // since yesterday (see AudioGuard).
                if (settings.keepRingerAudible) {
                    AudioGuard.liftDoNotDisturb(applicationContext)
                    if (AudioGuard.enforce(applicationContext, settings.minRingVolumePercent)) {
                        app.syncManager.recordRingerRestore()
                    }
                }
            }.onFailure { DebugLog.e(TAG, "restriction reassert failed", it) }
            // Housekeeping: the per-day counters have no natural end, so a device enrolled for
            // years would accumulate a row per category (and per app with its own budget) per
            // day forever. Nothing reads past the weekly report.
            runCatching { app.repository.pruneOldUsage() }
            // Retention is a window of hours; a phone whose notifications stopped never writes.
            runCatching { es.makensi.android.walcott.notifications.NotificationLog.prune(app.repository.notifications) }
                .onFailure { DebugLog.w(TAG, "usage prune failed", it) }
            // Doze-resilient check-in: the in-process re-emit freezes while the device
            // sleeps, but this worker still runs in Doze maintenance windows — so a phone
            // resting all night keeps checking in a few times without any extra wakeups.
            runCatching { app.syncManager.publishHeartbeatIfStale(HEARTBEAT_MIN_INTERVAL_MS) }
        }
        return Result.success()
    }

    companion object {
        private const val NAME = "walcott_watchdog"
        private const val TAG = "WalcottWatchdog"
        /** Skip the heartbeat when something already published this recently (see SyncManager.ROUTINE_PUBLISH_MIN_MS). */
        private const val HEARTBEAT_MIN_INTERVAL_MS = es.makensi.android.walcott.sync.SyncManager.ROUTINE_PUBLISH_MIN_MS

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
