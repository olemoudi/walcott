package es.makensi.android.walcott.ui.child

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.enrollment.SelfEnrollmentFlow
import es.makensi.android.walcott.ui.components.WalcottAlertDialog
import es.makensi.android.walcott.ui.theme.Tokens

/**
 * Makes this phone Device Owner without a computer and without the setup wizard's QR reader —
 * the way in for a music player or a phone without Google's setup screens (see
 * [SelfEnrollmentFlow]). Each step re-checks itself when the person comes back from Settings.
 */
@Composable
internal fun SelfEnrollDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val spacing = Tokens.spacing
    val status by SelfEnrollmentFlow.status.collectAsStateWithLifecycle()
    // Bumped on every resume, so the checks below are read again after a trip to Settings.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose { }
    }
    val wifi = remember(resumes) { onWifi(context) }
    val developer = remember(resumes) { developerOptionsOn(context) }
    var notificationsAsked by remember { mutableIntStateOf(0) }
    val notifications = remember(resumes, notificationsAsked) { NotificationManagerCompat.from(context).areNotificationsEnabled() }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notificationsAsked++
        // Refused twice before (Walcott asks on its first launches), Android no longer asks and
        // answers "no" at once: the switch is in the app's notification settings.
        if (!granted) open(context, appNotificationSettings(context))
    }

    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (status == SelfEnrollmentFlow.Status.Done) R.string.self_enroll_notif_done_title else R.string.self_enroll_title))
        },
        text = {
            // WalcottAlertDialog already scrolls the body.
            // Done is the whole answer: on a 4" screen it would otherwise sit below the steps.
            if (status == SelfEnrollmentFlow.Status.Done) {
                Text(
                    stringResource(R.string.self_enroll_notif_done_text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else Column(verticalArrangement = Arrangement.spacedBy(spacing.md)) {
                Text(stringResource(R.string.self_enroll_intro), style = MaterialTheme.typography.bodyMedium)
                Step(
                    done = wifi,
                    text = stringResource(R.string.self_enroll_step_wifi),
                    action = stringResource(R.string.self_enroll_open_wifi),
                ) { open(context, Intent(Settings.ACTION_WIFI_SETTINGS)) }
                Step(
                    done = developer,
                    text = stringResource(R.string.self_enroll_step_developer),
                    action = stringResource(R.string.self_enroll_open_about),
                ) { open(context, Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) }
                Step(
                    done = notifications,
                    text = stringResource(R.string.self_enroll_step_notifications),
                    action = stringResource(R.string.self_enroll_allow),
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        open(context, appNotificationSettings(context))
                    }
                }
                Text(stringResource(R.string.self_enroll_step_pair), style = MaterialTheme.typography.bodyMedium)
                when (val current = status) {
                    SelfEnrollmentFlow.Status.WaitingForCode -> Hint(stringResource(R.string.self_enroll_waiting))
                    SelfEnrollmentFlow.Status.Working -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(spacing.sm))
                        Text(stringResource(R.string.self_enroll_notif_working), style = MaterialTheme.typography.bodySmall)
                    }
                    SelfEnrollmentFlow.Status.Done -> Unit
                    is SelfEnrollmentFlow.Status.Failed -> Text(
                        stringResource(SelfEnrollmentFlow.reasonText(current.reason)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    SelfEnrollmentFlow.Status.Idle -> Unit
                }
            }
        },
        confirmButton = {
            if (status == SelfEnrollmentFlow.Status.Done) {
                TextButton(onClick = { SelfEnrollmentFlow.reset(context); onDismiss() }) { Text(stringResource(R.string.self_enroll_continue)) }
            } else {
                Button(
                    enabled = wifi && developer && notifications && status != SelfEnrollmentFlow.Status.Working,
                    onClick = {
                        SelfEnrollmentFlow.waitForCode(context)
                        open(context, Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    },
                ) { Text(stringResource(R.string.self_enroll_start)) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun Step(done: Boolean, text: String, action: String, onAction: () -> Unit) {
    val spacing = Tokens.spacing
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (done) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
            contentDescription = null,
            tint = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(spacing.sm))
        Column(Modifier.weight(1f)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            if (!done) TextButton(onClick = onAction) { Text(action) }
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth())
}

private fun open(context: Context, intent: Intent) {
    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

private fun appNotificationSettings(context: Context): Intent =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

private fun onWifi(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
    return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
}

private fun developerOptionsOn(context: Context): Boolean =
    Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
