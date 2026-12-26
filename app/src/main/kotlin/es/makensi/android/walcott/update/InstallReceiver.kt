package es.makensi.android.walcott.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.runHeld

/**
 * Receives PackageInstaller status callbacks. On a Device Owner device the install is silent
 * and lands as STATUS_SUCCESS. On a non-owner device (the parent) the system may still ask for
 * confirmation, which arrives here as STATUS_PENDING_USER_ACTION with an intent to launch.
 * Launching directly only works while the app is foregrounded (background activity starts
 * are blocked since Android 10), so we also post a tappable notification — that's what makes
 * the parent flow reliable when the check ran in the background.
 */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        DebugLog.i(TAG, "install status=$status message=$message")
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                UpdateCenter.report(UpdateUiState.PendingConfirmation(UpdateCenter.lastTarget()))
                UpdateNotifications.notifyConfirmationNeeded(context, Intent(confirm))
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(confirm) }
                // A child without Device Owner: the update waits for whoever holds the phone,
                // and the parent should know that is what it is waiting for.
                reportToParent(context, UpdateErrors.PENDING_CONFIRMATION)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Self-update: the process is normally restarted before this runs; tidy up if not.
                UpdateNotifications.cancel(context)
                UpdateCenter.report(UpdateUiState.Idle)
                discardApk(context)
            }
            else -> {
                val detail = message?.let { ": $it" } ?: ""
                UpdateCenter.report(UpdateUiState.Failed("install status $status$detail"))
                // The verdict on the session, which nothing else ever learns: the check that
                // committed it reported "installing" and the next one only sees a build that
                // did not install. On a child this is the parent's only way to hear of it.
                reportToParent(context, UpdateErrors.installRefused(status, message))
                val deviceOwner = isDeviceOwner(context)
                if (keepsApkAfterFailure(status, deviceOwner)) {
                    // Somebody said no. The APK is fine, so it stays and the shade does not go
                    // quiet on it: the notification turns into the way back, and the button in
                    // settings installs what is already on disk without touching the network.
                    // Losing an update to one reflexive "Cancel" is not a thing this should do.
                    //
                    // Not on a Device Owner child, though (see keepsApkAfterFailure): there was
                    // no dialog to decline there, so a blocked install is our own restriction
                    // misfiring, and the person who can act on it is the parent — who hears about
                    // it through the refusal reported above, not through a notification here.
                    UpdateNotifications.cancel(context)
                    UpdateNotifications.notifyInstallDeclined(context)
                } else {
                    UpdateNotifications.cancel(context)
                    discardApk(context)
                }
            }
        }
    }

    /** Records [code] as this child's update state and publishes it; nothing on a parent. */
    private fun reportToParent(context: Context, code: String) {
        val app = context.applicationContext as? es.makensi.android.walcott.WalcottApplication ?: return
        runHeld {
            if (app.identityStore.current().role != es.makensi.android.walcott.sync.Role.CHILD) return@runHeld
            app.syncManager.recordUpdateError(code)
        }
    }

    private fun isDeviceOwner(context: Context): Boolean = runCatching {
        context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
            .isDeviceOwnerApp(context.packageName)
    }.getOrDefault(false)

    /**
     * Drops the downloaded APK once the install reached a terminal state. It is ~50 MB sitting
     * in the cache of a child's phone, which is exactly the device least likely to have room
     * to spare — and the next check downloads it again anyway.
     */
    private fun discardApk(context: Context) {
        runCatching { java.io.File(context.cacheDir, Updater.APK_FILE).delete() }
    }

    companion object {
        const val ACTION = "es.makensi.android.walcott.update.INSTALL_STATUS"
        private const val TAG = "WalcottUpdater"
    }
}
