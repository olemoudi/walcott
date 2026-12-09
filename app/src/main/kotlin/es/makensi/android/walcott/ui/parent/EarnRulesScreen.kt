package es.makensi.android.walcott.ui.parent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.data.IdleEarnDto
import es.makensi.android.walcott.data.WindowDto
import es.makensi.android.walcott.rules.DayType
import es.makensi.android.walcott.ui.DAY_TYPES
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.CardGroup
import es.makensi.android.walcott.ui.components.CardPosition
import es.makensi.android.walcott.ui.components.Stepper
import es.makensi.android.walcott.ui.components.TimePickerDialog
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.components.WalcottTopBar
import es.makensi.android.walcott.ui.format.hhmm
import es.makensi.android.walcott.ui.labelRes
import es.makensi.android.walcott.ui.theme.Tokens
import java.time.LocalTime

/**
 * Idle-earn editor (token-window model): the child banks idle time — time NOT on managed apps,
 * screen off included — and it converts into extra minutes for a target category, capped by a
 * rolling window and a weekly ceiling, and only during the enabled earn windows (so it can't
 * earn during class).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EarnRulesScreen(viewModel: WalcottViewModel, onBack: () -> Unit, onOpenSpecialDays: () -> Unit) {
    val spacing = Tokens.spacing
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val cfg = settings.idleEarn

    Column(Modifier.fillMaxSize()) {
        WalcottTopBar(stringResource(R.string.nav_earn_title), onBack)
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = spacing.screen),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            item {
                Text(
                    stringResource(R.string.earn_idle_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item {
                WalcottCard {
                    Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.earn_enable), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Switch(
                            checked = cfg != null,
                            onCheckedChange = { on -> viewModel.setIdleEarn(if (on) defaultConfig() else null) },
                        )
                    }
                }
            }
            if (cfg != null) {
                item {
                    CardGroup {
                        RateCard(cfg, position = CardPosition.First, onChange = viewModel::setIdleEarn)
                        CapsCard(cfg, position = CardPosition.Middle, onChange = viewModel::setIdleEarn)
                        EarnWindowsCard(
                            cfg,
                            position = CardPosition.Last,
                            specialDaysOwnRules = settings.specialDaysOwnRules,
                            onOpenSpecialDays = onOpenSpecialDays,
                            onSetSpecialDaysOwnRules = viewModel::setSpecialDaysOwnRules,
                            onSetWindow = { d, w -> viewModel.setEarnWindow(d, w) },
                        )
                    }
                }
            }
            item { Spacer(Modifier.size(spacing.xl)) }
        }
    }
}

private fun defaultConfig() = IdleEarnDto(
    minutesIdlePerReward = 10,
    rewardMinutes = 5,
    windowHours = 4,
    windowCapMinutes = 20,
    weeklyCapMinutes = 120,
)

@Composable
private fun RateCard(cfg: IdleEarnDto, position: CardPosition = CardPosition.Single, onChange: (IdleEarnDto) -> Unit) {
    val spacing = Tokens.spacing
    WalcottCard(position = position) {
        Column(Modifier.padding(spacing.lg)) {
            Text(stringResource(R.string.earn_rate_title), style = MaterialTheme.typography.titleMedium)
            StepperRow(
                label = stringResource(R.string.earn_idle_per),
                valueLabel = stringResource(R.string.minutes_fmt, cfg.minutesIdlePerReward),
                onDecrement = { onChange(cfg.copy(minutesIdlePerReward = (cfg.minutesIdlePerReward - 5).coerceAtLeast(5))) },
                onIncrement = { onChange(cfg.copy(minutesIdlePerReward = cfg.minutesIdlePerReward + 5)) },
            )
            StepperRow(
                label = stringResource(R.string.earn_reward_each),
                valueLabel = stringResource(R.string.minutes_fmt, cfg.rewardMinutes),
                onDecrement = { onChange(cfg.copy(rewardMinutes = (cfg.rewardMinutes - 5).coerceAtLeast(5))) },
                onIncrement = { onChange(cfg.copy(rewardMinutes = cfg.rewardMinutes + 5)) },
            )
        }
    }
}

@Composable
private fun CapsCard(cfg: IdleEarnDto, position: CardPosition = CardPosition.Single, onChange: (IdleEarnDto) -> Unit) {
    val spacing = Tokens.spacing
    WalcottCard(position = position) {
        Column(Modifier.padding(spacing.lg)) {
            Text(stringResource(R.string.earn_caps_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.earn_caps_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StepperRow(
                label = stringResource(R.string.earn_window_hours),
                valueLabel = stringResource(R.string.hours_fmt, cfg.windowHours),
                onDecrement = { onChange(cfg.copy(windowHours = (cfg.windowHours - 1).coerceAtLeast(1))) },
                onIncrement = { onChange(cfg.copy(windowHours = cfg.windowHours + 1)) },
            )
            StepperRow(
                label = stringResource(R.string.earn_window_cap),
                valueLabel = stringResource(R.string.minutes_fmt, cfg.windowCapMinutes),
                onDecrement = { onChange(cfg.copy(windowCapMinutes = (cfg.windowCapMinutes - 5).coerceAtLeast(5))) },
                onIncrement = { onChange(cfg.copy(windowCapMinutes = cfg.windowCapMinutes + 5)) },
            )
            StepperRow(
                label = stringResource(R.string.earn_weekly_cap),
                valueLabel = stringResource(R.string.minutes_fmt, cfg.weeklyCapMinutes),
                onDecrement = { onChange(cfg.copy(weeklyCapMinutes = (cfg.weeklyCapMinutes - 15).coerceAtLeast(15))) },
                onIncrement = { onChange(cfg.copy(weeklyCapMinutes = cfg.weeklyCapMinutes + 15)) },
            )
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun EarnWindowsCard(
    cfg: IdleEarnDto,
    position: CardPosition = CardPosition.Single,
    specialDaysOwnRules: Boolean,
    onOpenSpecialDays: () -> Unit,
    onSetSpecialDaysOwnRules: (Boolean) -> Unit,
    onSetWindow: (DayType, WindowDto?) -> Unit,
) {
    val spacing = Tokens.spacing
    var editing by remember { mutableStateOf<Pair<DayType, Boolean>?>(null) } // dayType, isStart

    WalcottCard(position = position) {
        Column(Modifier.padding(spacing.lg)) {
            Text(stringResource(R.string.earn_windows_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.earn_windows_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            @Composable
            fun earnRow(dayType: DayType) {
                val window = cfg.earnWindows[dayType.name]?.firstOrNull()
                Column(Modifier.padding(top = spacing.md)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(dayType.labelRes()),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = window != null,
                            onCheckedChange = { on ->
                                onSetWindow(dayType, if (on) WindowDto(16 * 60, 21 * 60) else null)
                            },
                        )
                    }
                    if (window != null) {
                        val start = LocalTime.ofSecondOfDay(window.startMinute * 60L)
                        val end = LocalTime.ofSecondOfDay(window.endMinute * 60L)
                        // Flowing, so at a large font or in 12-hour time the second time drops
                        // under the first instead of running off the card.
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(spacing.md),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                            modifier = Modifier.padding(top = spacing.xs),
                        ) {
                            // The same pill the bedtime and weekend editors use. Two ways to
                            // pick a time that looked alike and were two components stayed alike
                            // only while somebody remembered to change both.
                            TimeButton(stringResource(R.string.from), start.hhmm()) { editing = dayType to true }
                            TimeButton(stringResource(R.string.to), end.hhmm()) { editing = dayType to false }
                        }
                    } else {
                        Text(
                            stringResource(R.string.earn_window_all_day),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            DAY_TYPES.forEach { earnRow(it) }
            SpecialDaysSection(
                on = specialDaysOwnRules,
                onOpenCalendar = onOpenSpecialDays,
                onChange = onSetSpecialDaysOwnRules,
            ) { earnRow(DayType.HOLIDAY) }
        }
    }

    editing?.let { (dayType, isStart) ->
        val window = cfg.earnWindows[dayType.name]?.firstOrNull() ?: WindowDto(16 * 60, 21 * 60)
        val start = LocalTime.ofSecondOfDay(window.startMinute * 60L)
        val end = LocalTime.ofSecondOfDay(window.endMinute * 60L)
        TimePickerDialog(
            initial = if (isStart) start else end,
            title = stringResource(if (isStart) R.string.from else R.string.to),
            onDismiss = { editing = null },
            onConfirm = { picked ->
                val pm = picked.hour * 60 + picked.minute
                onSetWindow(dayType, if (isStart) window.copy(startMinute = pm) else window.copy(endMinute = pm))
                editing = null
            },
        )
    }
}

@Composable
private fun StepperRow(label: String, valueLabel: String, onDecrement: () -> Unit, onIncrement: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = Tokens.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Stepper(valueLabel = valueLabel, decrementEnabled = true, onDecrement = onDecrement, onIncrement = onIncrement)
    }
}

