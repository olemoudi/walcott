package es.makensi.android.walcott.ui.parent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.data.FamilyRule
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.ChoiceChip
import es.makensi.android.walcott.ui.components.CustomValueChip
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.components.WalcottTopBar
import es.makensi.android.walcott.ui.theme.Tokens

/**
 * Family-wide location defaults: how often every child device reports, and whether the
 * 48h history is kept. Individual children inherit these unless their detail screen
 * switches on a per-child customization.
 */
@Composable
fun LocationSettingsScreen(
    viewModel: WalcottViewModel,
    onBack: () -> Unit,
    /**
     * Opens one member's own rules, for the note that says who is not following a family
     * rule. Null on a phone with nowhere to send them (see [OverriddenNote]).
     */
    onOpenMemberRules: ((String) -> Unit)? = null,
) {
    val spacing = Tokens.spacing
    val settings by viewModel.settings.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize()) {
        WalcottTopBar(stringResource(R.string.nav_location_title), onBack)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = spacing.screen),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            Text(
                stringResource(R.string.location_family_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            WalcottCard {
                Column(Modifier.padding(spacing.lg)) {
                    Text(stringResource(R.string.tracking_periodic_title), style = MaterialTheme.typography.titleSmall)
                    TrackingIntervalChips(
                        selected = settings.trackingIntervalMinutes,
                        onSelect = { viewModel.setFamilyTrackingInterval(it) },
                    )
                    // Spaced from the chips above and the warning below: this card's column has no
                    // arrangement of its own, so the tinted note sat flush against both.
                    OverriddenNote(
                        settings,
                        FamilyRule.TRACKING_INTERVAL,
                        Modifier.padding(top = spacing.xs, bottom = spacing.sm),
                        onOpenMemberRules = onOpenMemberRules,
                    )
                    Text(
                        stringResource(R.string.tracking_battery_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(top = spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.location_history_title), style = MaterialTheme.typography.titleSmall)
                            Text(
                                stringResource(R.string.location_history_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(spacing.sm))
                        Switch(
                            checked = settings.locationHistoryEnabled,
                            onCheckedChange = { viewModel.setFamilyLocationHistory(it) },
                        )
                    }
                    OverriddenNote(
                        settings,
                        FamilyRule.LOCATION_HISTORY,
                        Modifier.padding(top = spacing.sm),
                        onOpenMemberRules = onOpenMemberRules,
                    )
                }
            }
        }
    }
}

/** Interval chips shared by the family defaults and the per-child override editor. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrackingIntervalChips(selected: Int, onSelect: (Int) -> Unit) {
    val spacing = Tokens.spacing
    // Wraps rather than scrolls: the chosen one could be the one off the edge.
    FlowRow(
        Modifier.padding(vertical = spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(spacing.sm),
    ) {
        TRACKING_INTERVALS.forEach { m ->
            ChoiceChip(
                selected = m == selected,
                onClick = { onSelect(m) },
                label = if (m == 0) stringResource(R.string.tracking_off)
                else stringResource(R.string.tracking_minutes_fmt, m),
            )
        }
        // Any interval up to 24h the presets don't cover.
        CustomValueChip(
            selected = selected > 0 && selected !in TRACKING_INTERVALS,
            customLabel = if (selected > 0 && selected !in TRACKING_INTERVALS) {
                stringResource(R.string.tracking_minutes_fmt, selected)
            } else {
                null
            },
            dialogTitle = stringResource(R.string.custom_minutes_title),
            initial = selected.takeIf { it > 0 } ?: 45,
            onConfirm = onSelect,
        )
    }
}

internal val TRACKING_INTERVALS = listOf(0, 5, 15, 30, 60)
