package es.makensi.android.walcott.ui.parent

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material.icons.outlined.LocationOff
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Redeem
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.PanicProtocol
import es.makensi.android.walcott.sync.ParentEvent
import es.makensi.android.walcott.sync.RemoteAction
import es.makensi.android.walcott.sync.SyncNotifications
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.format.humanizeSilence
import es.makensi.android.walcott.ui.theme.Tokens
import java.time.Duration

/**
 * The activity feed ("wall"): the durable, tappable record behind every parent alert, so a
 * dismissed notification is never a lost message. Renders raw [ParentEvent] data in the
 * device's current locale; types this build doesn't know are skipped (forward compat).
 */

/** True when this build can render [event] (unknown types from newer builds are hidden). */
internal fun eventRenderable(event: ParentEvent): Boolean = event.type in RENDERABLE_TYPES

private val RENDERABLE_TYPES = setOf(
    ParentEvent.TYPE_UNPROTECTED, ParentEvent.TYPE_PROTECTION_DEGRADED, ParentEvent.TYPE_USAGE_ACCESS_OFF,
    ParentEvent.TYPE_MOCK_LOCATION, ParentEvent.TYPE_LOW_BATTERY, ParentEvent.TYPE_LOW_STORAGE, ParentEvent.TYPE_ENFORCEMENT_GAP,
    ParentEvent.TYPE_ENFORCEMENT_GAP_CLEARED, ParentEvent.TYPE_CLOCK_TAMPER, ParentEvent.TYPE_INDOOR_LOCATION_OFF,
    ParentEvent.TYPE_NEW_APP, ParentEvent.TYPE_WRONG_PIN, ParentEvent.TYPE_STALE, ParentEvent.TYPE_NEVER_REPORTED,
    ParentEvent.TYPE_BACK, ParentEvent.TYPE_LAST_GASP, ParentEvent.TYPE_LOST_MODE,
    ParentEvent.TYPE_TIME_REQUEST, ParentEvent.TYPE_ASK, ParentEvent.TYPE_REQUEST_APPROVED,
    ParentEvent.TYPE_REQUEST_DENIED, ParentEvent.TYPE_BONUS, ParentEvent.TYPE_REMOTE_DONE,
    ParentEvent.TYPE_PANIC_REQUEST, ParentEvent.TYPE_PANIC_RELEASED, ParentEvent.TYPE_PANIC_DENIED,
    ParentEvent.TYPE_PANIC_CANCELLED, ParentEvent.TYPE_DOMAINS, ParentEvent.TYPE_INSTALL_WINDOW,
    ParentEvent.TYPE_WRONG_APP, ParentEvent.TYPE_APP_TIME_OUT, ParentEvent.TYPE_BEDTIME,
    ParentEvent.TYPE_SCREEN_FREE, ParentEvent.TYPE_WEB_FILTER_DOWN, ParentEvent.TYPE_WEB_FILTER_BACK,
    ParentEvent.TYPE_LIVE_TRACKING_ENDED, ParentEvent.TYPE_CURFEW_CUT, ParentEvent.TYPE_RESCUE,
    ParentEvent.TYPE_CHILD_CRASHED, ParentEvent.TYPE_RULES_APPLIED,
    ParentEvent.TYPE_SAFE_MODE, ParentEvent.TYPE_SAFE_MODE_OVER,
    ParentEvent.TYPE_SETUP_PENDING, ParentEvent.TYPE_SETUP_DONE, ParentEvent.TYPE_DEVICE_REPLACED,
    ParentEvent.TYPE_RELEASE_UNCONFIRMED,
)

@Composable
internal fun EventRow(
    event: ParentEvent,
    childName: String,
    nowMs: Long,
    onClick: (() -> Unit)?,
    /** How many identical consecutive entries this row stands for (see [ParentEvent.collapseRepeats]). */
    repeat: Int = 1,
) {
    val spacing = Tokens.spacing
    val text = eventText(event, childName) ?: return
    val (icon, tint) = eventBadge(event)
    val age = eventAge(event, nowMs, repeat)

    WalcottCard(onClick = onClick ?: {}, enabled = onClick != null) {
        Row(
            Modifier.padding(horizontal = Tokens.spacing.lg, vertical = Tokens.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(text, style = MaterialTheme.typography.bodyMedium)
                Text(
                    age,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Compact, non-card feed line for embedding inside another card (the child dashboard). */
@Composable
internal fun EventLine(event: ParentEvent, childName: String, nowMs: Long, repeat: Int = 1) {
    val text = eventText(event, childName) ?: return
    val (icon, tint) = eventBadge(event)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(Tokens.spacing.sm))
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(Tokens.spacing.sm))
        Text(
            eventAge(event, nowMs, repeat),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The relative age of [event], with a ×N mark when the line stands for [repeat] identical entries. */
@Composable
private fun eventAge(event: ParentEvent, nowMs: Long, repeat: Int): String {
    val age = DateUtils.getRelativeTimeSpanString(
        event.atMs,
        // Never against a clock older than the event itself: the tick is a minute wide, so a
        // line the parent just caused is in its future (see ageReference).
        es.makensi.android.walcott.ui.format.ageReference(event.atMs, nowMs),
        DateUtils.MINUTE_IN_MILLIS,
    ).toString()
    return if (repeat > 1) stringResource(R.string.event_repeat_times, age, repeat) else age
}

@Composable
private fun eventBadge(event: ParentEvent): Pair<ImageVector, Color> {
    val warn = es.makensi.android.walcott.ui.theme.Tokens.warning
    val error = MaterialTheme.colorScheme.error
    val good = MaterialTheme.colorScheme.secondary
    val neutral = MaterialTheme.colorScheme.primary
    return when (event.type) {
        ParentEvent.TYPE_UNPROTECTED -> Icons.Filled.Warning to error
        ParentEvent.TYPE_PROTECTION_DEGRADED -> Icons.Filled.Warning to warn
        ParentEvent.TYPE_USAGE_ACCESS_OFF -> Icons.Filled.Warning to error
        ParentEvent.TYPE_MOCK_LOCATION -> Icons.Outlined.LocationOff to warn
        ParentEvent.TYPE_LOW_BATTERY -> Icons.Outlined.BatteryAlert to warn
        ParentEvent.TYPE_LOW_STORAGE -> Icons.Outlined.Storage to warn
        ParentEvent.TYPE_ENFORCEMENT_GAP -> Icons.Filled.Warning to error
        ParentEvent.TYPE_ENFORCEMENT_GAP_CLEARED -> Icons.Filled.CheckCircle to good
        ParentEvent.TYPE_CLOCK_TAMPER -> Icons.Outlined.Schedule to error
        ParentEvent.TYPE_INDOOR_LOCATION_OFF -> Icons.Outlined.LocationOff to warn
        ParentEvent.TYPE_NEW_APP -> Icons.Outlined.InstallMobile to neutral
        ParentEvent.TYPE_WRONG_PIN -> Icons.Outlined.Key to warn
        ParentEvent.TYPE_STALE -> Icons.Outlined.CloudOff to error
        ParentEvent.TYPE_NEVER_REPORTED -> Icons.Outlined.CloudOff to warn
        ParentEvent.TYPE_BACK -> Icons.Filled.CheckCircle to good
        ParentEvent.TYPE_LAST_GASP -> Icons.Outlined.CloudOff to error
        ParentEvent.TYPE_LOST_MODE -> Icons.Outlined.LocationOff to if (event.count == 1) error else good
        ParentEvent.TYPE_TIME_REQUEST -> Icons.Outlined.Timer to neutral
        ParentEvent.TYPE_ASK -> Icons.AutoMirrored.Outlined.Chat to neutral
        ParentEvent.TYPE_REQUEST_APPROVED -> Icons.Filled.CheckCircle to good
        ParentEvent.TYPE_REQUEST_DENIED -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.onSurfaceVariant
        ParentEvent.TYPE_BONUS -> Icons.Outlined.Redeem to good
        ParentEvent.TYPE_PANIC_REQUEST -> Icons.Outlined.LockOpen to error
        ParentEvent.TYPE_PANIC_RELEASED -> Icons.Outlined.LockOpen to error
        ParentEvent.TYPE_PANIC_DENIED -> Icons.Filled.CheckCircle to good
        ParentEvent.TYPE_PANIC_CANCELLED -> Icons.Filled.CheckCircle to good
        ParentEvent.TYPE_DOMAINS -> Icons.Outlined.Language to neutral
        ParentEvent.TYPE_INSTALL_WINDOW -> Icons.Outlined.InstallMobile to warn
        ParentEvent.TYPE_WRONG_APP -> Icons.Filled.Warning to error
    ParentEvent.TYPE_DEVICE_REPLACED -> Icons.Outlined.PhoneAndroid to warn
        ParentEvent.TYPE_RELEASE_UNCONFIRMED -> Icons.Outlined.LockOpen to warn
        ParentEvent.TYPE_APP_TIME_OUT -> Icons.Outlined.Timer to neutral
        ParentEvent.TYPE_BEDTIME -> Icons.Outlined.Bedtime to neutral
        ParentEvent.TYPE_SCREEN_FREE -> Icons.Outlined.Schedule to neutral
        ParentEvent.TYPE_LIVE_TRACKING_ENDED -> Icons.Outlined.LocationOff to neutral
        ParentEvent.TYPE_CURFEW_CUT -> Icons.Outlined.Language to warn
        ParentEvent.TYPE_RESCUE -> Icons.Outlined.VpnKey to warn
        ParentEvent.TYPE_WEB_FILTER_DOWN -> Icons.Outlined.Language to error
        ParentEvent.TYPE_WEB_FILTER_BACK -> Icons.Filled.CheckCircle to good
        ParentEvent.TYPE_CHILD_CRASHED -> Icons.Filled.Warning to warn
        ParentEvent.TYPE_SAFE_MODE -> Icons.Filled.Warning to error
        ParentEvent.TYPE_SAFE_MODE_OVER -> Icons.Filled.CheckCircle to good
        ParentEvent.TYPE_RULES_APPLIED -> Icons.Filled.CheckCircle to good
        ParentEvent.TYPE_SETUP_PENDING -> Icons.Filled.Warning to error
        ParentEvent.TYPE_SETUP_DONE -> Icons.Filled.CheckCircle to good
        else -> Icons.Outlined.Build to neutral
    }
}

/** The localized one-liner for [event], or null when the type is unknown to this build. */
@Composable
private fun eventText(event: ParentEvent, name: String): String? = when (event.type) {
    ParentEvent.TYPE_UNPROTECTED -> stringResource(R.string.enforcement_off_title, name)
    ParentEvent.TYPE_PROTECTION_DEGRADED -> stringResource(R.string.enforcement_degraded_title, name)
    ParentEvent.TYPE_USAGE_ACCESS_OFF -> stringResource(R.string.usage_access_off_title, name)
    ParentEvent.TYPE_MOCK_LOCATION -> stringResource(R.string.mock_location_title, name)
    ParentEvent.TYPE_LOW_BATTERY -> stringResource(R.string.event_low_battery, name, event.count)
    ParentEvent.TYPE_LOW_STORAGE -> stringResource(R.string.event_low_storage, name, event.count)
    ParentEvent.TYPE_ENFORCEMENT_GAP ->
        pluralStringResource(R.plurals.event_enforcement_gap, event.count, name, event.count)
    ParentEvent.TYPE_ENFORCEMENT_GAP_CLEARED -> stringResource(R.string.event_enforcement_gap_cleared, name)
    ParentEvent.TYPE_CLOCK_TAMPER -> stringResource(
        R.string.event_clock_tamper, name,
        SyncNotifications.formatSkew(LocalContext.current, event.detail.toLongOrNull() ?: 0L),
    )
    ParentEvent.TYPE_INDOOR_LOCATION_OFF -> stringResource(R.string.net_location_off_title, name)
    ParentEvent.TYPE_WEB_FILTER_DOWN -> stringResource(R.string.web_filter_down_title, name)
    ParentEvent.TYPE_WEB_FILTER_BACK -> stringResource(R.string.event_web_filter_back, name)
    ParentEvent.TYPE_RULES_APPLIED -> stringResource(R.string.event_rules_applied, name)
    ParentEvent.TYPE_CHILD_CRASHED ->
        pluralStringResource(R.plurals.event_child_crashed, event.count, name, event.count)
    ParentEvent.TYPE_SAFE_MODE -> stringResource(R.string.safe_mode_title, name)
    ParentEvent.TYPE_SAFE_MODE_OVER -> stringResource(R.string.event_safe_mode_over, name)
    ParentEvent.TYPE_NEW_APP ->
        if (event.count > 0) {
            stringResource(R.string.event_new_app_more, name, event.detail, event.count)
        } else {
            stringResource(R.string.event_new_app, name, event.detail)
        }
    ParentEvent.TYPE_WRONG_PIN -> pluralStringResource(R.plurals.event_wrong_pin, event.count, name, event.count)
    ParentEvent.TYPE_STALE -> stringResource(
        R.string.event_stale, name, Duration.ofMillis(event.detail.toLongOrNull() ?: 0L).humanizeSilence(),
    )
    ParentEvent.TYPE_NEVER_REPORTED -> stringResource(R.string.never_reported_title, name)
    ParentEvent.TYPE_BACK -> stringResource(R.string.event_back_online, name)
    ParentEvent.TYPE_LAST_GASP -> stringResource(
        if (event.detail == es.makensi.android.walcott.sync.LastGasp.KIND_SHUTDOWN) {
            R.string.event_last_gasp_shutdown
        } else {
            R.string.event_last_gasp_battery
        },
        name,
    )
    ParentEvent.TYPE_LOST_MODE -> stringResource(
        if (event.count == 1) R.string.event_lost_mode_on else R.string.event_lost_mode_off, name,
    )
    ParentEvent.TYPE_TIME_REQUEST -> stringResource(R.string.event_time_request, name, event.count)
    ParentEvent.TYPE_ASK -> stringResource(R.string.event_ask, name, event.detail)
    ParentEvent.TYPE_REQUEST_APPROVED ->
        if (event.count > 0) {
            stringResource(R.string.event_request_approved, name, event.count)
        } else {
            stringResource(R.string.event_request_approved_ask, name)
        }
    ParentEvent.TYPE_REQUEST_DENIED -> stringResource(R.string.event_request_denied, name)
    ParentEvent.TYPE_BONUS -> stringResource(R.string.event_bonus, name, event.count)
    // count = notices still to come, so the feed line ages honestly as the countdown runs.
    ParentEvent.TYPE_PANIC_REQUEST -> stringResource(
        R.string.event_panic_request, name,
        (event.count * PanicProtocol.CHECKPOINT_INTERVAL_SEC / 3600).toInt(),
    )
    ParentEvent.TYPE_PANIC_RELEASED -> stringResource(R.string.event_panic_released, name)
    ParentEvent.TYPE_PANIC_DENIED -> stringResource(R.string.event_panic_denied, name)
    ParentEvent.TYPE_PANIC_CANCELLED -> stringResource(R.string.event_panic_cancelled, name)
    ParentEvent.TYPE_DOMAINS ->
        pluralStringResource(R.plurals.event_domains, event.count, name, event.count, event.detail)
    ParentEvent.TYPE_INSTALL_WINDOW -> stringResource(R.string.event_install_window, name)
    ParentEvent.TYPE_SETUP_PENDING ->
        pluralStringResource(R.plurals.event_setup_pending, event.count, name, event.count)
    ParentEvent.TYPE_SETUP_DONE -> stringResource(R.string.event_setup_done, name)
    ParentEvent.TYPE_WRONG_APP -> stringResource(R.string.event_wrong_app, name, event.detail)
    ParentEvent.TYPE_APP_TIME_OUT -> stringResource(R.string.event_app_time_out, name, event.detail)
    ParentEvent.TYPE_BEDTIME -> stringResource(R.string.event_bedtime, name)
    ParentEvent.TYPE_SCREEN_FREE -> stringResource(R.string.event_screen_free, name)
    ParentEvent.TYPE_LIVE_TRACKING_ENDED -> stringResource(R.string.event_live_tracking_ended)
    ParentEvent.TYPE_CURFEW_CUT -> stringResource(R.string.event_curfew_cut, name, event.detail)
    ParentEvent.TYPE_RESCUE -> stringResource(R.string.event_rescue, name)
    ParentEvent.TYPE_DEVICE_REPLACED -> stringResource(R.string.event_device_replaced, name)
    ParentEvent.TYPE_RELEASE_UNCONFIRMED -> stringResource(R.string.event_release_unconfirmed, name)
    ParentEvent.TYPE_REMOTE_DONE -> stringResource(
        if (event.count > 0) R.string.event_remote_ok else R.string.event_remote_failed,
        name, remoteActionLabel(event.detail),
    )
    else -> null
}

@Composable
private fun remoteActionLabel(action: String): String = when (action) {
    RemoteAction.UPDATE_NOW -> stringResource(R.string.remote_update_now)
    RemoteAction.REAPPLY_POLICY -> stringResource(R.string.remote_reapply)
    RemoteAction.REQUEST_PERMISSIONS -> stringResource(R.string.remote_ask_permissions)
    RemoteAction.INSTALL_APP -> stringResource(R.string.install_share_title)
    RemoteAction.DIAGNOSE -> stringResource(R.string.diag_section)
    RemoteAction.RELEASE_DEVICE -> stringResource(R.string.release_remote_action)
    RemoteAction.ALLOW_INSTALLS -> stringResource(R.string.remote_allow_installs)
    RemoteAction.REMOVE_SPACE -> stringResource(R.string.other_space_remove)
    else -> action
}
