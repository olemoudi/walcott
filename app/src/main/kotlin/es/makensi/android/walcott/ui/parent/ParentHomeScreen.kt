package es.makensi.android.walcott.ui.parent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.EmojiEvents
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.InsertChart
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.enforcement.AppBlockerService
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.CardGroup
import es.makensi.android.walcott.ui.components.CardPosition
import es.makensi.android.walcott.ui.components.NavCard
import es.makensi.android.walcott.ui.components.SectionHeader
import es.makensi.android.walcott.ui.components.WalcottAlertDialog
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.components.WalcottTopBar
import es.makensi.android.walcott.ui.theme.SectionAccent
import es.makensi.android.walcott.ui.theme.Tokens

/**
 * Rules hub. In parent mode it is the family's settings (title = family name); in child
 * mode it sits behind the PIN gate as this device's local settings (fallback path).
 * App-level settings (updates, app lock, logs, device mode) live in [AppSettingsScreen].
 */
@Composable
fun ParentHomeScreen(
    viewModel: WalcottViewModel,
    title: String,
    deviceOwner: Boolean,
    childDevice: Boolean,
    onOpenApps: () -> Unit,
    onOpenBudgets: () -> Unit,
    onOpenChildren: () -> Unit,
    onOpenEarn: () -> Unit,
    onOpenCalendar: () -> Unit,
    onOpenReport: () -> Unit,
    onOpenBlocks: () -> Unit,
    onOpenWebFilter: () -> Unit,
    onOpenDomainMonitor: () -> Unit,
    onOpenProtection: () -> Unit,
    onOpenLocation: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenGuidedSetup: () -> Unit,
    onBack: () -> Unit,
) {
    val spacing = Tokens.spacing
    var showRenameFamily by remember { mutableStateOf(false) }
    val superseded by viewModel.supersededByAnotherParent.collectAsStateWithLifecycle()
    val supersededByChildren by viewModel.supersededByChildren.collectAsStateWithLifecycle()
    val handedOver by viewModel.handedOver.collectAsStateWithLifecycle()
    val policyUnreadable by viewModel.policyUnreadable.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        WalcottTopBar(title, onBack) {
            // The family name is user data, not chrome — let the parent change it in place.
            if (!childDevice) {
                IconButton(onClick = { showRenameFamily = true }) {
                    Icon(Icons.Outlined.Edit, contentDescription = stringResource(R.string.rename_family))
                }
            }
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = spacing.screen)
                .padding(bottom = spacing.xl),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            // Above everything: no edit on the screens below is being saved while it is up.
            if (!childDevice && policyUnreadable) PolicyUnreadableCard()
            // While this is up, every rule on the screens below is one this phone is keeping to
            // itself (see SyncManager.noteForeignParent).
            if (!childDevice && superseded) {
                SupersededCard(
                    byChildren = supersededByChildren,
                    onTakeBack = { viewModel.takeBackControl() },
                    onDismiss = { viewModel.dismissSupersededNotice() },
                )
            }
            if (!childDevice && handedOver) HandedOverCard(
                onTakeBack = { viewModel.takeBackControl() },
                modifier = Modifier.padding(top = spacing.md),
            )
            // Device-owner status describes THIS device's enforcement — child devices only.
            if (childDevice) {
                ProtectionBanner(deviceOwner)
                Spacer(Modifier.height(spacing.xs))
            }
            // The guided wizards stay reachable forever, not only during onboarding. Family
            // policy only — a child device's local fallback hub doesn't offer them.
            if (!childDevice) {
                NavCard(
                    Icons.Outlined.AutoFixHigh,
                    stringResource(R.string.guided_setup_card_title),
                    stringResource(R.string.guided_setup_card_desc),
                    onOpenGuidedSetup,
                    accent = SectionAccent.RULES,
                )
            }
            SectionHeader(
                stringResource(R.string.home_section_rules),
                icon = Icons.AutoMirrored.Outlined.Rule,
                accent = SectionAccent.RULES,
            )
            CardGroup {
                NavCard(Icons.Outlined.Apps, stringResource(R.string.nav_apps_title), stringResource(R.string.nav_apps_subtitle), onOpenApps, position = CardPosition.First, accent = SectionAccent.RULES)
                NavCard(Icons.Outlined.Schedule, stringResource(R.string.nav_limits_title), stringResource(R.string.nav_limits_subtitle), onOpenBudgets, position = CardPosition.Middle, accent = SectionAccent.RULES)
                NavCard(Icons.Outlined.Language, stringResource(R.string.nav_webfilter_title), stringResource(R.string.nav_webfilter_subtitle), onOpenWebFilter, position = CardPosition.Middle, accent = SectionAccent.RULES)
                NavCard(
                    Icons.Outlined.Security,
                    stringResource(R.string.nav_protection_title),
                    stringResource(R.string.nav_protection_subtitle),
                    onOpenProtection,
                    position = if (childDevice) CardPosition.Middle else CardPosition.Last,
                    accent = SectionAccent.RULES,
                )
                // Only on the child: it watches what THIS device resolves, and there is nothing
                // to watch on the parent's own phone.
                if (childDevice) {
                    NavCard(
                        Icons.Outlined.TravelExplore,
                        stringResource(R.string.domain_monitor_title),
                        stringResource(R.string.domain_monitor_nav_subtitle),
                        onOpenDomainMonitor,
                        position = CardPosition.Last,
                        accent = SectionAccent.RULES,
                    )
                }
            }
            SectionHeader(
                stringResource(R.string.home_section_family),
                icon = Icons.Outlined.Groups,
                accent = SectionAccent.FAMILY,
            )
            CardGroup {
                NavCard(Icons.Outlined.LocationOn, stringResource(R.string.nav_location_title), stringResource(R.string.nav_location_subtitle), onOpenLocation, position = CardPosition.First, accent = SectionAccent.FAMILY)
                NavCard(Icons.Outlined.EmojiEvents, stringResource(R.string.nav_earn_title), stringResource(R.string.nav_earn_subtitle), onOpenEarn, position = CardPosition.Middle, accent = SectionAccent.FAMILY)
                NavCard(
                    Icons.Outlined.CalendarMonth,
                    stringResource(R.string.nav_calendar_title),
                    stringResource(R.string.nav_calendar_subtitle),
                    onOpenCalendar,
                    position = if (childDevice) CardPosition.Last else CardPosition.Middle,
                    accent = SectionAccent.FAMILY,
                )
                if (!childDevice) {
                    NavCard(Icons.Outlined.Groups, stringResource(R.string.nav_children_title), stringResource(R.string.nav_children_subtitle), onOpenChildren, position = CardPosition.Last, accent = SectionAccent.FAMILY)
                }
            }
            SectionHeader(
                stringResource(R.string.home_section_insights),
                icon = Icons.Outlined.InsertChart,
                accent = SectionAccent.ACTIVITY,
            )
            CardGroup {
                NavCard(
                    Icons.Outlined.InsertChart,
                    stringResource(R.string.nav_report_title),
                    stringResource(R.string.nav_report_subtitle),
                    onOpenReport,
                    position = CardPosition.First,
                    accent = SectionAccent.ACTIVITY,
                )
                // The other half of "what happened": not where the time went, but what was
                // stopped. Only on the parent — a child's own device settings do not report on
                // the child to the child.
                if (!childDevice) {
                    NavCard(
                        Icons.Outlined.Block,
                        stringResource(R.string.nav_blocks_title),
                        stringResource(R.string.nav_blocks_subtitle),
                        onOpenBlocks,
                        position = CardPosition.Last,
                        accent = SectionAccent.ACTIVITY,
                    )
                }
                // On the parent the gear on the home screen opens App settings; only the
                // child's PIN-gated device-settings hub keeps an inline entry.
                if (childDevice) {
                    NavCard(
                        Icons.Outlined.Settings,
                        stringResource(R.string.app_settings_title),
                        stringResource(R.string.app_settings_subtitle),
                        onClick = onOpenAppSettings,
                        position = CardPosition.Last,
                        accent = SectionAccent.ACTIVITY,
                    )
                }
            }
        }
    }

    if (showRenameFamily) {
        RenameFamilyDialog(
            initial = title,
            onDismiss = { showRenameFamily = false },
            onRename = { name ->
                viewModel.renameFamily(name)
                showRenameFamily = false
            },
        )
    }
}

@Composable
private fun RenameFamilyDialog(initial: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_family)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.family_name_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onRename(name.trim()) }) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun ProtectionBanner(deviceOwner: Boolean) {
    val spacing = Tokens.spacing
    val context = LocalContext.current
    // Cheap re-read on each composition; returning from Accessibility settings recomposes this.
    val accessibilityOn = !deviceOwner && AppBlockerService.isEnabled(context)
    val amber = es.makensi.android.walcott.ui.theme.Tokens.warning
    val (color, icon, textRes) = when {
        deviceOwner -> Triple(MaterialTheme.colorScheme.secondary, Icons.Filled.CheckCircle, R.string.protection_active)
        accessibilityOn -> Triple(amber, Icons.Filled.CheckCircle, R.string.protection_accessibility)
        else -> Triple(MaterialTheme.colorScheme.error, Icons.Filled.Warning, R.string.protection_inactive)
    }
    WalcottCard(
        color = color.copy(alpha = 0.12f),
        onClick = if (deviceOwner) {
            null
        } else {
            {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
        },
        modifier = Modifier.padding(top = spacing.md),
    ) {
        Row(Modifier.padding(spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(spacing.sm))
            Text(stringResource(textRes), style = MaterialTheme.typography.bodyMedium, color = color, modifier = Modifier.weight(1f))
            if (!deviceOwner) {
                Text(stringResource(R.string.protection_enable_action), style = MaterialTheme.typography.labelLarge, color = color)
            }
        }
    }
}

/**
 * Says that the rules stored on this phone cannot be read, so nothing edited here is saved or sent.
 *
 * The other half of the guard in es.makensi.android.walcott.data.SettingsStore.update: refusing to save an edit of
 * an empty stand-in protects the children, and without this card it would look like a broken app.
 */
@Composable
private fun PolicyUnreadableCard() {
    val spacing = Tokens.spacing
    val color = MaterialTheme.colorScheme.error
    WalcottCard(color = color.copy(alpha = 0.12f), modifier = Modifier.padding(top = spacing.md)) {
        Column(Modifier.padding(spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(spacing.sm))
                Text(
                    stringResource(R.string.policy_unreadable_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = color,
                )
            }
            Spacer(Modifier.height(spacing.xs))
            Text(
                stringResource(R.string.policy_unreadable_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/**
 * This phone handed the family over ("Leave it with them") and is no longer the one the children
 * follow. Not an alarm — it was a choice — but it stays for as long as it is true, above every
 * rule, because every edit made here from now on stays here.
 */
@Composable
internal fun HandedOverCard(onTakeBack: () -> Unit, modifier: Modifier = Modifier) {
    val spacing = Tokens.spacing
    val color = MaterialTheme.colorScheme.tertiary
    WalcottCard(color = color.copy(alpha = 0.12f), modifier = modifier) {
        Column(Modifier.padding(spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Info, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(spacing.sm))
                Text(
                    stringResource(R.string.handed_over_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = color,
                )
            }
            Spacer(Modifier.height(spacing.xs))
            Text(
                stringResource(R.string.handed_over_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(Modifier.fillMaxWidth().padding(top = spacing.xs), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onTakeBack) { Text(stringResource(R.string.superseded_card_take)) }
            }
        }
    }
}

/**
 * Says that the children in this family are following another phone, and offers the two honest
 * answers: take them back, or accept it.
 *
 * Above every rule card on purpose. Everything below it is an edit that will not leave this
 * phone, and a parent reading a limit they set an hour ago has no other way to find that out.
 */
@Composable
private fun SupersededCard(byChildren: Boolean, onTakeBack: () -> Unit, onDismiss: () -> Unit) {
    val spacing = Tokens.spacing
    val color = MaterialTheme.colorScheme.error
    WalcottCard(color = color.copy(alpha = 0.12f), modifier = Modifier.padding(top = spacing.md)) {
        Column(Modifier.padding(spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(spacing.sm))
                Text(
                    stringResource(if (byChildren) R.string.superseded_children_title else R.string.superseded_card_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = color,
                )
            }
            Spacer(Modifier.height(spacing.xs))
            Text(
                stringResource(if (byChildren) R.string.superseded_children_card_body else R.string.superseded_card_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(
                Modifier.fillMaxWidth().padding(top = spacing.xs),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.superseded_card_leave)) }
                TextButton(onClick = onTakeBack) { Text(stringResource(R.string.superseded_card_take)) }
            }
        }
    }
}
