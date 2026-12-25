package es.makensi.android.walcott.enrollment

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import es.makensi.android.walcott.MainActivity
import es.makensi.android.walcott.R
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.runHeld
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Enrolling this phone as Device Owner over its own wireless debugging, for a phone whose setup
 * wizard has no QR reader and no computer at hand (see [AdbSelfClient]).
 *
 * The six digits are typed into a notification, because the dialog that shows them in Settings
 * must stay open while they are used: leaving Settings for this app would close it and change the
 * code. The screen that starts this ([status]) and the notification follow the same state.
 */
internal object SelfEnrollmentFlow {

    sealed interface Status {
        data object Idle : Status
        data object WaitingForCode : Status
        data object Working : Status
        data object Done : Status
        data class Failed(val reason: Reason) : Status
    }

    enum class Reason { NO_PAIRING_SERVICE, WRONG_CODE, NO_CONNECT_SERVICE, ACCOUNTS, ALREADY_MANAGED, REFUSED, ERROR }

    private const val TAG = "SelfEnrollment"
    private const val CHANNEL = "walcott_enrollment"
    private const val NOTIF_ID = 4721
    const val KEY_CODE = "code"

    /** How long the enrollment line may go without printing before the phone counts as gone. */
    private const val ENROLL_QUIET_MS = 60_000

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()
    private val running = Mutex()

    /** Puts up the notification the code is typed into. */
    fun waitForCode(context: Context) {
        _status.value = Status.WaitingForCode
        val reply = PendingIntent.getBroadcast(
            context, NOTIF_ID,
            Intent(context, SelfEnrollmentReceiver::class.java),
            // Mutable: the system writes the typed text into it. Explicit, so nobody else can.
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val action = NotificationCompat.Action.Builder(0, context.getString(R.string.self_enroll_notif_action), reply)
            .addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel(context.getString(R.string.self_enroll_notif_hint)).build())
            .build()
        post(context, context.getString(R.string.self_enroll_notif_waiting_title), context.getString(R.string.self_enroll_notif_waiting_text), action, ongoing = true)
    }

    /** What the person typed into the notification. */
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S)
    suspend fun onCode(context: Context, typed: String) {
        val code = typed.filter(Char::isDigit)
        if (code.length != 6) {
            fail(context, Reason.WRONG_CODE)
            return
        }
        if (!running.tryLock()) return
        try {
            _status.value = Status.Working
            post(context, context.getString(R.string.self_enroll_notif_working), null, null, ongoing = true, progress = true)
            val pairingPort = AdbServiceFinder.port(context, AdbServiceFinder.PAIRING)
                ?: return fail(context, Reason.NO_PAIRING_SERVICE)
            val client = AdbSelfClient()
            try {
                client.pair(LOOPBACK, pairingPort, code)
            } catch (e: AdbSelfClient.PairingRefused) {
                DebugLog.w(TAG, "pairing refused: ${e.message}")
                return fail(context, Reason.WRONG_CODE)
            }
            val connectPort = AdbServiceFinder.port(context, AdbServiceFinder.CONNECT)
                ?: return fail(context, Reason.NO_CONNECT_SERVICE)
            // A slow player can take a while over ten tries; the command prints a dot per try, and
            // a minute of silence is a phone that has stopped answering.
            val answer = runCatching { client.shell(LOOPBACK, connectPort, SelfEnrollment.enrollCommand(context.packageName), ENROLL_QUIET_MS) }
            val output = answer.getOrDefault("")
            DebugLog.i(TAG, "enrollment answered: ${output.trim().replace('\n', '|')} error=${answer.exceptionOrNull()}")
            // What Android says now outranks what made it back: a connection lost after the owner
            // was set is still an enrolled phone, and telling the parent "refused" would send them
            // to a computer to do what is already done.
            val outcome = if (es.makensi.android.walcott.enforcement.Enforcer(context).isDeviceOwner()) {
                SelfEnrollment.Outcome.OWNER
            } else {
                answer.exceptionOrNull()?.let { throw it }
                SelfEnrollment.outcome(output)
            }
            when (outcome) {
                SelfEnrollment.Outcome.OWNER -> Unit
                SelfEnrollment.Outcome.ACCOUNTS -> return fail(context, Reason.ACCOUNTS)
                SelfEnrollment.Outcome.ALREADY_MANAGED -> return fail(context, Reason.ALREADY_MANAGED)
                SelfEnrollment.Outcome.REFUSED -> return fail(context, Reason.REFUSED)
            }
            // Its own line, last: it ends the connection it travels on.
            runCatching { client.shell(LOOPBACK, connectPort, SelfEnrollment.DISABLE_WIRELESS_DEBUGGING) }
            _status.value = Status.Done
            post(context, context.getString(R.string.self_enroll_notif_done_title), context.getString(R.string.self_enroll_notif_done_text), null, ongoing = false)
        } catch (e: Exception) {
            DebugLog.e(TAG, "enrollment failed", e)
            fail(context, Reason.ERROR)
        } finally {
            running.unlock()
        }
    }

    fun reset(context: Context) {
        _status.value = Status.Idle
        NotificationManagerCompat.from(context).cancel(NOTIF_ID)
    }

    private fun fail(context: Context, reason: Reason) {
        _status.value = Status.Failed(reason)
        post(context, context.getString(R.string.self_enroll_notif_failed_title), context.getString(reasonText(reason)), null, ongoing = false)
    }

    fun reasonText(reason: Reason): Int = when (reason) {
        Reason.NO_PAIRING_SERVICE -> R.string.self_enroll_failed_no_pairing
        Reason.WRONG_CODE -> R.string.self_enroll_failed_code
        Reason.NO_CONNECT_SERVICE -> R.string.self_enroll_failed_no_connect
        Reason.ACCOUNTS -> R.string.self_enroll_failed_accounts
        Reason.ALREADY_MANAGED -> R.string.self_enroll_failed_managed
        Reason.REFUSED, Reason.ERROR -> R.string.self_enroll_failed_other
    }

    private fun post(
        context: Context,
        title: String,
        text: String?,
        action: NotificationCompat.Action?,
        ongoing: Boolean,
        progress: Boolean = false,
    ) {
        val nm = context.getSystemService(NotificationManager::class.java)
        // High importance: it has to drop down over Settings, which is where the person is.
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.self_enroll_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val open = PendingIntent.getActivity(
            context, NOTIF_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(title)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(!ongoing)
        if (text != null) builder.setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
        if (action != null) builder.addAction(action)
        if (progress) builder.setProgress(0, 0, true)
        runCatching { NotificationManagerCompat.from(context).notify(NOTIF_ID, builder.build()) }
    }

    private const val LOOPBACK = "127.0.0.1"
}

/** Where the code typed into [SelfEnrollmentFlow]'s notification arrives. */
class SelfEnrollmentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return
        val typed = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(SelfEnrollmentFlow.KEY_CODE)?.toString() ?: return
        val app = context.applicationContext
        // Up to two searches of 10-20 s plus the pairing: longer than a broadcast may stay open,
        // which is fine — the work goes on in this process after the hold is released.
        runHeld { SelfEnrollmentFlow.onCode(app, typed) }
    }
}
