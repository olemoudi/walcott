package es.makensi.android.walcott.ui.parent

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.MoreTime
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.Outbox
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.ui.components.ActionChip
import es.makensi.android.walcott.ui.components.LocalSnackbar
import es.makensi.android.walcott.data.ChildEntry
import es.makensi.android.walcott.data.PolicyDiff
import es.makensi.android.walcott.sync.ChildSnapshot
import es.makensi.android.walcott.sync.DeviceMode
import es.makensi.android.walcott.sync.EnforcementStatus
import es.makensi.android.walcott.sync.PanicProtocol
import es.makensi.android.walcott.sync.PanicRequest
import es.makensi.android.walcott.sync.RemoteAction
import es.makensi.android.walcott.sync.Staleness
import es.makensi.android.walcott.sync.SyncEngine
import es.makensi.android.walcott.sync.UsageLedger
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.CardGroup
import es.makensi.android.walcott.ui.components.CardPosition
import es.makensi.android.walcott.ui.components.ModeBadge
import es.makensi.android.walcott.ui.components.NavCard
import es.makensi.android.walcott.ui.components.PendingChip
import es.makensi.android.walcott.ui.components.PermissionFixRow
import es.makensi.android.walcott.ui.components.SectionHeader
import es.makensi.android.walcott.ui.components.WalcottAlertDialog
import es.makensi.android.walcott.ui.components.WalcottCard
import es.makensi.android.walcott.ui.components.cardPosition
import es.makensi.android.walcott.ui.format.humanize
import es.makensi.android.walcott.ui.format.relativeAge
import es.makensi.android.walcott.ui.theme.SectionAccent
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.LocalDateTime

/**
 * Parent-mode home: the family (list-shaped for future multi-family support) and its
 * children. Tapping the family opens the family-wide rules; tapping a child opens its
 * detail (enrollment QR, stats, per-child overrides).
 */
@Composable
fun FamiliesScreen(
    viewModel: WalcottViewModel,
    onOpenFamily: () -> Unit,
    onOpenChild: (String) -> Unit,
    onOpenAppSettings: () -> Unit,
    // Setup-checklist shortcuts: a first-time parent taps a pending step and lands on the
    // screen that completes it, instead of hunting through the rules hub.
    onOpenBudgets: () -> Unit,
    onOpenWebFilter: () -> Unit,
    onOpenGuidedSetup: () -> Unit,
    onOpenActivity: () -> Unit,
    onOpenDomainRequest: (String) -> Unit,
    // Day-to-day shortcuts: limits/schedules and special days are the two screens a settled
    // family keeps coming back to, so they're one tap from home instead of behind the hub.
    onOpenCalendar: () -> Unit,
    onOpenMap: (String) -> Unit,
    /** The chooser: switching between families, adding one, letting one go. */
    onOpenFamilies: () -> Unit,
) {
    val spacing = Tokens.spacing
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    // Rule edits still sitting on this phone, waiting out the coalescing window (see PolicyPush).
    val pendingKeys by viewModel.pendingPolicyKeys.collectAsStateWithLifecycle()
    // What this parent's OWN phone still needs switched on (see DeviceSetup).
    val deviceSetup = es.makensi.android.walcott.ui.setup.rememberDeviceSetup()
    val snapshots by viewModel.children.collectAsStateWithLifecycle()
    val lastSeen by viewModel.lastSeen.collectAsStateWithLifecycle()
    val requests by viewModel.pendingRequests.collectAsStateWithLifecycle()
    val asks by viewModel.pendingAsks.collectAsStateWithLifecycle()
    val domainRequests by viewModel.domainRequests.collectAsStateWithLifecycle()
    val pendingOps by viewModel.pendingOps.collectAsStateWithLifecycle()
    val releases by viewModel.releases.collectAsStateWithLifecycle()
    val rulesVersion by viewModel.rulesVersion.collectAsStateWithLifecycle()
    val events by viewModel.recentEvents.collectAsStateWithLifecycle()
    val ledgers by viewModel.usageLedgers.collectAsStateWithLifecycle()
    var showAddChild by remember { mutableStateOf(false) }
    // Which member's quick actions are open (see QuickActionsSheet).
    var quickActionsFor by remember { mutableStateOf<String?>(null) }
    var showSetPin by remember { mutableStateOf(false) }
    var removingDevice by remember { mutableStateOf<ChildSnapshot?>(null) }
    // The three answers to an unmanaged device, one dialog each (see OrphanDeviceDialog).
    var orphanDevice by remember { mutableStateOf<ChildSnapshot?>(null) }
    var adoptingDevice by remember { mutableStateOf<ChildSnapshot?>(null) }
    var releasingDevice by remember { mutableStateOf<ChildSnapshot?>(null) }
    val needsBackupPin by viewModel.localBackupOff.collectAsStateWithLifecycle()
    var showBackupPin by remember { mutableStateOf(false) }
    val families by viewModel.familySummaries.collectAsStateWithLifecycle()
    val multiFamily = families.size > 1

    // Re-check when the user comes back from the notification settings we deep-link into.
    var notificationsEnabled by remember { mutableStateOf(true) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Minute tick so the staleness line ages without new data arriving.
    val nowMs by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(60_000)
        }
    }

    // Who is ringing, and until when BY THIS PHONE'S CLOCK.
    //
    // The child reports how much ring is LEFT, not a deadline, so the arithmetic is done here
    // against the moment its message arrived (`lastSeen`). Two phones do not agree about the
    // time closely enough to place a two-minute window, and the failure would be silent: a
    // button that never appears, or one that outlives the noise it was offering to end.
    val ringingUntil = remember(snapshots, lastSeen) {
        snapshots.mapNotNull { snapshot ->
            es.makensi.android.walcott.sync.RemoteAction.ringEndsAt(snapshot.ringingSeconds, lastSeen[snapshot.deviceId])
                ?.let { snapshot.deviceId to it }
        }.toMap()
    }
    // Dismissed by hand, per ring. The card expires on its own when the noise is due to end,
    // but "due to" is the child's last word on the subject: a phone that goes flat, or is
    // switched off by whoever found it, stops ringing without ever saying so. A card that
    // cannot be got rid of is worse than one that is sometimes wrong.
    var dismissedRings by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(ringingUntil.keys.joinToString()) {
        dismissedRings = dismissedRings.filterTo(mutableSetOf()) { it in ringingUntil.keys }
    }
    // Its own clock, and only while something is ringing: the minute tick above is what ages a
    // staleness line, and a minute is most of a ring.
    val anyRinging = ringingUntil.isNotEmpty()
    val ringNowMs by produceState(System.currentTimeMillis(), anyRinging) {
        if (!anyRinging) return@produceState
        while (true) {
            value = System.currentTimeMillis()
            delay(2_000)
        }
    }
    val ringingNow = ringingUntil.filter { (deviceId, until) ->
        until > ringNowMs && deviceId !in dismissedRings
    }

    // Whether anybody is paused right now, so the row can offer the way back instead of a
    // fourth way in. Read from the rules rather than from what was tapped: a pause started on a
    // member's own sheet is the same pause.
    val anyPaused = remember(settings, nowMs) {
        settings.children.any { child ->
            (child.overrides.todayException?.pauseUntilMs ?: 0L) > nowMs
        }
    }

    val registryIds = settings.children.map { it.childId }.toSet()
    val legacyDevices = snapshots.filter { it.childId !in registryIds }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = spacing.screen),
        verticalArrangement = Arrangement.spacedBy(spacing.md),
    ) {
        item {
            Row(
                Modifier.fillMaxWidth().padding(top = spacing.xxl, bottom = spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The home IS this family's home: its name is the title. (A future multi-family
                // build puts a chooser in front of this screen; the layout already assumes one.)
                Text(
                    settings.familyName.ifBlank { stringResource(R.string.family_default_name) },
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.weight(1f),
                )
                ModeBadge(DeviceMode.PARENT)
                // App-level settings (updates, app lock, logs) live at top level, not
                // inside the family's rules.
                IconButton(onClick = onOpenAppSettings) {
                    Icon(
                        Icons.Outlined.Settings,
                        contentDescription = stringResource(R.string.app_settings_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Above the family itself: a phone is making a noise somewhere and the person who
        // started it is holding this screen. Two minutes is not long enough to go looking
        // through a member's page for the way to end it.
        ringingNow.keys.forEach { deviceId ->
            item(key = "ringing-$deviceId") {
                RingingChildCard(
                    name = snapshots.firstOrNull { it.deviceId == deviceId }
                        ?.let { snapshot ->
                            settings.children.firstOrNull { it.childId == snapshot.childId }?.name
                                ?: snapshot.displayName
                        }
                        .orEmpty(),
                    onStop = { viewModel.stopRingChild(deviceId) },
                    onDismiss = { dismissedRings = dismissedRings + deviceId },
                )
            }
        }

        // Dinner, the car, the room where everybody is looking at a screen. One tap rather than
        // one sheet per child — offered only with two or more members, because with one the
        // member's own quick actions are already on the next row and this would be a second
        // button for the same thing.
        if (settings.children.size > 1) {
            item { PauseEveryoneRow(viewModel, anyPaused = anyPaused) }
        }

        // The way out of this family: to the chooser when there are others, straight to
        // "add one" when this is still the only family the phone manages.
        item {
            OutlinedButton(onClick = onOpenFamilies, modifier = Modifier.fillMaxWidth()) {
                Icon(
                    if (multiFamily) Icons.Outlined.SwapHoriz else Icons.Filled.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(spacing.xs))
                Text(
                    if (multiFamily) {
                        stringResource(R.string.switch_family, families.size)
                    } else {
                        stringResource(R.string.add_family)
                    },
                )
            }
        }

        // A child asking to be released outranks everything else on this screen: ignore it for
        // 24 hours and the device leaves the family (see PanicProtocol).
        items(snapshots.filter { it.panic != null }, key = { "panic-${it.deviceId}" }) { child ->
            PanicHomeRow(
                childName = childNameFor(child.deviceId, settings.children, snapshots),
                request = child.panic!!,
                onOpen = { if (child.childId in registryIds) onOpenChild(child.childId) },
            )
        }

        // Everything a child is waiting on an answer for, always at the very top: a pending
        // request is the one thing on this screen with a person on the other end of it.
        if (requests.isNotEmpty() || asks.isNotEmpty() || domainRequests.isNotEmpty()) {
            item {
                SectionHeader(
                    stringResource(R.string.pending_requests),
                    icon = Icons.Outlined.MoreTime,
                    accent = SectionAccent.RULES,
                )
            }
            items(requests, key = { "req-" + it.request.requestId }) { pending ->
                // animateItem: resolved requests slide out instead of popping (and new ones in).
                Box(Modifier.animateItem()) {
                    ExtraTimeRequestCard(
                        pending = pending,
                        settings = settings,
                        viewModel = viewModel,
                        onResolve = { approved, minutes ->
                            viewModel.resolveRequest(pending.request.requestId, approved, minutes)
                        },
                    )
                }
            }
            items(asks, key = { "ask-" + it.ask.requestId }) { pending ->
                Box(Modifier.animateItem()) {
                    AskCard(pending, viewModel)
                }
            }
            // A domain selection a parent went and gathered on the child's phone: the parent is
            // standing there having just done the work, so this is the moment worth answering.
            items(domainRequests, key = { "domains-" + it.batchId }) { request ->
                Box(Modifier.animateItem()) {
                    DomainRequestHomeRow(
                        childName = childNameFor(request.deviceId, settings.children, snapshots),
                        appLabel = request.label.ifBlank { request.packageName },
                        count = request.domains()?.size ?: 0,
                        onOpen = { onOpenDomainRequest(request.batchId) },
                    )
                }
            }
        }

        // Every child alert (requests, tamper, stale) arrives as a notification; if the parent
        // turned them off, the whole alerting channel is silently dead — surface that here.
        if (!notificationsEnabled) {
            item {
                PermissionFixRow(
                    text = stringResource(R.string.perm_parent_notifications_missing),
                    action = stringResource(R.string.perm_notifications_fix),
                    onFix = {
                        es.makensi.android.walcott.setup.DeviceSetupProbe.openFix(context, es.makensi.android.walcott.setup.DeviceRequirement.NOTIFICATIONS)
                    },
                )
            }
        }

        // The parent's own phone silently breaking the app: notifications turned off, or battery
        // optimisation deferring the catch-up poll. Not a setup step that gets ticked once — both
        // can be revoked months later — so it re-checks itself on every resume, and dismissing
        // moves it to Settings → Device setup rather than deleting it (see DeviceSetup).
        items(deviceSetup.toNag, key = { it.key }) { requirement ->
            es.makensi.android.walcott.ui.setup.SetupNudgeCard(
                requirement = requirement,
                onFixed = deviceSetup::refreshNow,
                onDismiss = { deviceSetup.dismiss(requirement) },
            )
        }

        // Onboarding coach: a brand-new family enforces nothing until apps are classified and
        // limits set. Show the remaining steps until they're done, then it disappears.
        // Classifying apps is no longer a step: new apps land in General, usable under the
        // general limit — categories are an optional refinement, not setup.
        val childDone = settings.children.isNotEmpty()
        // Any limit at all counts: the family default, or a limit on one app. (It reads the
        // new fields — `budgets` is the pre-0.35 category map and is always empty now.)
        val limitsDone = settings.defaultAppBudget.isNotEmpty() ||
            settings.appPolicies.values.any { it.budgets.isNotEmpty() } ||
            settings.bedtime.isNotEmpty()
        val bedtimeDone = settings.bedtime.isNotEmpty()
        // Not a rule but the family's spare key: without a PIN nobody can authorise the
        // emergency release on a child's phone, so a lost parent phone means a 24-hour
        // countdown instead of thirty seconds. Families set up before this was asked for are
        // exactly the ones that need telling, which is why an otherwise-finished setup shows
        // the list again for this one step.
        val pinDone = settings.pinHash != null
        // Enrolling a device is two halves, and the second one — granting what the rules need on
        // the child's phone — is the one that can be walked away from with nothing looking
        // wrong. Done means every enrolled child says it has everything; a registered child that
        // has never checked in counts as not done, because that is what it is.
        val enrolledChildren = snapshots.filter { it.childId in registryIds }
        val childNeedingSetup = enrolledChildren.firstOrNull { it.setupUnmet.isNotEmpty() }
        val deviceSetupDone = childDone && enrolledChildren.isNotEmpty() && childNeedingSetup == null
        val rulesIncomplete = !(childDone && limitsDone && bedtimeDone)
        if (rulesIncomplete) {
            // The guided wizards, front and center until the family is fully set up (they
            // stay reachable afterwards from the family rules hub).
            item { GuidedSetupCard(onOpenGuidedSetup) }
        }
        if (rulesIncomplete || !pinDone || !deviceSetupDone) {
            item {
                SetupChecklistCard(
                    steps = listOf(
                        SetupStep(stringResource(R.string.setup_step_child), childDone) { showAddChild = true },
                        // Lands on the child that still needs it — the screen with the QR, the
                        // list of what is missing, and the remote nudge all on it.
                        SetupStep(stringResource(R.string.setup_step_prepare), deviceSetupDone) {
                            val target = childNeedingSetup?.childId
                                ?: settings.children.firstOrNull()?.childId
                            target?.let(onOpenChild)
                        },
                        SetupStep(stringResource(R.string.setup_step_limits), limitsDone, onOpenBudgets),
                        SetupStep(stringResource(R.string.setup_step_bedtime), bedtimeDone, onOpenBudgets),
                        SetupStep(stringResource(R.string.setup_step_pin), pinDone) { showSetPin = true },
                        // Deliberately not part of the condition above: a family that has
                        // decided against a filter should not be shown a permanent unticked
                        // box. It belongs on the list while the list is up, and the web-filter
                        // screen keeps the same door open afterwards.
                        SetupStep(stringResource(R.string.setup_step_filter), settings.hasWebFilter(), onOpenWebFilter),
                    ),
                )
            }
        }

        // The children of THIS family, with the day's numbers at a glance.
        item {
            SectionHeader(
                stringResource(R.string.children_section),
                icon = Icons.Outlined.Groups,
                accent = SectionAccent.FAMILY,
            )
        }
        if (settings.children.isEmpty()) {
            item {
                Text(
                    stringResource(R.string.children_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            CardGroup {
                val parentNow = LocalDateTime.now()
                settings.children.forEachIndexed { index, entry ->
                    val snapshot = snapshots.firstOrNull { it.childId == entry.childId }
                    // Averages come from the parent-side ledger, dated by the child's clock
                    // (a child in another timezone is on another calendar day).
                    val ledger = snapshot?.let { ledgers[UsageLedger.keyOf(it.childId, it.deviceId)].orEmpty() }
                    val childToday = snapshot?.let {
                        es.makensi.android.walcott.data.ChildStats.localNow(it.tzOffsetMinutes, nowMs, parentNow)
                            .toLocalDate().toEpochDay()
                    }
                    // The map is only worth a slot when it can show something: tracking or
                    // history on for this child, or a trail already reported.
                    val resolved = settings.resolveForChild(entry.childId)
                    val locationOn = resolved.trackingIntervalMinutes > 0 || resolved.locationHistoryEnabled ||
                        snapshot?.locations?.isNotEmpty() == true
                    ChildRow(
                        entry = entry,
                        snapshot = snapshot,
                        lastSeenMs = snapshot?.let { lastSeen[it.deviceId] },
                        nowMs = nowMs,
                        rulesVersion = rulesVersion,
                        devices = es.makensi.android.walcott.sync.SyncEngine.devicesOf(snapshots, entry.childId),
                        avg7 = ledger?.let { UsageLedger.averageDaily(it, childToday!!, days = 7) },
                        avg30 = ledger?.let { UsageLedger.averageDaily(it, childToday!!, days = 30) },
                        showMap = snapshot != null && locationOn,
                        pending = PolicyDiff.childKey(entry.childId) in pendingKeys,
                        position = cardPosition(index, settings.children.size),
                        onClick = { onOpenChild(entry.childId) },
                        onOpenMap = { onOpenMap(entry.childId) },
                        // A member with no phone yet has nothing to act on — their card leads to
                        // the page with the pairing code instead. An adult being helped gets the
                        // sheet without the rows about limits: opening installs for a setup
                        // afternoon, catching up and finding the phone are theirs as much as anyone's.
                        onQuickActions = if (snapshot == null) {
                            null
                        } else {
                            ({ quickActionsFor = entry.childId })
                        },
                    )
                }
            }
        }
        item {
            OutlinedButton(onClick = { showAddChild = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(spacing.xs))
                Text(stringResource(R.string.add_child))
            }
        }

        // This family's general settings, under the children: the home reads top-down as
        // "who is on the phone right now" first, and "how the family's rules are set" after.
        item {
            SectionHeader(
                stringResource(R.string.home_section_manage),
                icon = Icons.AutoMirrored.Outlined.Rule,
                accent = SectionAccent.RULES,
            )
        }
        item {
            CardGroup {
                // Each row says whether what it leads to is waiting to be sent, so a parent can
                // see from here that a change of theirs is still on this phone.
                NavCard(
                    Icons.Outlined.Schedule,
                    stringResource(R.string.nav_limits_title),
                    stringResource(R.string.nav_limits_subtitle),
                    onOpenBudgets,
                    position = CardPosition.First,
                    pending = pendingKeys.any {
                        it == PolicyDiff.DEFAULT_BUDGET || it == PolicyDiff.BEDTIME ||
                            it == PolicyDiff.SCREEN_FREE || it.startsWith("app:")
                    },
                )
                NavCard(
                    Icons.Outlined.CalendarMonth,
                    stringResource(R.string.nav_calendar_title),
                    stringResource(R.string.nav_calendar_subtitle),
                    onOpenCalendar,
                    position = CardPosition.Middle,
                    pending = PolicyDiff.CALENDAR in pendingKeys,
                )
                NavCard(
                    Icons.Outlined.Groups,
                    stringResource(R.string.nav_family_settings_title),
                    stringResource(R.string.nav_family_settings_subtitle),
                    onOpenFamily,
                    position = CardPosition.Last,
                    // The family hub is everything that isn't the two rows above.
                    pending = pendingKeys.any {
                        it in setOf(
                            PolicyDiff.WEB_FILTER, PolicyDiff.RESTRICTIONS, PolicyDiff.EARN,
                            PolicyDiff.LOCATION, PolicyDiff.NEW_APP_ALERTS, PolicyDiff.FAMILY_NAME,
                        )
                    },
                )
            }
        }

        // The wall, in digest form: the last few lines in one compact card, with the full feed
        // one tap away. A notification can be swiped away and lost; its message survives there.
        val renderable = events.filter(::eventRenderable)
        if (renderable.isNotEmpty()) {
            item {
                RecentActivityCard(
                    events = es.makensi.android.walcott.sync.ParentEvent.collapseRepeats(renderable).take(HOME_FEED_COUNT),
                    childName = { event ->
                        settings.children.firstOrNull { it.childId == event.childId }?.name
                            ?: event.childName.ifBlank { stringResource(R.string.family_default_name) }
                    },
                    nowMs = nowMs,
                    onSeeAll = onOpenActivity,
                )
            }
        }

        // Everything sent to a child device that hasn't finished: queued remote fixes, pushed
        // installs waiting for their tap in Play, location requests. Visible so the parent
        // doesn't re-send blindly, and cancellable while still queued.
        if (pendingOps.isNotEmpty()) {
            item {
                SectionHeader(
                    stringResource(R.string.pending_ops_title),
                    supporting = stringResource(R.string.pending_ops_hint),
                )
            }
            items(pendingOps, key = { "op-" + it.deviceId + it.action + it.arg + it.sentAtMs }) { op ->
                Box(Modifier.animateItem()) {
                    PendingOpRow(
                        op = op,
                        childName = childNameFor(op.deviceId, settings.children, snapshots),
                        nowMs = nowMs,
                        onCancel = when {
                            // Delivered installs can be dismissed: the child may simply never
                            // finish in Play, and the parent shouldn't stare at it for a week.
                            op.delivered -> {
                                { viewModel.dismissPendingOp(op.id) }
                            }
                            op.action == SyncEngine.ACTION_LOCATE -> {
                                { viewModel.cancelLocationRequest(op.deviceId) }
                            }
                            else -> {
                                { viewModel.cancelRemoteCommand(op.id) }
                            }
                        },
                    )
                }
            }
        }

        // A family that existed before the on-device copies did has no key for them yet, and
        // there is no reliable moment when it would appear: app lock is off by default, and with
        // biometrics on the PIN is never typed at all. Left to a settings screen this would be
        // the same opt-in nobody switches on that the copies exist to replace.
        if (needsBackupPin) {
            item { EnableLocalBackupCard(onEnable = { showBackupPin = true }) }
        }


        if (legacyDevices.isNotEmpty()) {
            item {
                SectionHeader(
                    stringResource(R.string.legacy_devices_header),
                    icon = Icons.Outlined.PhoneAndroid,
                    accent = SectionAccent.DEVICE,
                )
            }
            item {
                CardGroup {
                    legacyDevices.forEachIndexed { index, device ->
                        LegacyDeviceRow(
                            device,
                            release = releases[device.deviceId],
                            nowMs = nowMs,
                            position = cardPosition(index, legacyDevices.size),
                            onClick = { orphanDevice = device },
                        )
                    }
                }
            }
        }

        item { Spacer(Modifier.height(spacing.xl)) }
    }

    orphanDevice?.let { device ->
        OrphanDeviceDialog(
            device = device,
            release = releases[device.deviceId],
            nowMs = nowMs,
            onDismiss = { orphanDevice = null },
            onCancelRelease = { commandId ->
                orphanDevice = null
                viewModel.cancelRemoteCommand(commandId)
            },
            onAdopt = { orphanDevice = null; adoptingDevice = device },
            onRelease = { orphanDevice = null; releasingDevice = device },
            onForget = { orphanDevice = null; removingDevice = device },
        )
    }

    adoptingDevice?.let { device ->
        AdoptDeviceDialog(
            initialName = device.displayName,
            onDismiss = { adoptingDevice = null },
            onAdopt = { name ->
                viewModel.adoptOrphanDevice(device.childId, name)
                adoptingDevice = null
            },
        )
    }

    releasingDevice?.let { device ->
        WalcottAlertDialog(
            onDismissRequest = { releasingDevice = null },
            title = { Text(stringResource(R.string.orphan_release)) },
            text = { Text(stringResource(R.string.orphan_release_confirm, device.displayName)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.releaseChildDevice(device.deviceId)
                    releasingDevice = null
                }) { Text(stringResource(R.string.orphan_release_confirm_button)) }
            },
            dismissButton = {
                TextButton(onClick = { releasingDevice = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }

    removingDevice?.let { device ->
        WalcottAlertDialog(
            onDismissRequest = { removingDevice = null },
            title = { Text(stringResource(R.string.legacy_remove_title)) },
            text = {
                val releasing = releases[device.deviceId]?.let { !it.expired } == true
                Text(
                    stringResource(
                        if (releasing) R.string.legacy_remove_confirm_releasing else R.string.legacy_remove_confirm,
                        device.displayName,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removeLegacyDevice(device.deviceId)
                    removingDevice = null
                }) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { removingDevice = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }

    if (showBackupPin) {
        LocalBackupPinDialog(
            viewModel = viewModel,
            onDismiss = { showBackupPin = false },
        )
    }

    quickActionsFor?.let { childId ->
        QuickActionsSheet(
            viewModel = viewModel,
            childId = childId,
            onDismiss = { quickActionsFor = null },
            onOpenDetail = { onOpenChild(childId) },
        )
    }

    if (showAddChild) {
        AddChildDialog(
            onDismiss = { showAddChild = false },
            onAdd = { name, kind ->
                showAddChild = false
                onOpenChild(viewModel.addChild(name, kind))
            },
        )
    }

    if (showSetPin) ChangePinDialog(viewModel) { showSetPin = false }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChildRow(
    entry: ChildEntry,
    snapshot: ChildSnapshot?,
    lastSeenMs: Long?,
    nowMs: Long,
    rulesVersion: Long,
    /** Every device of theirs in use; the status chips say the worst of them. */
    devices: List<ChildSnapshot> = listOfNotNull(snapshot),
    avg7: UsageLedger.Average?,
    avg30: UsageLedger.Average?,
    /** Show the map shortcut (location on for this child, or a trail already reported). */
    showMap: Boolean,
    /** This child's own rules were edited here and haven't been sent yet (see PolicyDiff). */
    pending: Boolean,
    position: CardPosition = CardPosition.Single,
    onClick: () -> Unit,
    onOpenMap: () -> Unit,
    /** The small sheet of things done in seconds (see [QuickActionsSheet]); null for an adult. */
    onQuickActions: (() -> Unit)? = null,
) {
    val spacing = Tokens.spacing
    // Dated by the child's clock, not the parent's: a child in another timezone is on another
    // calendar day, and matched against the parent's its usage would read as zero all day.
    // Every device of theirs, added up, like the averages beside it (see UsageLedger.combined).
    val usageToday = devices
        .filter { es.makensi.android.walcott.data.ChildStats.reportsCurrentDay(it.epochDay, it.tzOffsetMinutes, nowMs, LocalDateTime.now()) }
        .sumOf { device -> es.makensi.android.walcott.data.ChildStats.screenTodaySeconds(device.usage.map { it.seconds }, device.screenTimeTodaySeconds) }
    // A quiet child is almost always just a phone at rest (Doze) — say so neutrally, and
    // save the red for silences longer than any benign gap (see Staleness).
    val tier = if (snapshot == null) Staleness.Tier.FRESH else Staleness.tierOf(lastSeenMs, nowMs)

    val accent = if (tier == Staleness.Tier.SILENT) {
        MaterialTheme.colorScheme.error
    } else {
        Tokens.accent(SectionAccent.FAMILY)
    }
    // The one line under the name, when there is something to say: no phone yet, or a phone that
    // has gone quiet. Everything else about this member is a number or a chip below.
    val silence = Duration.ofMillis(Staleness.silenceMs(lastSeenMs, nowMs) ?: 0).humanize()
    // The phone's own account of why it is quiet, when it left one (see LastGasp): "its battery
    // ran out at 17:42" outranks any silence counted from here.
    val lastWord = snapshot?.lastGasp?.let { es.makensi.android.walcott.sync.LastGaspText.describe(LocalContext.current, it) }
    val subtitle: Pair<String, Color>? = when {
        snapshot == null ->
            stringResource(R.string.device_not_linked) to MaterialTheme.colorScheme.onSurfaceVariant
        lastWord != null -> lastWord to if (tier == Staleness.Tier.SILENT) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
        tier == Staleness.Tier.SILENT ->
            stringResource(R.string.child_stale_line, silence) to MaterialTheme.colorScheme.error
        tier != Staleness.Tier.FRESH ->
            stringResource(R.string.child_resting_line, silence) to MaterialTheme.colorScheme.onSurfaceVariant
        else -> null
    }

    WalcottCard(onClick = onClick, position = position) {
        // Three blocks, top to bottom, answering three questions in the order they are asked:
        // who is this, how is their day going, and what can I do about it. They used to be one
        // row — name, three numbers and three bare icons competing for the same line — which put
        // the day's figures in a column so narrow they wrapped mid-phrase, and left the only
        // things on the card you can actually press looking like decoration.
        Column(Modifier.padding(spacing.lg)) {
            // --- Who ---
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(AVATAR_SIZE).clip(CircleShape).background(accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        // Two kinds of member, told apart before a word is read: a phone being
                        // limited and a phone being looked after are not the same job.
                        memberIcon(entry.kind),
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.width(spacing.md))
                Column(Modifier.weight(1f)) {
                    Text(entry.name, style = MaterialTheme.typography.titleMedium)
                    subtitle?.let { (text, color) ->
                        Text(text, style = MaterialTheme.typography.bodySmall, color = color)
                    }
                }
                // The card opens their page; this says so. It is not a button — the whole card
                // is the target, which is why it is comfortably large enough to hit.
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Edited here and not sent yet, then sent and not confirmed yet: two states, in the
            // order they happen. Indented to the name rather than to the card, because they are
            // facts about this person; and with the card's whole width to wrap into, so several
            // warnings at once are lines instead of a tower.
            Column(Modifier.padding(start = AVATAR_SIZE + spacing.md)) {
                if (pending) PendingChip(Modifier.padding(top = spacing.sm))
                if (snapshot != null) StatusChips(devices.ifEmpty { listOf(snapshot) }, rulesVersion)
            }

            // --- How their day is going ---
            // Three equal columns rather than a flowing row: the numbers line up between
            // siblings, and a long label in the long locale can no longer push the last one onto
            // a line of its own.
            if (snapshot != null) {
                Row(
                    Modifier.fillMaxWidth().padding(top = spacing.md),
                    horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                ) {
                    ChildStat(
                        Duration.ofSeconds(usageToday).humanize(),
                        stringResource(R.string.stat_today),
                        Modifier.weight(1f),
                    )
                    ChildStat(
                        avg7?.let { Duration.ofSeconds(it.seconds).humanize() } ?: "—",
                        stringResource(R.string.stat_avg7),
                        Modifier.weight(1f),
                    )
                    ChildStat(
                        avg30?.let { Duration.ofSeconds(it.seconds).humanize() } ?: "—",
                        stringResource(R.string.stat_avg30),
                        Modifier.weight(1f),
                    )
                }
            }

            // --- What you can do about it ---
            // Buttons with words on them, on their own line under a rule. As icons they were
            // three small glyphs in a row that also held a chevron, and nothing said which of
            // them did something and which was decoration.
            if (onQuickActions != null || showMap) {
                HorizontalDivider(
                    Modifier.padding(top = spacing.md),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = spacing.md),
                    horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                ) {
                    onQuickActions?.let { open ->
                        CardAction(
                            icon = Icons.Outlined.Bolt,
                            label = stringResource(R.string.child_card_actions),
                            onClick = open,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (showMap) {
                        CardAction(
                            icon = Icons.Outlined.Map,
                            label = stringResource(R.string.child_card_map),
                            onClick = onOpenMap,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/** The member's avatar, and therefore the indent everything else about them lines up with. */
private val AVATAR_SIZE = 44.dp

/** One of the card's own actions: a real button, thumb-sized, with the word on it. */
@Composable
private fun CardAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = Tokens.spacing.md),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(Tokens.spacing.sm))
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** One of the day's three numbers, with what it measures under it. */
@Composable
private fun ChildStat(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(value, style = MaterialTheme.typography.titleLarge, softWrap = false)
        Text(
            // labelMedium, like the tiles on the member's own page: the same number in the same
            // words has to look the same in both places.
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
        )
    }
}

/**
 * The home's activity digest: the newest few lines, compact, in one card. The wall used to be
 * eight full-size rows and dominated the screen — the family, not the log, is what the home is
 * for. Everything else lives behind "see all" ([ActivityScreen]).
 */
@Composable
private fun RecentActivityCard(
    /** Collapsed feed entries: each with how many identical lines it stands for. */
    events: List<Pair<es.makensi.android.walcott.sync.ParentEvent, Int>>,
    childName: @Composable (es.makensi.android.walcott.sync.ParentEvent) -> String,
    nowMs: Long,
    onSeeAll: () -> Unit,
) {
    val spacing = Tokens.spacing
    WalcottCard(modifier = Modifier.padding(top = spacing.sm)) {
        Column(Modifier.padding(spacing.lg)) {
            Text(stringResource(R.string.timeline_title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(spacing.sm))
            events.forEach { (event, times) -> EventLine(event, childName(event), nowMs, repeat = times) }
            TextButton(
                onClick = onSeeAll,
                modifier = Modifier.align(Alignment.End).padding(top = spacing.xs),
            ) { Text(stringResource(R.string.timeline_see_all)) }
        }
    }
}

/**
 * A child's domain selection waiting to be turned into rules. Highlighted in the primary colour
 * rather than the panic red: this is an invitation, not an alarm.
 */
@Composable
private fun DomainRequestHomeRow(childName: String, appLabel: String, count: Int, onOpen: () -> Unit) {
    val spacing = Tokens.spacing
    val color = MaterialTheme.colorScheme.primary
    WalcottCard(onClick = onOpen, color = color.copy(alpha = 0.12f)) {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Language, contentDescription = null, tint = color, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.domains_home_title, childName),
                    style = MaterialTheme.typography.titleMedium,
                    color = color,
                )
                Text(
                    pluralStringResource(R.plurals.domains_home_sub, count, count, appLabel),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * A child's pending emergency release, at the very top of the parent's home. The child detail
 * screen holds the actual refusal button; this is the "you cannot miss this" line.
 */
@Composable
private fun PanicHomeRow(childName: String, request: PanicRequest, onOpen: () -> Unit) {
    val spacing = Tokens.spacing
    val color = MaterialTheme.colorScheme.error
    val hoursLeft = (PanicProtocol.remainingCheckpoints(request) * PanicProtocol.CHECKPOINT_INTERVAL_SEC / 3600).toInt()
    WalcottCard(onClick = onOpen, color = color.copy(alpha = 0.12f)) {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Warning, contentDescription = null, tint = color, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.panic_alert_title, childName),
                    style = MaterialTheme.typography.titleMedium,
                    color = color,
                )
                Text(
                    if (hoursLeft > 0) {
                        pluralStringResource(R.plurals.panic_card_left, hoursLeft, hoursLeft)
                    } else {
                        stringResource(R.string.panic_card_done)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = color,
                )
            }
        }
    }
}

@Composable
private fun GuidedSetupCard(onClick: () -> Unit) {
    val spacing = Tokens.spacing
    WalcottCard(onClick = onClick, color = MaterialTheme.colorScheme.primaryContainer) {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Outlined.AutoFixHigh,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.guided_setup_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                    stringResource(R.string.guided_setup_card_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

private data class SetupStep(val label: String, val done: Boolean, val onClick: () -> Unit)

@Composable
private fun SetupChecklistCard(steps: List<SetupStep>) {
    val spacing = Tokens.spacing
    WalcottCard(color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(spacing.lg)) {
            Text(
                stringResource(R.string.setup_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                stringResource(R.string.setup_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
            )
            Spacer(Modifier.height(spacing.sm))
            steps.forEach { step ->
                Row(
                    Modifier.fillMaxWidth()
                        // Done steps stay as a record, not a button; pending ones navigate.
                        .then(if (step.done) Modifier else Modifier.clickable(onClick = step.onClick))
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // The check "lights up" when a step completes rather than swapping abruptly.
                    val stepTint by animateColorAsState(
                        targetValue = if (step.done) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.5f)
                        },
                        animationSpec = tween(Tokens.motion.medium),
                        label = "stepTint",
                    )
                    Icon(
                        if (step.done) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                        contentDescription = null,
                        tint = stepTint,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(spacing.sm))
                    Text(
                        step.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    if (!step.done) {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.6f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

/** At-a-glance health of a linked child: a green shield when all good, warning chips otherwise. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusChips(devices: List<ChildSnapshot>, rulesVersion: Long) {
    val spacing = Tokens.spacing
    val warn = es.makensi.android.walcott.ui.theme.Tokens.warning
    val error = MaterialTheme.colorScheme.error
    // A member with a phone and a tablet is as well as the worse of the two: each chip below asks
    // its question of every device of theirs.
    val enforcement = listOf(EnforcementStatus.NONE, EnforcementStatus.ACCESSIBILITY, EnforcementStatus.DEVICE_OWNER)
        .firstOrNull { status -> devices.any { it.enforcement == status } }
    val setupUnmet = devices.flatMap { it.setupUnmet }.distinct()
    val chips = buildList {
        // Rule edits in flight: the child hasn't confirmed the latest policy version yet
        // (legacy children that don't report it never show this, rather than always).
        if (devices.any { it.appliedPolicyVersion in 1 until rulesVersion }) {
            add(Triple(Icons.Outlined.Sync, stringResource(R.string.chip_rules_syncing), warn))
        }
        when (enforcement) {
            EnforcementStatus.DEVICE_OWNER ->
                add(Triple(Icons.Filled.Shield, stringResource(R.string.chip_protected), MaterialTheme.colorScheme.secondary))
            EnforcementStatus.ACCESSIBILITY ->
                add(Triple(Icons.Filled.Shield, stringResource(R.string.chip_partial), warn))
            EnforcementStatus.NONE ->
                add(Triple(Icons.Filled.Warning, stringResource(R.string.chip_unprotected), error))
        }
        // Settings nobody granted at enrollment. Shown instead of the usage-access chip when it
        // is one of them: the fuller answer, and two chips for one cause is just noise.
        if (setupUnmet.isNotEmpty()) {
            add(
                Triple(
                    Icons.Filled.Warning,
                    pluralStringResource(R.plurals.chip_setup_pending, setupUnmet.size, setupUnmet.size),
                    error,
                ),
            )
        } else if (devices.any { !it.usageAccessOn }) {
            add(Triple(Icons.Filled.Warning, stringResource(R.string.chip_usage_off), error))
        }
        if (devices.any { !it.networkLocationOn }) add(Triple(Icons.Filled.Warning, stringResource(R.string.chip_indoor_off), warn))
        if (devices.any { it.appVersionCode in 1 until es.makensi.android.walcott.BuildConfig.VERSION_CODE }) {
            add(Triple(Icons.Filled.Warning, stringResource(R.string.chip_outdated), warn))
        }
    }
    if (chips.isEmpty()) return
    // FlowRow, not Row: with the longer locale and several warnings at once the chips outgrow
    // the column, and a plain Row squeezes the last one into a zero-width, letter-per-line
    // tower that stretches the whole card. Overflowing chips wrap to the next line instead.
    FlowRow(
        Modifier.padding(top = spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(spacing.xs),
        verticalArrangement = Arrangement.spacedBy(spacing.xs),
    ) {
        chips.forEach { (icon, label, color) ->
            Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.14f)) {
                Row(
                    Modifier.padding(horizontal = spacing.sm, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(label, style = MaterialTheme.typography.labelSmall, color = color, softWrap = false)
                }
            }
        }
    }
}

/**
 * A device that reports in but has no entry in the registry.
 *
 * Two different phones look identical from here and must not be described identically: one paired
 * with a pre-registry build and never had a childId, the other belonged to a member somebody
 * removed. The second is the one that used to be quietly abandoned — still enforcing the family's
 * rules, still Device Owner, unmanageable — so it is the one that gets the two ways out
 * ([onAdopt] takes it back, [onRelease] frees the phone for good).
 *
 * A phone with a release queued says where that stands instead ([release]): the row is kept until
 * the phone confirms, and without saying so it looked exactly like one nobody had done anything about.
 */
@Composable
private fun LegacyDeviceRow(
    device: ChildSnapshot,
    release: SyncEngine.ReleaseStatus?,
    nowMs: Long,
    position: CardPosition = CardPosition.Single,
    onClick: () -> Unit,
) {
    val spacing = Tokens.spacing
    WalcottCard(position = position, onClick = onClick) {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Outlined.PhoneAndroid,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(spacing.md))
            Column(Modifier.weight(1f)) {
                Text(device.displayName, style = MaterialTheme.typography.titleMedium)
                when {
                    release == null -> Text(
                        stringResource(
                            if (device.childId.isBlank()) R.string.legacy_device_hint else R.string.orphan_device_hint,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Still managed, and nothing more will happen on its own: the parent's to act on.
                    release.expired -> Text(
                        stringResource(R.string.release_unconfirmed_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    // The same waiting line as an install the child has still to finish in Play.
                    else -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.5.dp,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        Spacer(Modifier.width(spacing.xs))
                        Text(
                            stringResource(R.string.release_pending_hint, relativeAge(release.sentAtMs, nowMs)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                }
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * What can be done about an unmanaged device: take it back, free it, or forget it here.
 *
 * "Forget" is deliberately last and deliberately described as doing nothing to the phone — it is
 * the one that reads like the answer and is not.
 */
@Composable
private fun OrphanDeviceDialog(
    device: ChildSnapshot,
    /** Its queued release, if any: while one is on its way, the dialog is about that. */
    release: SyncEngine.ReleaseStatus?,
    nowMs: Long,
    onDismiss: () -> Unit,
    onAdopt: () -> Unit,
    onRelease: () -> Unit,
    onCancelRelease: (commandId: String) -> Unit,
    onForget: () -> Unit,
) {
    val context = LocalContext.current
    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(device.displayName) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spacing.md)) {
                Text(
                    when {
                        release == null -> stringResource(R.string.orphan_device_body)
                        release.expired -> stringResource(R.string.release_unconfirmed_text)
                        else -> stringResource(
                            R.string.release_pending_text,
                            relativeAge(release.sentAtMs, nowMs),
                            android.text.format.DateUtils.formatDateTime(
                                context,
                                release.sentAtMs + RemoteAction.RELEASE_TTL_MS,
                                android.text.format.DateUtils.FORMAT_SHOW_DATE or
                                    android.text.format.DateUtils.FORMAT_SHOW_TIME,
                            ),
                        )
                    },
                )
                if (release != null && !release.expired) {
                    // Taking back a phone that is on its way out would contradict the order still
                    // queued for it, and sending the order twice adds nothing: the one answer
                    // offered is withdrawing it.
                    OutlinedButton(onClick = { onCancelRelease(release.commandId) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.release_cancel))
                    }
                } else {
                    if (device.childId.isNotBlank()) {
                        OutlinedButton(onClick = onAdopt, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.orphan_adopt))
                        }
                    }
                    if (es.makensi.android.walcott.sync.RemoteAction.canRelease(device.appVersionCode)) {
                        OutlinedButton(onClick = onRelease, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.orphan_release))
                        }
                    } else {
                        // Say why the way out is missing, rather than offering one that answers
                        // "unsupported": this device's build predates the remote release.
                        Text(
                            stringResource(R.string.release_needs_update),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                OutlinedButton(onClick = onForget, modifier = Modifier.fillMaxWidth()) {
                    // Says what it does to a release on its way: it withdraws it (see
                    // SyncManager.forgetChildDevice), and a button that read "just remove from
                    // this list" there would be describing the opposite.
                    Text(
                        stringResource(
                            if (release != null && !release.expired) R.string.orphan_forget_and_cancel else R.string.orphan_forget,
                        ),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/** Names the member an orphaned device is coming back as. */
@Composable
private fun AdoptDeviceDialog(initialName: String, onDismiss: () -> Unit, onAdopt: (String) -> Unit) {
    var name by remember { mutableStateOf(initialName) }
    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.orphan_adopt)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spacing.sm)) {
                Text(stringResource(R.string.orphan_adopt_body))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.child_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onAdopt(name.trim()) }) {
                Text(stringResource(R.string.orphan_adopt_confirm))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** How many wall entries the home shows (the full capped feed stays in the store). */
private const val HOME_FEED_COUNT = 4

/** The registry name for a device, falling back to what the device calls itself. */
private fun childNameFor(deviceId: String, children: List<ChildEntry>, snapshots: List<ChildSnapshot>): String {
    val snapshot = snapshots.firstOrNull { it.deviceId == deviceId } ?: return deviceId
    return children.firstOrNull { it.childId == snapshot.childId }?.name ?: snapshot.displayName
}

/**
 * One in-flight remote operation. Queued ones carry a cancel affordance; delivered ones
 * (an install prompt already opened on the child) only wait, so they just say so.
 */
@Composable
private fun PendingOpRow(
    op: SyncEngine.PendingOp,
    childName: String,
    nowMs: Long,
    onCancel: (() -> Unit)?,
) {
    val spacing = Tokens.spacing
    val (icon, title) = when (op.action) {
        RemoteAction.INSTALL_APP -> Icons.Outlined.InstallMobile to stringResource(R.string.pending_op_install, op.arg)
        RemoteAction.UPDATE_NOW -> Icons.Outlined.SystemUpdate to stringResource(R.string.remote_update_now)
        RemoteAction.REAPPLY_POLICY -> Icons.Outlined.Security to stringResource(R.string.remote_reapply)
        RemoteAction.REQUEST_PERMISSIONS -> Icons.Outlined.Key to stringResource(R.string.remote_ask_permissions)
        RemoteAction.RELEASE_DEVICE -> Icons.Outlined.LockOpen to stringResource(R.string.release_remote_action)
        RemoteAction.REMOVE_SPACE -> Icons.Outlined.PhoneAndroid to stringResource(R.string.other_space_remove)
        SyncEngine.ACTION_LOCATE -> Icons.Outlined.MyLocation to stringResource(R.string.pending_op_locate)
        // A newer build's action this one doesn't know: show it raw rather than hide it.
        else -> Icons.Outlined.PhoneAndroid to op.action
    }
    val age = Duration.ofMillis((nowMs - op.sentAtMs).coerceAtLeast(0)).humanize()

    WalcottCard {
        Row(
            Modifier.padding(horizontal = spacing.lg, vertical = spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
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
                    stringResource(R.string.pending_op_meta, childName, age),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (op.delivered) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.5.dp,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        Spacer(Modifier.width(spacing.xs))
                        Text(
                            stringResource(R.string.pending_op_waiting_install),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                }
            }
            if (onCancel != null) {
                IconButton(onClick = onCancel) {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.action_cancel),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * The name and the one thing that has to be decided before the phone exists: whose it is.
 *
 * Asked here rather than offered as a setting afterwards, because the kind is what picks this
 * member's starting defaults (see [es.makensi.android.walcott.data.MemberKind]), and defaults only mean anything
 * at the moment something is created.
 */
@Composable
private fun AddChildDialog(onDismiss: () -> Unit, onAdd: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(es.makensi.android.walcott.data.MemberKind.CHILD) }
    var explaining by remember { mutableStateOf(false) }
    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_child)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spacing.md)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.child_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MemberKindChooser(
                    kind = kind,
                    onSelect = { kind = it },
                    onExplain = { explaining = true },
                )
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onAdd(name.trim(), kind) }) {
                Text(stringResource(R.string.action_add))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
    if (explaining) MemberKindSheet(onDismiss = { explaining = false })
}

/**
 * Asks for the PIN once so the nightly on-device copies can start (see [es.makensi.android.walcott.sync.LocalBackupStore]).
 * Only shown while there is no key: it disappears for good the moment one is derived.
 */
@Composable
private fun EnableLocalBackupCard(onEnable: () -> Unit) {
    val spacing = Tokens.spacing
    WalcottCard(color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f)) {
        Column(Modifier.padding(spacing.lg)) {
            Text(
                stringResource(R.string.local_backup_enable_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                stringResource(R.string.local_backup_enable_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = spacing.xs),
            )
            androidx.compose.material3.TextButton(
                onClick = onEnable,
                modifier = Modifier.padding(top = spacing.xs),
            ) { Text(stringResource(R.string.local_backup_enable_action)) }
        }
    }
}

/** Takes the PIN once and derives the on-device backup key from it; wrong PINs keep it open. */
@Composable
private fun LocalBackupPinDialog(viewModel: WalcottViewModel, onDismiss: () -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    WalcottAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.local_backup_enable_title)) },
        text = {
            Column {
                Text(stringResource(R.string.local_backup_pass_prompt), style = MaterialTheme.typography.bodyMedium)
                es.makensi.android.walcott.ui.components.PassphraseField(
                    value = pin,
                    onValueChange = { pin = it; failed = false },
                    label = stringResource(R.string.backup_pass_label),
                    minLength = es.makensi.android.walcott.sync.FamilyBackup.MIN_PASSPHRASE_CHARS,
                    enabled = !busy,
                    isError = failed,
                    supportingText = if (failed) stringResource(R.string.backup_save_failed) else null,
                    autoFocus = true,
                    modifier = Modifier.padding(top = Tokens.spacing.sm),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = pin.length >= es.makensi.android.walcott.sync.FamilyBackup.MIN_PASSPHRASE_CHARS && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        val ok = runCatching { viewModel.enableLocalBackups(pin) }.isSuccess
                        if (ok) onDismiss() else failed = true
                        busy = false
                    }
                },
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(stringResource(R.string.local_backup_enable_action))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/**
 * A phone in this family is ringing right now, with the way to end it and the way to put the
 * card away.
 *
 * Both, because they answer different situations. "Stop" is for the ordinary one — the phone has
 * been found, or was never lost. Dismiss is for the one nobody can see from here: a phone that
 * stopped ringing without being able to say so, because its battery went or whoever found it
 * switched it off. The card would otherwise sit there until its own deadline passed, offering to
 * stop a sound that ended minutes ago.
 */
@Composable
private fun RingingChildCard(name: String, onStop: () -> Unit, onDismiss: () -> Unit) {
    val spacing = Tokens.spacing
    WalcottCard(color = MaterialTheme.colorScheme.errorContainer) {
        Row(Modifier.padding(spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Outlined.NotificationsActive,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(26.dp),
            )
            Spacer(Modifier.width(spacing.md))
            Text(
                if (name.isBlank()) {
                    stringResource(R.string.ring_active_title_unnamed)
                } else {
                    stringResource(R.string.ring_active_title, name)
                },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onStop) {
                Text(
                    stringResource(R.string.ring_active_stop),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.ring_active_dismiss),
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

/**
 * "Everybody put it down" — the whole family paused at once, and given back the same way.
 *
 * The same instant, undoable action as the per-member chips, and deliberately the same three
 * durations: a family that has learnt what "30" means on one member's sheet has learnt it here.
 */
@Composable
private fun PauseEveryoneRow(viewModel: WalcottViewModel, anyPaused: Boolean) {
    val spacing = Tokens.spacing
    val snackbar = LocalSnackbar.current
    val undo = stringResource(R.string.action_undo)
    Row(
        Modifier.fillMaxWidth().padding(vertical = spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Outlined.PauseCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(R.string.pause_everyone),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (anyPaused) {
            val resumed = stringResource(R.string.pause_everyone_resumed)
            ActionChip(stringResource(R.string.quick_resume)) {
                viewModel.resumeEveryone()
                snackbar.show(resumed)
            }
        } else {
            PAUSE_EVERYONE_MINUTES.forEach { minutes ->
                val label = stringResource(R.string.quick_minutes, minutes)
                val said = stringResource(R.string.pause_everyone_done, minutes)
                ActionChip(label) {
                    viewModel.pauseEveryone(minutes)
                    snackbar.show(said, undo) { viewModel.resumeEveryone() }
                }
            }
        }
    }
}

/** The same three the per-member sheet offers, so the numbers mean one thing in this app. */
private val PAUSE_EVERYONE_MINUTES = listOf(15, 30, 60)
