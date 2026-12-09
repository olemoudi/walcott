package es.makensi.android.walcott.enforcement

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.sync.IdentityStore
import es.makensi.android.walcott.sync.ParentPollWorker
import es.makensi.android.walcott.sync.StaleChildWorker
import es.makensi.android.walcott.update.UpdateWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Restarts enforcement (on enforcing devices) after a reboot AND after a self-update: a
 * committed install kills the process, and without MY_PACKAGE_REPLACED the enforcement loop
 * would stay dead until the watchdog (≤15 min) or a manual launch. Both broadcasts are on the
 * Android 12+ exemption list for starting a foreground service from the background.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        DebugLog.i(TAG, "restart after $action")
        UpdateWorker.runNow(context)
        // Belt and braces: WorkManager persists across updates, but rescheduling is free.
        WatchdogWorker.schedule(context)
        StaleChildWorker.schedule(context)
        ParentPollWorker.schedule(context)
        // The mode lives in DataStore; keep the receiver alive while we read it so the
        // foreground-service start stays within the broadcast's exemption window.
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Guarded: a throw on this scope is a crash at boot, and the watchdog and the
                // heartbeat bring enforcement back later anyway.
                val identity = runCatching { IdentityStore(context).current() }
                    .onFailure { DebugLog.e(TAG, "could not read this device's identity after $action", it) }
                    .getOrNull() ?: return@launch
                if (identity.enforcesLocally) {
                    // A close-tracking session cannot survive a restart: its deadline is on the
                    // monotonic clock, which starts again from zero here, so a stored one would
                    // read as a session with hours left to run (see SyncManager.liveDeadlineOf).
                    // The parent can always start another; a phone silently holding a wakelock
                    // after a reboot nobody asked for is the outcome worth ruling out.
                    val app = context.applicationContext as es.makensi.android.walcott.WalcottApplication
                    runCatching { app.syncManager.endLiveTracking(stoppedForBattery = false) }
                    // A phone that has just booted is not dying and not being switched off: its
                    // last word, if it left one, no longer applies (see LastGasp).
                    runCatching { app.syncManager.clearLastGasp(kind = null) }
                    // Unless it is lost, in which case the one session worth keeping starts
                    // again — a restart is the first thing a finder tries (see LostMode).
                    runCatching { app.syncManager.resumeLostModeAfterBoot() }
                        .onFailure { DebugLog.e(TAG, "could not resume lost mode", it) }
                    runCatching { EnforcementService.start(context) }
                        .onFailure { DebugLog.e(TAG, "enforcement restart failed", it) }
                    // Alarms don't survive a reboot: re-arm the 30-min check-in chain.
                    runCatching { es.makensi.android.walcott.sync.HeartbeatAlarm.schedule(context) }
                    // And an emergency release in progress, which is the one countdown on this
                    // phone that a reboot could otherwise stop for ever (see PanicAlarm). Its
                    // request is on disk; only the alarm that drives it is not.
                    runCatching { es.makensi.android.walcott.sync.PanicAlarm.sync(context) }
                    runCatching { AppUpdateWindowAlarm.sync(context) }
                }
                // Same for the parent's catch-up chain, and for the same reason: without this a
                // parent who reboots their phone silently falls back to WorkManager alone.
                if (identity.effectiveMode == es.makensi.android.walcott.sync.DeviceMode.PARENT) {
                    runCatching { es.makensi.android.walcott.sync.ParentCheckAlarm.schedule(context) }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "WalcottBoot"
    }
}
