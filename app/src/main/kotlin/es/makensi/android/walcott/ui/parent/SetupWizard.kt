package es.makensi.android.walcott.ui.parent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.EmojiEvents
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Weekend
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.data.SetupPresets
import es.makensi.android.walcott.enforcement.DeviceRestrictions
import es.makensi.android.walcott.rules.DayType
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.ChoiceChip
import es.makensi.android.walcott.ui.components.CustomValueChip
import es.makensi.android.walcott.ui.format.hhmm
import es.makensi.android.walcott.ui.format.humanize
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.theme.Tokens
import java.time.Duration
import java.time.LocalTime

/**
 * Guided setup: three presets a parent can run right after creating the family — or any time
 * later from the family screen. Every step teaches what the setting does, applies the change
 * immediately (so skipping a step simply changes nothing), shows how far along the wizard is,
 * and nothing here is irreversible: each screen the wizard touches stays editable on its own.
 */

enum class WizardStep { BEDTIME, SCREEN_TIME, WEEKEND, PROTECTION, LOCATION, EARN, WEBFILTER, SUMMARY }

/**
 * WEEKEND follows SCREEN_TIME everywhere: the question ("do weekends need their own limits,
 * and when does yours actually start?") only means something once there is a cap to differ
 * from, and it's a common enough house rule to belong even in the shortest preset.
 */
enum class SetupPreset(val minutes: Int, val steps: List<WizardStep>) {
    BASIC(3, listOf(WizardStep.BEDTIME, WizardStep.SCREEN_TIME, WizardStep.WEEKEND, WizardStep.SUMMARY)),
    RECOMMENDED(
        6,
        listOf(
            WizardStep.BEDTIME, WizardStep.SCREEN_TIME, WizardStep.WEEKEND, WizardStep.PROTECTION,
            WizardStep.LOCATION, WizardStep.WEBFILTER, WizardStep.SUMMARY,
        ),
    ),
    /**
     * The filter on its own, for a family that set everything else up before the lists existed.
     * Not offered on the chooser — it is entered from the web-filter screen, which is where a
     * parent is when the question occurs to them.
     */
    FILTER(1, listOf(WizardStep.WEBFILTER, WizardStep.SUMMARY)),
    FULL(
        9,
        listOf(
            WizardStep.BEDTIME, WizardStep.SCREEN_TIME, WizardStep.WEEKEND, WizardStep.PROTECTION,
            WizardStep.LOCATION, WizardStep.EARN, WizardStep.WEBFILTER, WizardStep.SUMMARY,
        ),
    ),
}

// --- Chooser ---

@Composable
fun SetupPresetChooserScreen(onPick: (SetupPreset) -> Unit, onSkip: () -> Unit) {
    val spacing = Tokens.spacing
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(spacing.screen),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            stringResource(R.string.setup_presets_title),
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            stringResource(R.string.setup_presets_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = spacing.sm, bottom = spacing.xl),
        )
        PresetCard(
            title = stringResource(R.string.preset_basic_title),
            description = stringResource(R.string.preset_basic_desc),
            preset = SetupPreset.BASIC,
            onClick = { onPick(SetupPreset.BASIC) },
        )
        Spacer(Modifier.height(spacing.md))
        PresetCard(
            title = stringResource(R.string.preset_recommended_title),
            description = stringResource(R.string.preset_recommended_desc),
            preset = SetupPreset.RECOMMENDED,
            highlighted = true,
            onClick = { onPick(SetupPreset.RECOMMENDED) },
        )
        Spacer(Modifier.height(spacing.md))
        PresetCard(
            title = stringResource(R.string.preset_full_title),
            description = stringResource(R.string.preset_full_desc),
            preset = SetupPreset.FULL,
            onClick = { onPick(SetupPreset.FULL) },
        )
        OutlinedButton(onClick = onSkip, modifier = Modifier.fillMaxWidth().padding(top = spacing.xl)) {
            Text(stringResource(R.string.setup_presets_skip))
        }
    }
}

@Composable
private fun PresetCard(
    title: String,
    description: String,
    preset: SetupPreset,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    val spacing = Tokens.spacing
    WalcottCard(
        onClick = onClick,
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(spacing.lg)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(
                        stringResource(R.string.preset_minutes, preset.minutes),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = spacing.xs),
            )
        }
    }
}

// --- Wizard ---

@Composable
fun SetupWizardScreen(
    viewModel: WalcottViewModel,
    preset: SetupPreset,
    onDone: () -> Unit,
    onExit: () -> Unit,
) {
    val spacing = Tokens.spacing
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    var stepIndex by rememberSaveable { mutableIntStateOf(0) }
    val steps = preset.steps
    val step = steps[stepIndex.coerceIn(0, steps.size - 1)]

    // Hoisted: the screen-time step writes weekdays only once this is on, and the weekend step
    // edits the other side. Latched ON from the stored policy (which arrives after the first
    // composition) so re-entering the wizard shows the family's real answer; turning it off is
    // the parent's own choice and writes the policy, so the latch can't undo it.
    var weekendSplit by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(settings) {
        if (SetupPresets.hasWeekendDistinction(settings)) weekendSplit = true
    }

    Column(Modifier.fillMaxSize()) {
        // Header: where we are, how much is left.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = spacing.sm, vertical = spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(start = spacing.sm)) {
                Text(
                    stringResource(
                        when (preset) {
                            SetupPreset.BASIC -> R.string.preset_basic_title
                            SetupPreset.RECOMMENDED -> R.string.preset_recommended_title
                            SetupPreset.FULL -> R.string.preset_full_title
                            SetupPreset.FILTER -> R.string.preset_filter_title
                        },
                    ),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    stringResource(
                        R.string.dot_join,
                        stringResource(R.string.wizard_progress, stepIndex + 1, steps.size),
                        stringResource(R.string.preset_minutes, preset.minutes),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onExit) {
                Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.action_cancel))
            }
        }
        // Progress eases forward instead of jumping — the bar itself rewards each step.
        val progress by animateFloatAsState(
            targetValue = (stepIndex + 1f) / steps.size,
            animationSpec = tween(Tokens.motion.medium, easing = Tokens.motion.emphasized),
            label = "wizardProgress",
        )
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.screen),
        )

        AnimatedContent(
            targetState = step,
            transitionSpec = {
                val forward = steps.indexOf(targetState) >= steps.indexOf(initialState)
                val dir = if (forward) 1 else -1
                (slideInHorizontally(tween(220)) { w -> dir * w / 4 } + fadeIn(tween(180)))
                    .togetherWith(slideOutHorizontally(tween(220)) { w -> -dir * w / 4 } + fadeOut(tween(140)))
            },
            label = "wizardStep",
            modifier = Modifier.weight(1f),
        ) { current ->
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = spacing.screen, vertical = spacing.lg),
                verticalArrangement = Arrangement.spacedBy(spacing.md),
            ) {
                when (current) {
                    WizardStep.BEDTIME -> BedtimeStep(viewModel)
                    WizardStep.SCREEN_TIME -> ScreenTimeStep(viewModel, weekdaysOnly = weekendSplit)
                    WizardStep.WEEKEND -> WeekendStep(
                        viewModel = viewModel,
                        settings = settings,
                        split = weekendSplit,
                        onSplitChange = { on ->
                            weekendSplit = on
                            if (!on) viewModel.clearWeekendDistinction()
                        },
                    )
                    WizardStep.PROTECTION -> ProtectionStep(viewModel)
                    WizardStep.LOCATION -> LocationStep(viewModel)
                    WizardStep.EARN -> EarnStep(viewModel)
                    WizardStep.WEBFILTER -> BlocklistStep(viewModel)
                    WizardStep.SUMMARY -> SummaryStep(settings = settings, steps = steps)
                }
            }
        }

        // Footer: back / next. Every step applies its change the moment it's made, so
        // "next" never loses anything and there is no separate skip.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = spacing.screen, vertical = spacing.md),
            horizontalArrangement = Arrangement.spacedBy(spacing.sm),
        ) {
            if (stepIndex > 0) {
                OutlinedButton(onClick = { stepIndex-- }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.back))
                }
            }
            Button(
                onClick = { if (stepIndex == steps.size - 1) onDone() else stepIndex++ },
                modifier = Modifier.weight(2f),
            ) {
                Text(
                    stringResource(
                        if (stepIndex == steps.size - 1) R.string.wizard_finish else R.string.enroll_next,
                    ),
                )
            }
        }
    }
}

@Composable
private fun StepHeader(icon: ImageVector, title: String, teach: String) {
    val spacing = Tokens.spacing
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
        Spacer(Modifier.width(spacing.sm))
        Text(title, style = MaterialTheme.typography.titleLarge)
    }
    Text(teach, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun BedtimeStep(viewModel: WalcottViewModel) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    StepHeader(
        Icons.Outlined.Bedtime,
        stringResource(R.string.bedtime_title),
        stringResource(R.string.step_bedtime_teach),
    )
    // The shared bedtime editor: the switch turns it on with 21:30–07:30 prefilled.
    BedtimeCard(bedtime = settings.bedtime, onChange = { viewModel.setBedtime(it) })
}

@Composable
private fun ScreenTimeStep(viewModel: WalcottViewModel, weekdaysOnly: Boolean) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    StepHeader(
        Icons.Outlined.Schedule,
        stringResource(R.string.step_screen_time_title),
        stringResource(R.string.step_screen_time_teach),
    )
    if (weekdaysOnly) {
        Text(
            stringResource(R.string.step_screen_time_weekdays_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    // Selection derives from the stored policy, so re-entering the wizard shows what is
    // actually configured rather than a fresh default.
    LeisureBudgetChips(
        current = SetupPresets.defaultBudget(settings, DayType.SCHOOL),
        onSelect = { viewModel.setDefaultBudgetPreset(it, weekdaysOnly = weekdaysOnly) },
    )
}

@Composable
private fun WeekendStep(
    viewModel: WalcottViewModel,
    settings: es.makensi.android.walcott.data.PolicySettings,
    split: Boolean,
    onSplitChange: (Boolean) -> Unit,
) {
    val spacing = Tokens.spacing
    StepHeader(
        Icons.Outlined.Weekend,
        stringResource(R.string.step_weekend_title),
        stringResource(R.string.step_weekend_teach),
    )
    WalcottCard {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.step_weekend_split), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(R.string.step_weekend_split_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = split, onCheckedChange = onSplitChange)
        }
    }
    // Turning the switch on writes nothing: the weekend cap starts equal to the weekday one,
    // and the parent raises it here. Only the edges below and this row change the policy.
    if (split) {
        Text(stringResource(R.string.step_weekend_budget_title), style = MaterialTheme.typography.titleSmall)
        LeisureBudgetChips(
            current = SetupPresets.defaultBudget(settings, DayType.WEEKEND),
            onSelect = { viewModel.setWeekendDefaultBudget(it) },
        )
        WeekendEdgesCard(
            startMinute = settings.weekendStartsFridayAtMinute,
            endMinute = settings.weekendEndsSundayAtMinute,
            onChange = viewModel::setWeekendEdges,
        )
    }
}

/** The daily-cap chip row, shared by the weekday and weekend steps. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LeisureBudgetChips(current: Int?, onSelect: (Int?) -> Unit) {
    val presets = listOf(60, 90, 120, 180)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spacing.sm)) {
        ChoiceChip(
            selected = current == null,
            onClick = { onSelect(null) },
            label = stringResource(R.string.no_limit),
        )
        presets.forEach { minutes ->
            ChoiceChip(
                selected = current == minutes,
                onClick = { onSelect(minutes) },
                label = Duration.ofMinutes(minutes.toLong()).humanize(),
            )
        }
        CustomValueChip(
            selected = current != null && current !in presets,
            customLabel = if (current != null && current !in presets) {
                Duration.ofMinutes(current.toLong()).humanize()
            } else {
                null
            },
            dialogTitle = stringResource(R.string.custom_minutes_title),
            initial = current ?: 120,
            onConfirm = { onSelect(it) },
        )
    }
}

@Composable
private fun ProtectionStep(viewModel: WalcottViewModel) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val spacing = Tokens.spacing
    StepHeader(
        Icons.Outlined.Security,
        stringResource(R.string.nav_protection_title),
        stringResource(R.string.step_protection_teach),
    )
    val watchInstalls = DeviceRestrictions.KEY_INSTALLS in settings.deviceRestrictions
    WalcottCard {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.step_protection_installs), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(R.string.step_protection_installs_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = watchInstalls, onCheckedChange = { viewModel.applyProtectionPreset(it) })
        }
    }
    // The one thing that makes the first hour with the phone bearable, said where the parent is
    // about to live it: they are usually holding the child's phone with a list of apps to put on
    // it, and watching turns that into a queue of alerts about apps they installed themselves.
    if (watchInstalls) {
        Text(
            stringResource(R.string.pause_watch_setup_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = spacing.sm),
        )
    }
    // When new apps aren't watched at all, offer the softer option: just be told one appeared.
    if (!watchInstalls) {
        WalcottCard {
            Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.new_app_alerts_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.new_app_alerts_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = settings.newAppAlerts, onCheckedChange = { viewModel.setNewAppAlerts(it) })
            }
        }
    }
}

@Composable
private fun LocationStep(viewModel: WalcottViewModel) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    StepHeader(
        Icons.Outlined.LocationOn,
        stringResource(R.string.nav_location_title),
        stringResource(R.string.step_location_teach),
    )
    // Reuse the shared interval chips (comfortable sizing + a custom option, up to 24h).
    TrackingIntervalChips(
        selected = settings.trackingIntervalMinutes,
        onSelect = { viewModel.setFamilyTrackingInterval(it) },
    )
}

@Composable
private fun EarnStep(viewModel: WalcottViewModel) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val spacing = Tokens.spacing
    StepHeader(
        Icons.Outlined.EmojiEvents,
        stringResource(R.string.nav_earn_title),
        stringResource(R.string.step_earn_teach),
    )
    WalcottCard {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.step_earn_enable), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(R.string.step_earn_enable_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = settings.idleEarn != null,
                onCheckedChange = { on -> viewModel.setIdleEarn(if (on) SetupPresets.defaultIdleEarn() else null) },
            )
        }
    }
}

/**
 * The filter step: the lists, not a text box.
 *
 * Typing domains one at a time was the only thing on offer here, which meant the honest answer
 * to "what does this family block?" was "whatever they could think of in thirty seconds" —
 * usually nothing. The two lists nobody argues about start switched on for a family that has
 * never touched this, so the default is a filter rather than an empty one; the privacy list is
 * offered next to them with what it costs written on the row.
 */
@Composable
private fun BlocklistStep(viewModel: WalcottViewModel) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val spacing = Tokens.spacing
    StepHeader(
        Icons.Outlined.Language,
        stringResource(R.string.nav_webfilter_title),
        stringResource(R.string.step_blocklists_teach),
    )
    // Only ever on the way IN, and only for a family that has never configured a filter: a
    // parent who deliberately turned a list off must not find it back on because they walked
    // through the wizard again.
    LaunchedEffect(Unit) {
        if (!settings.hasWebFilter()) {
            es.makensi.android.walcott.rules.Blocklists.CONSERVATIVE.forEach { viewModel.setBlocklist(it, true) }
        }
    }
    BlocklistRows(
        enabled = settings.enabledBlocklists,
        onToggle = { id, on -> viewModel.setBlocklist(id, on) },
    )
    Text(
        stringResource(R.string.webfilter_dns_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = spacing.xs),
    )
    Text(
        stringResource(R.string.step_blocklists_own_domains),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SummaryStep(settings: es.makensi.android.walcott.data.PolicySettings, steps: List<WizardStep>) {
    val spacing = Tokens.spacing
    StepHeader(
        Icons.Outlined.AutoFixHigh,
        stringResource(R.string.step_summary_title),
        stringResource(R.string.step_summary_teach),
    )
    // Only recap what THIS preset walked through: the basic wizard never asked about
    // protection or location, so listing them as "Off" would read as something undone.
    val bedtime = settings.bedtime[DayType.SCHOOL.name]
    val leisure = SetupPresets.defaultBudget(settings, DayType.SCHOOL)
    if (WizardStep.BEDTIME in steps) {
        SummaryRow(
            stringResource(R.string.bedtime_title),
            bedtime?.let {
                stringResource(
                    R.string.bedtime_range,
                    LocalTime.ofSecondOfDay(it.startMinute * 60L).hhmm(),
                    LocalTime.ofSecondOfDay(it.endMinute * 60L).hhmm(),
                )
            } ?: stringResource(R.string.summary_not_set),
            bedtime != null,
        )
    }
    if (WizardStep.SCREEN_TIME in steps) {
        SummaryRow(
            stringResource(R.string.step_screen_time_title),
            leisure?.let { Duration.ofMinutes(it.toLong()).humanize() } ?: stringResource(R.string.no_limit),
            leisure != null,
        )
    }
    if (WizardStep.WEEKEND in steps) {
        val split = SetupPresets.hasWeekendDistinction(settings)
        val weekend = SetupPresets.defaultBudget(settings, DayType.WEEKEND)
        SummaryRow(
            stringResource(R.string.step_weekend_title),
            when {
                !split -> stringResource(R.string.summary_weekend_same)
                weekend != null -> Duration.ofMinutes(weekend.toLong()).humanize()
                else -> stringResource(R.string.no_limit)
            },
            split,
        )
        // Only worth recapping when an edge actually moved off midnight.
        if (settings.weekendStartsFridayAtMinute != null || settings.weekendEndsSundayAtMinute != null) {
            SummaryRow(stringResource(R.string.summary_weekend_runs), weekendRangeText(settings), true)
        }
    }
    if (WizardStep.PROTECTION in steps) {
        SummaryRow(
            stringResource(R.string.step_protection_installs),
            stringResource(
                if (DeviceRestrictions.KEY_INSTALLS in settings.deviceRestrictions) R.string.summary_on
                else R.string.summary_off,
            ),
            DeviceRestrictions.KEY_INSTALLS in settings.deviceRestrictions,
        )
    }
    if (WizardStep.LOCATION in steps) {
        SummaryRow(
            stringResource(R.string.nav_location_title),
            if (settings.trackingIntervalMinutes > 0) {
                stringResource(R.string.tracking_minutes_fmt, settings.trackingIntervalMinutes)
            } else {
                stringResource(R.string.tracking_off)
            },
            settings.trackingIntervalMinutes > 0,
        )
    }
    if (WizardStep.EARN in steps) {
        SummaryRow(
            stringResource(R.string.nav_earn_title),
            stringResource(if (settings.idleEarn != null) R.string.summary_on else R.string.summary_off),
            settings.idleEarn != null,
        )
    }
    if (WizardStep.WEBFILTER in steps) {
        val lists = settings.enabledBlocklists.size
        SummaryRow(
            stringResource(R.string.nav_webfilter_title),
            if (lists > 0) {
                pluralStringResource(R.plurals.summary_blocklists, lists, lists)
            } else {
                stringResource(R.string.summary_off)
            },
            lists > 0,
        )
    }
    Spacer(Modifier.height(spacing.sm))
    Text(
        stringResource(R.string.summary_next_hint),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** "Fri 14:00 → Mon 00:00": each end reads either the parent's edge or the plain default. */
@Composable
private fun weekendRangeText(settings: es.makensi.android.walcott.data.PolicySettings): String {
    val from = settings.weekendStartsFridayAtMinute?.let {
        stringResource(R.string.weekend_edge_from_friday_fmt, LocalTime.ofSecondOfDay(it * 60L).hhmm())
    } ?: stringResource(R.string.weekend_edge_from_saturday)
    val to = settings.weekendEndsSundayAtMinute?.let {
        stringResource(R.string.weekend_edge_to_sunday_fmt, LocalTime.ofSecondOfDay(it * 60L).hhmm())
    } ?: stringResource(R.string.weekend_edge_to_monday)
    return stringResource(R.string.weekend_range_fmt, from, to)
}

@Composable
private fun SummaryRow(label: String, value: String, done: Boolean) {
    val spacing = Tokens.spacing
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Filled.CheckCircle,
            contentDescription = null,
            tint = if (done) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(spacing.sm))
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
