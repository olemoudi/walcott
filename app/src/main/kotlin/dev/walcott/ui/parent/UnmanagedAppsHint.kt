package dev.walcott.ui.parent

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.walcott.R
import dev.walcott.sync.InstalledAppInfo
import dev.walcott.ui.components.WalcottCard
import dev.walcott.ui.format.humanize
import dev.walcott.ui.theme.Tokens
import java.time.Duration

/**
 * The preinstalled apps this member used this week that their phone does not manage, beside the
 * rules that cannot close them.
 *
 * A bedtime or a spent day's total suspends what the phone manages, which is what the family
 * installed; a browser or video app that came with the phone only loses its network (see
 * `dev.walcott.rules.Curfew`). The parent decides whether that is enough — and the place they
 * decide it is here, where they set the rule, with the one tap that makes the phone manage the app
 * (see [dev.walcott.rules.AppPolicy.manageSystemApp]). The list is worked out by
 * [dev.walcott.data.ChildStats.unmanagedPreinstalled]; empty draws nothing.
 */
@Composable
fun UnmanagedAppsHint(
    name: String,
    apps: List<Pair<InstalledAppInfo, Long>>,
    onManage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (apps.isEmpty()) return
    val spacing = Tokens.spacing
    WalcottCard(modifier = modifier.animateContentSize()) {
        Column(Modifier.padding(spacing.lg), verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
            Text(stringResource(R.string.unmanaged_hint_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.unmanaged_hint_body, name),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            apps.forEach { (app, seconds) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            app.label,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            stringResource(R.string.unmanaged_hint_used, Duration.ofSeconds(seconds).humanize()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { onManage(app.packageName) }) {
                        Text(stringResource(R.string.unmanaged_hint_manage))
                    }
                }
            }
        }
    }
}
