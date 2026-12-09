package es.makensi.android.walcott.ui.parent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.OtherSpace
import es.makensi.android.walcott.ui.components.WalcottAlertDialog
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.theme.Tokens

/**
 * A second user or a cloned-apps profile on a member's phone, which none of the rules reach (see
 * [es.makensi.android.walcott.sync.ChildSnapshot.otherSpaces]): what is in it, how to remove it on the phone, and
 * — for a phone new enough and a space the phone could name — the remote "Remove it", asked first
 * because everything in it goes with it.
 */
@Composable
fun OtherSpaceCard(
    name: String,
    space: OtherSpace,
    /** Whether the phone understands the remote removal (see RemoteAction.canRemoveSpaces). */
    canRemove: Boolean,
    /** A removal of this space is queued and has not been answered yet. */
    removing: Boolean,
    onRemove: () -> Unit,
) {
    val spacing = Tokens.spacing
    val color = MaterialTheme.colorScheme.error
    var confirming by remember { mutableStateOf(false) }
    WalcottCard(color = color.copy(alpha = 0.12f)) {
        Column(Modifier.padding(spacing.lg), verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(spacing.md))
                Text(
                    stringResource(R.string.other_space_title, name),
                    style = MaterialTheme.typography.titleSmall,
                    color = color,
                )
            }
            Text(
                if (space.apps.isEmpty()) {
                    stringResource(R.string.other_space_no_apps)
                } else {
                    stringResource(R.string.other_space_apps, space.apps.joinToString())
                },
                style = MaterialTheme.typography.bodyMedium,
                color = color,
            )
            Text(
                stringResource(
                    if (space.kind == OtherSpace.KIND_USER) R.string.other_space_how_user else R.string.other_space_how_profile,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = color,
            )
            when {
                !canRemove -> Text(
                    stringResource(R.string.other_space_old_child, name),
                    style = MaterialTheme.typography.bodySmall,
                    color = color,
                )
                space.serial < 0 -> Unit
                removing -> Text(
                    stringResource(R.string.other_space_removing),
                    style = MaterialTheme.typography.bodySmall,
                    color = color,
                )
                else -> Button(
                    onClick = { confirming = true },
                    colors = ButtonDefaults.buttonColors(containerColor = color),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.other_space_remove)) }
            }
        }
    }

    if (confirming) {
        WalcottAlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.other_space_remove_confirm_title)) },
            text = { Text(stringResource(R.string.other_space_remove_confirm, name)) },
            confirmButton = {
                TextButton(onClick = { confirming = false; onRemove() }) {
                    Text(stringResource(R.string.other_space_remove_confirm_button))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}
