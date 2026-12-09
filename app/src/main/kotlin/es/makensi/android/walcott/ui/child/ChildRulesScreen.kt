package es.makensi.android.walcott.ui.child

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.outlined.DoNotDisturbOn
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.rules.TimeWindow
import es.makensi.android.walcott.ui.AppStatusUi
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.AppIcon
import es.makensi.android.walcott.ui.components.SectionHeader
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.components.WalcottTopBar
import es.makensi.android.walcott.ui.format.hhmm
import es.makensi.android.walcott.ui.format.humanize
import es.makensi.android.walcott.ui.theme.Tokens
import es.makensi.android.walcott.ui.format.joinList
import java.time.Duration
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale

/**
 * Everything the rules say about this phone today, for the child living under them.
 *
 * The home was rebuilt around what is about to run out, which is the right thing for it to be
 * and left nowhere to answer the other question a child has: what are my rules, and how much do
 * I have in the apps that are NOT about to close? That question does not deserve a place on the
 * home — asking it is rare next to being told — but it does deserve an answer, and until now it
 * had none: the only complete list lived inside the "ask for more time" picker, which is a place
 * you go to ask for something, not to look something up.
 *
 * Read-only on purpose. A child cannot change any of this, and a screen that looked editable
 * would be offering something it cannot deliver.
 */
@Composable
fun ChildRulesScreen(viewModel: WalcottViewModel, onBack: () -> Unit) {
    val spacing = Tokens.spacing
    val state by viewModel.childState.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize()) {
        WalcottTopBar(stringResource(R.string.child_rules_title), onBack)
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = spacing.screen),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            // Where today stands, before the rules themselves — including the ones that are NOT
            // running. "No bedtime until 21:30" is not the absence of information: it says the
            // phone is free AND when that stops being true, which is the whole question a child
            // opens this screen with. The parent's own card, unchanged: there is no version of
            // this that is true for one of them and not the other.
            state.ruleContext?.let { context ->
                item { es.makensi.android.walcott.ui.parent.RuleContextCard(context, java.time.LocalDateTime.now()) }
            }

            item { SectionHeader(stringResource(R.string.child_rules_general)) }

            // The standing rules, in the order they bite: the whole phone first, then per app.
            val bedtime = state.bedtimeTonight
            if (bedtime == null && state.screenFreeToday.isEmpty() &&
                state.defaultBudget == null && state.screenBudget == null
            ) {
                item {
                    Text(
                        stringResource(R.string.child_rules_none),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            bedtime?.let { window ->
                item {
                    RuleCard(
                        icon = Icons.Filled.Bedtime,
                        title = stringResource(R.string.bedtime_title),
                        detail = stringResource(R.string.window_range, window.start.hhmm(), window.end.hhmm()),
                    )
                }
            }
            items(state.screenFreeToday, key = { "sf-${it.start}-${it.end}-${it.days}" }) { window ->
                RuleCard(
                    icon = Icons.Outlined.DoNotDisturbOn,
                    title = stringResource(R.string.all_apps_windows_title),
                    detail = stringResource(R.string.window_range, window.start.hhmm(), window.end.hhmm()),
                    // Which days, spelled out: a window that only bites on school days is a very
                    // different rule from one that bites every day, and the times alone hide that.
                    // And what it leaves open, which is the half a child most needs from this
                    // screen: "no screens at five" and "no screens at five except the dictionary"
                    // are different afternoons.
                    footnote = listOfNotNull(
                        daysLabel(window),
                        window.allowedPackages
                            .mapNotNull { viewModel.repository.inventory.label(it) }
                            .sorted()
                            .takeIf { it.isNotEmpty() }
                            ?.let { stringResource(R.string.window_still_open, joinList(it)) },
                    ).joinToString(" · ").takeIf { it.isNotBlank() },
                )
            }
            // The phone's own day, before the per-app limits: it is the one that governs.
            state.screenBudget?.let { budget ->
                item {
                    RuleCard(
                        icon = Icons.Outlined.HourglassEmpty,
                        title = stringResource(R.string.screen_budget_card_title),
                        detail = state.screenLeft?.takeIf { it > java.time.Duration.ZERO }?.let { left ->
                            stringResource(R.string.home_limit_screen_left, budget.humanize(), left.humanize())
                        } ?: stringResource(R.string.home_limit_screen, budget.humanize()),
                    )
                }
            }
            state.defaultBudget?.let { budget ->
                item {
                    RuleCard(
                        icon = Icons.Outlined.Schedule,
                        title = stringResource(R.string.default_budget_title),
                        detail = stringResource(R.string.home_limit_default, budget.humanize()),
                    )
                }
            }

            item { SectionHeader(stringResource(R.string.child_rules_apps)) }
            if (state.apps.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.child_rules_no_apps),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // Every app with a limit today, not only the ones running out — this list IS the
            // answer the home deliberately stopped giving.
            items(state.apps, key = { "app-${it.packageName}" }) { app ->
                AppLimitRow(app, viewModel)
            }
            item { Spacer(Modifier.navigationBarsPadding().padding(bottom = spacing.xl)) }
        }
    }
}

/** One standing rule: what it is, when it applies, and — when it matters — on which days. */
@Composable
private fun RuleCard(icon: ImageVector, title: String, detail: String, footnote: String? = null) {
    val spacing = Tokens.spacing
    WalcottCard {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                footnote?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * One app's limit and where it stands: "45m of 1h", plus what is left.
 *
 * Both halves, because either alone leaves a question. The limit without the spend does not say
 * whether there is any left; the time left without the limit does not say whether that is a lot.
 */
@Composable
private fun AppLimitRow(app: AppStatusUi, viewModel: WalcottViewModel) {
    val spacing = Tokens.spacing
    WalcottCard {
        Row(
            Modifier.padding(horizontal = spacing.lg, vertical = spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(app.packageName, viewModel.repository.inventory, size = 32.dp)
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(
                    app.label,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // "20m of 1h used" — where the total is the allowance ACTUALLY in force, which
                // is the base limit plus anything a parent has granted today. Showing the base
                // limit instead reads as a contradiction the moment there is extra time: a child
                // with an hour's limit, an hour granted and 3h20m spent saw "3h 20m of 1h used"
                // beside "9h 14m left". Blocked apps drop the total: they have spent whatever
                // they had, and the pill beside says so.
                val allowance = app.remaining?.let { app.used + it }
                Text(
                    if (allowance == null) {
                        stringResource(R.string.child_rules_used, app.used.humanize())
                    } else {
                        stringResource(R.string.child_rules_used_of, app.used.humanize(), allowance.humanize())
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(spacing.sm))
            if (app.blocked) {
                Text(
                    stringResource(R.string.status_blocked),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                Text(
                    (app.remaining ?: Duration.ZERO).humanize(),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** "Mon, Tue, Wed" — or nothing at all when the window applies every day and there is no news. */
@Composable
private fun daysLabel(window: TimeWindow): String? {
    if (window.days.isEmpty()) return null
    val locale = Locale.getDefault()
    // In the reader's week, as the rule editors' day picker shows it: a Sunday-first locale
    // read "Mon, Sun" for a window the parent had set up as "Sun, Mon".
    val first = WeekFields.of(locale).firstDayOfWeek
    return joinList(
        window.days.sortedBy { (it.value - first.value + 7) % 7 }
            .map { it.getDisplayName(TextStyle.SHORT, locale) },
    )
}
