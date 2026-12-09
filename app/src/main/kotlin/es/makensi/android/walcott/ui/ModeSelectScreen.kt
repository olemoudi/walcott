package es.makensi.android.walcott.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.SettingsBackupRestore
import androidx.compose.material.icons.outlined.SupervisorAccount
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.DeviceMode
import es.makensi.android.walcott.ui.components.WalcottAlertDialog
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.launch

/**
 * First-launch choice between parent and child mode. The parent card expands into the
 * family creation form; the child card just persists the mode — enrollment happens on
 * the child home by scanning a per-child QR.
 */
@Composable
fun ModeSelectScreen(
    viewModel: WalcottViewModel,
    onParentCreated: () -> Unit,
    onChildSelected: () -> Unit,
) {
    val spacing = Tokens.spacing
    val scope = rememberCoroutineScope()
    var parentExpanded by rememberSaveable { mutableStateOf(false) }
    var familyName by rememberSaveable { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    val defaultFamilyName = stringResource(R.string.family_default_name)
    val identity by viewModel.identity.collectAsStateWithLifecycle()

    // imePadding: the app's content insets leave the keyboard out, and the family-name field
    // sits low enough on a small phone to end up under it.
    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(spacing.screen),
        verticalArrangement = Arrangement.Center,
    ) {
        // A phone that was just freed lands here. Say so, and say what (if anything) could not
        // be given back — this is the one screen its owner is certain to see afterwards.
        if (identity.released) {
            ReleasedCard(identity.releaseReport)
            Spacer(Modifier.height(spacing.xl))
        }
        Text(
            stringResource(R.string.mode_select_title),
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            stringResource(R.string.mode_select_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = spacing.sm, bottom = spacing.xl),
        )

        ModeCard(
            icon = Icons.Outlined.SupervisorAccount,
            title = stringResource(R.string.mode_parent_card_title),
            description = stringResource(R.string.mode_parent_card_desc),
            selected = parentExpanded,
            onClick = { parentExpanded = !parentExpanded },
        )
        AnimatedVisibility(parentExpanded) {
            Column(Modifier.padding(top = spacing.md)) {
                OutlinedTextField(
                    value = familyName,
                    onValueChange = { familyName = it },
                    label = { Text(stringResource(R.string.family_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        creating = true
                        scope.launch {
                            viewModel.becomeParent(familyName.trim().ifBlank { defaultFamilyName })
                            onParentCreated()
                        }
                    },
                    enabled = !creating,
                    modifier = Modifier.fillMaxWidth().padding(top = spacing.md),
                ) {
                    // Creating the family generates keys in the Keystore — worth a beat of feedback.
                    if (creating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                    } else {
                        Text(stringResource(R.string.action_continue))
                    }
                }
            }
        }

        Spacer(Modifier.height(spacing.md))

        ModeCard(
            icon = Icons.Outlined.Face,
            title = stringResource(R.string.mode_child_card_title),
            description = stringResource(R.string.mode_child_card_desc),
            selected = false,
            onClick = {
                viewModel.setMode(DeviceMode.CHILD)
                onChildSelected()
            },
        )

        Spacer(Modifier.height(spacing.md))

        // Disaster recovery: a replaced parent phone loads the family backup file and the
        // whole family comes back — children keep obeying without being touched.
        RestoreBackupCard(viewModel, onRestored = onParentCreated)
    }
}

/** The release's last word on the device it left (see PanicRelease and DeviceHandback). */
@Composable
private fun ReleasedCard(report: List<String>) {
    val spacing = Tokens.spacing
    val context = androidx.compose.ui.platform.LocalContext.current
    WalcottCard(color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(spacing.lg)) {
            Text(stringResource(R.string.released_card_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.released_card_text),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = spacing.xs),
            )
            if (report.isNotEmpty()) {
                Text(
                    stringResource(R.string.released_card_report, report.joinToString()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = spacing.xs),
                )
            }
            TextButton(
                onClick = { es.makensi.android.walcott.enforcement.PanicRelease.requestUninstall(context) },
                modifier = Modifier.padding(top = spacing.xs),
            ) {
                Text(stringResource(R.string.release_uninstall_action))
            }
        }
    }
}

@Composable
private fun RestoreBackupCard(viewModel: WalcottViewModel, onRestored: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var backupText by remember { mutableStateOf<String?>(null) }
    // Set when a restore found this family live on another phone: file + passphrase, held so
    // confirming does not ask for it a second time.
    var takeover by remember { mutableStateOf<Pair<String, String>?>(null) }
    val readFailed = stringResource(R.string.backup_read_failed)

    // Accept any type: cloud providers often serve the .json as octet-stream or text.
    val openLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        // Opens straight at Documents/Walcott/ when the provider honours the hint, so the nightly
        // on-device copies are the first thing listed. Scoped storage forbids finding them
        // ourselves (see LocalBackupStore), and this is as close to that as Android allows.
        OpenBackupDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { String(it.readBytes()) }
                }.getOrNull()
            }
            if (text == null) {
                android.widget.Toast.makeText(context, readFailed, android.widget.Toast.LENGTH_LONG).show()
            } else {
                backupText = text
            }
        }
    }

    ModeCard(
        icon = Icons.Outlined.SettingsBackupRestore,
        title = stringResource(R.string.restore_card_title),
        description = stringResource(R.string.restore_card_desc),
        selected = false,
        onClick = { openLauncher.launch(arrayOf("*/*")) },
    )

    takeover?.let { (text, passphrase) ->
        TakeoverDialog(
            onDismiss = { takeover = null },
            onConfirm = {
                viewModel.restoreBackup(text, passphrase.toCharArray(), takeover = true) { result ->
                    takeover = null
                    if (result == es.makensi.android.walcott.sync.RestoreResult.OK) onRestored()
                }
            },
        )
    }

    backupText?.let { text ->
        RestorePassphraseDialog(
            fromPin = es.makensi.android.walcott.sync.FamilyBackup.keySourceOf(text) == es.makensi.android.walcott.sync.FamilyBackup.SOURCE_PIN,
            onDismiss = { backupText = null },
            onRestore = { passphrase, onError ->
                // Not `scope.launch`: the work has to outlive this composition (see the
                // ViewModel). A rotation here used to cancel the restore mid-write.
                viewModel.restoreBackup(text, passphrase.toCharArray()) { result ->
                    when (result) {
                        es.makensi.android.walcott.sync.RestoreResult.OK -> {
                            backupText = null
                            onRestored()
                        }
                        // The passphrase was right; the family is simply live somewhere else.
                        // Blaming the passphrase here would send a parent looking for a typo
                        // in the one thing that was correct.
                        es.makensi.android.walcott.sync.RestoreResult.ALREADY_MANAGED_ELSEWHERE -> {
                            takeover = text to passphrase
                            backupText = null
                        }
                        es.makensi.android.walcott.sync.RestoreResult.BAD_FILE -> onError()
                    }
                }
            },
        )
    }
}

/**
 * Secret prompt for a picked backup file; stays open with an error on a wrong one.
 *
 * [fromPin] switches the wording to the parent PIN, which is what the automatic on-device copies
 * are sealed with. Asking for "the passphrase" on a file that wants a 4-digit PIN is the kind of
 * small lie that makes someone give up on a recovery that would have worked.
 */
@Composable
internal fun RestorePassphraseDialog(
    fromPin: Boolean,
    onDismiss: () -> Unit,
    onRestore: (String, onError: () -> Unit) -> Unit,
) {
    val spacing = Tokens.spacing
    var passphrase by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }

    WalcottAlertDialog(
        onDismissRequest = { if (!restoring) onDismiss() },
        title = { Text(stringResource(if (fromPin) R.string.restore_pin_title else R.string.restore_pass_title)) },
        text = {
            Column {
                // A PIN-sealed copy asks in boxes, a passphrase in a field with an eye: the
                // shape of the question is half of telling somebody which secret is wanted.
                if (fromPin) {
                    es.makensi.android.walcott.ui.components.PinEntryField(
                        value = passphrase,
                        onValueChange = { passphrase = it; failed = false },
                        label = stringResource(R.string.restore_pin_label),
                        maxLength = es.makensi.android.walcott.data.Pin.MAX_LENGTH,
                        enabled = !restoring,
                        isError = failed,
                        autoFocus = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (failed) {
                        Text(
                            stringResource(R.string.restore_pin_failed),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = spacing.sm),
                        )
                    }
                } else {
                    es.makensi.android.walcott.ui.components.PassphraseField(
                        value = passphrase,
                        onValueChange = { passphrase = it; failed = false },
                        label = stringResource(R.string.backup_pass_label),
                        enabled = !restoring,
                        isError = failed,
                        supportingText = if (failed) stringResource(R.string.restore_failed) else null,
                        autoFocus = true,
                    )
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = passphrase.isNotEmpty() && !restoring,
                onClick = {
                    restoring = true
                    onRestore(passphrase) { failed = true; restoring = false }
                },
            ) {
                if (restoring) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(R.string.restore_action))
                }
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss, enabled = !restoring) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun ModeCard(
    icon: ImageVector,
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val spacing = Tokens.spacing
    WalcottCard(
        onClick = onClick,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
    ) {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(36.dp),
            )
            Spacer(Modifier.width(spacing.md))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * [ActivityResultContracts.OpenDocument] that asks the picker to start in the folder the nightly
 * backups live in. The hint is advisory — providers may ignore it — so the flow still works
 * unchanged when it lands somewhere else.
 */
internal class OpenBackupDocument : androidx.activity.result.contract.ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: android.content.Context, input: Array<String>): android.content.Intent =
        super.createIntent(context, input).apply {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                initialFolderUri()?.let { putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, it) }
            }
        }

    private fun initialFolderUri(): android.net.Uri? = runCatching {
        android.provider.DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:${es.makensi.android.walcott.sync.LocalBackupStore.FOLDER}",
        )
    }.getOrNull()
}

/**
 * Asked when a restore finds the family already live on another phone.
 *
 * The wording matters more than the buttons. Restoring is how a household tries to give a second
 * parent a phone, so the person in front of this dialog usually believes they are ADDING one —
 * and what they would actually be doing is taking the children off the phone that has them.
 */
@Composable
internal fun TakeoverDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    // How recently that phone spoke is what tells a phone lost last week from one in the next
    // room, and it is the parent who has to judge which this is (see SyncManager.probeLiveParent).
    val heardAtMs = remember { es.makensi.android.walcott.sync.SyncManager.lastLiveParentHeardAtMs }
    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.takeover_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spacing.sm)) {
                Text(stringResource(R.string.takeover_body))
                if (heardAtMs > 0) {
                    Text(
                        stringResource(
                            R.string.takeover_last_heard,
                            es.makensi.android.walcott.ui.format.relativeAge(heardAtMs, System.currentTimeMillis()),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.takeover_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
