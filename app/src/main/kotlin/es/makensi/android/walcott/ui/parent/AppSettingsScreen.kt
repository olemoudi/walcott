package es.makensi.android.walcott.ui.parent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.ui.components.PinEntryField
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.data.PinResult
import es.makensi.android.walcott.enforcement.DeviceRestrictions
import es.makensi.android.walcott.data.ThemeMode
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.ChoiceChip
import es.makensi.android.walcott.ui.components.NavCard
import es.makensi.android.walcott.ui.components.SectionHeader
import es.makensi.android.walcott.ui.components.WalcottAlertDialog
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.components.WalcottTopBar
import es.makensi.android.walcott.ui.format.humanize
import es.makensi.android.walcott.ui.theme.SectionAccent
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.launch
import java.time.Duration

/**
 * Settings about the Walcott app itself — updates, the parent app lock, debug logs, and
 * device-level actions — kept apart from the family's rules so the rules hub stays about
 * the children, not about the tool.
 */
@Composable
fun AppSettingsScreen(
    viewModel: WalcottViewModel,
    deviceOwner: Boolean,
    childDevice: Boolean,
    installsBlocked: Boolean,
    /** True in the guarded mode, where the button below pauses the guard rather than a block. */
    watching: Boolean,
    installExemptionUntil: Long,
    onAllowInstalls: (durationMs: Long) -> Unit,
    onEndInstallWindow: () -> Unit,
    onOpenDebugLogs: () -> Unit,
    onOpenDeviceSetup: () -> Unit,
    onChangeMode: () -> Unit,
    onReleased: () -> Unit,
    onBack: () -> Unit,
    /**
     * Opens one member's own rules, for the note that says who is not following a family
     * rule. Null on a phone with nowhere to send them (see [OverriddenNote]).
     */
    onOpenMemberRules: ((String) -> Unit)? = null,
) {
    val spacing = Tokens.spacing
    val context = androidx.compose.ui.platform.LocalContext.current
    var confirmChangeMode by remember { mutableStateOf(false) }
    var confirmRelease by remember { mutableStateOf(false) }
    var releasing by remember { mutableStateOf(false) }
    var released by remember { mutableStateOf(false) }
    var showAllowInstalls by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        WalcottTopBar(stringResource(R.string.app_settings_title), onBack)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = spacing.screen)
                .padding(bottom = spacing.xl),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            SectionHeader(
                stringResource(R.string.app_settings_section_appearance),
                icon = Icons.Outlined.Palette,
                accent = SectionAccent.DEVICE,
            )
            ThemeCard()
            if (!childDevice) {
                SectionHeader(
                    stringResource(R.string.app_settings_section_security),
                    icon = Icons.Outlined.Lock,
                    accent = SectionAccent.DEVICE,
                )
                AppLockCard(viewModel)
            }
            // The family's disaster recovery lives on the parent, whose keys are the family.
            val identity by viewModel.identity.collectAsStateWithLifecycle()
            if (identity.role == es.makensi.android.walcott.sync.Role.PARENT) {
                // Parent-only, and for the same reason PinGateScreen refuses to create a PIN on
                // a child device: the PIN is what releases a child's phone.
                ParentPinCard(viewModel)
                // Beside the PIN, because it is the answer to the question the PIN was being
                // misused for: opening a phone that cannot be reached.
                RescueCodeCard(viewModel)
                FamilyBackupCard(viewModel)
                // Where the family's phones meet. Only worth a parent's attention when it stops
                // working — which, until now, was invisible.
                SectionHeader(
                    stringResource(R.string.app_settings_section_connection),
                    icon = Icons.Outlined.CloudSync,
                    accent = SectionAccent.DEVICE,
                )
                RelayServerCard(viewModel)
            }
            SectionHeader(
                stringResource(R.string.app_settings_section_updates),
                icon = Icons.Outlined.SystemUpdate,
                accent = SectionAccent.DEVICE,
            )
            AppUpdateCard(deviceOwner)
            // Wi-Fi-only updates: a family policy, so it's only editable on the parent.
            if (!childDevice) {
                val settings by viewModel.settings.collectAsStateWithLifecycle()
                UpdateWifiOnlyCard(
                    enabled = settings.updateWifiOnly,
                    onToggle = { viewModel.setUpdateWifiOnly(it) },
                )
                OverriddenNote(settings, es.makensi.android.walcott.data.FamilyRule.UPDATE_WIFI_ONLY, onOpenMemberRules = onOpenMemberRules)
            }
            SectionHeader(
                stringResource(R.string.app_settings_section_device),
                icon = Icons.Outlined.PhoneAndroid,
                accent = SectionAccent.DEVICE,
            )
            // The permanent record behind the home-screen nudges — including any that were
            // hidden, which is what makes offering "Not now" safe at all.
            val deviceSetup = es.makensi.android.walcott.ui.setup.rememberDeviceSetup()
            val pending = deviceSetup.unmet.size
            NavCard(
                if (pending > 0) Icons.Outlined.Warning else Icons.Outlined.CheckCircle,
                stringResource(R.string.nav_device_setup_title),
                if (pending > 0) {
                    androidx.compose.ui.res.pluralStringResource(
                        R.plurals.nav_device_setup_pending, pending, pending,
                    )
                } else {
                    stringResource(R.string.nav_device_setup_ok)
                },
                onClick = onOpenDeviceSetup,
            )
            NavCard(
                Icons.Outlined.BugReport,
                stringResource(R.string.nav_debug_title),
                stringResource(R.string.nav_debug_subtitle),
                onClick = onOpenDebugLogs,
            )
            if (childDevice && installsBlocked) {
                val remainingMs = installExemptionUntil - System.currentTimeMillis()
                // The one door for "I am the parent and I am installing things on this phone
                // right now" — and the sentence it needs is not the same in the two modes. With
                // Play refused at the door the block is what lifts; with Play working all day
                // nothing was ever blocked, and what this pauses is the judging of what appears.
                // Said the wrong way round it is either a lie or an invitation.
                NavCard(
                    Icons.Outlined.InstallMobile,
                    stringResource(if (watching) R.string.pause_watch_title else R.string.allow_installs_title),
                    when {
                        remainingMs > 0 -> stringResource(
                            if (watching) R.string.pause_watch_active else R.string.allow_installs_active,
                            Duration.ofMillis(remainingMs).humanize(),
                        )
                        watching -> stringResource(R.string.pause_watch_desc)
                        else -> stringResource(R.string.allow_installs_desc)
                    },
                    onClick = { showAllowInstalls = true },
                )
            }
            if (childDevice) {
                NavCard(
                    Icons.Outlined.SwapHoriz,
                    stringResource(R.string.change_device_mode),
                    stringResource(R.string.change_device_mode_subtitle),
                    onClick = { confirmChangeMode = true },
                )
                // The parent-PIN way out: for the family whose parent phone (and backup) is
                // gone but who still knows the PIN. Unlike "change mode", which only unlinks,
                // this hands the whole device back — see PanicRelease.
                //
                // With no PIN synced there is nothing to check an attempt against, so the door
                // says so rather than rejecting every entry forever. New families can't reach
                // this state (a child can't be enrolled without one — see EnrollmentSection);
                // families set up before that gate can, and this is what they see.
                val pinSynced by viewModel.hasPin.collectAsStateWithLifecycle()
                DangerCard(
                    title = stringResource(R.string.release_device_title),
                    description = stringResource(
                        if (pinSynced) R.string.release_device_subtitle else R.string.release_device_no_pin,
                    ),
                    onClick = { if (pinSynced) confirmRelease = true },
                )
            }
        }
    }

    if (showAllowInstalls) {
        AllowInstallsDialog(
            watching = watching,
            windowOpen = installExemptionUntil > System.currentTimeMillis(),
            onPick = { durationMs -> showAllowInstalls = false; onAllowInstalls(durationMs) },
            onReblock = { showAllowInstalls = false; onEndInstallWindow() },
            onDismiss = { showAllowInstalls = false },
        )
    }

    if (confirmChangeMode) {
        // Re-verify the PIN before leaving child mode (which would drop enforcement).
        PinConfirmDialog(
            viewModel = viewModel,
            title = stringResource(R.string.change_device_mode),
            message = stringResource(R.string.change_mode_confirm),
            confirmLabel = stringResource(R.string.change_mode_confirm_button),
            onDismiss = { confirmChangeMode = false },
            onConfirmed = { confirmChangeMode = false; onChangeMode() },
        )
    }

    if (confirmRelease) {
        // The PIN again, for the same reason it guards leaving child mode — and here the stakes
        // are higher: this is irreversible without re-enrolling the device from scratch.
        PinConfirmDialog(
            viewModel = viewModel,
            title = stringResource(R.string.release_device_title),
            message = stringResource(R.string.release_device_confirm),
            confirmLabel = stringResource(R.string.release_device_confirm_button),
            busy = releasing,
            onDismiss = { confirmRelease = false },
            onConfirmed = {
                releasing = true
                (context.applicationContext as es.makensi.android.walcott.WalcottApplication).releaseDevice {
                    releasing = false
                    confirmRelease = false
                    released = true
                }
            },
        )
    }

    if (released) {
        // Done, and the app no longer manages anything. Offer the last step — removing it —
        // since "as if it had never been installed" is the whole point of this door.
        WalcottAlertDialog(
            onDismissRequest = { released = false; onReleased() },
            title = { Text(stringResource(R.string.release_done_title)) },
            text = { Text(stringResource(R.string.release_done_text)) },
            confirmButton = {
                TextButton(onClick = { es.makensi.android.walcott.enforcement.PanicRelease.requestUninstall(context) }) {
                    Text(stringResource(R.string.release_uninstall_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { released = false; onReleased() }) {
                    Text(stringResource(R.string.action_close))
                }
            },
        )
    }
}

/**
 * The PIN-gated "allow installs" flow, in the two steps the situation deserves: is this
 * temporary — and if so, for how long? "I don't know" opens the long window (8 h) with hourly
 * reminders on the parent phone from the first hour, and the block re-arms itself at the end.
 * Not-temporary is a policy change, which belongs in Device protection on the parent's phone —
 * a local policy edit here would be overwritten by the next sync.
 */
@Composable
private fun AllowInstallsDialog(
    watching: Boolean,
    windowOpen: Boolean,
    onPick: (durationMs: Long) -> Unit,
    onReblock: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Step 1 asks "temporary?"; "yes" advances, "no" swaps in the permanent-path hint.
    var step by remember { mutableStateOf(if (windowOpen) Step.DURATION else Step.TEMPORARY) }

    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (watching) R.string.pause_watch_title else R.string.allow_installs_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spacing.sm)) {
                when (step) {
                    Step.TEMPORARY -> Text(
                        stringResource(
                            if (watching) R.string.pause_watch_q_temporary else R.string.allow_installs_q_temporary,
                        ),
                    )
                    Step.PERMANENT_HINT -> Text(
                        stringResource(
                            if (watching) {
                                R.string.pause_watch_permanent_hint
                            } else {
                                R.string.allow_installs_permanent_hint
                            },
                        ),
                    )
                    Step.DURATION -> {
                        Text(stringResource(R.string.allow_installs_duration_q))
                        DurationOption(stringResource(R.string.allow_installs_10)) {
                            onPick(DeviceRestrictions.INSTALL_EXEMPTION_SHORT_MS)
                        }
                        DurationOption(stringResource(R.string.allow_installs_30)) {
                            onPick(DeviceRestrictions.INSTALL_EXEMPTION_MEDIUM_MS)
                        }
                        DurationOption(
                            stringResource(R.string.allow_installs_unsure),
                            supporting = stringResource(
                                if (watching) R.string.pause_watch_unsure_hint else R.string.allow_installs_unsure_hint,
                            ),
                        ) { onPick(DeviceRestrictions.INSTALL_EXEMPTION_UNSURE_MS) }
                        if (windowOpen) {
                            DurationOption(
                                stringResource(
                                    if (watching) R.string.pause_watch_resume else R.string.allow_installs_reblock,
                                ),
                            ) { onReblock() }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (step == Step.TEMPORARY) {
                TextButton(onClick = { step = Step.DURATION }) {
                    Text(stringResource(R.string.allow_installs_temp_yes))
                }
            }
        },
        dismissButton = {
            when (step) {
                Step.TEMPORARY -> TextButton(onClick = { step = Step.PERMANENT_HINT }) {
                    Text(stringResource(R.string.allow_installs_temp_no))
                }
                else -> TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
            }
        },
    )
}

private enum class Step { TEMPORARY, PERMANENT_HINT, DURATION }

/** One tappable duration row inside [AllowInstallsDialog]. */
@Composable
private fun DurationOption(label: String, supporting: String? = null, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = Tokens.spacing.sm),
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
        if (supporting != null) {
            Text(
                supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * A destructive action's card: same shape as [NavCard] but in the error colour, because the
 * two actions that use it (leaving child mode, releasing the device) can't be undone from
 * this phone.
 */
@Composable
private fun DangerCard(title: String, description: String, onClick: () -> Unit) {
    val spacing = Tokens.spacing
    val color = MaterialTheme.colorScheme.error
    WalcottCard(onClick = onClick, color = color.copy(alpha = 0.10f)) {
        Column(Modifier.padding(spacing.lg)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = color)
            Text(description, style = MaterialTheme.typography.bodySmall, color = color)
        }
    }
}

/**
 * Asks for the parent PIN before an irreversible local action, with the same brute-force
 * lockout as every other PIN entry (see [WalcottViewModel.verifyPin]).
 */
@Composable
private fun PinConfirmDialog(
    viewModel: WalcottViewModel,
    title: String,
    message: String,
    confirmLabel: String,
    busy: Boolean = false,
    onDismiss: () -> Unit,
    onConfirmed: () -> Unit,
) {
    val spacing = Tokens.spacing
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }
    val wrongPin = stringResource(R.string.pin_incorrect)
    val lockedFmt = stringResource(R.string.pin_locked)
    val noPin = stringResource(R.string.release_device_no_pin)

    WalcottAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = {
            Column {
                Text(message)
                PinEntryField(
                    value = pin,
                    onValueChange = { pin = it; pinError = null },
                    label = stringResource(R.string.pin_label),
                    maxLength = es.makensi.android.walcott.data.Pin.MAX_LENGTH,
                    enabled = !busy,
                    isError = pinError != null,
                    autoFocus = true,
                    modifier = Modifier.fillMaxWidth().padding(top = spacing.md),
                )
                pinError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = pin.isNotEmpty() && !busy, onClick = {
                scope.launch {
                    when (val result = viewModel.verifyPin(pin)) {
                        is PinResult.Ok -> onConfirmed()
                        is PinResult.Wrong -> { pinError = wrongPin; pin = "" }
                        is PinResult.Locked -> {
                            pinError = lockedFmt.format(((result.remainingMs + 59_999) / 60_000).toInt())
                            pin = ""
                        }
                        // Nothing to check against — the family never set a PIN. Rejecting
                        // every entry as "wrong" is what used to wall this door up for good.
                        is PinResult.NotSet -> pinError = noPin
                    }
                }
            }) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun UpdateWifiOnlyCard(enabled: Boolean, onToggle: (Boolean) -> Unit) {
    val spacing = Tokens.spacing
    WalcottCard {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.update_wifi_only_title), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(R.string.update_wifi_only_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(spacing.sm))
            Switch(checked = enabled, onCheckedChange = onToggle)
        }
    }
}

/**
 * Manual light/dark choice, stored on this device only — a display preference, not policy,
 * so it never syncs to the family.
 */
@Composable
private fun ThemeCard() {
    val spacing = Tokens.spacing
    val context = androidx.compose.ui.platform.LocalContext.current
    val themeStore = (context.applicationContext as WalcottApplication).themeStore
    val mode by themeStore.mode.collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
    val scope = rememberCoroutineScope()
    WalcottCard {
        Column(Modifier.padding(spacing.lg)) {
            Text(stringResource(R.string.theme_title), style = MaterialTheme.typography.titleSmall)
            Row(
                Modifier.padding(top = spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                ThemeMode.entries.forEach { candidate ->
                    ChoiceChip(
                        selected = mode == candidate,
                        onClick = { scope.launch { themeStore.setMode(candidate) } },
                        label = stringResource(
                            when (candidate) {
                                ThemeMode.SYSTEM -> R.string.theme_system
                                ThemeMode.LIGHT -> R.string.theme_light
                                ThemeMode.DARK -> R.string.theme_dark
                            },
                        ),
                    )
                }
            }
        }
    }
}
