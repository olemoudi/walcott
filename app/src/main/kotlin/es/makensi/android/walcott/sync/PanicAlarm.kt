package es.makensi.android.walcott.sync

import es.makensi.android.walcott.runHeld
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.debug.DebugLog

/**
 * The clock an emergency release runs on: one wake-up an hour for twelve hours, and one last
 * one three minutes after the twelfth notice.
 *
 * An alarm rather than a timer, for the reason every cadence in this app is an alarm: a
 * `delay()` stops counting the moment the phone suspends, and a phone in a drawer overnight is
 * exactly the phone serving out a twelve-hour countdown. Exact and allow-while-idle where the
 * platform lets it be (see [es.makensi.android.walcott.OnTimeAlarm]), so each step lands when the parent was told
 * it would; Doze still limits how often an app's allow-while-idle alarms fire, which these steps,
 * minutes apart at their closest, stay well clear of.
 *
 * Alarms do not survive a reboot, so [sync] is called from the boot receiver and from the
 * half-hourly heartbeat as well as from each step: a request whose alarm was lost would
 * otherwise sit there for ever, neither advancing nor dying, which is the one outcome this
 * feature must never produce.
 */
object PanicAlarm {

    private const val TAG = "WalcottPanic"
    private const val REQUEST_CODE = 4714

    /**
     * Ceiling on the wakelock held while a notice is sent.
     *
     * It has to outlast the whole retry ladder — the first attempt plus 30 s, 1 min and 3 min of
     * waiting, each followed by a publish that is itself capped — because the CPU is free to
     * suspend the instant `onReceive` returns and a ladder that stops counting halfway is a
     * request cancelled for a failure that never happened.
     */
    private const val WAKELOCK_TIMEOUT_MS = 7 * 60 * 1000L

    /** Arms the next step [delayMs] from now. Idempotent — the PendingIntent is unique. */
    fun schedule(context: Context, delayMs: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + delayMs.coerceAtLeast(0)
        runCatching {
            es.makensi.android.walcott.OnTimeAlarm.set(alarms, at, pendingIntent(context))
            DebugLog.i(TAG, "next emergency-release step in ${delayMs / 1000}s")
        }.onFailure { DebugLog.e(TAG, "could not schedule the emergency-release step", it) }
    }

    /**
     * Arms whatever the request in the store is owed next, or cancels the alarm when there is no
     * request at all. Safe to call from anywhere, including on a device that never had one.
     */
    suspend fun sync(context: Context) {
        val app = context.applicationContext as WalcottApplication
        val state = runCatching { app.syncManager.panicStateNow() }.getOrNull() ?: return
        val request = state.first
        if (request == null) {
            cancel(context)
            return
        }
        val at = PanicProtocol.nextWakeUpAtMs(request, state.second)
        schedule(context, at - System.currentTimeMillis())
    }

    fun cancel(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { alarms.cancel(pendingIntent(context)) }
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, PanicStepReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * Keeps the CPU up while the notice is sent and, if it will not go, while the retry ladder
     * plays out. Always taken with a timeout, and always released in a `finally`.
     */
    internal fun wakeLock(context: Context): PowerManager.WakeLock? =
        runCatching {
            context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "walcott:panic")
                .apply { setReferenceCounted(false); acquire(WAKELOCK_TIMEOUT_MS) }
        }.getOrNull()
}

/** Fires on each hour of a live request; the step it runs arms the next one. */
class PanicStepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val lock = PanicAlarm.wakeLock(context)
        // The wakelock holds the CPU through a retry ladder that can take minutes; the broadcast
        // is held open only for the first seconds, so the process is not reaped before the first
        // publish attempt, and never long enough to be an ANR (see runHeld).
        runHeld {
            try {
                val app = context.applicationContext as WalcottApplication
                app.syncManager.runPanicStep()
            } catch (t: Throwable) {
                DebugLog.e("WalcottPanic", "emergency-release step failed", t)
                // Never leave a live request with no alarm behind it: a step that threw must
                // still come back, or the countdown simply stops with nothing to say so. Unless
                // the release itself has begun — its next wake-up is already overdue, so re-arming
                // would fire at once, and the next start-up finishes it anyway.
                val app = context.applicationContext as WalcottApplication
                if (runCatching { !app.identityStore.current().released }.getOrDefault(true)) {
                    runCatching { PanicAlarm.sync(context) }
                }
            } finally {
                runCatching { lock?.release() }
            }
        }
    }
}
