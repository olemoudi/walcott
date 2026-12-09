package es.makensi.android.walcott.ui

import android.app.Activity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.data.Pin
import es.makensi.android.walcott.data.PinResult
import es.makensi.android.walcott.ui.components.CenteredScrollColumn
import es.makensi.android.walcott.ui.components.PinEntryField
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.launch

/**
 * Full-screen lock shown in parent mode when the app lock is on, before the app content is
 * revealed. Unlock with the parent PIN, or with biometrics when enabled (auto-prompted).
 * There is no way past it other than authenticating — no back button.
 */
@Composable
fun AppLockScreen(viewModel: WalcottViewModel, onUnlocked: () -> Unit) {
    val spacing = Tokens.spacing
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val identity by viewModel.identity.collectAsStateWithLifecycle()

    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    // PBKDF2 runs off-main but still takes a beat; show it instead of a frozen field.
    var verifying by remember { mutableStateOf(false) }
    val wrongPin = stringResource(R.string.pin_incorrect)
    val lockedFmt = stringResource(R.string.pin_locked)
    val pinFocus = remember { FocusRequester() }

    val biometricEnabled = identity.appLockBiometric && activity != null &&
        remember { BiometricAuth.isAvailable(context) }

    val promptTitle = stringResource(R.string.app_lock_biometric_title)
    val promptSubtitle = stringResource(R.string.app_lock_biometric_subtitle)
    val usePin = stringResource(R.string.app_lock_use_pin)

    fun promptBiometric() {
        val act = activity ?: return
        BiometricAuth.authenticate(
            activity = act,
            title = promptTitle,
            subtitle = promptSubtitle,
            negativeButton = usePin,
            onSuccess = onUnlocked,
            onCancel = { pinFocus.requestFocus() },
        )
    }

    fun submit() {
        if (verifying) return
        verifying = true
        scope.launch {
            when (val result = viewModel.verifyPin(pin)) {
                is PinResult.Ok -> onUnlocked()
                // Cleared as well as refused: the next attempt starts from empty boxes, the
                // way every lock screen on the phone behaves.
                is PinResult.Wrong -> { error = wrongPin; pin = "" }
                is PinResult.Locked -> {
                    error = lockedFmt.format(((result.remainingMs + 59_999) / 60_000).toInt())
                    pin = ""
                }
                // The lock is on and the family has no PIN: a gate with nothing behind it,
                // which would otherwise shut the parent out of their own app for good.
                is PinResult.NotSet -> onUnlocked()
            }
            verifying = false
        }
    }

    // Auto-prompt biometrics on open; otherwise focus the PIN field.
    LaunchedEffect(biometricEnabled) {
        if (biometricEnabled) promptBiometric() else pinFocus.requestFocus()
    }

    Column(Modifier.fillMaxSize()) {
        // No back affordance: the lock can only be passed by authenticating.
        Text(
            stringResource(R.string.app_lock_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = spacing.lg, vertical = spacing.lg),
        )
        // Scrolls once the keyboard leaves less room than the block needs (small phone, large
        // font), so the error and the fingerprint button never end up out of reach.
        CenteredScrollColumn(
            Modifier.fillMaxSize().imePadding(),
            contentModifier = Modifier.padding(spacing.screen),
        ) {
            Icon(
                Icons.Filled.Lock, contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                stringResource(R.string.app_lock_subtitle),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(vertical = spacing.md),
            )
            PinEntryField(
                value = pin,
                onValueChange = { pin = it; error = null },
                label = stringResource(R.string.pin_label),
                maxLength = Pin.MAX_LENGTH,
                enabled = !verifying,
                isError = error != null,
                focusRequester = pinFocus,
                onImeAction = ::submit,
                modifier = Modifier.fillMaxWidth(),
            )
            if (verifying) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp).padding(top = spacing.sm),
                    strokeWidth = 2.dp,
                )
            }
            error?.let {
                Text(
                    it, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = spacing.md),
                )
            }
            if (biometricEnabled) {
                OutlinedButton(
                    onClick = { promptBiometric() },
                    modifier = Modifier.fillMaxWidth().padding(top = spacing.lg),
                ) {
                    Icon(Icons.Filled.Fingerprint, contentDescription = null, modifier = Modifier.size(20.dp))
                    Text(
                        stringResource(R.string.app_lock_use_biometrics),
                        modifier = Modifier.padding(start = spacing.sm),
                    )
                }
            }
        }
    }
}
