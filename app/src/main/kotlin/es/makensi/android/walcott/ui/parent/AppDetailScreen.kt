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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Block
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import es.makensi.android.walcott.rules.DayType
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.AppIcon
import es.makensi.android.walcott.ui.components.ChoiceChip
import es.makensi.android.walcott.ui.components.ComfortableChipPadding
import es.makensi.android.walcott.ui.components.CustomValueChip
import es.makensi.android.walcott.ui.components.MinutesPickerDialog
import es.makensi.android.walcott.ui.components.WalcottTopBar
import es.makensi.android.walcott.ui.format.humanize
import es.makensi.android.walcott.ui.DAY_TYPES
import es.makensi.android.walcott.ui.labelRes
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.theme.Tokens
import es.makensi.android.walcott.ui.format.joinList
import java.time.Duration

/**
 * Per-app settings, reached by tapping an app in "Apps & categories": its category, plus
 * app-specific restrictions that TIGHTEN the category — an own daily budget, an own blocked
 * window, and a shortcut into the web filter. Everything here only ever restricts further.
 */
@Composable
fun AppDetailScreen(
    viewModel: WalcottViewModel,
    packageName: String,
    onBack: () -> Unit,
    onOpenWebFilter: () -> Unit,
    onOpenSpecialDays: () -> Unit,
    // Set = editing ONE child's per-app override (their rules fold guarantees it is active).
    // The category stays family-wide and reads as plain text in that scope.
    childId: String? = null,
    childName: String? = null,
    /**
     * Opens one member's own rules, for the note that says who is not following a family
     * rule. Null on a phone with nowhere to send them (see [OverriddenNote]).
     */
    onOpenMemberRules: ((String) -> Unit)? = null,
) {
    val spacing = Tokens.spacing
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val rows by viewModel.appRows.collectAsStateWithLifecycle()
    val iconRefresh by viewModel.iconRefresh.collectAsStateWithLifecycle()
    val row = rows.firstOrNull { it.app.packageName == packageName }
    val label = row?.app?.label ?: packageName
    val isSystemApp = row?.app?.isSystem == true
    val reachOut = row?.reachOut == true
    val alwaysAvailable = row?.alwaysAvailable == true
    val children by viewModel.children.collectAsStateWithLifecycle()
    // The members who have this app on a build that cannot manage a preinstalled one. Named
    // rather than counted: with two phones in a family, "one of them" is not an answer.
    val tooOldFor = remember(children, settings, packageName, childId, isSystemApp) {
        if (!isSystemApp) {
            emptyList()
        } else {
            children
                .filter { childId == null || it.childId == childId }
                .filter { snap -> snap.apps.any { it.packageName == packageName } }
                .filterNot { es.makensi.android.walcott.sync.RemoteAction.canManageSystemApps(it.appVersionCode) }
                // The name the parent gave them, not the one the phone calls itself.
                .map { snap ->
                    settings.children.firstOrNull { it.childId == snap.childId }?.name ?: snap.displayName
                }
                .distinct()
        }
    }
    // The members whose phones would still limit this app: a build from before "always
    // available" drops the field and treats the app like any other.
    val ignoresAlwaysAvailable = remember(children, settings, packageName, childId) {
        children
            .filter { childId == null || it.childId == childId }
            .filter { snap -> snap.apps.any { it.packageName == packageName } }
            .filterNot { es.makensi.android.walcott.sync.RemoteAction.honoursAlwaysAvailable(it.appVersionCode) }
            .map { snap -> settings.children.firstOrNull { it.childId == snap.childId }?.name ?: snap.displayName }
            .distinct()
    }
    val appPolicy = if (childId == null) {
        settings.appPolicies[packageName]
    } else {
        settings.children.firstOrNull { it.childId == childId }?.overrides?.appPolicies?.get(packageName)
    }
    // Lit next to the section it belongs to when the app carries it — the same icon the list
    // badges it with, so a parent can connect the two without a word of explanation. Scoped
    // to what this child actually gets when editing their override.
    val restrictions = appRestrictions(
        if (childId == null) settings else settings.resolveForChild(childId),
        packageName,
    )

    Column(Modifier.fillMaxSize()) {
        WalcottTopBar(label, onBack)
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = spacing.screen),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            if (childId != null) {
                item {
                    OverrideScopeBanner(
                        childName.orEmpty(),
                        onOpenMemberRules = childId?.let { id -> onOpenMemberRules?.let { open -> { open(id) } } },
                    )
                }
            } else {
                item { OverriddenNote(settings, es.makensi.android.walcott.data.FamilyRule.APP_LIMITS, onOpenMemberRules = onOpenMemberRules) }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(top = spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                    AppIcon(
                        packageName,
                        viewModel.repository.inventory,
                        size = 44.dp,
                        remoteLoader = { viewModel.childAppIcon(it) },
                        refreshKey = iconRefresh,
                        label = label,
                    )
                    Spacer(Modifier.width(spacing.md))
                    Text(label, style = MaterialTheme.typography.titleLarge)
                }
            }

            // Before anything else on this screen, because it changes what every control below
            // it means: this is how the child contacts somebody, so the rules nobody wrote about
            // it by name — the family default, the day's total — leave it alone. A limit set
            // HERE does not, and the parent is owed that sentence before they set one.
            // First of all: nothing on this screen applies to this app, and a parent about to set a
            // limit on the keyboard is owed that before the controls rather than after.
            if (alwaysAvailable) {
                item {
                    WalcottCard(color = MaterialTheme.colorScheme.secondaryContainer) {
                        Column(Modifier.padding(spacing.lg)) {
                            Text(
                                stringResource(R.string.app_always_available_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Text(
                                stringResource(R.string.app_always_available_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }
            if (reachOut) {
                item {
                    WalcottCard(color = MaterialTheme.colorScheme.secondaryContainer) {
                        Column(Modifier.padding(spacing.lg)) {
                            Text(
                                stringResource(R.string.app_reach_out_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Text(
                                stringResource(R.string.app_reach_out_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }
            if (isSystemApp) {
                item {
                    WalcottCard {
                        Column(Modifier.padding(spacing.lg)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        stringResource(R.string.app_manage_system),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Text(
                                        stringResource(R.string.app_manage_system_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                androidx.compose.material3.Switch(
                                    checked = appPolicy?.manageSystemApp == true,
                                    onCheckedChange = { viewModel.setAppManageSystem(packageName, it, childId) },
                                )
                            }
                            if (appPolicy?.manageSystemApp == true && tooOldFor.isNotEmpty()) {
                                Text(
                                    stringResource(R.string.app_manage_system_old_child, joinList(tooOldFor)),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = spacing.sm),
                                )
                            }
                        }
                    }
                }
            }
            // Above every limit, because it overrides all of them: an app that must never go quiet.
            // Not offered for the apps the phone needs anyway (the card above says why).
            if (!alwaysAvailable) item {
                WalcottCard {
                    Column(Modifier.padding(spacing.lg)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.app_keep_available), style = MaterialTheme.typography.titleMedium)
                                Text(
                                    stringResource(R.string.app_keep_available_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            androidx.compose.material3.Switch(
                                checked = appPolicy?.alwaysAvailable == true,
                                onCheckedChange = { viewModel.setAppAlwaysAvailable(packageName, it, childId) },
                            )
                        }
                        if (appPolicy?.alwaysAvailable == true && ignoresAlwaysAvailable.isNotEmpty()) {
                            Text(
                                stringResource(R.string.app_manage_system_old_child, joinList(ignoresAlwaysAvailable)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = spacing.sm),
                            )
                        }
                    }
                }
            }
            item { SectionTitle(stringResource(R.string.app_own_limit), AppRestriction.OWN_BUDGET, restrictions) }
            item {
                // A limit on a preinstalled app nobody opted into is a preference, not a rule:
                // it saves, it shows on this screen, and the phone goes on opening the app. Said
                // here rather than only by the switch above, because this is where the parent is
                // when they set it.
                val idle = isSystemApp && appPolicy?.manageSystemApp != true
                // A limit already set on the app the child texts from: the warning is no longer
                // about what could happen, so it says what IS happening.
                val limitingReachOut = reachOut && !idle &&
                    appPolicy?.let { it.budgets.isNotEmpty() || it.blockedWindows.isNotEmpty() } == true
                Text(
                    stringResource(
                        when {
                            idle -> R.string.app_limit_not_applied
                            limitingReachOut -> R.string.app_reach_out_limited
                            else -> R.string.app_own_limit_hint
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (idle || limitingReachOut) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            // The third state, and the only way to say "never cut this one off" without turning
            // the family default off for everybody (see AppPolicyDto.unlimited).
            item {
                WalcottCard {
                    Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.app_no_limit_ever), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.app_no_limit_ever_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        androidx.compose.material3.Switch(
                            checked = appPolicy?.unlimited == true,
                            onCheckedChange = { viewModel.setAppUnlimited(packageName, it, childId) },
                        )
                    }
                }
            }
            item {
                PerDayBudgetCard(
                    perDay = appPolicy?.budgets.orEmpty(),
                    specialDaysOwnRules = settings.specialDaysOwnRules,
                    onOpenSpecialDays = onOpenSpecialDays,
                    onSetSpecialDaysOwnRules = viewModel::setSpecialDaysOwnRules,
                    onSetBudget = { dayType, minutes -> viewModel.setAppBudget(packageName, dayType, minutes, childId) },
                    onSetAllDays = { minutes -> viewModel.setAppBudgetAllDays(packageName, minutes, childId) },
                )
            }

            item { SectionTitle(stringResource(R.string.app_own_window), AppRestriction.OWN_WINDOWS, restrictions) }
            item {
                BlockedWindowsCard(
                    title = null,
                    hint = stringResource(R.string.app_windows_hint),
                    windowsByDay = appPolicy?.blockedWindows.orEmpty(),
                    specialDaysOwnRules = settings.specialDaysOwnRules,
                    onOpenSpecialDays = onOpenSpecialDays,
                    onSetSpecialDaysOwnRules = viewModel::setSpecialDaysOwnRules,
                    onChange = { windows -> viewModel.setAppWindows(packageName, windows, childId) },
                )
            }

            // Family scope only: the child's own web rules live behind their web-filter override.
            if (childId == null) {
                item { SectionTitle(stringResource(R.string.app_web_filter), AppRestriction.WEB_RULE, restrictions) }
                item {
                    WalcottCard(onClick = onOpenWebFilter) {
                        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.app_web_filter_link),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            item { Spacer(Modifier.size(spacing.xl)) }
        }
    }
}

@Composable
private fun SectionTitle(text: String, restriction: AppRestriction? = null, active: List<AppRestriction> = emptyList()) {
    Row(
        Modifier.padding(top = Tokens.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (restriction != null) {
            // Lit when this app carries the rule — exactly when the list badges it. Dim
            // otherwise, so the icon still teaches what the badge would have meant.
            val on = restriction in active
            Icon(
                restriction.icon,
                contentDescription = null,
                tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(Tokens.spacing.sm))
        }
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

/**
 * Per-app daily limit editor. Each day type is one of three states — Blocked (a 0-minute cap
 * that shuts the app even inside its category), a timed limit, or No limit — and an "apply to
 * all days" row sets the common case (one limit everywhere, or block it outright) in one tap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PerDayBudgetCard(
    perDay: Map<String, Int>,
    specialDaysOwnRules: Boolean,
    onOpenSpecialDays: () -> Unit,
    onSetSpecialDaysOwnRules: (Boolean) -> Unit,
    onSetBudget: (DayType, Int?) -> Unit,
    onSetAllDays: (Int?) -> Unit,
) {
    val spacing = Tokens.spacing
    WalcottCard {
        Column(Modifier.padding(spacing.lg)) {
            // Quick apply-all, so a single daily limit (or a blanket block) needs one tap, not three.
            Text(
                stringResource(R.string.budget_apply_all),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                Modifier.padding(top = spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                QuickChip(stringResource(R.string.app_limit_blocked)) { onSetAllDays(0) }
                QuickChip(stringResource(R.string.no_limit)) { onSetAllDays(null) }
                QuickChip("1h") { onSetAllDays(60) }
                QuickChip("2h") { onSetAllDays(120) }
                // Type any daily limit (up to 24h) applied to every day type at once.
                var customAll by remember { mutableStateOf(false) }
                QuickChip(stringResource(R.string.custom_value)) { customAll = true }
                if (customAll) {
                    MinutesPickerDialog(
                        title = stringResource(R.string.custom_minutes_title),
                        initial = 60,
                        onDismiss = { customAll = false },
                        onConfirm = { onSetAllDays(it); customAll = false },
                    )
                }
            }

            @Composable
            fun budgetRow(dayType: DayType) {
                HorizontalDivider(Modifier.padding(vertical = spacing.sm))
                val minutes = perDay[dayType.name]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(dayType.labelRes()), style = MaterialTheme.typography.titleSmall)
                }
                FlowRow(
                    Modifier.padding(top = spacing.xs),
                    horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                    verticalArrangement = Arrangement.Center,
                ) {
                    ChoiceChip(
                        selected = minutes == 0,
                        onClick = { onSetBudget(dayType, 0) },
                        label = stringResource(R.string.app_limit_blocked),
                    )
                    ChoiceChip(
                        selected = minutes == null,
                        onClick = { onSetBudget(dayType, null) },
                        label = stringResource(R.string.no_limit),
                    )
                    if (minutes != null && minutes > 0) {
                        // A timed limit: the chip shows it and taps open a dialog to set any value up to 24h.
                        CustomValueChip(
                            selected = true,
                            customLabel = Duration.ofMinutes(minutes.toLong()).humanize(),
                            dialogTitle = stringResource(R.string.custom_minutes_title),
                            initial = minutes,
                            onConfirm = { onSetBudget(dayType, it) },
                        )
                    } else {
                        ChoiceChip(
                            selected = false,
                            onClick = { onSetBudget(dayType, 60) }, // enter "limit" at a sensible default
                            label = stringResource(R.string.app_limit_timed),
                        )
                    }
                }
            }
            DAY_TYPES.forEach { budgetRow(it) }
            SpecialDaysSection(
                on = specialDaysOwnRules,
                onOpenCalendar = onOpenSpecialDays,
                onChange = onSetSpecialDaysOwnRules,
            ) { budgetRow(DayType.HOLIDAY) }
        }
    }
}

@Composable
private fun QuickChip(label: String, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(ComfortableChipPadding),
        )
    }
}

