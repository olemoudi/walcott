package es.makensi.android.walcott.ui.child

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import es.makensi.android.walcott.R
import es.makensi.android.walcott.data.PinResult
import es.makensi.android.walcott.sync.SyncManager
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.WalcottAlertDialog
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.launch
import java.time.Duration

/**
 * An adult's PIN, typed on this phone, for one thing only the family could otherwise undo from
 * afar — and from afar is exactly what a dead relay takes away. [onCheck] verifies the PIN and does
 * the thing (see [WalcottViewModel.clearClockWithPin]); the lockout is the usual one.
 */
@Composable
internal fun ParentPinDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onCheck: suspend (String) -> PinResult,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<PinResult?>(null) }
    var checking by remember { mutableStateOf(false) }

    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spacing.md)) {
                Text(body, style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(8); error = null },
                    label = { Text(stringResource(R.string.pin_adult_label)) },
                    singleLine = true,
                    isError = error != null,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                when (val result = error) {
                    is PinResult.Locked -> PinError(
                        stringResource(R.string.pin_locked, Duration.ofMillis(result.remainingMs).toMinutes() + 1),
                    )
                    is PinResult.NotSet -> PinError(stringResource(R.string.pin_gate_no_pin))
                    is PinResult.Wrong -> PinError(stringResource(R.string.pin_incorrect))
                    else -> Unit
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = pin.isNotEmpty() && !checking,
                onClick = {
                    checking = true
                    scope.launch {
                        val result = onCheck(pin)
                        checking = false
                        if (result is PinResult.Ok) {
                            onDismiss()
                        } else {
                            error = result
                            pin = ""
                        }
                    }
                },
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun PinError(text: String) {
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

/**
 * This phone is in lost mode, and whoever is holding it with the screen unlocked is very likely the
 * family that got it back. Turning it off used to need the parent's phone and a working relay; the
 * PIN typed here is the same authority, without either.
 */
@Composable
internal fun LostModeCard(viewModel: WalcottViewModel) {
    val spacing = Tokens.spacing
    var asking by remember { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.error
    WalcottCard(onClick = { asking = true }, color = color.copy(alpha = 0.12f)) {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.TravelExplore, contentDescription = null, tint = color, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.lost_mode_card_title), style = MaterialTheme.typography.titleMedium, color = color)
                Text(stringResource(R.string.lost_mode_card_desc), style = MaterialTheme.typography.bodySmall, color = color)
            }
        }
    }
    if (asking) {
        ParentPinDialog(
            title = stringResource(R.string.lost_mode_pin_title),
            body = stringResource(R.string.lost_mode_pin_body),
            confirmLabel = stringResource(R.string.lost_mode_pin_confirm),
            onCheck = viewModel::endLostModeWithPin,
            onDismiss = { asking = false },
        )
    }
}

/**
 * The scanner, opened for a re-connection code (see [es.makensi.android.walcott.sync.RepointCode]) on a phone
 * already in the family. The same in-app scanner pairing uses; what it reads is checked where the
 * family key is, and the outcome said in a toast.
 */
@Composable
internal fun rememberRepointScanner(viewModel: WalcottViewModel): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { text -> scope.launch { announceRepoint(context, viewModel.acceptRepointCode(text)) } }
    }
    return { launcher.launch(familyScanOptions()) }
}

/**
 * Whether this phone has a camera for the in-app scanner to open. A music player may have none,
 * and the scanner on such a phone is a screen that can only say it failed.
 */
internal fun canScan(context: android.content.Context): Boolean =
    context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)

/** How this app opens the in-app scanner, for pairing and re-connection codes alike. */
internal fun familyScanOptions(): ScanOptions = ScanOptions().setBeepEnabled(false).setOrientationLocked(false)

/** What a scanned re-connection code did, said to whoever scanned it. */
internal fun announceRepoint(context: android.content.Context, result: SyncManager.RepointResult) {
    val text = when (result) {
        SyncManager.RepointResult.ACCEPTED -> R.string.repoint_accepted
        SyncManager.RepointResult.ALREADY_CURRENT -> R.string.repoint_current
        SyncManager.RepointResult.NOT_THIS_FAMILY -> R.string.repoint_wrong
    }
    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
}
