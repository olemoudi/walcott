package es.makensi.android.walcott.ui.parent

import android.app.Activity
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.data.Pin
import es.makensi.android.walcott.data.PinResult
import es.makensi.android.walcott.ui.BiometricAuth
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.PinEntryField
import es.makensi.android.walcott.ui.components.PinReadout
import es.makensi.android.walcott.ui.components.PinSetup
import es.makensi.android.walcott.ui.components.WalcottAlertDialog
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.launch

/**
 * Parent-mode PIN management: read it back when it has slipped your mind, or change it.
 *
 * The readable copy lives on THIS phone only ([es.makensi.android.walcott.sync.FamilyIdentity.pinPlain]).
 * What travels to the children, inside the policy, is still only the PBKDF2 hash + salt (see
 * [es.makensi.android.walcott.data.Pin]) — they verify an emergency release offline against it — so the PIN in
 * the clear never reaches the phone of the person it exists to keep out.
 *
 * Showing it asks for exactly what resetting it asks for ([pinResetPath]), because it grants
 * exactly as much: a parent who may set a new PIN without knowing the old one may equally be
 * told the old one. The reminder exists so that forgetting costs nothing — setting a new PIN
 * bumps the policy, and until each child has adopted it, the old one is what their device still
 * answers to.
 */
@Composable
internal fun ParentPinCard(viewModel: WalcottViewModel) {
    val spacing = Tokens.spacing
    var changing by remember { mutableStateOf(false) }
    var revealing by remember { mutableStateOf(false) }
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val snapshots by viewModel.children.collectAsStateWithLifecycle()
    val parentVersion by viewModel.parentVersion.collectAsStateWithLifecycle()
    val rulesVersion by viewModel.rulesVersion.collectAsStateWithLifecycle()
    val readablePin by viewModel.readablePin.collectAsStateWithLifecycle()

    WalcottCard {
        // The list grows as the children's snapshots land; grow with it instead of popping.
        Column(Modifier.padding(spacing.lg).animateContentSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Outlined.Password,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp),
                )
                Spacer(Modifier.width(spacing.md))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.parent_pin_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.parent_pin_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                stringResource(
                    // A PIN set before this phone kept a readable copy — or restored from a
                    // backup, which doesn't carry one — can't be shown until it is next typed.
                    // Say so, rather than hiding the button and letting it look unsupported.
                    if (readablePin.isBlank()) R.string.parent_pin_not_shown else R.string.parent_pin_reminder_hint,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = spacing.sm),
            )
            // A PIN from before the minimum went up still works, and is still four digits: said
            // here, where the button to change it is, rather than enforced on a PIN that guards
            // every child's phone right now.
            if (readablePin.isNotBlank() && readablePin.length < es.makensi.android.walcott.data.Pin.MIN_LENGTH) {
                Text(
                    stringResource(R.string.parent_pin_short_warning, es.makensi.android.walcott.data.Pin.MIN_LENGTH),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = spacing.xs),
                )
            }
            // Who can already verify this PIN. A child only adopts rules strictly newer than
            // the ones it applied, so "up to date" is proof it has the current PIN; anything
            // else is "can't tell yet", never "definitely stale".
            if (settings.children.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(vertical = spacing.md))
                Text(
                    stringResource(R.string.parent_pin_children_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                settings.children.forEach { entry ->
                    AdoptionRow(
                        name = entry.name,
                        // Every device of theirs: the PIN guards each one, and "up to date"
                        // has to be true of all of them to be said (see leastAdopted).
                        adoption = leastAdopted(
                            snapshots.filter { it.childId == entry.childId }.map {
                                policyAdoption(it.appliedPolicyVersion, parentVersion, rulesVersion)
                            },
                        ),
                    )
                }
            }
            if (readablePin.isNotBlank()) {
                OutlinedButton(
                    onClick = { revealing = true },
                    modifier = Modifier.fillMaxWidth().padding(top = spacing.md),
                ) { Text(stringResource(R.string.parent_pin_show)) }
            }
            OutlinedButton(
                onClick = { changing = true },
                modifier = Modifier.fillMaxWidth().padding(top = spacing.sm),
            ) { Text(stringResource(R.string.parent_pin_change)) }
        }
    }

    if (changing) ChangePinDialog(viewModel) { changing = false }
    if (revealing) RevealPinDialog(viewModel, readablePin) { revealing = false }
}

/**
 * Shows the PIN, once whoever is holding the phone has proved the same thing that resetting it
 * would require ([pinResetPath]). Nothing is copied to the clipboard on purpose — a clipboard
 * is readable by whatever the child opens next.
 */
@Composable
private fun RevealPinDialog(viewModel: WalcottViewModel, pin: String, onDismiss: () -> Unit) {
    val spacing = Tokens.spacing
    val context = LocalContext.current
    val activity = context as? Activity
    val identity by viewModel.identity.collectAsStateWithLifecycle()
    val biometricHardware = remember { BiometricAuth.isAvailable(context) }
    val biometricAvailable = activity != null && biometricHardware

    var shown by remember { mutableStateOf(false) }
    val promptTitle = stringResource(R.string.pin_show_biometric_title)
    val promptSubtitle = stringResource(R.string.pin_show_biometric_subtitle)
    val cancelLabel = stringResource(R.string.action_cancel)

    val path = pinResetPath(
        appLock = identity.appLock,
        appLockBiometric = identity.appLockBiometric,
        biometricAvailable = biometricAvailable,
    )

    // Ask as the dialog opens: the prompt IS the dialog's first step, not a button inside it.
    LaunchedEffect(path) {
        when (path) {
            PinResetPath.DIRECT -> shown = true
            PinResetPath.BIOMETRIC -> activity?.let {
                BiometricAuth.authenticate(
                    activity = it,
                    title = promptTitle,
                    subtitle = promptSubtitle,
                    negativeButton = cancelLabel,
                    onSuccess = { shown = true },
                    onCancel = { onDismiss() },
                )
            }
            else -> Unit
        }
    }

    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.parent_pin_show)) },
        text = {
            Column {
                if (shown) {
                    // The same boxes it is typed into everywhere else, so the thing being read
                    // off the screen looks like the thing that will be typed into a phone.
                    PinReadout(pin, Modifier.padding(vertical = spacing.md))
                    Text(
                        stringResource(R.string.parent_pin_show_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    // The same two dead ends the reset path has, worded the same way: with the
                    // app lock on and no usable biometric, nothing on this phone can vouch for
                    // the parent except the PIN itself.
                    Text(
                        stringResource(
                            when (path) {
                                PinResetPath.NEEDS_APP_LOCK_BIOMETRIC -> R.string.pin_forgot_needs_app_lock_biometrics
                                PinResetPath.NEEDS_BIOMETRIC_HARDWARE -> R.string.pin_forgot_needs_biometrics
                                else -> R.string.pin_show_authenticating
                            },
                        ),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )
}

/** Whether a child's phone is known to be running the parent's current rules. */
internal enum class PolicyAdoption { UP_TO_DATE, PENDING, AHEAD, UNKNOWN }

/**
 * One answer for a member with several devices: the one furthest from "up to date" — a device
 * ignoring this phone first, then one still waiting, then one that cannot say. No device at all
 * is [PolicyAdoption.UNKNOWN].
 */
internal fun leastAdopted(adoptions: List<PolicyAdoption>): PolicyAdoption =
    listOf(PolicyAdoption.AHEAD, PolicyAdoption.PENDING, PolicyAdoption.UNKNOWN).firstOrNull { it in adoptions }
        ?: if (adoptions.isEmpty()) PolicyAdoption.UNKNOWN else PolicyAdoption.UP_TO_DATE

/**
 * Read-side mirror of [es.makensi.android.walcott.sync.SyncEngine.adoptsPolicy]: a child only ever adopts a
 * snapshot strictly newer than the one it applied, so a child reporting the parent's current
 * version is certainly running the current rules — PIN included.
 *
 * [UNKNOWN] covers both "never reported" (no snapshot) and the 0 a child too old to report the
 * field sends. Measured against the rules' own version, not the counter every bonus and answer
 * bumps, so a child is not [PENDING] for a ring — and a child reading [UP_TO_DATE] still can
 * never be missing the PIN, which is part of the rules.
 */
internal fun policyAdoption(
    appliedPolicyVersion: Long?,
    parentVersion: Long,
    /** Where this phone's current rules start (see [es.makensi.android.walcott.sync.SyncEngine.rulesVersion]). */
    rulesVersion: Long = parentVersion,
): PolicyAdoption = when {
    appliedPolicyVersion == null || appliedPolicyVersion <= 0L -> PolicyAdoption.UNKNOWN
    // On rules newer than this phone has ever sent: it refuses everything from here, the new PIN
    // included (see SyncEngine.childAhead). This used to read "up to date".
    es.makensi.android.walcott.sync.SyncEngine.childAhead(parentVersion, appliedPolicyVersion) -> PolicyAdoption.AHEAD
    appliedPolicyVersion >= rulesVersion -> PolicyAdoption.UP_TO_DATE
    else -> PolicyAdoption.PENDING
}

@Composable
private fun AdoptionRow(name: String, adoption: PolicyAdoption) {
    val spacing = Tokens.spacing
    val (icon, labelRes, tint) = when (adoption) {
        PolicyAdoption.UP_TO_DATE -> Triple(
            Icons.Filled.CheckCircle,
            R.string.parent_pin_child_up_to_date,
            MaterialTheme.colorScheme.secondary,
        )
        PolicyAdoption.PENDING -> Triple(
            Icons.Outlined.Sync,
            R.string.parent_pin_child_pending,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PolicyAdoption.AHEAD -> Triple(
            Icons.Filled.Warning,
            R.string.parent_pin_child_ahead,
            MaterialTheme.colorScheme.error,
        )
        PolicyAdoption.UNKNOWN -> Triple(
            Icons.Outlined.HelpOutline,
            R.string.parent_pin_child_unknown,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Row(
        Modifier.fillMaxWidth().padding(top = spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(spacing.sm))
        Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(
            stringResource(labelRes),
            style = MaterialTheme.typography.bodySmall,
            color = tint,
        )
    }
}

/** What "I forgot it" may do, given how the parent has set this phone up. */
internal enum class PinResetPath {
    /** Biometrics stands in for the forgotten PIN. */
    BIOMETRIC,

    /** Nothing was guarding this screen anyway, so asking for proof would be theatre. */
    DIRECT,

    /** No usable biometric on this phone: the current PIN is the only way through. */
    NEEDS_BIOMETRIC_HARDWARE,

    /** Biometrics exists, but the parent hasn't accepted it as equivalent to the PIN. */
    NEEDS_APP_LOCK_BIOMETRIC,
}

/**
 * The rule for resetting a forgotten PIN. Pure, so the thing guarding the family's PIN is
 * unit-tested rather than only clicked through.
 *
 * Biometrics may stand in for the PIN only where the parent already said it may — with the app
 * lock on, that is exactly the [es.makensi.android.walcott.sync.FamilyIdentity.appLockBiometric] toggle. A
 * parent who turned it off usually did so because someone else's finger is enrolled on this
 * phone, and honouring that here is the whole point. With the app lock off, nothing guarded
 * this screen to begin with, so refusing would strand the family without protecting anything.
 */
internal fun pinResetPath(
    appLock: Boolean,
    appLockBiometric: Boolean,
    biometricAvailable: Boolean,
): PinResetPath = when {
    !appLock -> if (biometricAvailable) PinResetPath.BIOMETRIC else PinResetPath.DIRECT
    !biometricAvailable -> PinResetPath.NEEDS_BIOMETRIC_HARDWARE
    !appLockBiometric -> PinResetPath.NEEDS_APP_LOCK_BIOMETRIC
    else -> PinResetPath.BIOMETRIC
}

/**
 * Sets the family PIN, asking for the current one first when there is one to ask for.
 *
 * The "no PIN yet" case is not a lesser version of changing it — it is the one that matters, and
 * it is reachable from the places that must not let a family go without: enrolling a child, and
 * the home's setup checklist. Without a PIN the emergency release on a child's phone can never
 * be authorised, and the family's only way back is the 24-hour countdown.
 */
@Composable
internal fun ChangePinDialog(viewModel: WalcottViewModel, onDismiss: () -> Unit) {
    val spacing = Tokens.spacing
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val activity = context as? Activity
    val identity by viewModel.identity.collectAsStateWithLifecycle()
    val hasPin by viewModel.hasPin.collectAsStateWithLifecycle()
    // remember() unconditionally: behind a short-circuiting && it would be skipped on some
    // compositions and not others, which is exactly the slot mismatch Compose forbids.
    val biometricHardware = remember { BiometricAuth.isAvailable(context) }
    val biometricAvailable = activity != null && biometricHardware

    // Cleared once the current PIN checks out, or biometrics vouched for whoever is holding
    // the phone. Only then are the new-PIN fields shown — unless there is no PIN yet, where
    // there is nothing to prove and asking would be a door with no lock behind it.
    var authorized by remember(hasPin) { mutableStateOf(!hasPin) }
    var current by remember { mutableStateOf("") }
    var setup by remember { mutableStateOf(PinSetup()) }
    var error by remember { mutableStateOf<String?>(null) }
    // PBKDF2 at 120k iterations runs off-main but still takes a beat.
    var busy by remember { mutableStateOf(false) }

    val wrongPin = stringResource(R.string.pin_incorrect)
    val lockedFmt = stringResource(R.string.pin_locked)
    val promptTitle = stringResource(R.string.pin_forgot_biometric_title)
    val promptSubtitle = stringResource(R.string.pin_forgot_biometric_subtitle)
    val cancelLabel = stringResource(R.string.action_cancel)

    val resetPath = pinResetPath(
        appLock = identity.appLock,
        appLockBiometric = identity.appLockBiometric,
        biometricAvailable = biometricAvailable,
    )

    fun forget() {
        when (resetPath) {
            PinResetPath.BIOMETRIC -> activity?.let {
                BiometricAuth.authenticate(
                    activity = it,
                    title = promptTitle,
                    subtitle = promptSubtitle,
                    negativeButton = cancelLabel,
                    onSuccess = { authorized = true; error = null },
                    onCancel = {},
                )
            }
            PinResetPath.DIRECT -> { authorized = true; error = null }
            else -> Unit
        }
    }

    fun verifyCurrent() {
        if (busy) return
        busy = true
        scope.launch {
            when (val result = viewModel.verifyPin(current)) {
                is PinResult.Ok -> { authorized = true; error = null }
                is PinResult.Wrong -> { error = wrongPin; current = "" }
                is PinResult.Locked -> {
                    error = lockedFmt.format(((result.remainingMs + 59_999) / 60_000).toInt())
                    current = ""
                }
                // There is no current PIN to prove; the dialog is already in create mode.
                is PinResult.NotSet -> { authorized = true; error = null }
            }
            busy = false
        }
    }

    // Saved the moment the two halves agree, exactly as the first PIN is (see PinGateScreen).
    LaunchedEffect(setup.completed) {
        val chosen = setup.completed ?: return@LaunchedEffect
        busy = true
        viewModel.setPin(chosen).join()
        busy = false
        onDismiss()
    }

    WalcottAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(stringResource(if (hasPin) R.string.parent_pin_change else R.string.parent_pin_create))
        },
        text = {
            Column {
                if (!hasPin) {
                    // Why this is being asked for at all, at the one moment the parent is
                    // actually here to answer it.
                    Text(
                        stringResource(R.string.parent_pin_create_why),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = spacing.sm),
                    )
                }
                if (!authorized) {
                    Text(stringResource(R.string.parent_pin_change_prompt))
                    PinEntryField(
                        value = current,
                        onValueChange = { current = it; error = null },
                        label = stringResource(R.string.pin_current_label),
                        maxLength = Pin.MAX_LENGTH,
                        enabled = !busy,
                        isError = error != null,
                        autoFocus = true,
                        onImeAction = ::verifyCurrent,
                        modifier = Modifier.padding(top = spacing.md),
                    )
                    when (resetPath) {
                        PinResetPath.BIOMETRIC, PinResetPath.DIRECT -> TextButton(
                            onClick = ::forget,
                            modifier = Modifier.padding(top = spacing.xs),
                        ) { Text(stringResource(R.string.pin_forgot)) }
                        // Say which door is shut, not just that one is.
                        PinResetPath.NEEDS_BIOMETRIC_HARDWARE, PinResetPath.NEEDS_APP_LOCK_BIOMETRIC -> Text(
                            stringResource(
                                if (resetPath == PinResetPath.NEEDS_BIOMETRIC_HARDWARE) {
                                    R.string.pin_forgot_needs_biometrics
                                } else {
                                    R.string.pin_forgot_needs_app_lock_biometrics
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = spacing.sm),
                        )
                    }
                } else {
                    Text(
                        stringResource(
                            if (setup.confirming) R.string.pin_step_repeat else R.string.parent_pin_new_prompt,
                        ),
                    )
                    Text(
                        stringResource(R.string.pin_length_hint, Pin.MIN_LENGTH, Pin.MAX_LENGTH),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = spacing.xs),
                    )
                    PinEntryField(
                        value = setup.entry,
                        onValueChange = { setup = setup.typed(it, Pin.MAX_LENGTH); error = null },
                        label = stringResource(R.string.pin_new_label),
                        slots = Pin.MIN_LENGTH,
                        maxLength = Pin.MAX_LENGTH,
                        enabled = !busy,
                        isError = setup.mismatch,
                        autoFocus = true,
                        onImeAction = { setup = setup.advance(Pin.MIN_LENGTH) },
                        modifier = Modifier.padding(top = spacing.md),
                    )
                    if (setup.mismatch) {
                        Text(
                            stringResource(R.string.pin_mismatch_restart),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = spacing.sm),
                        )
                    }
                }
                error?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = spacing.sm),
                    )
                }
            }
        },
        confirmButton = {
            if (authorized) {
                TextButton(
                    enabled = setup.canAdvance(Pin.MIN_LENGTH) && !busy,
                    onClick = { setup = setup.advance(Pin.MIN_LENGTH) },
                ) {
                    Text(
                        stringResource(if (setup.confirming) R.string.action_save else R.string.action_continue),
                    )
                }
            } else {
                TextButton(enabled = current.isNotEmpty() && !busy, onClick = ::verifyCurrent) {
                    Text(stringResource(R.string.action_continue))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

