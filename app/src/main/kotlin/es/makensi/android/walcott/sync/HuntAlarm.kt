package es.makensi.android.walcott.sync

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.runHeld

/**
 * The child's look for the parent's switch order (see [RelayHunt]) — every quarter of an hour at
 * first, then less often (see [RelayHunt.roundEveryMs]) — armed only
 * while it is hunting — a phone whose relay carries the parent never sets it, and the mirrors hear
 * nothing from it.
 *
 * An inexact `setAndAllowWhileIdle` alarm, like the parent's catch-up (see [ParentCheckAlarm]):
 * the half-hourly heartbeat is what notices the outage, and Doze would stretch an in-process timer
 * to hours, which is the time a child spends cut off from its family.
 */
object HuntAlarm {

    private const val TAG = "WalcottSync"
    private const val REQUEST_CODE = 4713

    fun schedule(context: Context, inMs: Long = RelayHunt.ROUND_EVERY_MS) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + inMs, pendingIntent(context))
        }.onFailure { DebugLog.e(TAG, "could not schedule the hunt for the parent's switch order", it) }
    }

    fun cancel(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { alarms.cancel(pendingIntent(context)) }
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, HuntReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

/**
 * Fires while hunting and runs a round. Re-armed by the check itself, and only while the phone is
 * still hunting; a round that throws leaves it to the half-hourly heartbeat to arm again.
 */
class HuntReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runHeld(holdMs = RECEIVER_BUDGET_MS) {
            val app = context.applicationContext as? WalcottApplication ?: return@runHeld
            runCatching { app.syncManager.huntCheck(runRound = true) }
                .onFailure { DebugLog.w("WalcottSync", "hunt round failed", it) }
        }
    }
}
