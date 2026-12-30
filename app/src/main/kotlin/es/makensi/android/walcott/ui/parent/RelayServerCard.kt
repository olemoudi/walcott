package es.makensi.android.walcott.ui.parent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.RelayServer
import es.makensi.android.walcott.sync.SyncManager
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.FlushTextButtonPadding
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.launch

/**
 * The relay this family's phones talk through, and — when it is refusing them — the reason to
 * care about it at all.
 *
 * Changed freely before the first child is enrolled; after that, by moving the whole family (see
 * [SyncManager.migrateRelay]). Below it, the backups the phones fall back on when it stops
 * answering, and the re-connection code for a phone that can reach none of them.
 */
@Composable
fun RelayServerCard(viewModel: WalcottViewModel) {
    val spacing = Tokens.spacing
    val scope = rememberCoroutineScope()
    val server by viewModel.relayServer.collectAsStateWithLifecycle()
    val health by viewModel.publishHealth.collectAsStateWithLifecycle()
    val tooLarge by viewModel.policyTooLarge.collectAsStateWithLifecycle()
    val migration by viewModel.relayMigration.collectAsStateWithLifecycle()
    val ledger by viewModel.publishedToday.collectAsStateWithLifecycle()
    val children by viewModel.children.collectAsStateWithLifecycle()
    val plan by viewModel.relayPlan.collectAsStateWithLifecycle()
    val relayHealth by viewModel.relayHealth.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf(false) }
    var addingBackup by remember { mutableStateOf(false) }
    val showingCode by viewModel.repointOpen.collectAsStateWithLifecycle()
    val attention by viewModel.relayAttention.collectAsStateWithLifecycle()
    val switchOpen by viewModel.relaySwitchOpen.collectAsStateWithLifecycle()
    val switchProgress by viewModel.relaySwitchProgress.collectAsStateWithLifecycle()
    val primaryRefused = relayHealth.relays[server]?.let {
        it.failure == es.makensi.android.walcott.sync.RelayFailure.AUTH && it.lastFailureMs > it.lastProofMs
    } == true

    WalcottCard(onClick = { editing = true }) {
        Column(Modifier.padding(spacing.lg)) {
            Text(stringResource(R.string.relay_title), style = MaterialTheme.typography.titleSmall)
            Text(
                server,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = spacing.xs),
            )
            if (plan.tokenFor(server).isNotEmpty()) {
                Text(
                    stringResource(R.string.relay_with_token),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                stringResource(R.string.relay_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = spacing.sm),
            )
            // The rules being too big to send is reported HERE, next to the relay, because that is
            // what it looks like from the outside: a channel that refuses everything. It is also
            // the one cause the parent cannot fix by waiting, so it gets said first.
            // A move in flight, and who has not followed yet. The one thing worth saying on this
            // card while it lasts: until every phone has moved, the old relay is still carrying
            // this family, and a phone that never moves has to be noticed rather than assumed.
            // How much of the hosted relay's day this family has spent: this phone, and every phone
            // that reported a count for the same UTC day. On the hosted relay only, where the limit
            // is real and shared by every phone behind one router.
            if (es.makensi.android.walcott.sync.RelayServer.keepsLargeMessages(server)) {
                val day = es.makensi.android.walcott.sync.LedgerDay.utcDayOf(System.currentTimeMillis())
                val own = ledger.on(System.currentTimeMillis()).sent
                Text(
                    stringResource(R.string.relay_sent_today, es.makensi.android.walcott.sync.FamilyQuota.familySentToday(own, children, day), own),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = spacing.sm),
                )
            }
            migration?.let {
                Text(
                    stringResource(R.string.relay_migrating, it.to, it.moved, it.total),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = spacing.sm),
                )
                // Phones that tried and could not find the family there. They stay on the old
                // relay, which is kept open for them, and the way to have one address again is
                // moving the family back — said here, with the address to type.
                if (it.stranded > 0) {
                    Text(
                        pluralStringResource(R.plurals.relay_stranded, it.stranded, it.stranded, it.from),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = spacing.xs),
                    )
                }
            }
            // Refused, not unreachable: the relay wants credentials — the one cause that a token,
            // typed into this card, fixes.
            if (primaryRefused) {
                Text(
                    stringResource(R.string.relay_refused_auth),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = spacing.sm),
                )
            }
            RelayAttention(
                attention = attention,
                switching = switchProgress?.done == false,
                onSwitch = viewModel::openRelaySwitch,
            )
            BackupRelays(
                backups = plan.backups(server),
                health = relayHealth.relays,
                canAdd = plan.relays.size < es.makensi.android.walcott.sync.RelayPlan.MAX_RELAYS,
                onAdd = { addingBackup = true },
                onRemove = { url -> scope.launch { viewModel.removeBackupRelay(url) } },
                onShowCode = viewModel::openRepointCode,
            )
            if (tooLarge || health.failing) {
                val color = MaterialTheme.colorScheme.error
                Row(
                    Modifier.fillMaxWidth().padding(top = spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = color, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(spacing.sm))
                    Text(
                        stringResource(
                            when {
                                tooLarge -> R.string.relay_policy_too_large
                                health.rateLimited -> R.string.relay_rate_limited
                                else -> R.string.relay_failing
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = color,
                    )
                }
            }
        }
    }

    if (editing) {
        RelayServerDialog(
            current = server,
            onDismiss = { editing = false },
            onSave = { typed, token ->
                // The same server with a token is the family's credentials changing, which every
                // phone has to be told about: a "move" to where they already are.
                val normalized = RelayServer.normalize(typed, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
                if (normalized == server) {
                    viewModel.migrateRelay(typed, token)
                } else {
                    viewModel.setRelayServer(typed).also { result ->
                        if (result == SyncManager.RelayChangeResult.OK && token.isNotEmpty() && normalized != null) {
                            viewModel.addBackupRelay(normalized, token, RelayServer.keepsLargeMessages(normalized))
                        }
                    }
                }
            },
            onMigrate = { typed, token -> viewModel.migrateRelay(typed, token) },
            blockers = { typed, token -> viewModel.relayMoveBlockers(typed, token) },
            hasToken = plan.tokenFor(server).isNotEmpty(),
            onClearToken = { viewModel.clearRelayToken() },
            scopeLaunch = { block -> scope.launch { block() } },
        )
    }
    if (addingBackup) {
        AddBackupRelayDialog(viewModel, onDismiss = { addingBackup = false })
    }
    if (switchOpen) {
        RelaySwitchSheet(viewModel, onDismiss = viewModel::closeRelaySwitch)
    }
    if (showingCode) {
        val code by viewModel.repointCode.collectAsStateWithLifecycle()
        RepointCodeDialog(code, onDismiss = viewModel::closeRepointCode)
    }
}

/**
 * What is wrong with the relay itself, if anything, and the way to another one (see
 * [RelaySwitchSheet]): failing — the same thing the urgent notice says — or every phone silent
 * while it answers, which is only said here; and a switch in progress, to watch the phones follow.
 */
@Composable
private fun RelayAttention(
    attention: es.makensi.android.walcott.sync.RelaySwitchPrompt.Level,
    switching: Boolean,
    onSwitch: () -> Unit,
) {
    val spacing = Tokens.spacing
    // A relay failing outranks a switch in progress: the switch may be what went wrong.
    val line = when {
        attention == es.makensi.android.walcott.sync.RelaySwitchPrompt.Level.URGENT -> R.string.relay_attention_failing
        switching -> R.string.relay_switch_in_progress
        attention == es.makensi.android.walcott.sync.RelaySwitchPrompt.Level.CHILDREN_SILENT -> R.string.relay_attention_children_silent
        else -> null
    }
    Column(Modifier.fillMaxWidth().padding(top = spacing.sm)) {
        line?.let {
            Text(
                stringResource(it),
                style = MaterialTheme.typography.bodySmall,
                color = if (it == R.string.relay_attention_failing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (attention == es.makensi.android.walcott.sync.RelaySwitchPrompt.Level.URGENT) {
            androidx.compose.material3.Button(onClick = onSwitch, modifier = Modifier.padding(top = spacing.xs)) {
                Text(stringResource(R.string.relay_switch_open))
            }
        } else {
            TextButton(onClick = onSwitch) {
                Text(stringResource(if (switching) R.string.relay_switch_see_phones else R.string.relay_switch_open))
            }
        }
    }
}

/**
 * The family's own backup relays (see [es.makensi.android.walcott.sync.RelayPlan]) — offered first when the
 * family has to switch, before the public mirrors — each with what this phone last learned of it,
 * and the re-connection code for a phone that can reach none of them.
 */
@Composable
private fun BackupRelays(
    backups: List<es.makensi.android.walcott.sync.RelaySpec>,
    health: Map<String, es.makensi.android.walcott.sync.RelayHealth>,
    canAdd: Boolean,
    onAdd: () -> Unit,
    onRemove: (String) -> Unit,
    onShowCode: () -> Unit,
) {
    val spacing = Tokens.spacing
    Column(Modifier.fillMaxWidth().padding(top = spacing.md)) {
        Text(stringResource(R.string.relay_backups_title), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.relay_backups_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = spacing.xs),
        )
        backups.forEach { spec ->
            val known = health[spec.url]
            val status = when {
                known == null || (known.lastProofMs == 0L && known.lastFailureMs == 0L) -> R.string.relay_status_unknown
                known.lastProofMs >= known.lastFailureMs -> R.string.relay_status_ok
                known.failure == es.makensi.android.walcott.sync.RelayFailure.AUTH || known.failure == es.makensi.android.walcott.sync.RelayFailure.QUOTA ->
                    R.string.relay_status_refused
                else -> R.string.relay_status_unreachable
            }
            Row(Modifier.fillMaxWidth().padding(top = spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(spec.url, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        listOfNotNull(
                            stringResource(status),
                            stringResource(R.string.relay_with_token).takeIf { spec.token.isNotEmpty() },
                        ).joinToString(". "),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (status == R.string.relay_status_ok || status == R.string.relay_status_unknown) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
                IconButton(onClick = { onRemove(spec.url) }) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.relay_backup_remove, spec.url))
                }
            }
        }
        Column(Modifier.padding(top = spacing.xs)) {
            if (canAdd) TextButton(onClick = onAdd, contentPadding = FlushTextButtonPadding) { Text(stringResource(R.string.relay_backup_add)) }
            TextButton(onClick = onShowCode, contentPadding = FlushTextButtonPadding) { Text(stringResource(R.string.relay_repoint_show)) }
        }
    }
}

/**
 * Adds a backup relay after asking it the question the phones will: does it answer this family?
 * A relay that does not is still addable — it may be one the family is about to set up — but only
 * once the parent has been told what the probe found.
 */
@Composable
private fun AddBackupRelayDialog(viewModel: WalcottViewModel, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var large by remember { mutableStateOf(false) }
    var largeTouched by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    // Set once a probe has failed for these exact inputs: the next tap adds without asking again.
    var probedFailing by remember { mutableStateOf(false) }

    fun add() {
        busy = true
        scope.launch {
            when (viewModel.addBackupRelay(url, token, large)) {
                SyncManager.RelayChangeResult.OK -> onDismiss()
                else -> error = R.string.relay_error_invalid
            }
            busy = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.relay_backup_add_title)) },
        text = {
            Column {
                Text(stringResource(R.string.relay_backup_add_help), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        error = null
                        probedFailing = false
                        // Until the parent says otherwise, what is known of the server they typed.
                        if (!largeTouched) {
                            large = RelayServer.normalize(it, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
                                ?.let(RelayServer::keepsLargeMessages) == true
                        }
                    },
                    label = { Text(stringResource(R.string.relay_field_label)) },
                    singleLine = true,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth().padding(top = Tokens.spacing.md),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it.trim(); error = null; probedFailing = false },
                    label = { Text(stringResource(R.string.relay_token_label)) },
                    singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().padding(top = Tokens.spacing.sm),
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = Tokens.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = large, onCheckedChange = { large = it; largeTouched = true })
                    Text(stringResource(R.string.relay_large_messages), style = MaterialTheme.typography.bodySmall)
                }
                error?.let {
                    Text(
                        stringResource(it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = Tokens.spacing.xs),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && url.isNotBlank(),
                onClick = {
                    if (probedFailing) {
                        add()
                        return@TextButton
                    }
                    busy = true
                    scope.launch {
                        when (viewModel.probeRelay(url, token)) {
                            SyncManager.RelayProbe.OK -> add()
                            SyncManager.RelayProbe.INVALID -> error = R.string.relay_error_invalid
                            SyncManager.RelayProbe.REFUSED -> { error = R.string.relay_probe_refused; probedFailing = true }
                            SyncManager.RelayProbe.UNREACHABLE -> { error = R.string.relay_probe_unreachable; probedFailing = true }
                            SyncManager.RelayProbe.NO_NETWORK -> { error = R.string.relay_probe_offline; probedFailing = true }
                        }
                        if (error != null) busy = false
                    }
                },
            ) {
                Text(stringResource(if (probedFailing) R.string.relay_backup_add_anyway else R.string.relay_backup_check_add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/**
 * The re-connection code (see [es.makensi.android.walcott.sync.RepointCode]), from a plan edition minted for it
 * when the dialog opened (see [WalcottViewModel.openRepointCode]), so it is always newer than what
 * any child holds. Drawn off the main thread.
 */
@Composable
private fun RepointCodeDialog(code: String?, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.relay_repoint_title)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.relay_repoint_body), style = MaterialTheme.typography.bodySmall)
                val bitmap = code?.let { es.makensi.android.walcott.ui.qr.rememberQrBitmap(it, size = 240.dp) }
                if (bitmap != null) {
                    androidx.compose.foundation.Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        modifier = Modifier.padding(top = Tokens.spacing.md).size(240.dp),
                    )
                } else {
                    androidx.compose.material3.CircularProgressIndicator(Modifier.padding(Tokens.spacing.xl))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
private fun RelayServerDialog(
    current: String,
    onDismiss: () -> Unit,
    onSave: suspend (String, String) -> SyncManager.RelayChangeResult,
    onMigrate: suspend (String, String) -> SyncManager.RelayChangeResult,
    blockers: suspend (String, String) -> List<String>,
    hasToken: Boolean,
    onClearToken: suspend () -> SyncManager.RelayChangeResult,
    scopeLaunch: (suspend () -> Unit) -> Unit,
) {
    var typed by remember { mutableStateOf(current) }
    // Empty, not the current relay's token: a token typed for one server must never be sent to
    // another, and a blank field keeps whatever the plan already holds (see SyncManager.migrateRelay).
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<Int?>(null) }
    // The phones that would be left behind, named, when a move is refused for them.
    var tooOld by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    // Set when the plain change is refused because children are enrolled: the move is possible,
    // but it is a migration of the whole family and it is asked for in those words.
    var offerMigration by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.relay_title)) },
        text = {
            Column {
                Text(stringResource(R.string.relay_dialog_help), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it; error = null },
                    label = { Text(stringResource(R.string.relay_field_label)) },
                    singleLine = true,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth().padding(top = Tokens.spacing.md),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it.trim(); error = null },
                    label = { Text(stringResource(R.string.relay_token_label)) },
                    singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().padding(top = Tokens.spacing.sm),
                )
                error?.let {
                    Text(
                        if (it == R.string.relay_error_too_old) {
                            stringResource(it, tooOld.joinToString())
                        } else {
                            stringResource(it)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = Tokens.spacing.xs),
                    )
                }
                TextButton(
                    onClick = { typed = RelayServer.DEFAULT; error = null },
                    modifier = Modifier.padding(top = Tokens.spacing.xs),
                ) {
                    Text(stringResource(R.string.relay_use_default))
                }
                // A blank token field keeps the token the plan holds; taking it away is its own act.
                if (hasToken) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scopeLaunch {
                                if (onClearToken() == SyncManager.RelayChangeResult.OK) onDismiss()
                                busy = false
                            }
                        },
                    ) {
                        Text(stringResource(R.string.relay_remove_token))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    scopeLaunch {
                        when (onSave(typed, token)) {
                            SyncManager.RelayChangeResult.OK -> onDismiss()
                            SyncManager.RelayChangeResult.INVALID -> error = R.string.relay_error_invalid
                            // Not a dead end any more: the family CAN move, it just has to take
                            // its children with it, which is a different button.
                            SyncManager.RelayChangeResult.HAS_CHILDREN -> offerMigration = true
                            SyncManager.RelayChangeResult.MIGRATION_RUNNING ->
                                error = R.string.relay_error_migrating
                            SyncManager.RelayChangeResult.TOO_OLD -> {
                                tooOld = blockers(typed, token)
                                error = R.string.relay_error_too_old
                            }
                        }
                        busy = false
                    }
                },
            ) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) }
        },
    )

    if (offerMigration) {
        AlertDialog(
            onDismissRequest = { offerMigration = false },
            title = { Text(stringResource(R.string.relay_migrate_title)) },
            text = { Text(stringResource(R.string.relay_migrate_body, typed)) },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scopeLaunch {
                            when (onMigrate(typed, token)) {
                                SyncManager.RelayChangeResult.OK -> {
                                    offerMigration = false
                                    onDismiss()
                                }
                                SyncManager.RelayChangeResult.INVALID -> error = R.string.relay_error_invalid
                                SyncManager.RelayChangeResult.MIGRATION_RUNNING ->
                                    error = R.string.relay_error_migrating
                                SyncManager.RelayChangeResult.HAS_CHILDREN -> error = R.string.relay_error_locked
                                // Named, so the parent knows which phones to update first.
                                SyncManager.RelayChangeResult.TOO_OLD -> {
                                    tooOld = blockers(typed, token)
                                    error = R.string.relay_error_too_old
                                }
                            }
                            if (error != null) offerMigration = false
                            busy = false
                        }
                    },
                ) { Text(stringResource(R.string.relay_migrate_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { offerMigration = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}
