package es.makensi.android.walcott.ui.parent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.SyncManager
import es.makensi.android.walcott.sync.SyncNotifications
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.theme.Tokens

/**
 * Where the family chooses another relay when its own has died (see [SyncManager.switchRelay]),
 * and then watches its phones follow.
 *
 * The choices are the family's configured backups, then the public mirrors, each probed the moment
 * this opens — the only time a mirror hears from this family outside a switch. The recommended one
 * is the first that answers and can carry this family's rules. Once chosen, the order goes out
 * first, and the screen becomes the list of phones: moved, or waiting since they were last heard.
 */
@Composable
fun RelaySwitchSheet(viewModel: WalcottViewModel, onDismiss: () -> Unit) {
    val progress by viewModel.relaySwitchProgress.collectAsStateWithLifecycle()
    val motion = Tokens.motion
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            AnimatedContent(
                targetState = progress == null,
                transitionSpec = { fadeIn(tween(motion.medium, easing = motion.emphasized)) togetherWith fadeOut(tween(motion.fast)) },
                label = "relay-switch",
            ) { choosing ->
                if (choosing) {
                    SwitchChooser(viewModel, onDismiss)
                } else {
                    progress?.let { SwitchProgressView(it, viewModel, onDismiss) }
                }
            }
        }
    }
}

@Composable
private fun SwitchChooser(viewModel: WalcottViewModel, onDismiss: () -> Unit) {
    val spacing = Tokens.spacing
    val candidates by viewModel.switchCandidates.collectAsStateWithLifecycle()
    val rulesFit by viewModel.rulesFitOneMessage.collectAsStateWithLifecycle()
    val server by viewModel.relayServer.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf<SyncManager.SwitchCandidate?>(null) }
    // Held by the ViewModel: the switch outlives this part of the screen, which is replaced by the
    // progress the moment the switch is recorded.
    val switching by viewModel.switchBusy.collectAsStateWithLifecycle()
    val failure by viewModel.switchOutcome.collectAsStateWithLifecycle()

    // The first that answers and can carry the rules: large messages, unless they fit in one.
    val recommended = candidates?.firstOrNull { it.probe == SyncManager.RelayProbe.OK && (it.spec.largeMessages || rulesFit) }

    Column(Modifier.fillMaxSize().padding(horizontal = spacing.screen)) {
        Text(
            stringResource(R.string.relay_switch_title),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(top = spacing.xl),
        )
        Text(
            stringResource(R.string.relay_switch_desc, SyncNotifications.hostOf(server)),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = spacing.sm),
        )
        failure?.let {
            Text(
                when (it) {
                    is SyncManager.SwitchOutcome.TooOld -> stringResource(R.string.relay_error_too_old, it.phones.joinToString())
                    is SyncManager.SwitchOutcome.NotUsable -> stringResource(
                        when (it.probe) {
                            SyncManager.RelayProbe.REFUSED -> R.string.relay_probe_refused
                            SyncManager.RelayProbe.NO_NETWORK -> R.string.relay_probe_offline
                            else -> R.string.relay_switch_probe_failed
                        },
                    )
                    else -> stringResource(R.string.relay_error_invalid)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = spacing.sm),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(top = spacing.md)) {
            val list = candidates
            if (list == null || switching) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Text(
                        stringResource(if (switching) R.string.relay_switch_switching else R.string.relay_switch_checking),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = spacing.sm),
                    )
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
                    items(list, key = { it.spec.url }) { candidate ->
                        CandidateRow(
                            candidate,
                            recommended = candidate == recommended,
                            fits = candidate.spec.largeMessages || rulesFit,
                            onClick = { confirming = candidate },
                        )
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(vertical = spacing.md),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = viewModel::refreshSwitchCandidates, enabled = !switching) {
                Text(stringResource(R.string.relay_switch_check_again))
            }
            TextButton(onClick = onDismiss, enabled = !switching) { Text(stringResource(R.string.action_close)) }
        }
    }

    confirming?.let { candidate ->
        val fits = candidate.spec.largeMessages || rulesFit
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(stringResource(R.string.relay_switch_confirm_title, SyncNotifications.hostOf(candidate.spec.url))) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
                    Text(stringResource(R.string.relay_switch_confirm_body), style = MaterialTheme.typography.bodyMedium)
                    if (!fits) {
                        Text(
                            stringResource(R.string.relay_switch_too_small),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = null
                    viewModel.switchRelay(candidate.spec)
                }) { Text(stringResource(R.string.relay_switch_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

@Composable
private fun CandidateRow(
    candidate: SyncManager.SwitchCandidate,
    recommended: Boolean,
    fits: Boolean,
    onClick: () -> Unit,
) {
    val spacing = Tokens.spacing
    val ok = candidate.probe == SyncManager.RelayProbe.OK
    val accent = if (recommended) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    WalcottCard(
        onClick = onClick,
        color = if (recommended) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (ok) Icons.Outlined.Public else Icons.Outlined.CloudOff,
                contentDescription = null,
                tint = if (ok) accent else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(SyncNotifications.hostOf(candidate.spec.url), style = MaterialTheme.typography.titleSmall)
                val status = stringResource(
                    when (candidate.probe) {
                        SyncManager.RelayProbe.OK -> R.string.relay_status_ok
                        SyncManager.RelayProbe.REFUSED -> R.string.relay_status_refused
                        else -> R.string.relay_status_unreachable
                    },
                )
                val details = listOfNotNull(
                    stringResource(R.string.relay_switch_recommended).takeIf { recommended },
                    stringResource(R.string.relay_switch_yours).takeIf { candidate.configured },
                    status,
                    stringResource(if (fits) R.string.relay_switch_fits else R.string.relay_switch_small),
                )
                Text(
                    details.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ok && fits) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun SwitchProgressView(progress: SyncManager.SwitchProgress, viewModel: WalcottViewModel, onDismiss: () -> Unit) {
    val spacing = Tokens.spacing
    val moved = progress.devices.count { it.moved }
    Column(Modifier.fillMaxSize().padding(horizontal = spacing.screen)) {
        Text(
            stringResource(
                when {
                    progress.expired -> R.string.relay_switch_expired_title
                    progress.done -> R.string.relay_switch_done_title
                    else -> R.string.relay_switch_progress_title
                },
                SyncNotifications.hostOf(progress.to),
            ),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(top = spacing.xl),
        )
        Text(
            if (progress.expired) {
                stringResource(R.string.relay_switch_expired_desc)
            } else if (progress.done) {
                stringResource(R.string.relay_switch_done_desc)
            } else {
                pluralStringResource(R.plurals.relay_switch_progress_desc, progress.devices.size, moved, progress.devices.size)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = spacing.sm),
        )
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().padding(top = spacing.md),
            verticalArrangement = Arrangement.spacedBy(spacing.sm),
        ) {
            items(progress.devices, key = { it.deviceId }) { device ->
                DeviceMoveRow(device, ended = progress.done, onIgnore = { viewModel.ignoreForSwitch(device.deviceId) })
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = spacing.md), horizontalArrangement = Arrangement.End) {
            if (progress.done) {
                Button(onClick = { viewModel.dismissRelaySwitch() }) { Text(stringResource(R.string.relay_switch_finish)) }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
            }
        }
    }
}

@Composable
private fun DeviceMoveRow(device: SyncManager.SwitchDevice, ended: Boolean, onIgnore: () -> Unit) {
    val spacing = Tokens.spacing
    WalcottCard(color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.padding(horizontal = spacing.lg, vertical = spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (device.moved) Icons.Outlined.CheckCircle else Icons.Outlined.HourglassEmpty,
                contentDescription = null,
                tint = if (device.moved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(device.name, style = MaterialTheme.typography.titleSmall)
                val line = when {
                    device.moved -> stringResource(R.string.relay_switch_moved)
                    device.ignored -> stringResource(R.string.relay_switch_ignored)
                    ended -> stringResource(R.string.relay_switch_never_moved)
                    device.lastSeenMs > 0 -> stringResource(
                        R.string.relay_switch_waiting,
                        android.text.format.DateUtils.getRelativeTimeSpanString(device.lastSeenMs).toString(),
                    )
                    else -> stringResource(R.string.relay_switch_waiting_never)
                }
                Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!device.moved && !device.ignored && !ended) {
                TextButton(onClick = onIgnore) { Text(stringResource(R.string.relay_switch_ignore)) }
            }
        }
    }
}
