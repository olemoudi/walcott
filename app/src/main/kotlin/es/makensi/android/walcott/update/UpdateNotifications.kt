package es.makensi.android.walcott.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import es.makensi.android.walcott.MainActivity
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.SyncNotifications

/** "Update ready — tap to install" prompt for devices where installs need confirmation. */
object UpdateNotifications {

    // "_quiet" id: see ChildFixNotifications — channel importance is immutable, so going
    // silent needs a fresh channel. An update prompt is never urgent enough to buzz.
    private const val CHANNEL = "walcott_updates_quiet"
    private const val OLD_CHANNEL = "walcott_updates"

    // One id for the whole conversation: "ready", then "you cancelled, here's the way back".
    // They are the same subject, so the second must replace the first rather than pile on it.
    private const val NOTIF_ID = 43

    fun notifyConfirmationNeeded(context: Context, confirmIntent: Intent) {
        val tap = PendingIntent.getActivity(
            context, 0, confirmIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(
            context,
            title = context.getString(R.string.update_ready_title),
            text = context.getString(R.string.update_ready_text),
            tap = tap,
        )
    }

    /**
     * Posted when the install was declined — the "Cancel" that gets tapped by reflex, or a
     * policy that got in the way. Deep-links into the app's own update settings rather than
     * back into the system dialog, because the session that dialog belonged to is gone: what
     * survives is the downloaded APK, and the button there installs it with no network at all.
     */
    fun notifyInstallDeclined(context: Context) {
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(SyncNotifications.EXTRA_DEST, SyncNotifications.DEST_APP_SETTINGS)
        val tap = PendingIntent.getActivity(
            context, NOTIF_ID, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(
            context,
            title = context.getString(R.string.update_declined_title),
            text = context.getString(R.string.update_declined_text),
            tap = tap,
        )
    }

    fun cancel(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIF_ID) }
    }

    private fun post(context: Context, title: String, text: String, tap: PendingIntent?) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.deleteNotificationChannel(OLD_CHANNEL)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.update_channel_name), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(tap)
            // Ongoing, and this is the one notification in the app that earns it: a swipe is
            // how an update gets lost for good, and every other route back (the shade, the
            // settings card) exists precisely because that swipe is so easy to make by mistake.
            // It goes away when the install reaches a terminal state, and only then.
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(NOTIF_ID, notification) }
    }
}
