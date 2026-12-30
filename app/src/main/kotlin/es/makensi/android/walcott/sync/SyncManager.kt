package es.makensi.android.walcott.sync

import android.content.Context
import android.os.Build
import es.makensi.android.walcott.data.BlockKinds
import es.makensi.android.walcott.data.PinLockout
import es.makensi.android.walcott.data.PinResult
import es.makensi.android.walcott.data.PolicySettings
import es.makensi.android.walcott.data.SettingsStore
import es.makensi.android.walcott.data.WalcottRepository
import es.makensi.android.walcott.data.withChildDomainRules
import es.makensi.android.walcott.data.withFamilyDomainRules
import es.makensi.android.walcott.BuildConfig
import es.makensi.android.walcott.enforcement.DeviceRestrictions
import es.makensi.android.walcott.enforcement.EnforcementBackends
import es.makensi.android.walcott.enforcement.UsageAccess
import es.makensi.android.walcott.notifications.NotificationLog
import es.makensi.android.walcott.location.LocationSampler
import es.makensi.android.walcott.rules.EarnGrant
import es.makensi.android.walcott.rules.IdleEarnConfig
import es.makensi.android.walcott.rules.IdleEarnEngine
import es.makensi.android.walcott.ui.format.humanizeSilence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.LocalDate
import java.util.UUID

/**
 * How a restore ended (see [SyncManager.restoreBackup]).
 *
 * [ALREADY_MANAGED_ELSEWHERE] is not a failure of the file: it is this family being live on
 * another phone right now, which restoring on top of would end for good.
 */
enum class RestoreResult { OK, BAD_FILE, ALREADY_MANAGED_ELSEWHERE }

/**
 * How pairing a child's phone ended.
 *
 * [PAIRED_NO_CONTACT] is a success that has to be reported honestly: the code was right and this
 * phone joined the family, but nothing it published reached the relay, so the parent will not see
 * it check in until whatever is in the way is gone.
 */
enum class PairResult {
    PAIRED, PAIRED_NO_CONTACT, BAD_CODE,

    /** This phone already belongs to another family: leaving it takes that family's PIN. */
    NEEDS_PIN,
}

/**
 * Orchestrates the family sync: pairing, publishing this device's snapshot, applying
 * incoming ones, and the remote extra-time flow. Enforcement stays fully local — this only
 * distributes rules and reports over the [SyncTransport].
 */
class SyncManager(
    private val context: Context,
    private val repository: WalcottRepository,
    private val settingsStore: SettingsStore,
    private val identityStore: IdentityStore,
    private val syncStore: SyncStore,
    private val scope: CoroutineScope,
    private val iconStore: IconStore = IconStore(context),
    /**
     * Which family this manager speaks for. Only ever visible where two families would otherwise
     * collide outside their own stores — the on-device backup files, so far. The wire has no
     * notion of it: a family IS its topic and key (see [es.makensi.android.walcott.data.FamilyIds]).
     */
    /** Which family this manager speaks for; public so a callback can find its way back here. */
    val familyId: String = es.makensi.android.walcott.data.FamilyIds.DEFAULT,
    /**
     * This family's name when alerts need to say which family they are about (a parent holding
     * more than one), null otherwise. A lambda because both halves of that answer — the family
     * count and the name — change while the app runs.
     */
    private val familyLabel: suspend () -> String? = { null },
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var transport: SyncTransport? = null

    /**
     * Relays this phone listens to — and publishes on — besides the primary, by URL.
     *
     * Two reasons to have one. On the parent, the relay the family is moving AWAY from, kept
     * connected during a migration: the parent publishes to both while any device might still be
     * listening to the old one, and listens on both so a straggler's acknowledgement arrives
     * wherever it is sent from; closed as soon as every known device has confirmed the move, or
     * when the window runs out (see [RemoteAction.RELAY_MIGRATION_WINDOW_MS]). On a child, the
     * backups of the family's plan that failover has switched on (see [RelayFailover]).
     */
    private val extraTransports = java.util.concurrent.ConcurrentHashMap<String, SyncTransport>()

    /**
     * Parent: the relays a switch order is published to without a socket open on them — the
     * family's backups and the public mirrors a hunting child may be looking on (see
     * [extraTargets]). Built on first use, dropped on any reconnect.
     */
    private val backupPublishers = java.util.concurrent.ConcurrentHashMap<String, SyncTransport>()

    /** In-memory mirror of [SyncState.relayCursors], for the extra transports' sinceProviders. */
    private val relayCursorCache = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var reEmitJob: Job? = null
    /** Parent-only republish-on-edit collector; tracked so reconnects don't stack duplicates. */
    private var settingsWatchJob: Job? = null
    /** In-memory mirror of [SyncState.ntfySinceSec] so the transport's sinceProvider never blocks. */
    @Volatile private var sinceCache: Long = 0

    /**
     * Everything the relay hands over, handled one item at a time and in the order it arrived.
     *
     * Each message used to be handled in a coroutine of its own on the default dispatcher, so two
     * that arrived a moment apart could be applied in either order — and for a parent snapshot that
     * withdrew a command, "either order" includes running the command after it was taken back.
     * One consumer, started on the first connection, makes arrival order the order of effect.
     */
    private val inbound = kotlinx.coroutines.channels.Channel<Inbound>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private val inboundConsumer: Job by lazy {
        scope.launch {
            for (item in inbound) {
                // Nothing an item does may end this loop. It is the only reader of everything the
                // relay sends: a throw that escaped it — a store write refused on a full phone, say
                // — left the channel filling with messages nobody would ever read, on a phone that
                // went on publishing and so looked perfectly alive to the parent.
                try {
                    when (item) {
                        is Inbound.Live -> {
                            // Advance the cursor even if handling throws: a single message that
                            // always fails to process must not wedge the `since=` replay and
                            // re-deliver itself forever. Losing its content is fine — the sender
                            // re-emits every cycle.
                            runCatching { handleIncoming(item.raw, item.connectedAs, item.timeSec, item.relay) }
                                .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "handleIncoming failed", it) }
                            if (item.relay != null) {
                                advanceRelayCursor(item.relay, item.timeSec)
                            } else if (item.advancesCursor) {
                                advanceCursor(item.timeSec)
                            }
                        }
                        is Inbound.Backlog -> {
                            runCatching { handleBacklog(item.messages, item.connectedAs, item.relay) }
                                .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "handling the relay backlog failed", it) }
                            val newest = item.messages.maxOfOrNull { it.timeSec }
                            when {
                                item.relay != null -> newest?.let { advanceRelayCursor(item.relay, it) }
                                newest != null -> advanceCursor(newest)
                                else -> markChannelOk()
                            }
                            // The primary's only: what a release waits on is its own reconnect.
                            if (item.relay == null) caughtUp.value = caughtUp.value + 1
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    es.makensi.android.walcott.debug.DebugLog.e(TAG, "the relay reader hit a failure it survives", t)
                }
            }
        }
    }

    /**
     * How many catch-ups have been handled — each read of the relay's backlog, empty ones too. A
     * counter, so a caller can wait for the catch-up that follows a reconnect of its own (see
     * [releaseAfterListening]) rather than for a fixed few seconds.
     */
    private val caughtUp = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /**
     * The relay just answered this phone's catch-up, with or without anything in it: the channel
     * works right now. Counted like a received message (see [advanceCursor]), because the
     * check-ins that used to bring this phone its own echo every quarter of an hour are now three
     * quarters apart, and "the channel works" is what the emergency release is gated on.
     */
    private suspend fun markChannelOk() {
        val now = System.currentTimeMillis()
        syncStore.update { it.copy(lastChannelOkMs = now) }
    }

    /** One thing [inbound] carries: a message as it arrives, or a backlog read in one go. */
    private sealed interface Inbound {
        val connectedAs: FamilyIdentity

        class Live(
            val raw: String,
            val timeSec: Long,
            override val connectedAs: FamilyIdentity,
            /** False for anything not off the primary's stream, whose cursor this is. */
            val advancesCursor: Boolean,
            /** The relay it came from when it is not the primary; that relay's cursor moves instead. */
            val relay: String? = null,
        ) : Inbound

        class Backlog(
            val messages: List<RelayMessage>,
            override val connectedAs: FamilyIdentity,
            val relay: String? = null,
        ) : Inbound
    }
    /** When the live socket was opened, so a socket that never delivered anything can still be
     *  judged stale (see [reconnectIfChannelStale]). */
    @Volatile private var connectedAtMs: Long = 0
    /** Wall clock of the last successful publish, so heartbeats can skip redundant ones. */
    @Volatile private var lastPublishAtMs: Long = 0


    /** Commands run while the store refused to record them (see applyCommands); newest last. */
    @Volatile private var commandsRunUnrecorded: Set<String> = emptySet()

    /** The answer to the last command, while the store refuses to hold it (see applyCommands). */
    @Volatile private var unrecordedAck: CommandAck? = null
    /**
     * The publish whose echo would prove something about this device's clock: its nonce, and
     * what the local clock read when it went out. Replaced by the next publish and cleared once
     * measured, so only the newest publish is ever paired (see [ClockGuard.skewFromOwnEcho]).
     */
    @Volatile private var awaitedEcho: Pair<Long, Long>? = null
    /** Serializes remote-command execution across concurrently handled parent snapshots. */
    private val commandMutex = Mutex()
    /**
     * Serializes [applyChildSnapshot] across concurrently handled child snapshots. Its event
     * gates ("this ack completes a queued command", "this request is new") are check-then-act
     * against a state read before the store update: when an ntfy reconnect replays a backlog,
     * the same snapshot content is in flight several times at once, and without the lock each
     * copy passes the gate and appends a duplicate feed entry.
     */
    private val childSnapshotMutex = Mutex()
    /** Same, for the emergency-release checkpoints (see [evaluatePanic]). */
    private val panicMutex = Mutex()
    /** In-flight debounced auto-backup rewrite; replaced on every new trigger. */
    /** Child-only resend loop for a domain batch in flight (see [nudgeDomainBatch]). */
    private var domainNudgeJob: Job? = null

    val identity: StateFlow<FamilyIdentity> =
        identityStore.identity.stateIn(scope, SharingStarted.Eagerly, FamilyIdentity())

    /** Device mode for boot routing: null until the first real DataStore read lands. */
    val bootMode: StateFlow<DeviceMode?> =
        identityStore.identity.map { it.effectiveMode }.stateIn(scope, SharingStarted.Eagerly, null)

    val state: StateFlow<SyncState> =
        syncStore.state.stateIn(scope, SharingStarted.Eagerly, SyncState())

    /**
     * Requests from all children that the parent hasn't resolved yet.
     *
     * Expired ones drop out here too, not only on the child that sent them: an older child
     * build keeps re-sending a request forever, and a question from last week has no business
     * sitting above today's on the parent's home. Judged when the store changes rather than on
     * a timer — a child publishes at least every half hour, so the list is never stale for long.
     *
     * Repeats collapse the same way ([SyncEngine.newestPerTarget]): an impatient child asking
     * three times about one app is one card, not three — three of which would let the parent
     * grant the same request three times over.
     */
    val pendingRequests: StateFlow<List<PendingRequest>> = syncStore.state.map { s ->
        val now = System.currentTimeMillis()
        val resolved = s.resolutions.map { it.requestId }.toSet()
        s.children.flatMap { child ->
            SyncEngine.newestPerTarget(child.requests).map { request ->
                PendingRequest(
                    childName = child.displayName,
                    request = request,
                    childId = child.childId,
                    usage = child.usage,
                    epochDay = child.epochDay,
                    tzOffsetMinutes = child.tzOffsetMinutes,
                    screenTotalSeconds = child.screenTimeTodaySeconds,
                )
            }
        }.filter {
            it.request.requestId !in resolved &&
                !SyncEngine.requestExpired(it.request.createdAtEpochMs, now)
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /**
     * A request, plus what the asking child had spent when they sent it. Carried here rather
     * than looked up at the card: the parent's screens hold requests and snapshots in separate
     * lists keyed differently, and the answer to "should I say yes" is the usage, so it travels
     * with the question (see [es.makensi.android.walcott.data.ChildStats.usedTodayOn]).
     */
    data class PendingRequest(
        val childName: String,
        val request: ExtraTimeRequest,
        val childId: String = "",
        val usage: List<UsageEntry> = emptyList(),
        val epochDay: Long = 0,
        val tzOffsetMinutes: Int? = null,
        /** The phone's own count of today (see ChildSnapshot.screenTimeTodaySeconds); -1 = not said. */
        val screenTotalSeconds: Long = -1,
    )

    /** Generic asks (apps, anything) from all children that the parent hasn't resolved yet. */
    val pendingAsks: StateFlow<List<PendingAsk>> = syncStore.state.map { s ->
        val now = System.currentTimeMillis()
        val resolved = s.resolutions.map { it.requestId }.toSet()
        s.children.flatMap { child -> child.asks.map { PendingAsk(child.displayName, it) } }
            .filter {
                it.ask.requestId !in resolved && !SyncEngine.requestExpired(it.ask.createdAtEpochMs, now)
            }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    data class PendingAsk(val childName: String, val ask: ChildRequest)

    /**
     * Domain selections from children that have arrived whole and the parent hasn't answered.
     * Incomplete batches are held back on purpose: acting on the slices that made it through
     * would block a list nobody chose (see [DomainInbox]).
     */
    val pendingDomainBatches: StateFlow<List<DomainInboxEntry>> = syncStore.state.map { s ->
        s.domainInbox.filter { it.complete && it.batchId !in s.domainsHandled }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Until when app installs are temporarily allowed on this device, whoever opened the window. */
    val installExemption: StateFlow<Long> =
        syncStore.state.map { it.installExemptionUntilMs }.stateIn(scope, SharingStarted.Eagerly, 0L)

    /**
     * The same window, but only when a PERSON opened it — a PIN window or an approved ask.
     *
     * What every screen wants, and never [installExemption]: during the nightly update hour
     * installs are technically possible and nothing about that is an invitation, since the guard
     * goes on suspending whatever appears. Told as "you can install your app now, 58 minutes
     * left", which is what the child's home screen used to say at four in the morning, it is
     * both false and an invitation.
     */
    val personalInstallExemption: StateFlow<Long> = syncStore.state
        .map { if (it.installWindowMaintenance) 0L else it.installExemptionUntilMs }
        .stateIn(scope, SharingStarted.Eagerly, 0L)

    // --- Child-side visibility of its own request lifecycle ---

    /** This device's own unanswered time requests (child home "waiting" section). */
    val myPendingRequests: StateFlow<List<ExtraTimeRequest>> =
        syncStore.state.map { it.pendingRequests }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /**
     * Help asks the store refused to hold, and receipts it refused to record: a phone whose storage
     * is full. Sent and shown from here until the store takes them, because the help button on a
     * full phone (an elderly relative's, most often) is exactly when it must still work.
     */
    private val unrecordedAsks = MutableStateFlow<List<ChildRequest>>(emptyList())
    private val unrecordedReceipts = MutableStateFlow<Set<String>>(emptySet())

    /** The stored asks with [unrecordedAsks] on top; a help ask in memory supersedes a stored one. */
    private fun asksWithUnrecorded(stored: List<ChildRequest>, extra: List<ChildRequest>): List<ChildRequest> {
        if (extra.isEmpty()) return stored
        val helpInMemory = extra.any { it.kind == ChildRequest.KIND_HELP }
        val kept = stored.filterNot { s -> (helpInMemory && s.kind == ChildRequest.KIND_HELP) || extra.any { it.requestId == s.requestId } }
        return kept + extra
    }

    /** This device's own unanswered asks (apps, anything). */
    val myPendingAsks: StateFlow<List<ChildRequest>> =
        kotlinx.coroutines.flow.combine(syncStore.state, unrecordedAsks) { s, extra -> asksWithUnrecorded(s.pendingAsks, extra) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Which of those asks the relay has confirmed it took (see [SyncState.askReceipts]). */
    val myAskReceipts: StateFlow<Set<String>> =
        kotlinx.coroutines.flow.combine(syncStore.state, unrecordedReceipts) { s, extra -> s.askReceipts + extra }
            .stateIn(scope, SharingStarted.Eagerly, emptySet())

    /** The domain selection this device last sent, and how far it got (see [sendDomains]). */
    val domainDelivery: StateFlow<DomainBatch?> =
        syncStore.state.map { it.domainBatch }.stateIn(scope, SharingStarted.Eagerly, null)

    /** The parents' latest answer (approval/denial/bonus), until the child dismisses it. */
    val notice: StateFlow<NoticeEntry?> =
        syncStore.state.map { it.lastNotice }.stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun dismissNotice() {
        syncStore.update { it.copy(lastNotice = null) }
    }

    // --- Lifecycle ---

    fun start() {
        scope.launch {
            val id = identityStore.current()
            connect(id)
            // A parent's process is started by its catch-up alarm every ten to thirty minutes
            // whenever Android has let it go, and each start used to publish — up to a hundred
            // messages a day from that alone. It publishes on start only when it has not lately.
            val lastSent = PublishLedger.today(id.ntfyServer).lastSentAtMs
            // A child that never had a parent snapshot written down starts counting the parent's
            // silence from now, not from 1970 (see SyncState.lastParentSnapshotAtMs).
            if (id.role == Role.CHILD && syncStore.current().lastParentSnapshotAtMs == 0L) {
                runCatching { syncStore.update { it.copy(lastParentSnapshotAtMs = System.currentTimeMillis()) } }
            }
            val recently = System.currentTimeMillis() - lastSent < ROUTINE_PUBLISH_MIN_MS
            // Unless something was queued after that last publish got through — a command or an
            // answer whose own publish failed in a process that has since gone.
            val s = syncStore.current()
            val queuedSince = maxOf(
                s.commands.maxOfOrNull { it.issuedAtMs } ?: 0L,
                s.resolutions.maxOfOrNull { it.resolvedAtEpochMs } ?: 0L,
            )
            if (id.isPaired && !(id.role == Role.PARENT && recently && queuedSince <= lastSent)) publishSelf()
        }
        watchNetwork()
        watchPublishHealth()
    }

    /**
     * Says out loud when the relay stops accepting this phone's messages.
     *
     * [PublishHealth] has counted this since 0.62 and showed it on the relay card, which is a
     * screen nobody opens until they already suspect something. The failure it describes is
     * silent by construction — the inbound socket is a different connection, so both phones go
     * on looking healthy to each other — and on the public relay the ordinary cause is a
     * per-visitor daily limit that a household shares. That limit is reachable by a family with
     * several children, and burnable on purpose by anyone in the house.
     *
     * One notice per outage, cleared when a publish succeeds, so a train tunnel says nothing.
     */
    private fun watchPublishHealth() {
        scope.launch {
            PublishHealth.status
                .map { it.failing to it.rateLimited }
                .distinctUntilChanged()
                .collect { (failing, rateLimited) ->
                    if (identityStore.current().effectiveMode != DeviceMode.PARENT) return@collect
                    if (failing) {
                        SyncNotifications.notifyRelayRefusing(context, familyLabel(), rateLimited)
                    } else {
                        SyncNotifications.cancelRelayRefusing(context)
                    }
                }
        }
    }

    /**
     * Brings a pending reconnect forward the moment the device has a usable network again.
     *
     * The socket's backoff grows with how long the outage has already lasted, which is right
     * while there is nothing to connect to and exactly wrong the instant there is: the longest
     * outages ended in the longest silences AFTER they were over. A child coming up from the
     * underground could sit for five more minutes, on a working network, with the parent's
     * message already waiting on the relay for it.
     *
     * Registered once for the process and never unregistered — it outlives every pairing, and a
     * healthy socket ignores the callback anyway, so there is nothing to leak but the callback
     * itself.
     *
     * **It asks about networks that are not VPNs, which is the only way to be told anything here.**
     * This used to watch the DEFAULT network, and on a child running the web filter the default
     * network is Walcott's own tunnel — whose `Network` object does not change when the thing
     * underneath it does. So the one event this exists for, a hand-off from Wi-Fi to mobile data,
     * never arrived. Nothing broke visibly, because the four-minute WebSocket ping notices a dead
     * socket within about eight minutes and the half-hourly heartbeat rebuilds whatever that
     * misses; the cost was up to eight minutes per hand-off in which rules, granted minutes and
     * every remote command stopped arriving while the child still looked healthy to the parent.
     * The filter's own callback was rewritten for exactly this reason (see
     * [es.makensi.android.walcott.net.WalcottVpnService]); this one had the same bug and no symptom loud enough
     * to find it.
     *
     * Below Android 12 every matching network reports itself rather than only the best, so this can
     * fire more than once for one hand-off. Harmless: a healthy socket ignores it.
     */
    private fun watchNetwork() {
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        val manager = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            // Only ever touched on the handler's single thread below.
            private val validated = HashSet<android.net.Network>()

            override fun onAvailable(network: android.net.Network) {
                transport?.onNetworkAvailable()
                extraTransports.values.forEach { it.onNetworkAvailable() }
                flushUnsentHelp()
                flushFailedPublish()
            }

            // A network arrives before it is any use when it sits behind a login page (a hotel,
            // a train, a school). The reconnect [onAvailable] brought forward hit the portal and
            // failed, the backoff grew, and when the person finished logging in nothing said so:
            // up to five minutes more on a working connection. The moment the system validates
            // the network is that missing "now".
            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    validated.remove(network)
                    return
                }
                if (!validated.add(network)) return
                transport?.onNetworkAvailable()
                extraTransports.values.forEach { it.onNetworkAvailable() }
            }

            override fun onLost(network: android.net.Network) {
                validated.remove(network)
            }
        }
        val request = android.net.NetworkRequest.Builder()
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        // Its own thread, not the main looper: the body opens a socket, and this fires several
        // times a minute on a phone being carried around. The thread lives as long as the callback,
        // which is the life of the process.
        val handler = android.os.Handler(
            android.os.HandlerThread("walcott-sync-net").apply { start() }.looper,
        )
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                // Android 12 and up names its best match and nothing else, which is the question.
                manager.registerBestMatchingNetworkCallback(request, callback, handler)
            } else {
                manager.registerNetworkCallback(request, callback, handler)
            }
        }.onFailure {
            networkCallbackRegistered.set(false)
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not follow the network: ${it.javaClass.simpleName}")
        }
    }

    private val networkCallbackRegistered = java.util.concurrent.atomic.AtomicBoolean(false)

    /** When this phone last re-sent a call for help on a network coming back (see [flushUnsentHelp]). */
    @Volatile private var lastHelpFlushAtMs = 0L

    /**
     * Sends a call for help the relay never took, the moment there is a network again.
     *
     * Everything else on this phone can wait for the next heartbeat; this cannot. A person who
     * pressed the button in a basement, a lift or a dead spot had their ask written down and then
     * waited on the re-emit (fifteen minutes, and only while the process lives) or the heartbeat
     * (thirty) — after the coverage came back, with the screen truthfully saying "it goes the
     * moment this phone can reach your family" and nothing making that moment arrive.
     *
     * Only for a help ask, and only while the relay has not confirmed it ([HelpAsks.unconfirmed]):
     * this callback fires several times a minute on a phone being carried around, and a publish
     * on each would be a radio bill for nothing.
     */
    private fun flushUnsentHelp() {
        scope.launch {
            val state = syncStore.current()
            val asks = asksWithUnrecorded(state.pendingAsks, unrecordedAsks.value)
            if (HelpAsks.unconfirmed(asks, state.askReceipts + unrecordedReceipts.value).isEmpty()) return@launch
            val now = System.currentTimeMillis()
            // Against a hand-off that flaps: one attempt a minute is already far faster than
            // anything that used to carry this, and a failed publish leaves the ask unconfirmed
            // so the next network event tries again.
            if (now - lastHelpFlushAtMs < HELP_FLUSH_MIN_INTERVAL_MS) return@launch
            lastHelpFlushAtMs = now
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "a network is back and a call for help is unsent; publishing now")
            runCatching { publishSelf() }
                .onFailure { es.makensi.android.walcott.debug.DebugLog.w(TAG, "re-sending the call for help failed", it) }
        }
    }

    @Volatile private var lastFailedFlushAtMs = 0L

    /**
     * A network is back and the last publish this phone tried did not get through: send the
     * current state now. With the quarter-hourly re-emit gone, a request or an answer lost to a
     * dead zone would otherwise wait for the next heartbeat; this is the same idea as
     * [flushUnsentHelp], for everything else. At most once a minute: hand-overs come in flurries.
     */
    private fun flushFailedPublish() {
        if (PublishHealth.status.value.consecutiveFailures == 0) return
        val now = System.currentTimeMillis()
        if (now - lastFailedFlushAtMs < 60_000L) return
        lastFailedFlushAtMs = now
        scope.launch {
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "a network is back after a failed publish; publishing now")
            runCatching { publishSelf() }
        }
    }

    /**
     * Parent: says when the hosted relay's daily allowance — one for every phone behind the home
     * connection — is nearly spent, or already refusing one of the family's phones.
     *
     * Each phone counts only itself, so until now only the phone that hit the wall knew, and a
     * child's refusal reached nobody: [ChildSnapshot.relayQuotaUntilMs] travelled in every
     * check-in and was read by no one. Run on every child report; each alert is said once — the
     * refusal once per refusal, the warning once per relay day.
     */
    private suspend fun noteFamilyRelayQuota() {
        val id = identityStore.current()
        if (!FamilyQuota.sharesAllowance(id.ntfyServer)) return
        val state = syncStore.current()
        val now = System.currentTimeMillis()
        val current = SyncEngine.currentDevices(state.children, state.lastSeen, now)
        // Never past the relay's midnight, which is when its count starts again: child messages are
        // not signed, and a forged figure must not hold an alert up for longer than a real one.
        val refusedUntil = minOf(FamilyQuota.refusedUntil(current, now), LedgerDay.nextUtcMidnight(now))
        if (refusedUntil > now && refusedUntil > state.relayQuotaNotifiedUntilMs) {
            syncStore.update { it.copy(relayQuotaNotifiedUntilMs = refusedUntil) }
            SyncNotifications.notifyFamilyRelayRefused(context, familyLabel(), refusedUntil)
            return
        }
        val day = LedgerDay.utcDayOf(now)
        if (state.relayNearLimitWarnedDay == day) return
        val sent = FamilyQuota.familySentToday(PublishLedger.today(id.ntfyServer).on(now).sent, current, day)
        if (!FamilyQuota.nearLimit(sent)) return
        syncStore.update { it.copy(relayNearLimitWarnedDay = day) }
        SyncNotifications.notifyRelayNearLimit(context, familyLabel(), sent)
    }

    /** The children this phone has republished for while they were behind (see [republishIfBehind]). */
    private val behindRepublished = java.util.concurrent.ConcurrentHashMap<String, SyncEngine.Behind>()

    /**
     * Parent: a child just said it is on older rules than this phone has published — the snapshot
     * that would bring it up to date was lost, or sent before it was listening. Publishing again,
     * once in a while per child, is what the quarter-hourly re-emit used to do for everybody all
     * the time. Not straight after a publish of our own: the child may simply not have read it yet.
     * And not for ever: a phone stuck through a few of them cannot take these rules, and the
     * family's relay allowance is better spent elsewhere (see SyncEngine.republishFor).
     */
    private fun republishIfBehind(snapshot: ChildSnapshot, rulesVersion: Long) {
        val now = System.currentTimeMillis()
        if (snapshot.appliedPolicyVersion in 1 until rulesVersion && now - lastPublishAtMs in 0 until BEHIND_GRACE_MS) return
        val previous = behindRepublished[snapshot.deviceId]
        val (go, next) = SyncEngine.republishFor(
            previous, snapshot.appliedPolicyVersion, rulesVersion, now, BEHIND_REPUBLISH_MIN_MS,
        )
        if (next == null) behindRepublished.remove(snapshot.deviceId) else behindRepublished[snapshot.deviceId] = next
        if (!go || next == null) return
        es.makensi.android.walcott.debug.DebugLog.i(
            TAG,
            "${snapshot.deviceId} is behind (${snapshot.appliedPolicyVersion} < $rulesVersion); publishing again" +
                if (next.republishes >= SyncEngine.MAX_BEHIND_REPUBLISHES) " for the last time" else "",
        )
        scope.launch { runCatching { publishSelf() } }
    }

    /**
     * One connect at a time. Between closing the old transport and installing the new one this
     * reads the store, which suspends, and two connects interleaving there — the screen turning
     * on as the heartbeat reconnects, say — each built a transport and only one was kept: the
     * other lived on unreferenced, with its own socket, reconnect loop and thread, handing every
     * message over twice for the rest of the process.
     */
    private val connectMutex = Mutex()

    private suspend fun connect(id: FamilyIdentity) = connectMutex.withLock { connectLocked(id) }

    private suspend fun connectLocked(id: FamilyIdentity) {
        transport?.close()
        // Forgotten at once, not when its replacement is installed below: a connect cancelled in
        // between (its caller's time ran out) left a closed transport in place, which every check
        // for "no channel" reads as one that exists.
        transport = null
        closeExtras()
        if (!id.isPaired) return
        // Released and still paired is a release interrupted before it forgot the family (see
        // PanicRelease.finishIfInterrupted). Reconnecting would publish this phone to a parent
        // that already let it go.
        if (id.released) return
        sinceCache = maxOf(sinceCache, syncStore.current().ntfySinceSec)
        connectedAtMs = System.currentTimeMillis()
        relayCursorCache.putAll(syncStore.current().relayCursors)
        transport = NtfyTransport(
            id.ntfyServer,
            id.topic,
            token = id.relayPlan.tokenFor(id.ntfyServer),
            // A short keepalive while someone is watching, a long one the rest of the day
            // (see Http.activeWebSocketClient). The interval is fixed when the client is
            // built, so this is read at connect time and a change means a reconnect.
            client = if (interactive) es.makensi.android.walcott.net.Http.activeWebSocketClient
            else es.makensi.android.walcott.net.Http.webSocketClient,
            sinceProvider = { sinceCache },
            // A child that has just been paired reads what its parent has already published, so it
            // starts on the family's rules rather than on none until the next publish. A parent
            // has nothing in a backlog it needs before it has a cursor.
            firstConnectBacklogSec = if (id.role == Role.CHILD) NtfyTransport.MAX_BACKLOG_SEC else 0L,
        ).also { t ->
            inboundConsumer.start()
            t.connect(
                onMessage = { raw, timeSec -> inbound.trySend(Inbound.Live(raw, timeSec, id, advancesCursor = true)) },
                onBacklog = { backlog -> inbound.trySend(Inbound.Backlog(backlog, id)) },
            )
        }
        connectExtras(id)
        // Parent republishes whenever the rules change. Cancel any previous collector
        // first: connect() runs again on re-pairing, and a leaked collector would double
        // every publish for the rest of the process's life.
        settingsWatchJob?.cancel()
        settingsWatchJob = if (id.role == Role.PARENT) {
            scope.launch {
                // Guard each emission: a transient failure while republishing a rule edit must
                // not tear down the collector and leave the parent silently no longer syncing
                // its edits for the rest of the process.
                settingsStore.settings.drop(1).collect {
                    runCatching { onPolicyEdited() }
                        .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "scheduling the policy push failed", it) }
                }
            }
        } else {
            null
        }
        // A burst of edits that was still being held when the process died: the child would
        // reject it for ever after (its version never went up), so push it now.
        if (id.role == Role.PARENT && syncStore.current().pendingPolicyPush) {
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "publishing a rule edit held across a restart")
            runCatching { flushPolicyPush() }
                .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "flushing the held policy failed", it) }
        }
        // Re-emit heals lost messages from the moment a device is paired — including devices
        // paired during this process's lifetime (pairing used to publish exactly once). The
        // parent's only: a child's check-ins are its heartbeat (see ROUTINE_PUBLISH_MIN_MS), and a
        // child re-emitting every quarter of an hour on top of it was most of what took a home to
        // the hosted relay's daily limit (see PublishLedger).
        if (id.role == Role.PARENT) periodicReEmit()
    }

    /** Whether someone is currently looking at the app; picks the keepalive (see [connect]). */
    @Volatile private var interactive = false

    /** The mode last asked for, which a deferred switch applies once the socket has settled. */
    @Volatile private var desiredInteractive = false
    private var modeSwitchJob: kotlinx.coroutines.Job? = null

    /**
     * Follows whether the app is in the foreground, so the socket's keepalive matches what is
     * being asked of it.
     *
     * The rebuild is the point as much as the interval is: it replaces a socket that may have
     * died silently at exactly the moment a person starts waiting on it, and the new one replays
     * from the `since=` cursor, so nothing is lost.
     *
     * A switch on a socket younger than [MODE_SWITCH_MIN_SOCKET_AGE_MS] is DEFERRED rather than
     * dropped, and that matters in both directions. Dropping it would leave the app on the long
     * keepalive for a whole session whenever the socket happened to be built moments before the
     * screen appeared — the ordinary case at start-up — and, worse, leave it on the SHORT one for
     * ever if the drop happened on the way to the background. Deferring converges either way, and
     * cancelling any pending switch means someone flicking between apps pays for one reconnect at
     * the end rather than one per flick.
     */
    suspend fun setInteractive(nowInteractive: Boolean) {
        // Putting the app away is the clearest possible "I have finished editing": there is
        // nothing left to coalesce with, so the held policy goes now instead of making a child
        // wait out the rest of a window nobody is going to add to.
        if (!nowInteractive) {
            runCatching { flushPolicyPush() }
                .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "flushing on background failed", it) }
        }
        desiredInteractive = nowInteractive
        modeSwitchJob?.cancel()
        val id = identityStore.current()
        // Nothing to rebuild yet: record it, and the next connect() picks the right client.
        if (!id.isPaired || transport == null) {
            interactive = nowInteractive
            return
        }
        if (nowInteractive == interactive) return
        val settledFor = System.currentTimeMillis() - connectedAtMs
        if (settledFor >= MODE_SWITCH_MIN_SOCKET_AGE_MS) {
            applyKeepalive(id, nowInteractive)
        } else {
            modeSwitchJob = scope.launch {
                delay(MODE_SWITCH_MIN_SOCKET_AGE_MS - settledFor)
                val want = desiredInteractive
                if (want != interactive) {
                    runCatching { applyKeepalive(identityStore.current(), want) }
                        .onFailure { es.makensi.android.walcott.debug.DebugLog.w(TAG, "deferred keepalive switch failed", it) }
                }
            }
        }
    }

    private suspend fun applyKeepalive(id: FamilyIdentity, nowInteractive: Boolean) {
        interactive = nowInteractive
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "keepalive now ${if (nowInteractive) "active" else "idle"}")
        connect(id)
    }

    /**
     * Rebuilds the socket when nothing has arrived over it for too long (see
     * [ChannelHealth.needsReconnect]). Called from the heartbeat, the one wakeup Doze always
     * honours.
     *
     * The inbound socket is the only way a child hears anything — new rules, granted time, every
     * remote command, the refusal of an emergency release — and publishing is a separate HTTP
     * call that keeps working regardless, so a dead socket looks like a perfectly healthy child
     * from the parent's side. Ping frames make most deaths visible to OkHttp itself; this is the
     * backstop for the ones that aren't, and it costs one comparison per half-hour.
     */
    suspend fun reconnectIfChannelStale() {
        val id = identityStore.current()
        if (!id.isPaired) return
        // No transport at all is the stalest channel there is: the first connect of this process
        // failed (a store read refused at start-up, say), and every path that rebuilds a socket
        // starts from an existing one — so nothing would ever have tried again.
        if (transport == null) {
            if (id.released) return
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "no relay connection at all; connecting")
            connect(id)
            runCatching { publishSelf() }
            return
        }
        // A reconnect still sitting out its backoff is brought forward. Its timer only runs while
        // the CPU does, so on a phone asleep in a pocket a three-second wait could last until the
        // fallback below, an hour and a half later; this alarm is what wakes the phone anyway.
        transport?.nudge()
        extraTransports.values.forEach { it.nudge() }
        // Whether the primary still carries the parent, now that another half hour has passed, or
        // it is time to look for the parent's switch order (see RelayHunt). Before the staleness check, which returns early on a healthy socket.
        runCatching { huntCheck() }.onFailure { es.makensi.android.walcott.debug.DebugLog.w(TAG, "hunt check failed", it) }
        val lastProof = maxOf(syncStore.current().lastChannelOkMs, connectedAtMs)
        if (!ChannelHealth.needsReconnect(lastProof, System.currentTimeMillis())) return
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "no message for ${ChannelHealth.RECONNECT_AFTER_MS / 60_000} min; reconnecting")
        connect(id)
        // The new socket replays from the cursor; this says "we are here" to anyone who missed us.
        runCatching { publishSelf() }
    }

    /**
     * Rebuilds the socket whatever its apparent health, and waits for the backlog it replays.
     *
     * For the one moment where "the socket looks fine" is not good enough: the three minutes
     * before a device releases itself. A refusal published while this phone was away is sitting
     * on the relay and only a fresh connection asks for it — and a socket that died fifty-nine
     * minutes ago is not stale enough for [reconnectIfChannelStale] to touch, which would leave
     * the parent's answer on the relay while the phone let itself go.
     */
    private suspend fun reconnectNow() {
        val id = identityStore.current()
        if (!id.isPaired || transport == null) return
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "rebuilding the relay socket before releasing")
        connect(id)
    }

    /**
     * Opens (or closes) the connection to the relay a parent is moving away from (see
     * [extraTransports]), and forgets the publish-only ones so the next order is published from
     * the plan as it now stands.
     *
     * Idempotent and called from [connect], so a process restart mid-migration puts the second
     * socket back rather than silently finishing the migration early for the phones that have not
     * moved yet.
     */
    private suspend fun connectExtras(id: FamilyIdentity) {
        closeExtras()
        if (!id.isPaired || id.released) return
        for (url in listenedRelays(id)) {
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "also listening on $url")
            extraTransports[url] = NtfyTransport(
                url,
                id.topic,
                token = id.relayPlan.tokenFor(url),
                primary = false,
                client = es.makensi.android.walcott.net.Http.webSocketClient,
                sinceProvider = { relayCursorCache[url] ?: 0L },
                // What matters on the relay being left arrives live: acknowledgements of the move.
                firstConnectBacklogSec = 0L,
            ).also { t ->
                inboundConsumer.start()
                t.connect(
                    onMessage = { raw, timeSec -> inbound.trySend(Inbound.Live(raw, timeSec, id, advancesCursor = false, relay = url)) },
                    onBacklog = { backlog -> inbound.trySend(Inbound.Backlog(backlog, id, relay = url)) },
                )
            }
        }
    }

    private fun closeExtras() {
        extraTransports.values.forEach { it.close() }
        extraTransports.clear()
        backupPublishers.values.forEach { it.close() }
        backupPublishers.clear()
    }

    /**
     * The relays besides the primary this phone holds a socket open to: on a parent, the relay of
     * a migration still in flight. A child listens to its primary only — when that dies, it looks
     * for the parent's switch order instead (see [huntCheck]).
     */
    private suspend fun listenedRelays(id: FamilyIdentity): List<String> =
        if (id.role == Role.PARENT) listOfNotNull(id.previousNtfyServer.takeIf { migrationOpen(id) }) else emptyList()

    /**
     * Child: one step of the watch over the primary (see [RelayHunt.next]). From the heartbeat —
     * the wakeup that notices the outage — and from [HuntAlarm], which alone runs the rounds
     * ([runRound]): a round polls several relays and can outlast the heartbeat's receiver.
     */
    suspend fun huntCheck(runRound: Boolean = false) {
        val id = identityStore.current()
        if (id.role != Role.CHILD || id.released) {
            HuntAlarm.cancel(context)
            return
        }
        val now = System.currentTimeMillis()
        RelayHealthBook.checkNetwork(now)
        val proof = RelayHealthBook.health(id.ntfyServer).lastProofMs
        val lastOffline = RelayHealthBook.lastOfflineMs()
        // Read and written in one store update, like every other change to this state.
        var before = RelayHunt.Hunt()
        var next = before
        syncStore.update { st ->
            before = st.hunt
            next = RelayHunt.next(st.hunt, id.ntfyServer, proof, st.relayHeardAtMs[id.ntfyServer] ?: 0L, lastOffline, now)
            st.copy(hunt = next)
        }
        if (!next.hunting) {
            if (before.hunting) es.makensi.android.walcott.debug.DebugLog.i(TAG, "${id.ntfyServer} carries the family again; no more looking")
            // Whatever armed it: a chain left over from a hunt this phone no longer remembers
            // (a re-pairing, a lost store) must not wake it every quarter of an hour for ever.
            HuntAlarm.cancel(context)
            return
        }
        if (!before.hunting) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "${id.ntfyServer} has not carried the family; looking for the parent's switch order")
        }
        if (runRound && RelayHunt.roundDue(next, now)) {
            huntRound(id, next, now)
            next = syncStore.current().hunt
        }
        // Armed for when the next round is due, every time: the alarm does not survive a reboot,
        // and the heartbeat that comes back after one is what puts it back. Never pushed later by
        // a heartbeat that comes more often than the rounds.
        val dueIn = if (next.lastRoundMs <= 0) HUNT_FIRST_ROUND_MS else next.lastRoundMs + RelayHunt.roundEveryMs(next, now) - now
        if (next.hunting) HuntAlarm.schedule(context, dueIn.coerceAtLeast(HUNT_FIRST_ROUND_MS))
    }

    /**
     * The debug harness's way in (`--es hunt now`): hunts at once, from twelve hours back, instead
     * of after an hour of silence a scenario cannot wait out.
     */
    internal suspend fun huntNow() {
        val id = identityStore.current()
        if (id.role != Role.CHILD) return
        val now = System.currentTimeMillis()
        syncStore.update {
            it.copy(hunt = RelayHunt.Hunt(primary = id.ntfyServer, sinceMs = now, outageFromMs = now - RelayHunt.MAX_LOOKBACK_MS))
        }
        huntCheck(runRound = true)
    }

    /**
     * Child: a relay to publish on as well, for the moment a switch order found there is handled
     * (see [huntRound]) — so the answer to it, a refusal included, reaches a parent that may only
     * be listening there, not only the primary that died.
     */
    @Volatile private var replyAlsoOn: RelaySpec? = null

    /**
     * One round of the hunt: one poll of each candidate (see [RelayHunt.candidates]), all at once,
     * each read from where the last round stopped there (from the outage's start the first time),
     * for the parent's switch order. Only the newest parent message on each is opened — fetched,
     * when the relay kept it as a file — which is all the order needs: on mobile data, a round is a
     * few small requests, not the whole backlog of four relays every quarter of an hour.
     *
     * The order is handled like any parent snapshot — the same keys, the same replay gate — so its
     * SET_RELAY moves this phone and its answer goes out on the new relay (and on the one the order
     * was found on); and the phone moves to the relay the order names even when the order holds no
     * command for it (one paired after the parent last heard it, say).
     */
    private suspend fun huntRound(id: FamilyIdentity, hunt: RelayHunt.Hunt, now: Long) {
        syncStore.update { it.copy(hunt = it.hunt.copy(lastRoundMs = now)) }
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(id.familyKeyB64))
        val parentPublic = FamilyCrypto.publicKeyFromBytes(FamilyCrypto.fromB64(id.parentPublicKeyB64))
        val candidates = RelayHunt.candidates(id.relayPlan, id.ntfyServer)
        val client = es.makensi.android.walcott.net.Http.client.newBuilder()
            .callTimeout(HUNT_POLL_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS).build()

        class Polled(val relay: RelaySpec, val newestSec: Long, val found: Pair<RelayHunt.Found, RelayMessage>?)

        val polled = withContext(Dispatchers.IO) {
            candidates.map { candidate ->
                async {
                    runCatching {
                        val since = RelayHunt.sinceSec(hunt, candidate.url, now).toString()
                        client.newCall(RelayBacklog.request(RelayBacklog.pollUrl(candidate.url, id.topic, since), candidate.token))
                            .execute().use { resp ->
                                val body = resp.peekBody(RelayBacklog.MAX_BYTES).string()
                                if (!resp.isSuccessful) {
                                    RelayHealthBook.recordHttpFailure(candidate.url, resp.code, body.take(2_048))
                                    return@use null
                                }
                                if (RelayBacklog.isPollAnswer(body)) RelayHealthBook.recordProof(candidate.url)
                                val messages = RelayBacklog.parse(body)
                                // Newest first, and only as far as the first parent message.
                                val found = messages.asReversed().asSequence().mapNotNull { message ->
                                    val resolved = RelayBacklog.resolved(message, candidate.url, client, candidate.token)
                                        ?: return@mapNotNull null
                                    (SyncProtocol.decode(resolved.body, familyKey, parentPublic) as? IncomingMessage.FromParent)
                                        ?.let { RelayHunt.Found(candidate.url, it.snapshot) to resolved }
                                }.firstOrNull()
                                Polled(candidate, messages.maxOfOrNull { it.timeSec } ?: 0L, found)
                            }
                    }.onFailure { RelayHealthBook.recordUnanswered(candidate.url) }.getOrNull()
                }
            }.mapNotNull { it.await() }
        }
        val cursors = polled.filter { it.newestSec > 0 }.associate { it.relay.url to it.newestSec }
        if (cursors.isNotEmpty()) syncStore.update { it.copy(hunt = it.hunt.copy(cursors = it.hunt.cursors + cursors)) }

        val found = polled.mapNotNull { it.found }
        val state = syncStore.current()
        val seen = SyncEngine.seenBaseline(state.parentSeenTopic, id.topic, state.parentSeenVersions)
        val order = RelayHunt.pickOrder(found.map { it.first }, id.ntfyServer, id.relayPlan.version, now) { snapshot ->
            SyncEngine.commandsLive(snapshot.version, seen[snapshot.parentInstanceId])
        } ?: run {
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "no switch order on ${candidates.size} relay(s) yet")
            return
        }
        val target = order.snapshot.relayPlan?.primary.orEmpty()
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "the parent's switch order to $target found on ${order.relay}")
        val message = found.first { it.first == order }.second
        replyAlsoOn = candidates.firstOrNull { it.url == order.relay }
        try {
            // Through the same door as any parent snapshot: plan, commands, the move and its answer.
            // With no relay time: a mirror is not the family's relay, and its clock is no evidence
            // about this phone's (see ClockGuard).
            runCatching { handleIncoming(message.body, id, timeSec = 0, relay = order.relay) }
                .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "handling the switch order failed", it) }
            if (identityStore.current().ntfyServer != target && relayCarriesFamily(target)) adoptRelay(target)
        } finally {
            replyAlsoOn = null
        }
    }

    /** Whether a migration is still running: a previous relay, inside its window. */
    private suspend fun migrationOpen(id: FamilyIdentity): Boolean =
        id.role == Role.PARENT && id.previousNtfyServer.isNotBlank() && (
            System.currentTimeMillis() - id.relayMigratedAtMs < RemoteAction.RELAY_MIGRATION_WINDOW_MS ||
                // Past its window, still open for a phone that could not follow: the old relay is
                // the only place it can hear the family (see closeMigrationIfDone).
                syncStore.current().relayStranded.isNotEmpty()
            )

    /**
     * Ends the migration once nobody is left behind — every device the parent knows about has
     * acknowledged the move — or once the window has run out.
     *
     * Called wherever a device's acknowledgement lands. Closing early matters: until it happens
     * every message this family sends is sent twice.
     */
    private suspend fun closeMigrationIfDone() {
        val id = identityStore.current()
        if (id.previousNtfyServer.isBlank()) return
        val state = syncStore.current()
        // The phones that are still in use, each confirmed by an acknowledgement of its own. Rows
        // a newer phone of the same child has replaced cannot answer, and used to keep the old relay
        // fed for the whole window; so did a phone that answered and then ran any other command.
        val devices = SyncEngine.currentDevices(state.children, state.lastSeen)
        val moved = movedDevices(state, id.ntfyServer)
        val allMoved = devices.isNotEmpty() && devices.all { it.deviceId in moved }
        val expired = System.currentTimeMillis() - id.relayMigratedAtMs >= RemoteAction.RELAY_MIGRATION_WINDOW_MS
        // Not while a phone has said it cannot reach the new relay: the old one is the only
        // address it can hear the family on, and closing it — on the window's own clock — is
        // what used to strand it for good. It closes once that phone moves, or is moved back.
        if (syncStore.current().relayStranded.isNotEmpty()) return
        if (!allMoved && !expired) return
        es.makensi.android.walcott.debug.DebugLog.w(
            TAG,
            if (allMoved) "every phone has moved relay; letting the old one go" else "relay migration window closed",
        )
        identityStore.update { it.copy(previousNtfyServer = "", relayMigratedAtMs = 0) }
        connectMutex.withLock { connectExtras(identityStore.current()) }
    }

    /**
     * Moves this family — parent AND children — to a different relay.
     *
     * The order is the whole of it. The instruction is queued and published while the parent is
     * still on the OLD relay, because that is where every child is listening; only then does the
     * parent move, and it keeps the old relay connected until the last device has said it moved
     * too. A child that is off for a week comes back to the address it knows and finds the
     * instruction waiting.
     *
     * Refused while another migration is still in flight: two overlapping moves would leave the
     * fleet spread across three relays with only one of them being listened to.
     */
    suspend fun migrateRelay(server: String, token: String = ""): RelayChangeResult =
        // Whole, or not at all, and one at a time: from the plan written to the parent moving, a
        // move cut short — the screen that asked for it closing, its coroutine cancelled — leaves
        // the children told to go somewhere this phone never went; and a second tap ran a second
        // move into the first.
        withContext(kotlinx.coroutines.NonCancellable) { migrateMutex.withLock { migrateRelayLocked(server, token) } }

    private val migrateMutex = Mutex()

    private suspend fun migrateRelayLocked(server: String, token: String): RelayChangeResult {
        val id = identityStore.current()
        if (id.role != Role.PARENT) return RelayChangeResult.HAS_CHILDREN
        val normalized = RelayServer.normalize(server, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
            ?: return RelayChangeResult.INVALID
        val spec = targetSpec(id, normalized, token) ?: return RelayChangeResult.INVALID
        // The same relay with new credentials is not a move: the plan carries the token to every
        // phone, and this one reconnects with it — once every phone reads the plan.
        if (normalized == id.ntfyServer) {
            if (spec.token == id.relayPlan.tokenFor(normalized)) return RelayChangeResult.OK
            if (relayMoveBlockers(spec).isNotEmpty()) return RelayChangeResult.TOO_OLD
            return saveRelayPlan { it.with(spec, System.currentTimeMillis()) }
        }
        // A phone too old to understand the instruction — or to reach a relay that needs a token —
        // would be left on the old relay for good.
        if (relayMoveBlockers(spec).isNotEmpty()) return RelayChangeResult.TOO_OLD
        // A move while another is still open is allowed, and keeps listening to the OLDEST
        // relay rather than the one just left: it is the way back from a migration to a relay
        // that turned out not to work, and the phones that never moved are still on the old
        // one. Phones that did move to the relay being abandoned cannot be reached from here.
        val open = migrationOpen(id)
        if (open) es.makensi.android.walcott.debug.DebugLog.w(TAG, "moving on from a migration still in flight")

        val now = System.currentTimeMillis()
        // The new relay's credentials ride in the same snapshot as the instruction, so a phone can
        // reach it the moment it is told to go there.
        val devices = syncStore.current().children.map { it.deviceId }
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "moving this family to $normalized (${devices.size} device(s) to tell)")
        // Told first, on every relay they might be listening to, in ONE snapshot: a command per
        // device, each published on its own, was one publish per phone and an echo from every
        // child for each — on a relay that counts messages per day.
        // A new edition naming the new primary: that is what makes this snapshot the switch order
        // a child whose relay has died goes looking for (see RelayHunt).
        relayMutex.withLock {
            identityStore.update { cur ->
                val edition = if (spec.token.isNotEmpty() || cur.relayPlan.specFor(normalized) != null) {
                    cur.relayPlan.with(spec, now)
                } else {
                    cur.relayPlan.copy(version = cur.relayPlan.nextVersion(now))
                }
                cur.copy(relayPlan = edition.copy(primary = normalized))
            }
        }
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                commands = devices.fold(s.commands) { queue, deviceId ->
                    SyncEngine.withCommand(
                        queue,
                        RemoteCommand(UUID.randomUUID().toString(), deviceId, RemoteAction.SET_RELAY, now, normalized),
                        now,
                    )
                },
                relayMoved = emptySet(),
                // A new primary: its silence is counted from now.
                primaryQuiet = RelayFailover.Quiet(),
                relaySwitch = RelaySwitchState(to = normalized, from = id.ntfyServer, startedAtMs = now, lastOrderAtMs = now),
                relayOutageNotified = "",
            )
        }
        SyncNotifications.cancelRelayOutage(context)
        // The order goes out first: on the relay being left, on the one it names, and on every
        // relay a hunting child may be looking on (see extraTargets).
        publishSelf(Reach.SWITCH)
        identityStore.update {
            it.copy(
                ntfyServer = normalized,
                previousNtfyServer = if (open) id.previousNtfyServer else id.ntfyServer,
                relayMigratedAtMs = now,
            )
        }
        // The cursor belongs to the old server's stream; it means nothing on the new one.
        syncStore.update { it.copy(ntfySinceSec = 0) }
        sinceCache = 0
        connect(identityStore.current())
        publishSelf()
        // A family with no devices yet has nobody to wait for.
        closeMigrationIfDone()
        return RelayChangeResult.OK
    }

    // --- Backup relays (see RelayPlan) ---

    /** The family's relay plan as this phone holds it, for the relay settings card. */
    val relayPlan: StateFlow<RelayPlan> =
        identityStore.identity.map { it.relayPlan }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), RelayPlan())

    /**
     * Parent: saves [plan] as the family's new edition and sends it to every phone. It rides in the
     * signed snapshot, which is published with a version bump so a child takes it at once.
     */
    private suspend fun saveRelayPlan(edit: (RelayPlan) -> RelayPlan): RelayChangeResult {
        if (identityStore.current().role != Role.PARENT) return RelayChangeResult.HAS_CHILDREN
        val (before, saved) = relayMutex.withLock {
            var before = RelayPlan()
            val saved = identityStore.update { cur -> before = cur.relayPlan; cur.copy(relayPlan = edit(cur.relayPlan)) }
            before to saved
        }
        for (spec in saved.relayPlan.relays) {
            if (spec.token != before.tokenFor(spec.url)) RelayHealthBook.forgetRefusal(spec.url)
        }
        syncStore.update { it.copy(parentVersion = it.parentVersion + 1) }
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "relay plan v${saved.relayPlan.version}: ${saved.relayPlan.backups(saved.ntfyServer).map { it.url }}")
        connect(identityStore.current())
        // On the family's own backups too — where a hunting child looks first — and never on the
        // public mirrors: those hear from this family only when it switches.
        publishSelf(Reach.BACKUPS)
        return RelayChangeResult.OK
    }

    /**
     * Parent: adds [url] as a backup relay (or updates its credentials), after the caller has
     * probed it (see [probeRelay]). The primary's own credentials are set the same way.
     */
    suspend fun addBackupRelay(url: String, token: String, largeMessages: Boolean): RelayChangeResult {
        val id = identityStore.current()
        val spec = RelaySpec(url, token, largeMessages).sanitized(cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
            ?: return RelayChangeResult.INVALID
        if (id.relayPlan.specFor(spec.url) == null && id.relayPlan.relays.size >= RelayPlan.MAX_RELAYS) {
            return RelayChangeResult.INVALID
        }
        return saveRelayPlan { it.with(spec, System.currentTimeMillis()) }
    }

    /** Parent: removes [url] from the family's plan. */
    suspend fun removeBackupRelay(url: String): RelayChangeResult {
        val id = identityStore.current()
        if (id.relayPlan.specFor(url) == null) return RelayChangeResult.OK
        return saveRelayPlan { it.without(url, System.currentTimeMillis()) }
    }

    /** What a probe of a relay found (see [probeRelay]). */
    enum class RelayProbe { OK, REFUSED, UNREACHABLE, NO_NETWORK, INVALID }

    /**
     * Whether the relay at [url] answers this family, with [token]: a poll of the family's topic,
     * read as ntfy answers one — the same question the migration's probe asks, without requiring
     * the family to be there yet (a new backup is empty).
     */
    suspend fun probeRelay(url: String, token: String): RelayProbe = withContext(Dispatchers.IO) {
        val spec = RelaySpec(url, token).sanitized(cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
            ?: return@withContext RelayProbe.INVALID
        val id = identityStore.current()
        val client = es.makensi.android.walcott.net.Http.client.newBuilder()
            .callTimeout(RELAY_PROBE_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS).build()
        val since = System.currentTimeMillis() / 1000 - 60
        val request = RelayBacklog.request(RelayBacklog.pollUrl(spec.url, id.topic, since.toString()), spec.token)
        runCatching {
            client.newCall(request).execute().use { resp ->
                val body = runCatching { resp.peekBody(RelayBacklog.MAX_BYTES).string() }.getOrDefault("")
                when {
                    resp.isSuccessful && RelayBacklog.isPollAnswer(body) -> RelayProbe.OK.also { RelayHealthBook.recordProof(spec.url) }
                    RelayOutcome.ofHttp(resp.code, body).let { it == RelayFailure.AUTH || it == RelayFailure.QUOTA } -> RelayProbe.REFUSED
                    else -> RelayProbe.UNREACHABLE
                }
            }
        }.getOrElse { if (RelayHealthBook.hasNetwork()) RelayProbe.UNREACHABLE else RelayProbe.NO_NETWORK }
    }

    /**
     * Parent: a re-connection code for this family (see [RepointCode]) — the contingency for a
     * child that can hear none of the relays it knows. A new edition of the plan, with the primary
     * in it, so the code is newer than anything a child holds and tells it where this phone
     * listens now; published too, so a child that can still hear gets the same edition.
     */
    suspend fun issueRepointCode(): String? {
        val id = identityStore.current()
        if (id.role != Role.PARENT) return null
        val now = System.currentTimeMillis()
        saveRelayPlan { current ->
            current.specFor(id.ntfyServer)?.let { current.copy(version = current.nextVersion(now)) }
                ?: current.with(RelaySpec.of(id.ntfyServer), now)
        }
        val fresh = identityStore.current()
        val plan = fresh.relayPlan
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(fresh.familyKeyB64))
        val rotation = fresh.rotationCertB64.takeIf { it.isNotBlank() }?.let { KeyRotation.decode(it) }
        return RepointCode.encode(RepointBody(fresh.topic, fresh.ntfyServer, plan, now, rotation), familyKey, signingKey(fresh))
    }

    /** How a scanned re-connection code was taken (see [acceptRepointCode]). */
    enum class RepointResult { ACCEPTED, ALREADY_CURRENT, NOT_THIS_FAMILY }

    /**
     * Child: takes a re-connection code scanned from the parent's screen. No PIN: the parent's
     * signature is the authority, and the code can only tell this phone where the family is — it
     * carries no family key, frees nothing and touches no rule. Its relays join the places this
     * phone looks for a switch order (see [RelayHunt.candidates]), and the parent's own relay is
     * probed: a phone that finds its family there moves to it.
     */
    suspend fun acceptRepointCode(text: String): RepointResult {
        val id = identityStore.current()
        if (id.role != Role.CHILD || id.released) return RepointResult.NOT_THIS_FAMILY
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(id.familyKeyB64))
        val parentPublic = FamilyCrypto.publicKeyFromBytes(FamilyCrypto.fromB64(id.parentPublicKeyB64))
        val body = when (val verdict = RepointCode.check(text, familyKey, parentPublic, id.topic, id.relayPlan.version)) {
            is RepointCode.Verdict.Accepted -> verdict.body
            RepointCode.Verdict.Stale -> return RepointResult.ALREADY_CURRENT
            RepointCode.Verdict.NotThisFamily -> return RepointResult.NOT_THIS_FAMILY
        }
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "re-connection code: the parent listens on ${body.primary}")
        adoptRelayPlan(body.plan)
        publishSelf()
        scope.launch {
            val primary = RelayServer.normalize(body.primary, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
            if (primary != null && primary != identityStore.current().ntfyServer && relayCarriesFamily(primary)) {
                adoptRelay(primary)
            }
        }
        return RepointResult.ACCEPTED
    }

    /** Child: how long since the parent was last heard (see [SyncState.lastParentSnapshotAtMs]); 0 when unknown. */
    suspend fun parentUnheardMs(): Long {
        val last = syncStore.current().lastParentSnapshotAtMs
        return if (last <= 0) 0 else (System.currentTimeMillis() - last).coerceAtLeast(0)
    }

    /**
     * Child, with the parent's PIN typed on this phone: the clock is right. Clears a clock-tamper
     * verdict that only the relay could settle before — a phone that cannot reach its relay kept
     * every limited app shut for as long as the outage lasted. The anchor is retaken as verified,
     * since an adult has just vouched for the clock as it reads now.
     */
    suspend fun clearClockVerdict() {
        val boot = currentBootCount()
        val nowWall = System.currentTimeMillis()
        syncStore.update {
            it.copy(
                clockSkewMs = 0,
                localClockDriftMs = 0,
                clockAnchorWallMs = nowWall,
                clockAnchorElapsedMs = android.os.SystemClock.elapsedRealtime(),
                clockAnchorBoot = boot,
                clockAnchorVerified = boot >= 0,
                clockDriftAnchorWallMs = nowWall,
                // A hand-picked time zone is the other half of the verdict: the zone on the
                // phone now becomes the reference, or the next tick would close it again.
                clockAnchorZone = java.util.TimeZone.getDefault().id,
                zoneShiftMs = 0,
                childVersion = it.childVersion + 1,
            )
        }
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "clock verdict cleared with the parent PIN")
        runCatching { publishSelf() }
    }

    /**
     * The relay a move or a token change is aimed at: [token] when one was typed, else the one the
     * plan already holds for it — a blank field must not wipe a backup's token on the way to
     * making it the primary.
     */
    private fun targetSpec(id: FamilyIdentity, normalized: String, token: String): RelaySpec? =
        RelaySpec(
            normalized,
            token.trim().ifEmpty { id.relayPlan.tokenFor(normalized) },
            id.relayPlan.specFor(normalized)?.largeMessages ?: RelayServer.keepsLargeMessages(normalized),
        ).sanitized(cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)

    /**
     * Parent: the phones that would be left behind by moving to [target], or by giving the current
     * relay its token — too old to understand the instruction, or to read the plan that carries a
     * token (see [RemoteAction.canFollowRelay]) — by name.
     */
    private suspend fun relayMoveBlockers(target: RelaySpec): List<String> {
        val state = syncStore.current()
        return SyncEngine.currentDevices(state.children, state.lastSeen)
            .filterNot { RemoteAction.canFollowRelay(it.appVersionCode, target) }
            .map { it.displayName.ifBlank { it.deviceId } }
    }

    /** [relayMoveBlockers] for what the relay dialog holds, for its message. */
    suspend fun relayMoveBlockers(server: String, token: String): List<String> {
        val id = identityStore.current()
        val normalized = RelayServer.normalize(server, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG) ?: return emptyList()
        return targetSpec(id, normalized, token)?.let { relayMoveBlockers(it) }.orEmpty()
    }

    /** Parent: the current relay's token taken out of the plan — it no longer needs one. */
    suspend fun clearRelayToken(): RelayChangeResult {
        val id = identityStore.current()
        val spec = id.relayPlan.specFor(id.ntfyServer)?.takeIf { it.token.isNotEmpty() } ?: return RelayChangeResult.OK
        return saveRelayPlan { it.with(spec.copy(token = ""), System.currentTimeMillis()) }
    }

    /**
     * Parent, from its catch-up alarm: publishes when nothing has gone out for an hour. The
     * hourly re-emit runs on an in-process timer that deep sleep freezes, so a parent's phone in a
     * drawer went quiet for hours — and a child counts hours without its parent before it goes
     * looking for a switch order (see RelayHunt). A relay whose day is spent holds this itself.
     */
    suspend fun publishIfQuiet() {
        val id = identityStore.current()
        if (id.role != Role.PARENT) return
        val last = PublishLedger.today(id.ntfyServer).lastSentAtMs
        if (System.currentTimeMillis() - last in 0 until PARENT_QUIET_PUBLISH_MS) return
        publishSelf()
    }

    // --- Switching relay when the primary dies (see RelayHunt, RelaySwitchPrompt) ---

    /** A relay the parent can switch to, as probed for the switch screen. */
    data class SwitchCandidate(val spec: RelaySpec, val probe: RelayProbe, val configured: Boolean)

    /**
     * Parent: every relay the family could switch to — its configured backups, then the public
     * mirrors — each probed now. Only asked while the switch screen is open: outside a switch, the
     * mirrors hear nothing from this family.
     */
    suspend fun switchCandidates(): List<SwitchCandidate> {
        val id = identityStore.current()
        val configured = id.relayPlan.relays.map { it.url }.toSet()
        return kotlinx.coroutines.coroutineScope {
            RelayHunt.candidates(id.relayPlan, id.ntfyServer).map { spec ->
                async { SwitchCandidate(spec, probeRelay(spec.url, spec.token), spec.url in configured) }
            }.map { it.await() }
        }
    }

    /**
     * Parent: whether this family's snapshot, as it would go out now, fits one ntfy message —
     * what a relay that keeps no large messages can carry (see [RelaySpec.largeMessages]).
     */
    suspend fun rulesFitOneMessage(): Boolean = runCatching {
        val id = identityStore.current()
        val state = syncStore.current()
        val settings = settingsStore.current()
        val policyJson = if (settings.fallback) state.deployedPolicyJson else json.encodeToString(PolicySettings.serializer(), settings)
        val snapshot = ParentSnapshot(
            version = state.parentVersion,
            policyJson = policyJson,
            resolutions = ParentFit.liveResolutions(state.resolutions, System.currentTimeMillis()),
            bonuses = state.bonuses,
            commands = state.commands,
            relayPlan = id.relayPlan,
        )
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(id.familyKeyB64))
        ParentFit.encode(snapshot, familyKey, signingKey(id), maxBytes = SnapshotFit.MAX_BYTES).degraded == null
    }.getOrDefault(true)

    /**
     * Whether [spec] takes a message from this family and gives it back: a publish answered with
     * the relay's clock, then a few polls for it. Some relays write their cache in batches, so the
     * read-back is tried over several seconds rather than once.
     */
    private suspend fun probePublish(spec: RelaySpec): RelayProbe = withContext(Dispatchers.IO) {
        val id = identityStore.current()
        val client = es.makensi.android.walcott.net.Http.client.newBuilder()
            .callTimeout(RELAY_PROBE_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS).build()
        // Not an envelope: every phone of the family drops it as one more unreadable message.
        val marker = "walcott-probe-" + UUID.randomUUID().toString()
        val post = okhttp3.Request.Builder().url("${spec.url}/${id.topic}")
            .post(marker.toByteArray().toRequestBody())
            .apply { if (spec.token.isNotEmpty()) header("Authorization", "Bearer ${spec.token}") }
            .build()
        val stamped = runCatching {
            client.newCall(post).execute().use { resp ->
                val body = resp.peekBody(2_048).string()
                if (!resp.isSuccessful) {
                    return@withContext when (RelayOutcome.ofHttp(resp.code, body)) {
                        RelayFailure.AUTH, RelayFailure.QUOTA -> RelayProbe.REFUSED
                        else -> RelayProbe.UNREACHABLE
                    }
                }
                RelayBacklog.stampedTime(body)
            }
        }.getOrElse { return@withContext if (RelayHealthBook.hasNetwork()) RelayProbe.UNREACHABLE else RelayProbe.NO_NETWORK }
            ?: return@withContext RelayProbe.UNREACHABLE
        repeat(PROBE_READ_BACK_TRIES) { attempt ->
            kotlinx.coroutines.delay(PROBE_READ_BACK_GAP_MS * (attempt + 1))
            val back = runCatching {
                client.newCall(RelayBacklog.request(RelayBacklog.pollUrl(spec.url, id.topic, (stamped - 5).toString()), spec.token))
                    .execute().use { resp -> resp.isSuccessful && RelayBacklog.parse(resp.peekBody(RelayBacklog.MAX_BYTES).string()).any { it.body == marker } }
            }.getOrDefault(false)
            if (back) return@withContext RelayProbe.OK.also { RelayHealthBook.recordPublished(spec.url) }
        }
        RelayProbe.UNREACHABLE
    }

    /**
     * Parent: switches the family to [spec], chosen on the switch screen. Probed first with a
     * publish read back; then the order — a new signed plan naming it, and SET_RELAY for every
     * phone — goes out before anything else, on every relay a phone may be on or looking on, and
     * this phone moves (see [migrateRelay], whose window, acknowledgements and stranded phones are
     * the switch's too).
     */
    /** The devices heard on [server] since the switch to it began (see [SyncState.heardOnPrimaryAtMs]). */
    private fun heardOnSince(state: SyncState, server: String): Set<String> {
        val switch = state.relaySwitch?.takeIf { it.to == server } ?: return emptySet()
        return state.heardOnPrimaryAtMs.filterValues { it > switch.startedAtMs }.keys
    }

    /** How a switch ended (see [switchRelay]). */
    sealed interface SwitchOutcome {
        data object Switched : SwitchOutcome

        /** The relay did not take a test message and give it back. */
        data class NotUsable(val probe: RelayProbe) : SwitchOutcome

        /** These phones cannot follow the family there (see [RemoteAction.canFollowRelay]). */
        data class TooOld(val phones: List<String>) : SwitchOutcome

        /** Not something this phone can do: not the family's parent, or not a relay address. */
        data object NotPossible : SwitchOutcome
    }

    /**
     * Parent: switches the family to [spec], chosen on the switch screen. Whether every phone can
     * follow is asked first, then the relay is probed with a publish read back; then the order —
     * a new signed plan naming it, and SET_RELAY for every phone — goes out before anything else,
     * on every relay a phone may be on or looking on, and this phone moves (see [migrateRelay],
     * whose window, acknowledgements and stranded phones are the switch's too).
     */
    suspend fun switchRelay(spec: RelaySpec): SwitchOutcome {
        val id = identityStore.current()
        if (id.role != Role.PARENT) return SwitchOutcome.NotPossible
        val normalized = RelayServer.normalize(spec.url, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
            ?: return SwitchOutcome.NotPossible
        val target = targetSpec(id, normalized, spec.token) ?: return SwitchOutcome.NotPossible
        relayMoveBlockers(target).takeIf { it.isNotEmpty() }?.let { return SwitchOutcome.TooOld(it) }
        val probe = probePublish(target)
        if (probe != RelayProbe.OK) return SwitchOutcome.NotUsable(probe)
        return when (migrateRelay(target.url, target.token)) {
            RelayChangeResult.OK -> SwitchOutcome.Switched
            RelayChangeResult.TOO_OLD -> SwitchOutcome.TooOld(relayMoveBlockers(target))
            else -> SwitchOutcome.NotPossible
        }
    }

    /**
     * Parent: the switch's bookkeeping, from its catch-up alarm. Done once every current phone not
     * ignored has moved; until then the order is published again on every candidate once an hour
     * (each relay's own transport holds it back while that relay's quota is spent).
     */
    suspend fun advanceRelaySwitch() {
        val id = identityStore.current()
        if (id.role != Role.PARENT) return
        val state = syncStore.current()
        val switch = state.relaySwitch?.takeIf { it.doneAtMs == 0L } ?: return
        val now = System.currentTimeMillis()
        // Not for ever: a phone that is off, lost or never coming back must not keep the order
        // going out on every relay. After the move's window the switch ends, saying who never moved.
        if (now - switch.startedAtMs >= RemoteAction.RELAY_MIGRATION_WINDOW_MS) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "the switch to ${switch.to} ran out of time")
            syncStore.update { it.copy(relaySwitch = it.relaySwitch?.copy(doneAtMs = now, expired = true)) }
            return
        }
        val moved = movedDevices(state, id.ntfyServer)
        val waiting = SyncEngine.currentDevices(state.children, state.lastSeen)
            .map { it.deviceId }.filterNot { it in moved || it in switch.ignored }
        if (waiting.isEmpty()) {
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "every phone has followed the switch to ${switch.to}")
            syncStore.update { it.copy(relaySwitch = it.relaySwitch?.copy(doneAtMs = now)) }
            runCatching { closeMigrationIfDone() }
            return
        }
        if (now - switch.lastOrderAtMs !in 0 until ORDER_REPUBLISH_MS) {
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "${waiting.size} phone(s) still on the old relay; publishing the order again")
            syncStore.update { it.copy(relaySwitch = it.relaySwitch?.copy(lastOrderAtMs = now)) }
            publishSelf(Reach.SWITCH)
        }
    }

    /** Parent: stop waiting for [deviceId] to follow the switch. */
    suspend fun ignoreForSwitch(deviceId: String) {
        syncStore.update { it.copy(relaySwitch = it.relaySwitch?.let { sw -> sw.copy(ignored = sw.ignored + deviceId) }) }
        advanceRelaySwitch()
    }

    /** Parent: put a finished switch away. */
    suspend fun dismissRelaySwitch() {
        syncStore.update { it.copy(relaySwitch = null) }
    }

    /**
     * Parent, from its catch-up alarm: asks the family to choose another relay once the primary
     * has failed for half an hour with this phone online (see [RelaySwitchPrompt]). Once per
     * outage, never during a switch, and taken back when the relay recovers.
     */
    suspend fun checkRelaySwitchPrompt() {
        val id = identityStore.current()
        if (id.role != Role.PARENT) return
        val state = syncStore.current()
        val now = System.currentTimeMillis()
        val current = SyncEngine.currentDevices(state.children, state.lastSeen)
        val level = RelaySwitchPrompt.level(
            RelayHealthBook.health(id.ntfyServer), state.primaryQuiet, current.map { state.lastSeen[it.deviceId] ?: 0L }, now,
        )
        // Held back only in the first hour of a switch, and never when the relay failing is the
        // one the family has just switched to: a switch that went wrong is still an outage.
        val switching = state.relaySwitch?.let { sw ->
            sw.doneAtMs == 0L && now - sw.startedAtMs in 0 until SWITCH_PROMPT_QUIET_MS && sw.to != id.ntfyServer
        } == true
        val urgent = level == RelaySwitchPrompt.Level.URGENT && !switching
        val told = state.relayOutageNotified.isNotEmpty()
        if (urgent && !told) {
            val refused = RelayHealthBook.health(id.ntfyServer).let { it.refusingPublishes || it.failure == RelayFailure.AUTH }
            SyncNotifications.notifyRelayOutage(context, familyLabel(), id.ntfyServer, refused)
            syncStore.update { it.copy(relayOutageNotified = RelaySwitchPrompt.Level.URGENT.name) }
        } else if (!urgent && told) {
            SyncNotifications.cancelRelayOutage(context)
            syncStore.update { it.copy(relayOutageNotified = "") }
        }
    }

    /** A phone in a switch: whether it has followed, and when it was last heard. */
    data class SwitchDevice(val deviceId: String, val name: String, val moved: Boolean, val ignored: Boolean, val lastSeenMs: Long)

    /** A switch as the switch screen shows it; [expired] when it ended with phones still behind. */
    data class SwitchProgress(val to: String, val from: String, val done: Boolean, val expired: Boolean, val devices: List<SwitchDevice>)

    val relaySwitchProgress: StateFlow<SwitchProgress?> =
        kotlinx.coroutines.flow.combine(identityStore.identity, syncStore.state) { id, sync ->
            sync.relaySwitch?.let { sw ->
                val moved = movedDevices(sync, id.ntfyServer)
                SwitchProgress(
                    to = sw.to,
                    from = sw.from,
                    done = sw.doneAtMs > 0,
                    expired = sw.expired,
                    devices = SyncEngine.currentDevices(sync.children, sync.lastSeen).map {
                        SwitchDevice(it.deviceId, it.displayName.ifBlank { it.deviceId }, it.deviceId in moved, it.deviceId in sw.ignored, sync.lastSeen[it.deviceId] ?: 0L)
                    },
                )
            }
        }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Parent: the phones that have moved to [server] — written down as they answer
     * ([SyncState.relayMoved]); heard on [server] since the switch to it began, whatever they
     * answered (a phone that moved by finding the order, or after a first try that failed); and,
     * for a move already under way when this build arrived, a row whose last answer is an accepted
     * SET_RELAY to [server] still in the queue.
     */
    private fun movedDevices(state: SyncState, server: String): Set<String> =
        state.relayMoved + heardOnSince(state, server) + state.children.filter { child ->
            val ack = child.lastCommand
            ack != null && ack.ok && ack.action == RemoteAction.SET_RELAY &&
                state.commands.any { it.id == ack.id && it.action == RemoteAction.SET_RELAY && it.arg == server }
        }.map { it.deviceId }

    /**
     * Child: whether this family's parent can be heard on the relay at [server] — a parent
     * snapshot, signed by the key this phone trusts, among what the relay holds. The parent
     * publishes there the moment it moves, so a relay that has nothing of it is a relay this
     * phone would be deaf on. A few tries a few seconds apart: the instruction to move and the
     * parent's first publish on the new relay leave at nearly the same moment, in that order.
     */
    private suspend fun relayCarriesFamily(server: String): Boolean = withContext(Dispatchers.IO) {
        val id = identityStore.current()
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(id.familyKeyB64))
        val parentPublic = FamilyCrypto.publicKeyFromBytes(FamilyCrypto.fromB64(id.parentPublicKeyB64))
        val client = es.makensi.android.walcott.net.Http.client.newBuilder()
            .callTimeout(RELAY_PROBE_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS).build()
        val since = System.currentTimeMillis() / 1000 - NtfyTransport.MAX_BACKLOG_SEC
        val token = id.relayPlan.tokenFor(server)
        val request = RelayBacklog.request(RelayBacklog.pollUrl(server, id.topic, since.toString()), token)
        repeat(RELAY_PROBE_ATTEMPTS) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(RELAY_PROBE_GAP_MS)
            val found = runCatching {
                client.newCall(request).execute().use { resp ->
                    resp.isSuccessful && RelayBacklog.parse(resp.peekBody(RelayBacklog.MAX_BYTES).string()).any { message ->
                        val body = RelayBacklog.resolved(message, server, client, token)?.body ?: return@any false
                        SyncProtocol.decode(body, familyKey, parentPublic) is IncomingMessage.FromParent
                    }
                }
            }.onFailure { es.makensi.android.walcott.debug.DebugLog.w(TAG, "probing $server failed: ${it.javaClass.simpleName}") }
                .getOrDefault(false)
            if (found) return@withContext true
        }
        false
    }

    /**
     * Takes [incoming] as this family's relay plan when it is newer than the one held (see
     * [RelayPlan.supersedes]), and reconnects so every socket uses the relays and credentials it
     * names. A relay whose token changed has its refusals forgotten: the next try is a new one.
     */
    private suspend fun adoptRelayPlan(incoming: RelayPlan?): Boolean {
        if (incoming == null) return false
        val plan = incoming.sanitized(cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
        val id = relayMutex.withLock {
            // Decided on what is stored at the moment of writing, not on an earlier read: a parent
            // editing its plan, or a second snapshot, may have moved it on in between.
            var before: RelayPlan? = null
            val saved = identityStore.update { cur ->
                if (cur.role == Role.UNPAIRED || !RelayPlan.supersedes(incoming, cur.relayPlan)) {
                    cur
                } else {
                    before = cur.relayPlan
                    cur.copy(relayPlan = plan)
                }
            }
            val previous = before ?: return false
            for (spec in plan.relays) {
                if (spec.token != previous.tokenFor(spec.url)) RelayHealthBook.forgetRefusal(spec.url)
            }
            saved
        }
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "relay plan v${plan.version}: ${plan.backups(id.ntfyServer).size} backup(s)")
        connect(identityStore.current())
        return true
    }

    /**
     * Serialises every change of which relays this phone uses — a plan adopted or edited, a move
     * to another primary — so a move found by a re-connection code's probe and a SET_RELAY, or a
     * plan from a snapshot and one from a code, cannot interleave.
     */
    private val relayMutex = Mutex()

    /** Child: adopts the relay the parent named, and reconnects there. */
    private suspend fun adoptRelay(server: String) {
        val normalized = RelayServer.normalize(server, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG) ?: return
        val moved = relayMutex.withLock {
            var moved = false
            identityStore.update { cur ->
                if (normalized == cur.ntfyServer || !cur.isPaired) cur else cur.copy(ntfyServer = normalized).also { moved = true }
            }
            if (moved) {
                syncStore.update { it.copy(ntfySinceSec = 0) }
                sinceCache = 0
            }
            moved
        }
        if (!moved) return
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "the parent moved this family to $normalized")
        connect(identityStore.current())
        publishSelf()
    }

    /**
     * What the parent's screen shows while a migration runs: where the family is going, and which
     * phones have not been heard from since. Null when nothing is in flight.
     */
    /**
     * A relay move in flight. [stranded] are the phones that tried and could not find the family
     * on the new relay (see [RemoteAction.DETAIL_RELAY_UNREACHABLE]): they stay on [from], which is
     * kept open for them.
     */
    data class RelayMigration(val from: String, val to: String, val moved: Int, val total: Int, val stranded: Int = 0)

    val relayMigration: StateFlow<RelayMigration?> =
        kotlinx.coroutines.flow.combine(identityStore.identity, syncStore.state) { id, sync ->
            if (id.previousNtfyServer.isBlank()) {
                null
            } else {
                RelayMigration(
                    from = id.previousNtfyServer,
                    to = id.ntfyServer,
                    moved = movedDevices(sync, id.ntfyServer).let { moved ->
                        SyncEngine.currentDevices(sync.children, sync.lastSeen).count { it.deviceId in moved }
                    },
                    total = SyncEngine.currentDevices(sync.children, sync.lastSeen).size,
                    stranded = sync.relayStranded.size,
                )
            }
        }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    private fun periodicReEmit() {
        if (reEmitJob?.isActive == true) return
        reEmitJob = scope.launch {
            while (true) {
                delay(RE_EMIT_MILLIS)
                // A relay whose quota is spent holds this itself, save its quarter-hourly probe
                // (see PublishLedger.probeDue); the backups still get it.
                publishSelf()
            }
        }
    }

    /**
     * Applies one raw transport message and advances the replay cursor — the primary's, or that of
     * the backup [relay] it was polled from. Poll-worker entry point.
     */
    suspend fun applyIncoming(raw: String, timeSec: Long = 0, relay: String? = null) {
        val id = identityStore.current()
        // Guarded like the live path: a message that can't be processed still advances the
        // cursor, so the background poll can't get stuck re-fetching the same poison message.
        if (id.isPaired) {
            runCatching { handleIncoming(raw, id, timeSec, relay) }
                .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "applyIncoming failed", it) }
        }
        if (relay != null) advanceRelayCursor(relay, timeSec) else advanceCursor(timeSec)
    }

    /**
     * [advanceCursor] for a relay other than the primary. Hearing the family there is as much
     * proof that this phone is connected to it as hearing it on the primary.
     */
    private suspend fun advanceRelayCursor(relay: String, timeSec: Long) {
        if (timeSec <= (relayCursorCache[relay] ?: 0L)) return
        relayCursorCache[relay] = timeSec
        val now = System.currentTimeMillis()
        syncStore.update {
            it.copy(relayCursors = it.relayCursors + (relay to maxOf(timeSec, it.relayCursors[relay] ?: 0L)), lastChannelOkMs = now)
        }
    }

    /**
     * Parent: brings [SyncState.primaryQuiet] up to now, from its catch-up alarm (see [ParentPoll]):
     * the primary's last proof of life against this phone's time online.
     */
    suspend fun tickPrimaryQuiet() {
        val id = identityStore.current()
        if (id.role != Role.PARENT) return
        val alive = RelayHealthBook.health(id.ntfyServer).lastProofMs
        val lastOffline = RelayHealthBook.lastOfflineMs()
        val now = System.currentTimeMillis()
        syncStore.update { it.copy(primaryQuiet = RelayFailover.tick(it.primaryQuiet, alive, lastOffline, now)) }
    }



    /**
     * Moves the `since=` cursor forward. Advances on EVERY message — including our own echoes
     * and undecodable ones — or reconnects would replay them forever. A received message is
     * also end-to-end proof the channel works right now, so the channel-health stamp rides
     * on the same write.
     */
    private suspend fun advanceCursor(timeSec: Long) {
        if (timeSec <= sinceCache) return
        sinceCache = timeSec
        val now = System.currentTimeMillis()
        syncStore.update {
            val next = if (timeSec > it.ntfySinceSec) it.copy(ntfySinceSec = timeSec) else it
            next.copy(lastChannelOkMs = now)
        }
    }

    // --- Mode & pairing ---

    /** Persist the user-chosen device mode (mode select screen). */
    suspend fun setMode(mode: DeviceMode) {
        identityStore.save(identityStore.current().copy(mode = mode))
    }

    /** Toggle requiring the parent PIN/biometrics on app open (parent mode). */
    suspend fun setAppLock(enabled: Boolean) {
        identityStore.save(identityStore.current().copy(appLock = enabled))
    }

    suspend fun setAppLockBiometric(enabled: Boolean) {
        identityStore.save(identityStore.current().copy(appLockBiometric = enabled))
    }

    /** Toggle the parent's backup-nudge notifications (see BackupReminder). */
    suspend fun setBackupReminders(enabled: Boolean) {
        identityStore.save(identityStore.current().copy(backupReminders = enabled))
    }

    /**
     * Unlink from the family and forget the mode choice, so the phone goes back to asking which
     * kind of device it is.
     *
     * The rules go with it, and that is not tidiness. A blank identity is UNSET, and UNSET
     * ENFORCES (see [FamilyIdentity.enforcesLocally]) — deliberately, so a local-fallback install
     * stays safe — so the transition out of child mode does not flip the flag that runs the
     * hand-back, and nothing else was clearing the policy. A phone passed from one child to
     * another, or handed to a cousin, went on applying the previous family's bedtime and limits
     * with no parent, no channel and no rescue code, because the family key it would need for one
     * had just been erased. The only door left was the old parent's PIN, and only because its
     * hash happened to survive in the policy this now clears.
     *
     * Order is crash-safety, not taste. The apps and settings come back FIRST, while the managed
     * set still says what to give back; the loop is stopped and awaited before that so a tick in
     * flight cannot put back what the sweep has just taken off (the race [PanicRelease] closed on
     * the other doors). Dying halfway then leaves a phone that still enforces and can be reset
     * again, rather than one with suspended apps and no policy left to name them.
     */
    suspend fun resetDeviceMode() {
        // An emergency release is already doing all of this, better, and racing it reports
        // hundreds of refusals for work that was done (see WalcottApplication.standDown).
        if (!identityStore.current().released && !es.makensi.android.walcott.enforcement.PanicRelease.inProgress) {
            es.makensi.android.walcott.enforcement.EnforcementService.stopAndAwait(context)
            runCatching {
                withContext(Dispatchers.IO) { es.makensi.android.walcott.enforcement.DeviceHandback.run(context) }
            }.onFailure {
                es.makensi.android.walcott.debug.DebugLog.e(TAG, "giving this device back before unlinking failed", it)
            }
        }
        unlink(FamilyIdentity())
        settingsStore.update(overUnreadable = true) { PolicySettings() }
        syncStore.update { SyncState() }
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "unlinked and forgot this family's rules")
        // And the loop started again, because nothing else will start it. Going from a child to
        // UNSET does not change `enforcesLocally` — UNSET enforces too — so the mode observer that
        // starts the service on a transition never sees one, and the service stopped above stayed
        // stopped: the next family's rules, the curfew's tunnel and the low-battery word all waited
        // for the watchdog, up to a quarter of an hour. With the rules just cleared it blocks
        // nothing, which is what an unlinked phone should do until it is paired again.
        if (identityStore.current().enforcesLocally) {
            runCatching { es.makensi.android.walcott.enforcement.EnforcementService.start(context) }
                .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "could not restart enforcement after unlinking", it) }
        }
    }

    /**
     * This parent stops managing this family for good (see [es.makensi.android.walcott.FamilyHub.removeFamily]):
     * the transport goes down and every trace of the family is erased from this device.
     *
     * The identity that stays behind keeps [DeviceMode.PARENT]. It is not cosmetic: an UNSET
     * identity enforces by default (see [FamilyIdentity.enforcesLocally]), so a blank one would
     * have the boot receiver start blocking apps on the parent's own phone.
     */
    suspend fun forgetFamily() {
        val before = identityStore.current()
        unlink(
            FamilyIdentity(
                mode = DeviceMode.PARENT,
                // Device-level preferences, not family ones: they happen to be stored per family
                // (every family needs its own copy), so dropping them here would silently turn
                // the app lock off on a parent who removed the family it was recorded in.
                appLock = before.appLock,
                appLockBiometric = before.appLockBiometric,
                backupReminders = before.backupReminders,
            ),
        )
        settingsStore.update(overUnreadable = true) { PolicySettings() }
        syncStore.update { SyncState() }
    }

    /**
     * The first thing an emergency release does ([es.makensi.android.walcott.enforcement.PanicRelease]): this
     * device stops enforcing NOW, and a process death from here on is finished on the next start.
     * The enrollment itself is kept for the moment — the channel has an acknowledgement to carry.
     */
    suspend fun markReleasing() {
        identityStore.save(identityStore.current().copy(released = true))
    }

    /**
     * The last identity write of an emergency release: unlink, keep the released flag (the wiped
     * identity alone would look like a fresh install and start enforcing an empty policy), and
     * keep [report] — what the handback could not give back — for the mode screen to show.
     */
    suspend fun markReleased(report: List<String>) =
        unlink(FamilyIdentity(released = true, releaseReport = report))

    /**
     * Forgets everything the sync layer recorded (emergency release): requests, notices,
     * the activity feed, per-child history. Separate from [markReleased] so the identity is
     * dropped — and the transport closed — before the record is erased.
     */
    suspend fun wipeSyncState() {
        syncStore.update { SyncState() }
    }

    private suspend fun unlink(identity: FamilyIdentity) {
        transport?.close()
        transport = null
        closeExtras()
        reEmitJob?.cancel()
        reEmitJob = null
        settingsWatchJob?.cancel()
        settingsWatchJob = null
        identityStore.save(identity)
    }

    /**
     * Make this device the parent of a new family. The signing key is generated in software
     * (not the Keystore) so the family backup can export it: it sits beside the family key,
     * which was always in the DataStore, so the at-rest exposure doesn't change class —
     * though unlike the Keystore the key becomes exportable under root/forensic access,
     * the accepted cost of restorability. Pre-v0.11 families keep their Keystore key
     * (see [signingKey]).
     */
    suspend fun becomeParent(familyName: String) {
        val signingPair = FamilyCrypto.generateSigningKeyPair()
        val familyKey = FamilyCrypto.generateFamilyKey()
        val topic = newTopic()
        val identity = FamilyIdentity(
            role = Role.PARENT,
            mode = DeviceMode.PARENT,
            deviceId = "parent",
            topic = topic,
            familyKeyB64 = FamilyCrypto.toB64(familyKey.encoded),
            parentPublicKeyB64 = FamilyCrypto.toB64(signingPair.public.encoded),
            parentPrivateKeyB64 = FamilyCrypto.toB64(signingPair.private.encoded),
        )
        identityStore.save(identity)
        // Anchors the "you still have no backup" reminder ladder (see BackupReminder).
        syncStore.update { it.copy(parentSetupAtMs = System.currentTimeMillis()) }
        // A new family starts with child updates on Wi-Fi only (see PolicySettings.updateWifiOnly):
        // set here rather than as the field's default, which is what OLD policies decode to.
        // A new family's policy is written whole, so a damaged file from before cannot stop it.
        settingsStore.update(overUnreadable = true) { it.copy(familyName = familyName, updateWifiOnly = true) }
        repository.seedHardeningIfNeeded()
        // The other half of dropping the ordering dependency: if the PIN was set first, the key
        // is already here and the copies should exist from the moment the family does, not from
        // whenever the nightly worker next happens to run.
        runCatching { writeDueLocalBackups(java.time.LocalDate.now()) }
            .onFailure { es.makensi.android.walcott.debug.DebugLog.w(TAG, "first local backup failed", it) }
        connect(identity)
        publishSelf()
    }

    /**
     * A fresh family topic: 128 random bits, base64url, and nothing that says what wrote it.
     *
     * Two things it must be. **Unguessable**, because the topic IS the family's address on a
     * public relay and anyone who knows it can read the (encrypted) traffic and publish noise into
     * it — this is 128 bits where the old form carried about 60, taken from the printed form of a
     * UUID. And **anonymous**: it used to start with "walcott-", which made every family's traffic
     * identifiable as this app's at a glance, and a relay operator's only means of acting on all
     * of it at once. There is no reason for a topic to say anything at all.
     *
     * Existing families keep the topic they were created with — it is written into every child's
     * pairing and every backup file — and can shed it by migrating (see [migrateRelay]).
     */
    private fun newTopic(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return FamilyCrypto.toB64(bytes)
    }

    /** Outcome of trying to move a family to a different relay (see [setRelayServer]). */
    enum class RelayChangeResult { OK, INVALID, HAS_CHILDREN, MIGRATION_RUNNING, TOO_OLD }

    /**
     * Moves this family to a different relay.
     *
     * Refused the moment the family has enrolled a child, and that limit is deliberate rather
     * than laziness: a child learns the relay from its pairing QR and from nowhere else, so
     * switching it under a paired child would leave that phone listening to a server nobody
     * publishes on — no rules, no granted time, no remote commands, and no way to tell it where
     * everyone went. Recovering means re-enrolling the device, which on a Device Owner child is
     * a factory reset. A migration that carried children across is a real feature; silently
     * risking a family's phones on a settings screen is not the way to ship it.
     *
     * Before the first child, none of that applies: nobody has been told anything yet.
     */
    suspend fun setRelayServer(server: String): RelayChangeResult {
        val id = identityStore.current()
        if (id.role != Role.PARENT) return RelayChangeResult.HAS_CHILDREN
        val normalized = RelayServer.normalize(server, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
            ?: return RelayChangeResult.INVALID
        // Both registers count: a child enrolled in the registry may not have checked in yet,
        // and a legacy child may have checked in without ever being in the registry.
        val enrolled = settingsStore.current().children.isNotEmpty() ||
            syncStore.current().children.isNotEmpty()
        if (enrolled) return RelayChangeResult.HAS_CHILDREN
        if (normalized == id.ntfyServer) return RelayChangeResult.OK
        // The plan's primary means "this relay" again (see the snapshot's relayPlan).
        identityStore.save(id.copy(ntfyServer = normalized, relayPlan = id.relayPlan.copy(primary = "")))
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "relay changed to $normalized")
        // The cursor belongs to the old server's message stream; carrying it over would ask the
        // new one to replay from a timestamp that means nothing there.
        syncStore.update { it.copy(ntfySinceSec = 0) }
        sinceCache = 0
        connect(identityStore.current())
        publishSelf()
        return RelayChangeResult.OK
    }

    /** Pair this device as a child from a scanned per-child (or legacy) QR. Returns success. */
    suspend fun pairAsChild(pairingText: String, leavingFamilyAllowed: Boolean = false): PairResult {
        val payload = PairingPayload.decode(pairingText) ?: return PairResult.BAD_CODE
        val current = identityStore.current()
        // A protected phone does not change hands on a scan. Anybody can install this app on a
        // second phone, start a family of their own and show its pairing code; a child who scans
        // it would get that family's rules (none) and its PIN (theirs), and with it the button
        // that gives Device Owner up. Showing the SAME family's code again stays free.
        if (!leavingFamilyAllowed && current.belongsElsewhere(payload)) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "pairing refused: this phone belongs to another family")
            return PairResult.NEEDS_PIN
        }
        val identity = FamilyIdentity(
            role = Role.CHILD,
            mode = DeviceMode.CHILD,
            // Keep the deviceId across re-pairs so the parent doesn't see ghost duplicates.
            deviceId = current.deviceId.ifBlank { UUID.randomUUID().toString() },
            displayName = payload.childName.ifBlank { Build.MODEL },
            childId = payload.childId,
            topic = payload.topic,
            familyKeyB64 = payload.familyKeyB64,
            parentPublicKeyB64 = payload.parentPublicKeyB64,
            ntfyServer = payload.ntfyServer,
            relayPlan = payload.relayPlan?.sanitized(cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG) ?: RelayPlan(),
        )
        identityStore.save(identity)
        // Joining a family is somebody at the phone choosing its rules: whatever this app did to
        // keep a phone it was crashing on usable (see CrashBreaker) has just been overruled.
        if (es.makensi.android.walcott.debug.CrashBreaker.leave("the phone joined a family")) {
            // And enforcement brought back now: it refused to start while the phone was open, and a
            // child that was already a child before this pairing is no mode change, so nothing
            // else would start it before the next check-in, half an hour away.
            runCatching { es.makensi.android.walcott.enforcement.EnforcementService.start(context) }
        }
        // A fresh pairing is a new trust bootstrap (the QR in hand IS the family): drop the
        // replay baseline so a new family's lower version counter isn't mistaken for replay.
        syncStore.update {
            it.copy(
                appliedParentVersion = 0,
                appliedParentTopic = payload.topic,
                // The same for the commands' baseline: a new family's phones start their own histories.
                parentSeenVersions = emptyMap(),
                parentSeenTopic = payload.topic,
                parentPhones = emptyMap(),
                appliedPolicyStamp = 0,
                // And the relay cursor, which belongs to the stream this phone was reading before:
                // a joining phone reads what its new family has already published (see
                // NtfyTransport's first-connection backlog), the same whether this is its first
                // family or a re-pair in a process that still remembers the last one's position.
                ntfySinceSec = 0,
                relayCursors = emptyMap(),
                relayHeardAtMs = emptyMap(),
                hunt = RelayHunt.Hunt(),
                lastParentSnapshotAtMs = System.currentTimeMillis(),
            )
        }
        sinceCache = 0
        relayCursorCache.clear()
        forgetUnrecorded()
        // Offer the guided setup again: a new family means new rules — possibly a web filter or
        // tracking the last one never asked for — and a different adult holding this phone.
        runCatching { es.makensi.android.walcott.setup.DeviceSetupStore(context).resetJourney() }
        // Show the family name right away; the first parent snapshot confirms it.
        if (payload.familyName.isNotBlank()) {
            settingsStore.update(overUnreadable = true) { it.copy(familyName = payload.familyName) }
        }
        connect(identity)
        // Waited on rather than fired and forgotten, because "paired" is the one word this
        // screen must not say lightly: a phone on a Wi-Fi that cannot reach the relay — a
        // school's, a guest network behind a portal — saved a perfectly good identity, told the
        // child they were linked, and left the parent watching an enrollment that never
        // finished, with nothing on either phone naming the network as the problem.
        val receipt = runCatching { publishSelfOrThrow(forReceipt = true) }.getOrNull()
        return if (receipt == null) PairResult.PAIRED_NO_CONTACT else PairResult.PAIRED
    }

    /**
     * Child: joins the family in [pairingText] in place of the one this phone belongs to, once
     * that family's PIN checks out here. Null when the code is unreadable.
     */
    suspend fun pairAsChildWithPin(pairingText: String, pin: String): Pair<PinResult, PairResult?> {
        val checked = verifyPinGuarded(pin)
        if (checked !is PinResult.Ok) return checked to null
        return checked to pairAsChild(pairingText, leavingFamilyAllowed = true)
    }

    // --- Child actions ---

    /** Ask the parents for something (an app, anything). Lands in their pending list. */
    suspend fun askFor(kind: String, text: String) {
        syncStore.update { s ->
            s.copy(
                childVersion = s.childVersion + 1,
                pendingAsks = s.pendingAsks + ChildRequest(
                    requestId = UUID.randomUUID().toString(),
                    kind = kind,
                    text = text,
                    createdAtEpochMs = System.currentTimeMillis(),
                ),
            )
        }
        publishSelf()
    }

    /** What pressing the help button did (see [askForHelp]). */
    enum class HelpAskResult {
        /** A new call for help is on its way. */
        SENT,

        /** One is already going out, too recently for a second to add anything. */
        TOO_SOON,
    }

    /**
     * Child: the help button (see [ChildRequest.KIND_HELP]), which is its own path and not
     * [askFor] for two reasons that pull in opposite directions.
     *
     * **It may not be sent twice in a moment.** The button is pressed by somebody flustered, and
     * the screen turns into a statement rather than offering a second press — but the screen only
     * changes once the store has been written, and two taps inside that window used to put two
     * identical calls in front of the family, of which answering one left the other sitting there.
     *
     * **And it may be sent again later, which nothing else here may.** Every other ask is a
     * question that stays asked until it is answered. This one is a person who is stuck, and the
     * family answers it by telephone — so the ask itself is very often never closed, and the
     * button it hid was gone for two days. After [HelpAsks.REASK_AFTER_MS] a new press REPLACES
     * the old ask: the family sees one call for help, alerted again, rather than a pile of them.
     */
    suspend fun askForHelp(text: String): HelpAskResult {
        val now = System.currentTimeMillis()
        val existing = asksWithUnrecorded(syncStore.current().pendingAsks, unrecordedAsks.value)
            .filter { it.kind == ChildRequest.KIND_HELP }
        val newest = existing.maxByOrNull { it.createdAtEpochMs }
        if (newest != null && !HelpAsks.reaskAllowed(newest.createdAtEpochMs, now)) {
            return HelpAskResult.TOO_SOON
        }
        val ask = ChildRequest(
            requestId = UUID.randomUUID().toString(),
            kind = ChildRequest.KIND_HELP,
            text = text,
            createdAtEpochMs = now,
        )
        runCatching {
            syncStore.update { s ->
                val superseded = s.pendingAsks.filter { it.kind == ChildRequest.KIND_HELP }.toSet()
                s.copy(
                    childVersion = s.childVersion + 1,
                    pendingAsks = s.pendingAsks - superseded + ask,
                    // The replaced ask's receipt would otherwise sit in here until it expired, and
                    // this set is what the screen reads to say "sent" rather than "sending".
                    askReceipts = s.askReceipts - superseded.map { it.requestId }.toSet(),
                )
            }
        }.onSuccess {
            unrecordedAsks.value = unrecordedAsks.value.filterNot { it.kind == ChildRequest.KIND_HELP }
        }.onFailure {
            // A full phone: the ask is sent from memory rather than lost (see unrecordedAsks).
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not store the help ask; sending it from memory", it)
            unrecordedAsks.value = unrecordedAsks.value.filterNot { a -> a.kind == ChildRequest.KIND_HELP } + ask
        }
        publishSelf()
        return HelpAskResult.SENT
    }

    enum class InstallRequestResult { SENT, DUPLICATE, ALREADY_INSTALLED }

    /**
     * Child: ask the parents for one concrete app, shared from its Play page. Approval pushes
     * an install of exactly this package (see [ChildRequest.KIND_INSTALL]) — never a blanket
     * window. Deduplicated so mashing "share" doesn't stack copies on the parent's home.
     */
    suspend fun sendInstallRequest(pkg: String, label: String): InstallRequestResult {
        if (runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess) {
            return InstallRequestResult.ALREADY_INSTALLED
        }
        if (syncStore.current().pendingAsks.any { it.kind == ChildRequest.KIND_INSTALL && it.pkg == pkg }) {
            return InstallRequestResult.DUPLICATE
        }
        syncStore.update { s ->
            s.copy(
                childVersion = s.childVersion + 1,
                pendingAsks = s.pendingAsks + ChildRequest(
                    requestId = UUID.randomUUID().toString(),
                    kind = ChildRequest.KIND_INSTALL,
                    text = label.ifBlank { pkg },
                    pkg = pkg,
                    createdAtEpochMs = System.currentTimeMillis(),
                ),
            )
        }
        publishSelf()
        return InstallRequestResult.SENT
    }

    /**
     * Child: hand the parent a selection of domains the monitor saw (see [DomainDelivery]).
     *
     * Deliberately the only path off this device for anything the monitor recorded. The selection
     * is sliced and then resent until each slice is confirmed, because a domain list is the one
     * payload here big enough to outgrow a message, and losing part of it silently would have the
     * parent blocking a list nobody chose.
     */
    suspend fun sendDomains(packageName: String, label: String, domains: List<String>) {
        val batch = DomainDelivery.start(UUID.randomUUID().toString(), packageName, label, domains) ?: return
        syncStore.update { it.copy(childVersion = it.childVersion + 1, domainBatch = batch) }
        publishSelf()
        nudgeDomainBatch()
    }

    /**
     * Resend the unconfirmed slices every [DOMAIN_NUDGE_MS] until the parent has them all, or
     * until the batch runs out of retries.
     *
     * Far tighter than the regular re-emit, and deliberately so: the parent handed the phone back
     * and is watching their own device right now, so the cost of a few extra messages buys the
     * only minute in which this request is interesting. The loop ends by itself — [DomainDelivery]
     * stops offering slices once the batch is delivered or abandoned.
     */
    private fun nudgeDomainBatch() {
        if (domainNudgeJob?.isActive == true) return
        domainNudgeJob = scope.launch {
            while (true) {
                delay(DOMAIN_NUDGE_MS)
                val batch = syncStore.current().domainBatch
                if (batch == null || batch.delivered || batch.abandoned) return@launch
                publishSelf()
            }
        }
    }

    // --- Emergency release, child-initiated (see PanicProtocol) ---

    /** Everything the child's emergency-release screen needs, in one reactive shape. */
    data class PanicStatus(
        val request: PanicRequest? = null,
        /** Newest server second this device has seen — the clock the request runs on. */
        val serverNowSec: Long = 0,
        /** Server second until which a parent's refusal blocks a new request. */
        val blockedUntilSec: Long = 0,
        /** Wall-clock ms of the last proof the channel works. */
        val lastChannelOkMs: Long = 0,
        /**
         * Whether the parent's build understands the request. An older parent silently ignores
         * the field, which would turn a loud, refusable request into a quiet escape hatch —
         * so the child isn't allowed to start one at all.
         */
        val parentSupported: Boolean = false,
        /** How long one "hour" of this request lasts here (see [SyncState.panicIntervalSec]). */
        val intervalSec: Long = PanicProtocol.CHECKPOINT_INTERVAL_SEC,
        /**
         * The newest notice is claimed but not yet acknowledged by the relay (see
         * [SyncState.panicNoticeUnconfirmed]). While this is true nothing is going out, and the
         * screens must not say otherwise.
         */
        val noticeUnconfirmed: Boolean = false,
    ) {

        /**
         * Notices the relay has actually taken.
         *
         * The claimed one is subtracted until it lands, because "delivered" is the only word this
         * screen is allowed to use for it and it is not true yet.
         */
        val deliveredNotices: Int
            get() = ((request?.checkpoints ?: 0) - if (noticeUnconfirmed) 1 else 0).coerceAtLeast(0)
        fun channelProven(nowMs: Long): Boolean = PanicProtocol.channelProven(nowMs - lastChannelOkMs)

        /** Whether the child may start a request right now (the rule itself is in [PanicProtocol]). */
        fun canStart(nowMs: Long): Boolean = PanicProtocol.mayStart(
            hasActiveRequest = request != null,
            parentSupported = parentSupported,
            msSinceChannelOk = nowMs - lastChannelOkMs,
            blockedUntilSec = blockedUntilSec,
            serverNowSec = serverNowSec,
        )

        /** Seconds of lockout left after a refusal (0 = none), for the "try again in…" line. */
        val cooldownRemainingSec: Long get() = (blockedUntilSec - serverNowSec).coerceAtLeast(0)
    }

    val panicStatus: StateFlow<PanicStatus> = syncStore.state.map { s ->
        PanicStatus(
            request = s.panic,
            serverNowSec = s.ntfySinceSec,
            blockedUntilSec = s.panicBlockedUntilSec,
            lastChannelOkMs = s.lastChannelOkMs,
            parentSupported = s.parentAppVersionCode >= PANIC_MIN_PARENT_VERSION,
            intervalSec = s.panicIntervalSec,
            noticeUnconfirmed = s.panicNoticeUnconfirmed,
        )
    }.stateIn(scope, SharingStarted.Eagerly, PanicStatus())

    /**
     * The live request and the length of one of its "hours", for whoever has to schedule the
     * next step (see [PanicAlarm]). Null request = nothing running.
     */
    suspend fun panicStateNow(): Pair<PanicRequest?, Long> =
        syncStore.current().let { it.panic to it.panicIntervalSec }

    /**
     * Starts the twelve-hour emergency release, and returns whether it started.
     *
     * The request is written down, then ANNOUNCED — published and waited on, so the relay's
     * receipt is what says this phone can reach the family at all. No receipt, no request: the
     * whole deal is twelve hours of a reachable phone, and starting one that could not send its
     * own opening notice would be a countdown running on a phone that cannot be refused.
     *
     * The receipt is also the anchor. The twelve hours are counted on the relay's clock from
     * here on (see [PanicProtocol.banks]), and taking the anchor from the same message that
     * proves the channel means it cannot be stale — which is what a request anchored on the
     * newest server second this device happened to have seen could always be.
     */
    suspend fun startPanic(): Boolean {
        val opening = panicMutex.withLock {
            // From the STORE, under the same lock as every other change to a request — not from
            // `panicStatus`, which is a mapped flow and therefore lags the writes behind it. Read
            // there, the gate could still see the request a refusal had just cleared, or miss the
            // three-day lockout that refusal had just written, and let the request through anyway.
            val s = syncStore.current()
            val status = PanicStatus(
                request = s.panic,
                serverNowSec = s.ntfySinceSec,
                blockedUntilSec = s.panicBlockedUntilSec,
                lastChannelOkMs = s.lastChannelOkMs,
                parentSupported = s.parentAppVersionCode >= PANIC_MIN_PARENT_VERSION,
                intervalSec = s.panicIntervalSec,
            )
            if (!status.canStart(System.currentTimeMillis())) return false
            // Anchored provisionally on the newest server second this device has, and corrected
            // to the receipt below. Nothing acts on the provisional value: it is replaced within
            // the same call, or the request is deleted.
            val request = PanicRequest(
                id = UUID.randomUUID().toString(),
                startedAtSec = s.ntfySinceSec,
                lastCheckpointSec = s.ntfySinceSec,
                lastNoticeAtMs = System.currentTimeMillis(),
            )
            syncStore.update {
                it.copy(panic = request, panicNoticeUnconfirmed = false, childVersion = it.childVersion + 1)
            }
            request
        }
        val receipt = publishSelfForReceipt()
        return panicMutex.withLock {
            val live = syncStore.current().panic
            // Withdrawn or refused while the announcement was in flight: that decision wins.
            if (live == null || live.id != opening.id) return@withLock false
            if (receipt == null) {
                syncStore.update { it.copy(panic = null, childVersion = it.childVersion + 1) }
                es.makensi.android.walcott.debug.DebugLog.w(TAG, "emergency release not started: the request would not send")
                return@withLock false
            }
            val anchored = live.copy(startedAtSec = receipt, lastCheckpointSec = receipt)
            syncStore.update { it.copy(panic = anchored, childVersion = it.childVersion + 1) }
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "emergency release requested by the child")
            PanicAlarm.sync(context)
            true
        }
    }

    /** The child withdraws their own request (starting again restarts the twelve hours). */
    suspend fun cancelPanic() = panicMutex.withLock {
        if (syncStore.current().panic == null) return@withLock
        syncStore.update {
            it.copy(panic = null, panicNoticeUnconfirmed = false, childVersion = it.childVersion + 1)
        }
        PanicAlarm.cancel(context)
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "emergency release withdrawn by the child")
        publishSelf()
    }

    /**
     * The parent refuses the pending request ([RemoteAction.DENY_PANIC]): it dies and the child
     * can't ask again for three days. [requestId] must match the live request — a refusal that
     * arrives after the child already withdrew must not punish a later, unrelated one.
     */
    private suspend fun denyPanic(requestId: String): Pair<Boolean, String> = panicMutex.withLock {
        // Under the same lock as the notices: a refusal landing at the same moment as the final
        // one must not lose the race to the release it is trying to prevent.
        val s = syncStore.current()
        val request = s.panic ?: return@withLock false to "no_request"
        if (requestId.isNotBlank() && requestId != request.id) return@withLock false to "stale_request"
        // The newest server second this device can vouch for. NOT `ntfySinceSec` alone: the
        // cursor only advances after the message carrying this refusal has been handled, and it
        // reads zero outright for the first message after a relay move — which would put the
        // three-day lockout three days after the epoch, i.e. nowhere. The request's own last
        // checkpoint is a real server second by construction.
        val deniedAt = maxOf(s.ntfySinceSec, request.lastCheckpointSec)
        syncStore.update {
            it.copy(
                panic = null,
                panicNoticeUnconfirmed = false,
                panicBlockedUntilSec = PanicProtocol.cooldownUntilSec(deniedAt),
                childVersion = it.childVersion + 1,
            )
        }
        PanicAlarm.cancel(context)
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "emergency release refused by the parent")
        PanicNotifications.notifyDenied(context)
        publishSelf()
        true to "denied"
    }

    /**
     * One step of a live request, driven by [PanicAlarm]: get the next notice out, or — once all
     * twelve are out and the parent's last three minutes are up — hand the device back.
     *
     * Deliberately NOT serialized with the whole step under [panicMutex]: a step can spend
     * minutes on the radio, and a refusal arriving in the middle of that must not have to queue
     * behind it. The lock is taken to read and to commit, and every commit re-checks that the
     * request it started on is still the live one.
     */
    suspend fun runPanicStep() {
        // A release that already began — this one's, or one the parent or the PIN started in the
        // meantime — is finished, not counted again: a step that threw halfway through the
        // teardown would otherwise re-fire at once and run the whole thing in a loop.
        if (identityStore.current().released) {
            PanicAlarm.cancel(context)
            es.makensi.android.walcott.enforcement.PanicRelease.finishIfInterrupted(context)
            return
        }
        val (request, intervalSec) = panicStateNow()
        if (request == null) {
            PanicAlarm.cancel(context)
            return
        }
        // A claim still marked unconfirmed when the NEXT step comes round is one whose retry
        // ladder never ran to an answer — this process was killed somewhere inside it, or the
        // phone rebooted. The relay never acknowledged that notice, and an unacknowledged notice
        // is the one thing this feature refuses to count: the deal is twelve hours of a phone
        // that can be REACHED, so the request dies here rather than carrying a notice the parent
        // never received. No alarm can land inside a live ladder to trip this by mistake — the
        // next one is only armed once a notice lands, an hour of the relay's clock later.
        if (syncStore.current().panicNoticeUnconfirmed) {
            abandonUnconfirmedNotice(request)
            return
        }
        if (PanicProtocol.earned(request)) {
            // Twelve notices are out; all that remains is the parent's last three minutes.
            if (PanicProtocol.releaseDue(request, System.currentTimeMillis(), intervalSec)) {
                releaseAfterListening(request, intervalSec)
            } else {
                PanicAlarm.sync(context)
            }
            return
        }
        sendNotice(request, intervalSec)
    }

    /**
     * Ends a request whose last notice was claimed and never acknowledged.
     *
     * The same ending an undelivered notice gets, and told the same way: the child is owed the
     * reason, and the number they are told is the one that was actually PROVEN — the claimed
     * notice is subtracted, because it is the one that did not happen.
     */
    private suspend fun abandonUnconfirmedNotice(request: PanicRequest) = panicMutex.withLock {
        val live = syncStore.current().panic
        if (live == null || live.id != request.id) return@withLock
        val proven = (live.checkpoints - 1).coerceAtLeast(0)
        syncStore.update {
            it.copy(panic = null, panicNoticeUnconfirmed = false, childVersion = it.childVersion + 1)
        }
        PanicAlarm.cancel(context)
        es.makensi.android.walcott.debug.DebugLog.w(
            TAG,
            "emergency release cancelled at $proven/${PanicProtocol.REQUIRED_CHECKPOINTS}: " +
                "a notice was never acknowledged and this phone stopped before it could be retried",
        )
        PanicNotifications.notifyUndelivered(context, proven)
        runCatching { publishSelf() }
    }

    /**
     * Gets one hourly notice out and acts on what happens.
     *
     * The count goes up BEFORE the message leaves, because the notice IS that message and the
     * number on it is what the parent is being told. Nothing survives a failure to send — the
     * request is cancelled outright — so the only rollback that ever happens is the one for a
     * notice the relay stamps too early, which is the clock-tamper case and puts itself right.
     *
     * The claim is marked provisional while it is in the air ([SyncState.panicNoticeUnconfirmed])
     * and that is not bookkeeping — it is what stops the count being a lie in the two ways it
     * used to be. The window is not "a few hundred milliseconds": the retry ladder below runs
     * for about four and a half minutes on a real hour, and for all of it the phone used to tell
     * the child that the notice had been DELIVERED and that the next one was an hour away, at
     * the one moment when nothing is going out and the request is minutes from dying. And a
     * process killed anywhere in that window left the claim on disk with nothing to say it had
     * never been acknowledged, so the countdown carried on having banked a notice the parent
     * never received. The screens now subtract a provisional claim, and the next step refuses to
     * inherit one (see [runPanicStep]).
     */
    private suspend fun sendNotice(request: PanicRequest, intervalSec: Long) {
        val sentAtMs = System.currentTimeMillis()
        panicMutex.withLock {
            val live = syncStore.current().panic
            if (live == null || live.id != request.id) return
            val claimed = live.copy(checkpoints = live.checkpoints + 1, lastNoticeAtMs = sentAtMs)
            // Provisional until the relay takes it: the screens subtract it, and a step that
            // finds this still set knows the ladder below never finished (see runPanicStep).
            syncStore.update {
                it.copy(panic = claimed, panicNoticeUnconfirmed = true, childVersion = it.childVersion + 1)
            }
        }
        val receipt = publishNoticeWithRetries(request.id, intervalSec)
        panicMutex.withLock {
            val live = syncStore.current().panic
            // Withdrawn or refused while we were on the radio: that decision wins, and there is
            // nothing left to roll back or advance.
            if (live == null || live.id != request.id) return@withLock
            if (receipt == null) {
                syncStore.update {
                    it.copy(panic = null, panicNoticeUnconfirmed = false, childVersion = it.childVersion + 1)
                }
                PanicAlarm.cancel(context)
                es.makensi.android.walcott.debug.DebugLog.w(
                    TAG,
                    "emergency release cancelled at ${request.checkpoints}/" +
                        "${PanicProtocol.REQUIRED_CHECKPOINTS}: the notice would not go out",
                )
                PanicNotifications.notifyUndelivered(context, request.checkpoints)
                return@withLock
            }
            if (!PanicProtocol.banks(request, receipt, intervalSec)) {
                // Early by the relay's clock — the phone's own is wrong, or somebody moved it.
                // Put the count back and wait out the rest of the hour the SERVER is counting.
                syncStore.update {
                    it.copy(panic = request, panicNoticeUnconfirmed = false, childVersion = it.childVersion + 1)
                }
                es.makensi.android.walcott.debug.DebugLog.w(TAG, "emergency release notice was early by the relay's clock")
                PanicAlarm.schedule(context, PanicProtocol.sendAgainInMs(request, receipt, intervalSec))
                // Put the corrected number in front of the parent rather than leaving them the
                // one this device claimed a moment ago and did not earn.
                publishSelf()
                return@withLock
            }
            // The relay's own second, never a computed one: a notice this device dated itself
            // would be a notice whose spacing nothing can check (see PanicProtocol.banks).
            val banked = live.copy(lastCheckpointSec = receipt)
            syncStore.update {
                it.copy(panic = banked, panicNoticeUnconfirmed = false, childVersion = it.childVersion + 1)
            }
            es.makensi.android.walcott.debug.DebugLog.w(
                TAG,
                "emergency release notice ${banked.checkpoints}/${PanicProtocol.REQUIRED_CHECKPOINTS} delivered",
            )
            PanicNotifications.notifyProgress(context, PanicProtocol.remainingCheckpoints(banked))
            PanicAlarm.sync(context)
        }
        // The twelfth notice landing does not release anything by itself: the alarm armed above
        // is the parent's last three minutes, and it is what comes back for the release.
    }

    /**
     * Publishes the notice and waits for the relay to take it, retrying on the schedule this
     * feature promises ([PanicProtocol.RETRY_DELAYS_MS]). Null means it never went out.
     *
     * Null is also what a request withdrawn mid-ladder returns; the caller re-checks the id
     * under the lock before acting on it, so a withdrawal is not reported as a failure.
     */
    private suspend fun publishNoticeWithRetries(requestId: String, intervalSec: Long): Long? {
        val delays = PanicProtocol.retryDelaysMs(intervalSec)
        for (attempt in 0..delays.size) {
            publishSelfForReceipt()?.let { return it }
            if (attempt == delays.size) break
            val wait = delays[attempt]
            es.makensi.android.walcott.debug.DebugLog.w(
                TAG,
                "emergency release notice did not go out; trying again in ${wait / 1000}s " +
                    "(${attempt + 1} of ${delays.size})",
            )
            delay(wait)
            if (syncStore.current().panic?.id != requestId) return null
        }
        return null
    }

    /**
     * Lets the socket speak before the device lets itself go.
     *
     * The three minutes after the twelfth notice are the parent's last chance, and normally the
     * phone spends them listening. It does not when it was switched off for them: a phone that
     * comes back an hour later finds its alarm already overdue and would release on the spot —
     * stepping straight over a refusal that has been sitting on the relay the whole time, because
     * the relay replays from the cursor only once the socket is back up. So the socket is brought
     * back first and given a bounded moment, and the request is read again afterwards. A phone
     * with no network waits the same moment and then goes, which is what it earned.
     */
    private suspend fun releaseAfterListening(request: PanicRequest, intervalSec: Long) {
        // The catch-up that follows the reconnect is waited for, not guessed at: a reconnect now
        // reads the relay's backlog in one request before it opens the socket, and a refusal
        // sitting there has to have been handled before this phone decides nobody refused.
        val before = caughtUp.value
        runCatching { reconnectNow() }
        kotlinx.coroutines.withTimeoutOrNull(RELEASE_CATCH_UP_MS) { caughtUp.first { it > before } }
        delay(PanicProtocol.finalGraceMs(intervalSec).coerceAtMost(RELEASE_LISTEN_MS))
        val live = syncStore.current().panic
        if (live == null || live.id != request.id) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "emergency release called off while the device listened")
            PanicAlarm.cancel(context)
            return
        }
        completeRelease()
    }

    /**
     * Hands the device back. The parent already has the record — the twelfth notice carried it —
     * so nothing here depends on a channel that is about to stop existing.
     */
    private suspend fun completeRelease() {
        PanicAlarm.cancel(context)
        // Posted BEFORE the teardown as well as by it: the teardown cancels every notification
        // this app ever posted and re-posts this one at its very end, but in between the process
        // is ordinary and killable, and a child who is told nothing at all is the worse failure.
        PanicNotifications.notifyReleased(context)
        es.makensi.android.walcott.enforcement.PanicRelease.releaseDevice(context)
    }

    /** PIN-gated manual exemption: allow installs on this device for [durationMs] (blanket). */
    suspend fun allowInstallsFor(durationMs: Long) {
        val until = System.currentTimeMillis() + durationMs
        syncStore.update {
            it.copy(
                installExemptionUntilMs = until,
                installWindowMaintenance = false,
                // Said outright, because the guard has to know whose window this is and could
                // not work it out: with a pushed install still pending it read this one as that
                // push's, and quarantined the apps being installed in it (see
                // [SyncState.installWindowBlanket]).
                installWindowBlanket = true,
            )
        }
        // Synchronous lift, like openInstallForPush: the parent is standing at the device with
        // Play already open — don't depend on the exemption collector being alive and prompt.
        applyInstallWindow(until)
        // The window is parent-visible state (and drives the reminder ladder on their phone).
        runCatching { publishSelf() }
    }

    /**
     * Child: open the nightly window in which Play may update what is installed.
     *
     * Deliberately NOT [allowInstallsFor]: that one is a person at the phone with their PIN
     * entered, and everything installed in it is theirs. This forgives nothing (see
     * [SyncState.installWindowMaintenance]) and does not go on the parent's reminder ladder.
     * Refuses to reopen over a window somebody else opened, whose terms are different.
     */
    suspend fun openUpdateWindow(untilMs: Long) {
        val now = System.currentTimeMillis()
        if (untilMs <= now) return
        val s = syncStore.current()
        if (s.installExemptionUntilMs > now && !s.installWindowMaintenance) return
        // Already open to exactly that deadline. Asked more than once on purpose — the alarm, a
        // policy edit during the hour, a reboot at 04:10 all ask — and each answer used to cost a
        // restriction round-trip and a publish for a window that was already running. A DIFFERENT
        // deadline is a real answer in either direction: the hour the policy names now is the
        // hour, whether the parent lengthened it or cut it short.
        if (s.installWindowMaintenance && s.installExemptionUntilMs == untilMs) return
        syncStore.update {
            it.copy(
                installExemptionUntilMs = untilMs,
                installWindowMaintenance = true,
                installWindowBlanket = false,
            )
        }
        applyInstallWindow(untilMs)
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "update window open for ${(untilMs - now) / 60_000} min")
        runCatching { publishSelf() }
    }

    /**
     * Closes an open nightly window because the family stopped wanting one — the mode changed,
     * the switch went off, the block was lifted altogether (see `AppUpdateWindowAlarm.sync`).
     *
     * Without this, turning the window off during it left the block down for the rest of the
     * hour: the setting that governs it is only read when the NEXT one is due.
     */
    suspend fun endUpdateWindow() {
        val s = syncStore.current()
        if (!s.installWindowMaintenance || s.installExemptionUntilMs <= System.currentTimeMillis()) return
        syncStore.update { it.copy(installExemptionUntilMs = 0) }
        applyInstallWindow(0)
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "update window closed early: this hour is no longer one")
        runCatching { publishSelf() }
    }

    /**
     * Puts the install block back now that a window has run out. Called by [InstallBlockAlarm],
     * which is the only clock that ticks on a sleeping phone, and by the enforcement service's
     * own countdown while it is awake.
     *
     * A no-op while the stored deadline is still in the future: whichever of the two gets here
     * first must not cut short a window the other extended.
     */
    suspend fun rearmInstallBlock() {
        if (syncStore.current().installExemptionUntilMs > System.currentTimeMillis()) return
        applyInstallWindow(0)
    }

    /**
     * Applies the family's restrictions with [untilMs] as the install exemption, and arms (or
     * cancels) the alarm that puts the block back when it runs out.
     *
     * One place, because there are five ways to open or close one of these windows and the
     * block coming back afterwards is not something to remember at each of them.
     */
    private suspend fun applyInstallWindow(untilMs: Long) {
        runCatching {
            settingsStore.current().restrictionKeysToApply()?.let { keys ->
                DeviceRestrictions.apply(context, keys, installExemptUntilMs = untilMs)
            }
        }.onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "could not apply the install restrictions", it) }
        es.makensi.android.walcott.enforcement.InstallBlockAlarm.arm(context, untilMs)
    }

    /**
     * Ends any open install window now and re-arms the block (the "re-block now" action, and
     * what a parent's [RemoteAction.REAPPLY_POLICY] does when it re-asserts the restrictions).
     *
     * Ends ALL of it, whatever is open and whoever opened it. The pushed half goes through
     * [closeInstallWindow] so the pending fields and the prompt notification are cleaned up with
     * it — and that call deliberately leaves a blanket window running, which is precisely what
     * this action exists to end, so the window itself is closed here afterwards.
     */
    suspend fun endInstallExemption() {
        // Every approval is kept, with its window shut: the child's card and notification still
        // open it again on a tap. Withdrawing them was never what anybody pressing these meant —
        // "re-apply protection" and "catch up" are what a parent presses while trying to work out
        // why an approved app will not install, and they used to cancel the approval.
        syncStore.update {
            it.copy(
                installExemptionUntilMs = 0,
                installWindowBlanket = false,
                pendingPushes = InstallGuard.closedWindows(pushesOf(it)),
                pendingInstallPackage = "",
                pendingInstallCommandId = "",
                pendingInstallLabel = "",
            )
        }
        applyInstallWindow(0)
        runCatching { publishSelf() }
    }

    /**
     * The approvals as they stand, the single one an older build kept folded in (see
     * [InstallGuard.migratedPushes]). Every write that touches them clears that old slot.
     */
    private fun pushesOf(s: SyncState): List<PendingPush> = InstallGuard.migratedPushes(
        s.pendingPushes, s.pendingInstallPackage, s.pendingInstallCommandId, s.pendingInstallLabel,
        legacyUntilMs = s.installExemptionUntilMs, nowMs = System.currentTimeMillis(),
    )

    /** The parent-pushed installs waiting for their app (the child's "you can install X" cards). */
    val pendingPushes: StateFlow<List<PendingPush>> =
        syncStore.state.map { pushesOf(it) }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /**
     * Apps on this phone kept paused for the family's answer (see [InstallGuard.HOLD_MS]), for the
     * person holding it. They used to vanish within seconds with nothing on this phone saying why;
     * now the home says what is waiting, and for whom.
     */
    val heldApps: StateFlow<List<UnauthorizedApp>> = syncStore.state
        .map { s -> s.unauthorizedApps.filter { InstallGuard.held(it, System.currentTimeMillis()) } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /**
     * Opens the tight, self-closing window for a parent-pushed install of [pkg], and keeps the
     * approval until the app lands or runs out (see [PendingPush]).
     *
     * The window's cap is short: the approved app landing shuts it, and so does the cap if
     * nothing installs at all. [reopenInstallWindow] re-extends it whenever the child actually
     * engages, so this first window expiring costs nothing — the approval is still there.
     *
     * A window somebody else opened is not cut short by it: a blanket one is the person at the
     * phone installing with their PIN, and the nightly one is the phone's security updates. The
     * push used to replace either, ending tonight's update hour five minutes after it arrived.
     */
    suspend fun openInstallForPush(pkg: String, commandId: String, label: String = "") {
        val now = System.currentTimeMillis()
        // Worked out INSIDE the write, from the state it replaces: two approvals arriving together
        // — a command and a tap on another app's card — each read the list, added their own and
        // wrote it back, and the second write dropped the first approval.
        var until = 0L
        var forgotten = emptyList<String>()
        syncStore.update { state ->
            val pushes = pushesOf(state)
            val blanketOpen = InstallGuard.blanketOpen(
                state.installExemptionUntilMs, now, state.installWindowBlanket, state.installWindowMaintenance,
                pushWindowOpen = InstallGuard.windowDeadline(pushes, now) > 0,
            )
            val maintenanceOpen = state.installWindowMaintenance && state.installExemptionUntilMs > now
            val next = InstallGuard.withPush(
                pushes,
                PendingPush(pkg, commandId, label, approvedAtMs = now, windowUntilMs = now + INSTALL_PUSH_EXEMPTION_MS),
            )
            forgotten = pushes.map { it.pkg } - next.map { it.pkg }.toSet()
            until = maxOf(
                if (blanketOpen || maintenanceOpen) state.installExemptionUntilMs else 0L,
                InstallGuard.windowDeadline(next, now),
            )
            state.copy(
                installExemptionUntilMs = until,
                installWindowMaintenance = maintenanceOpen,
                installWindowBlanket = blanketOpen,
                pendingPushes = next,
                pendingInstallPackage = "",
                pendingInstallCommandId = "",
                pendingInstallLabel = "",
            )
        }
        // An approval the cap had to forget takes its prompt with it.
        forgotten.forEach { InstallPromptNotifications.cancel(context, it) }
        // Synchronous lift, mirroring closeInstallWindow's re-arm: the child may be looking
        // at Play seconds from now, so don't depend on the exemption collector's timing.
        applyInstallWindow(until)
    }

    /**
     * Re-extends [pkg]'s install window at the moment the child engages (notification or in-app
     * card tap). The window opens when the command ARRIVES, which can be long before anyone
     * looks at the device; without this, tapping after it expired would open Play only for the
     * install to be blocked by [DeviceRestrictions.KEY_INSTALLS]. Only for an approval still on
     * file: a stale tap after the app landed just reaches its Play page, with the block armed.
     */
    suspend fun reopenInstallWindow(pkg: String) {
        val push = pushesOf(syncStore.current()).firstOrNull { it.pkg == pkg } ?: return
        openInstallForPush(push.pkg, push.commandId)
    }

    /**
     * An approved app has landed: its approval is used up, the "opened" acknowledgement becomes
     * "installed", and the install block comes back unless another window still wants it down.
     *
     * Only the app that was approved closes anything. Any new package used to close the window
     * for the one approved — a game sneaked in, an app Play installed on its own — and the
     * approved one, landing a minute later, was judged as never approved. Whatever else turned
     * up is judged by [reconcileInstalls], which runs right after and is still there when the
     * second app arrives three seconds later.
     */
    suspend fun closeInstallWindow(installedPkg: String) {
        val now = System.currentTimeMillis()
        // Inside the write for the same reason as openInstallForPush: an approval arriving while
        // another app lands must not be lost to a list read a moment earlier. And under the
        // guard's lock: a reconciliation in flight writes the baseline from what it read before
        // this, and would take back the landed app's place in it — the second of two approved
        // apps landing together was judged unapproved that way.
        var landed: PendingPush? = null
        var until = 0L
        installGuardMutex.withLock { syncStore.update { state ->
            val pushes = pushesOf(state)
            val match = pushes.firstOrNull { it.pkg == installedPkg } ?: return@update state
            landed = match
            val rest = InstallGuard.withoutPush(pushes, match.pkg)
            val blanketOpen = InstallGuard.blanketOpen(
                state.installExemptionUntilMs, now, state.installWindowBlanket, state.installWindowMaintenance,
                pushWindowOpen = InstallGuard.windowDeadline(pushes, now) > 0,
            )
            val maintenanceOpen = state.installWindowMaintenance && state.installExemptionUntilMs > now
            until = maxOf(
                if (blanketOpen || maintenanceOpen) state.installExemptionUntilMs else 0L,
                InstallGuard.windowDeadline(rest, now),
            )
            val acked = match.commandId.isNotEmpty()
            state.copy(
                installExemptionUntilMs = until,
                installWindowBlanket = blanketOpen,
                pendingPushes = rest,
                pendingInstallPackage = "",
                pendingInstallCommandId = "",
                pendingInstallLabel = "",
                // Remembered so an approved app that lands late is still recognised as approved
                // (see InstallGuard.LATE_LANDING_GRACE_MS).
                lastWindowPackage = match.pkg,
                lastWindowClosedAtMs = now,
                // And known from this moment, in the same write that used up its approval. The
                // grace above holds ONE package: two approved apps landing seconds apart left the
                // first judged after the second had taken its place — new, unapproved, removed.
                knownPackages = state.knownPackages + match.pkg,
                lastCommandAck = if (acked) {
                    CommandAck(
                        id = match.commandId,
                        action = RemoteAction.INSTALL_APP,
                        ok = true,
                        detail = RemoteAction.DETAIL_INSTALLED,
                        completedAtMs = now,
                        arg = match.pkg,
                    )
                } else {
                    state.lastCommandAck
                },
                childVersion = if (acked) state.childVersion + 1 else state.childVersion,
            )
        } }
        val done = landed ?: return
        InstallPromptNotifications.cancel(context, done.pkg)
        // Synchronous re-arm: don't wait for the settings/exemption collector to react.
        applyInstallWindow(until)
        if (done.commandId.isNotEmpty()) publishSelf()
    }

    /**
     * Device Owner silent uninstall (no-op elsewhere); the result lands in the debug log only,
     * through [UninstallResultReceiver].
     *
     * The result used to be addressed to a bare action string with no receiver behind it, so it
     * landed nowhere: a phone refusing to remove the same app forever said nothing about why.
     * The intent names the receiver now, which is also what makes it deliverable at all.
     */
    private fun silentUninstall(pkg: String) {
        val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
        if (dpm?.isDeviceOwnerApp(context.packageName) != true) return
        // Mutable, like the updater's: PackageInstaller reports by filling EXTRA_STATUS into this
        // intent, and an immutable one drops the fill-in — every result read as status -1. Safe
        // because the intent is explicit (it names the receiver), so nothing can redirect it.
        val sender = androidx.core.app.PendingIntentCompat.getBroadcast(
            context, pkg.hashCode(),
            android.content.Intent(context, UninstallResultReceiver::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT,
            true,
        )!!.intentSender
        // Locked uninstalls are a rule for the person holding the phone — the adult being helped
        // who cannot delete the app they call their family on (see DeviceRestrictions.KEY_UNINSTALL)
        // — and the platform applies it to this app's own removals too ("User is restricted:
        // no_uninstall_apps"), so the family's "remove it" did nothing on exactly those phones.
        // Lifted for this one request and put straight back: the platform checks it when it takes
        // the request, not when the removal finishes.
        val admin = es.makensi.android.walcott.WalcottAdminReceiver.componentName(context)
        val locked = runCatching {
            dpm.getUserRestrictions(admin).getBoolean(android.os.UserManager.DISALLOW_UNINSTALL_APPS)
        }.getOrDefault(false)
        if (locked) runCatching { dpm.clearUserRestriction(admin, android.os.UserManager.DISALLOW_UNINSTALL_APPS) }
        try {
            context.packageManager.packageInstaller.uninstall(pkg, sender)
        } finally {
            // Not while a release is taking every restriction off: that would put one back for good.
            if (locked && !es.makensi.android.walcott.enforcement.PanicRelease.inProgress) {
                runCatching { dpm.addUserRestriction(admin, android.os.UserManager.DISALLOW_UNINSTALL_APPS) }
            }
        }
    }

    // --- Install guard: what turned up that nobody approved (see InstallGuard) ---

    /** Apps quarantined right now; the enforcement loop keeps exactly these suspended. */
    val quarantined: StateFlow<Set<String>> = syncStore.state
        .map { s -> s.unauthorizedApps.map { it.pkg }.toSet() }
        .stateIn(scope, SharingStarted.Eagerly, emptySet())

    private val enforcer by lazy { es.makensi.android.walcott.enforcement.Enforcer(context) }
    private val installGuardMutex = Mutex()

    /** A package appeared or disappeared: close any window it answers, then judge what is here. */
    suspend fun onPackageChanged(added: String?) {
        if (added != null) closeInstallWindow(added)
        reconcileInstalls()
    }

    /**
     * The approvals' own housekeeping, before anything is judged: an approved app that is already
     * here landed while nothing was listening — a service an OEM had killed, a phone that was off
     * — and its card would otherwise go on offering an install that happened days ago, lifting the
     * block every time it was tapped. An approval that has run out goes, with its prompt.
     */
    private suspend fun settlePushes(installed: Set<String>) {
        val pushes = pushesOf(syncStore.current())
        if (pushes.isEmpty()) return
        // Not an archived app: it is listed as installed and is not, and a push for one is the
        // family approving it to come back — used up only when it really does.
        val present = installed - repository.inventory.archivedPackages()
        pushes.filter { it.pkg in present }.forEach { closeInstallWindow(it.pkg) }
        val now = System.currentTimeMillis()
        val current = pushesOf(syncStore.current())
        val live = InstallGuard.livePushes(current, now)
        if (live.size == current.size) return
        (current - live.toSet()).forEach { InstallPromptNotifications.cancel(context, it.pkg) }
        syncStore.update {
            it.copy(
                pendingPushes = InstallGuard.livePushes(pushesOf(it), now),
                pendingInstallPackage = "",
                pendingInstallCommandId = "",
                pendingInstallLabel = "",
            )
        }
    }

    /**
     * Compares what is installed against what was, and answers for the difference.
     *
     * This is the guarantee behind "approving one app installs one app". The install block is
     * all-or-nothing, so during any window the child could tap Install on something else, queue
     * three downloads at once, or let Play flush a queue it had been sitting on — and the old
     * close-on-first-install only ever caught the first of them. Here, everything that appeared
     * unapproved is suspended on the spot and reported to the parent, and the case stays open
     * (retried on every package event and every heartbeat) until the app is really gone or the
     * parent says it may stay.
     *
     * Runs on package events, on service start and on the heartbeat, so a device that was off,
     * killed by an OEM battery saver, or simply not listening still reconciles: the check does
     * not depend on having witnessed the install.
     *
     * The publish is deliberately outside the lock: it is a network call, and the package
     * receiver that fires during it has better things to do than wait for a socket.
     */
    suspend fun reconcileInstalls() {
        withContext(Dispatchers.IO) { repository.inventory.userPackages() }?.let { settlePushes(it) }
        if (installGuardMutex.withLock { withContext(Dispatchers.IO) { reconcileLocked() } }) {
            publishSelf()
        }
    }

    /** The reconciliation itself; returns whether the parent needs to hear about it. */
    private suspend fun reconcileLocked(): Boolean {
        // Frozen in safe mode (see CrashBreaker): nothing is enforced, so nothing is judged — and,
        // just as much, nothing is absolved. Run through the not-guarding branch, every open case
        // was released and every unapproved app folded into the baseline for good.
        if (es.makensi.android.walcott.debug.CrashBreaker.active) return false
        // Nor while the rules cannot be read: the empty stand-in has no install block, and judging
        // by it would release every quarantined app and fold it into the baseline for good.
        if (settingsStore.current().fallback) return false
        // Null, not empty: a device with no user apps at all is a normal state to record as the
        // baseline. Only a PackageManager that could not answer is a reason to judge nothing.
        val installed = repository.inventory.userPackages() ?: return false
        if (!syncStore.current().archivedBaselineSeeded) {
            val archived = repository.inventory.archivedPackages()
            syncStore.update {
                it.copy(
                    knownPackages = InstallGuard.seedArchived(it.knownPackages, archived, it.unauthorizedApps.map { e -> e.pkg }.toSet()),
                    archivedBaselineSeeded = true,
                )
            }
        }
        val s = syncStore.current()
        val now = System.currentTimeMillis()
        // A maintenance window is NOT a blanket one: nobody is standing at the phone installing
        // things, so nothing in it is forgiven. Updates are invisible here anyway — they do not
        // change the set of installed packages — and a package that IS new during that hour is
        // exactly what the guard exists for. Neither is a pushed install's window, which forgives
        // its one target and nothing else (see [InstallGuard.blanketOpen] for what this used to
        // get wrong, and what it cost).
        val pushes = pushesOf(s)
        val blanketWindow = InstallGuard.blanketOpen(
            s.installExemptionUntilMs, now, s.installWindowBlanket, s.installWindowMaintenance,
            pushWindowOpen = InstallGuard.windowDeadline(pushes, now) > 0,
        )
        // Device Owner is part of the question, not just of the answer: the install block is a
        // user restriction only a Device Owner can set, so anywhere else there is no block to
        // violate and every install is legitimate. Without this, the same policy read on a
        // PARENT's phone — which holds the same settings — would quarantine the parent's own
        // apps, and an accessibility-only child would be punished for a block it never had.
        val installsBlocked = enforcer.isDeviceOwner() &&
            DeviceRestrictions.KEY_INSTALLS in settingsStore.current().deviceRestrictions

        // Seed on first sight, and keep the baseline current whenever there is nothing to judge:
        // neither can be allowed to INDICT what it finds. Closing cases is a different matter —
        // a pass that judges nobody still has to let people go (see InstallGuard.retained), or a
        // withdrawn rule and a finished case both go on suspending apps with nothing left to
        // clear them.
        if (!s.installBaselineSeeded || !InstallGuard.guarding(installsBlocked, blanketWindow)) {
            val keep = InstallGuard.retained(s.unauthorizedApps, installed, installsBlocked)
            val freed = s.unauthorizedApps.filterNot { entry -> keep.any { it.pkg == entry.pkg } }
            // A write only when there is something to write. This pass runs on every heartbeat
            // for the life of the device, and on the ordinary phone — nothing installed, nothing
            // uninstalled, nothing quarantined — it had nothing to say and said it anyway, in a
            // rewrite of the whole sync blob (trails, ledgers and all) every half hour.
            if (!s.installBaselineSeeded || s.knownPackages != installed || freed.isNotEmpty()) {
                syncStore.update {
                    it.copy(
                        knownPackages = installed,
                        installBaselineSeeded = true,
                        unauthorizedApps = keep,
                        childVersion = if (freed.isEmpty()) it.childVersion else it.childVersion + 1,
                    )
                }
            }
            if (freed.isEmpty()) return false
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "quarantine released: ${freed.joinToString { it.pkg }}")
            // Only the ones still here can be un-suspended; the rest are gone, which is why
            // their case closed in the first place.
            runCatching { enforcer.release(freed.map { it.pkg }.filter { it in installed }) }
            return true
        }

        val approved = InstallGuard.approved(pushes, s.lastWindowPackage, s.lastWindowClosedAtMs, now)
        val fresh = InstallGuard
            .fresh(installed, s.knownPackages, approved, s.unauthorizedApps.map { it.pkg }.toSet())
            .map {
                val installer = repository.inventory.installerOf(it).orEmpty()
                UnauthorizedApp(
                    pkg = it,
                    label = repository.inventory.label(it) ?: it,
                    atMs = now,
                    installer = installer,
                    systemComponent = InstallGuard.isSystemComponent(installer, repository.inventory.hasLauncher(it)),
                )
            }
        val dropped = InstallGuard.overflow(s.unauthorizedApps, fresh, installed).map { it.pkg }.toSet()
        if (dropped.isNotEmpty()) {
            es.makensi.android.walcott.debug.DebugLog.w(
                TAG, "quarantine at capacity: ${dropped.joinToString()} waiting for a slot",
            )
        }
        val open = InstallGuard.nextQuarantine(s.unauthorizedApps, fresh, installed)
        if (open.isEmpty() && s.unauthorizedApps.isEmpty()) {
            // Same again: the quiet pass is the common one, and it is not worth a disk write.
            if (s.knownPackages != installed) syncStore.update { it.copy(knownPackages = installed) }
            return false
        }
        if (fresh.isNotEmpty()) {
            es.makensi.android.walcott.debug.DebugLog.w(
                TAG, "unauthorized install(s): ${fresh.joinToString { it.pkg }} — quarantining",
            )
        }

        // Held, in the watched mode, rather than removed on sight (see InstallGuard.HOLD_MS): the
        // child installed it from Play in plain sight, and the parent's "let it stay" used to
        // arrive to an app that was already gone. Held cases still suspend; only the removal
        // waits for the answer, or for the hold to run out. A full ledger gives up its oldest
        // held case, so the apps the cap is holding out are not left usable for days.
        val guarded = es.makensi.android.walcott.enforcement.AppUpdates.modeOf(settingsStore.current().installMode) ==
            es.makensi.android.walcott.enforcement.AppUpdates.MODE_GUARDED
        val held = InstallGuard.heldUnder(open, fresh.map { it.pkg }.toSet(), guarded, now)
        // Room already on its way out — cases being removed — is room: without counting it, each
        // pass gave up another held case for the same app still waiting.
        val leaving = held.count { InstallGuard.dueForRemoval(it, now) }
        val judged = InstallGuard.makeRoom(
            held,
            waiting = if (guarded) (dropped.size - leaving).coerceAtLeast(0) else 0,
            nowMs = now,
        )

        // Suspend before removing: it takes effect immediately, it survives a refused or
        // interrupted uninstall, and it is the part that can be taken back if the parent
        // decides the app may stay.
        val suspended = enforcer.quarantine(judged.map { it.pkg })
        val updated = judged.map { entry ->
            if (!InstallGuard.dueForRemoval(entry, now)) return@map entry.copy(suspended = entry.pkg in suspended)
            runCatching { silentUninstall(entry.pkg) }
            val attempts = entry.removalAttempts + 1
            if (attempts == InstallGuard.STUCK_REMOVAL_ATTEMPTS) {
                es.makensi.android.walcott.debug.DebugLog.w(TAG, "${entry.pkg} survived $attempts removal attempts")
            }
            entry.copy(suspended = entry.pkg in suspended, removalAttempts = attempts)
        }
        val resolved = s.unauthorizedApps.filter { it.pkg !in installed }
        if (resolved.isNotEmpty()) {
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "quarantine cleared: ${resolved.joinToString { it.pkg }}")
        }
        // The overflow is deliberately NOT folded into the baseline: an app the cap could not
        // hold is still unapproved, still usable, and would otherwise become "an app that was
        // always here" — invisible to every pass that follows. Held out, it is caught the moment
        // a slot frees (see InstallGuard.overflow).
        syncStore.update { it.copy(knownPackages = installed - dropped, unauthorizedApps = updated) }

        // Only tell the parent when the answer changed. A retry that failed the same way it
        // failed fifteen minutes ago is not news, and a snapshot per heartbeat for the lifetime
        // of a stuck case would be the loudest thing on the channel.
        val changed = fresh.isNotEmpty() || resolved.isNotEmpty() ||
            updated.any { entry ->
                s.unauthorizedApps.any {
                    it.pkg == entry.pkg && (it.suspended != entry.suspended || it.holdUntilMs != entry.holdUntilMs)
                }
            }
        if (changed) syncStore.update { it.copy(childVersion = it.childVersion + 1) }
        return changed
    }

    /**
     * Remote fix: remove an app now (the parent's "remove" answer). Works on any user app, not
     * only a quarantined one — "get that off their phone" is the same request either way.
     */
    suspend fun removeAppNow(pkg: String): Boolean = installGuardMutex.withLock {
        withContext(Dispatchers.IO) { removeAppLocked(pkg) }
    }

    private suspend fun removeAppLocked(pkg: String): Boolean {
        val installed = repository.inventory.userPackages() ?: return false
        if (pkg.isBlank() || pkg !in installed) return false
        // Suspended first so the app is unusable from this instant, whatever the uninstall does.
        val suspended = runCatching { enforcer.quarantine(listOf(pkg)) }.getOrDefault(emptySet())
        runCatching { silentUninstall(pkg) }
        // Tracked from here on even if it was never quarantined, so a removal the OS refuses is
        // retried on the next pass and visible, instead of a button that silently did nothing.
        val entry = syncStore.current().unauthorizedApps.firstOrNull { it.pkg == pkg }
        syncStore.update {
            it.copy(
                unauthorizedApps = InstallGuard.nextQuarantine(
                    it.unauthorizedApps.filterNot { open -> open.pkg == pkg },
                    listOf(
                        UnauthorizedApp(
                            pkg = pkg,
                            label = entry?.label ?: repository.inventory.label(pkg) ?: pkg,
                            atMs = entry?.atMs ?: System.currentTimeMillis(),
                            suspended = pkg in suspended,
                            removalAttempts = (entry?.removalAttempts ?: 0) + 1,
                            installer = entry?.installer.orEmpty()
                                .ifBlank { repository.inventory.installerOf(pkg).orEmpty() },
                        ),
                    ),
                    installed,
                ),
                childVersion = it.childVersion + 1,
            )
        }
        return true
    }

    /** Remote fix: let a quarantined app stay (the parent's "allow" answer). */
    suspend fun allowAppNow(pkg: String): Boolean = installGuardMutex.withLock {
        val s = syncStore.current()
        if (s.unauthorizedApps.none { it.pkg == pkg }) return@withLock false
        syncStore.update {
            it.copy(
                unauthorizedApps = it.unauthorizedApps.filterNot { entry -> entry.pkg == pkg },
                // Into the baseline, or the next reconciliation would quarantine it all over again.
                knownPackages = it.knownPackages + pkg,
                childVersion = it.childVersion + 1,
            )
        }
        runCatching { enforcer.release(listOf(pkg)) }
        true
    }

    suspend fun requestExtraTime(categoryId: String, minutes: Int, reason: String, targetLabel: String = "") {
        syncStore.update { s ->
            s.copy(
                childVersion = s.childVersion + 1,
                pendingRequests = s.pendingRequests + ExtraTimeRequest(
                    requestId = UUID.randomUUID().toString(),
                    categoryId = categoryId,
                    minutes = minutes,
                    reason = reason,
                    createdAtEpochMs = System.currentTimeMillis(),
                    targetLabel = targetLabel,
                ),
            )
        }
        publishSelf()
    }

    /**
     * Retires the child's own requests that nobody answered in time (see
     * [SyncEngine.REQUEST_TTL_MS]). Called from the heartbeat, so it happens on a phone whose
     * owner never opens the app.
     *
     * The point is not tidiness: the home refuses to send a second request for something that
     * already has one pending, so an unanswered one left that button dead for good.
     */
    suspend fun expireStaleRequests() {
        val s = syncStore.current()
        val now = System.currentTimeMillis()
        // Yesterday's answer, over minutes that expired with yesterday (see
        // [SyncEngine.noticeExpired]). Dropped here rather than only hidden on the screen, so it
        // stops travelling in the state at all — including to a child who never opens the app.
        if (s.lastNotice?.let { SyncEngine.noticeExpired(it.atMs, now) } == true) {
            syncStore.update { it.copy(lastNotice = null) }
        }
        val deadRequests = s.pendingRequests.filter { SyncEngine.requestExpired(it.createdAtEpochMs, now) }
        val deadAsks = s.pendingAsks.filter { SyncEngine.requestExpired(it.createdAtEpochMs, now) }
        unrecordedAsks.value.filter { SyncEngine.requestExpired(it.createdAtEpochMs, now) }.takeIf { it.isNotEmpty() }?.let { gone ->
            unrecordedAsks.value = unrecordedAsks.value - gone.toSet()
            unrecordedReceipts.value = unrecordedReceipts.value - gone.map { it.requestId }.toSet()
        }
        if (deadRequests.isEmpty() && deadAsks.isEmpty()) return
        val newest = deadRequests.maxByOrNull { it.createdAtEpochMs }
        // A call for help that ran out is not the same sentence as a request nobody answered: it
        // is the one ask whose whole point was that somebody would come. The screen it belongs on
        // says so in its own words and offers the button again (see AssistedStatusScreen).
        val helpRanOut = deadAsks.any { it.kind == ChildRequest.KIND_HELP }
        val expiredNotice = NoticeEntry(
            kind = if (helpRanOut) NOTICE_HELP_EXPIRED else NOTICE_EXPIRED,
            approved = false,
            text = newest?.targetLabel ?: deadAsks.maxByOrNull { it.createdAtEpochMs }?.text.orEmpty(),
            atMs = now,
        )
        syncStore.update { state ->
            state.copy(
                pendingRequests = state.pendingRequests - deadRequests.toSet(),
                pendingAsks = state.pendingAsks - deadAsks.toSet(),
                askReceipts = state.askReceipts - deadAsks.map { it.requestId }.toSet(),
                // Never over an answer the child hasn't read yet: an approval from a minute ago
                // matters more than a request that ran out, and this is the only copy of it.
                lastNotice = state.lastNotice ?: expiredNotice,
                childVersion = state.childVersion + 1,
            )
        }
        es.makensi.android.walcott.debug.DebugLog.i(
            TAG, "retired ${deadRequests.size + deadAsks.size} unanswered request(s)",
        )
        runCatching { publishSelf() }
    }

    // --- Parent actions ---

    suspend fun resolveRequest(requestId: String, approved: Boolean, grantedMinutes: Int) {
        // Feed context: which child asked (the request may be a time request or a generic ask).
        val owner = syncStore.current().children.firstOrNull { c ->
            c.requests.any { it.requestId == requestId } || c.asks.any { it.requestId == requestId }
        }
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                resolutions = s.resolutions.filterNot { it.requestId == requestId } + Resolution(
                    requestId = requestId,
                    approved = approved,
                    grantedMinutes = grantedMinutes,
                    resolvedAtEpochMs = System.currentTimeMillis(),
                ),
            ).let { next ->
                if (owner == null) {
                    next
                } else {
                    next.plusEvent(
                        event(
                            if (approved) ParentEvent.TYPE_REQUEST_APPROVED else ParentEvent.TYPE_REQUEST_DENIED,
                            owner,
                            count = grantedMinutes,
                        ),
                    )
                }
            }
        }
        // The card and the notification are two views of one question: answering either must
        // retire both. Without this, a parent who answered in the app kept a live Approve button
        // in their own shade — harmless to tap (the resolution is idempotent) but an invitation
        // to wonder whether the first answer took.
        SyncNotifications.cancelRequest(context, requestId)
        publishSelf()
    }

    /**
     * Answers a request straight from its notification, without opening the app.
     *
     * Approving grants exactly what was asked for: the shade has room for two buttons and no
     * picker, and "some other amount" is a considered answer that belongs on the card
     * ([es.makensi.android.walcott.ui.parent.ExtraTimeRequestCard]). This is for the answer a parent already
     * knows, which is most of them.
     *
     * Returns false when there is nothing to answer — the request was resolved in the app, or
     * belongs to another family. The receiver offers the id to every family this phone holds and
     * lets the one that owns it act, so a stale notification (or a second tap on the same one)
     * quietly does nothing instead of granting twice.
     */
    /**
     * What became of [requestId] in THIS family, for a notification tap that finds no card to
     * answer. The decision itself is [SyncEngine.requestState]; this only reads the store.
     */
    suspend fun requestState(requestId: String): SyncEngine.RequestState {
        val state = syncStore.current()
        val createdAt = buildMap {
            state.children.forEach { child ->
                child.requests.forEach { put(it.requestId, it.createdAtEpochMs) }
                child.asks.forEach { put(it.requestId, it.createdAtEpochMs) }
            }
        }
        return SyncEngine.requestState(
            requestId = requestId,
            resolvedIds = state.resolutions.mapTo(mutableSetOf()) { it.requestId },
            createdAtByRequestId = createdAt,
            nowMs = System.currentTimeMillis(),
        )
    }

    suspend fun resolveFromNotification(requestId: String, approved: Boolean): Boolean {
        val s = syncStore.current()
        if (s.resolutions.any { it.requestId == requestId }) return false
        val timeRequest = s.children.flatMap { it.requests }.firstOrNull { it.requestId == requestId }
        if (timeRequest != null) {
            resolveRequest(requestId, approved, if (approved) timeRequest.minutes else 0)
            return true
        }
        val ask = s.children.flatMap { it.asks }.firstOrNull { it.requestId == requestId } ?: return false
        // An approved install ask is more than a resolution: it also pushes the single-app
        // install window. Same call the card makes, so the two paths can't drift.
        if (approved && ask.kind == ChildRequest.KIND_INSTALL && ask.pkg.isNotBlank()) {
            approveInstallAsk(requestId)
        } else {
            resolveRequest(requestId, approved, 0)
        }
        return true
    }

    /** Parent: hide a delivered-but-unfinished op from the home (see SyncState.dismissedOpIds). */
    suspend fun dismissPendingOp(id: String) {
        syncStore.update { it.copy(dismissedOpIds = (it.dismissedOpIds + id).takeLast(50)) }
    }

    /**
     * Approves a child's install request ([ChildRequest.KIND_INSTALL]): resolves the ask and
     * pushes the tight single-app install to the device that asked — installs of anything else
     * stay blocked throughout. The app arrives with no limit, like any other new app; setting
     * one is a separate, deliberate act.
     */
    suspend fun approveInstallAsk(requestId: String) {
        val owner = syncStore.current().children.firstOrNull { c -> c.asks.any { it.requestId == requestId } }
        val ask = owner?.asks?.firstOrNull { it.requestId == requestId }
        if (owner == null || ask == null || ask.pkg.isBlank()) return
        resolveRequest(requestId, approved = true, grantedMinutes = 0)
        // The label travels with it: the app isn't installed on the child yet, so its own
        // package manager has nothing to show but the package name.
        sendCommand(owner.deviceId, RemoteAction.INSTALL_APP, arg = ask.pkg, label = ask.text)
    }

    /** Parent asks a child device to report its current location on its next check-in. */
    suspend fun requestLocation(targetDeviceId: String) {
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                locationRequests = SyncEngine.withLocationRequest(
                    s.locationRequests, targetDeviceId, System.currentTimeMillis(),
                ),
            )
        }
        publishSelf()
    }

    /**
     * Parent: make this device catch up NOW — re-adopt the current rules, and check for a new
     * app build without waiting for its own timer.
     *
     * Worth being precise about what this does and does not buy, because most of it is already
     * fast and offering a button that changes nothing would be theatre:
     *
     *  - **Rules are pushed, not polled**, and a child that missed a publish HEALS BY ITSELF.
     *    They reach a live socket in about a second; a phone that was off replays from the
     *    `since=` cursor when its socket returns, and any later re-emit is adopted as well —
     *    [SyncEngine.adoptsPolicy] compares the snapshot's version against what this child has
     *    applied, so a device sitting on version 49 takes the next re-emit of 50 like any other.
     *    Nothing here rescues a stale child, because nothing needs to. What the version bump
     *    buys is RE-ASSERTION: without it, sending the rules to a child already on this version
     *    is a genuine no-op, so "make sure this phone is running exactly what I am looking at"
     *    would have no way to be answered. It pairs with the [RemoteAction.REAPPLY_POLICY]
     *    below, which re-applies the copy the child already has.
     *  - **The app update check is the child's own timer** (~30 min via the heartbeat, 12 h via
     *    WorkManager), so this saves at most half an hour of waiting. It does something the
     *    timer cannot, though: [RemoteAction.UPDATE_NOW] forces past the family's Wi-Fi-only
     *    setting and past the canary gate that holds children at the parent's own build.
     *
     * One store write and one message for both, rather than two of each.
     */
    suspend fun forceCatchUp(targetDeviceId: String) {
        val now = System.currentTimeMillis()
        syncStore.update { s ->
            val withReapply = SyncEngine.withCommand(
                s.commands,
                RemoteCommand(UUID.randomUUID().toString(), targetDeviceId, RemoteAction.REAPPLY_POLICY, now),
                now,
            )
            s.copy(
                parentVersion = s.parentVersion + 1,
                commands = SyncEngine.withCommand(
                    withReapply,
                    RemoteCommand(UUID.randomUUID().toString(), targetDeviceId, RemoteAction.UPDATE_NOW, now),
                    now,
                ),
            )
        }
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "asking $targetDeviceId to catch up on rules and build")
        publishSelf()
    }

    /** Parent: rings [deviceId] out loud for [seconds] (see [RemoteAction.RING_NOW]). */
    suspend fun ringChildDevice(deviceId: String, seconds: Int = RemoteAction.RING_DEFAULT_SECONDS) =
        sendCommand(deviceId, RemoteAction.RING_NOW, arg = seconds.toString())

    /**
     * Parent: stop a ring that is running (see [RemoteAction.RING_STOP]).
     *
     * Its own command rather than a shorter ring, and offered from the parent's home rather than
     * from a member's page: the parent who started the noise is holding the other phone, and the
     * two minutes it can last are not two minutes to spend navigating.
     */
    suspend fun stopRingChildDevice(deviceId: String) =
        sendCommand(deviceId, RemoteAction.RING_STOP)

    /**
     * Parent: lost mode on [deviceId], with [message] for its lock screen, or off (see
     * [RemoteAction.LOST_MODE]). What was asked is remembered here so the card can say "asked,
     * not yet there" until the phone's own snapshot confirms it.
     */
    suspend fun setChildLostMode(deviceId: String, on: Boolean, message: String) {
        val line = message.trim().take(RemoteAction.LOST_MESSAGE_MAX_CHARS)
        syncStore.update { s ->
            s.copy(lostModeAsked = if (on) s.lostModeAsked + (deviceId to line) else s.lostModeAsked - deviceId)
        }
        sendCommand(
            deviceId, RemoteAction.LOST_MODE,
            arg = if (on) RemoteAction.LOST_ON else RemoteAction.LOST_OFF,
            label = if (on) line else "",
        )
    }

    /**
     * Parent queues a remote fix for a child device (see [RemoteAction]). Applied when the child
     * receives the snapshot carrying it, and acknowledged back in the child's own.
     */
    suspend fun sendCommand(targetDeviceId: String, action: String, arg: String = "", label: String = "") {
        val now = System.currentTimeMillis()
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                commands = SyncEngine.withCommand(
                    s.commands,
                    RemoteCommand(UUID.randomUUID().toString(), targetDeviceId, action, now, arg, label),
                    now,
                ),
            )
        }
        publishSelf()
    }

    /**
     * Withdraws a queued command before the child fetches it. Best-effort: a command the
     * child's transport already delivered will still run (and ack), which is the honest
     * outcome — cancellation is for commands still sitting in the queue.
     */
    suspend fun cancelCommand(commandId: String) {
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                commands = s.commands.filterNot { it.id == commandId },
            )
        }
        publishSelf()
    }

    /**
     * Parent: let [targetDeviceId] install anything for [minutes] — the quick action for setting a
     * phone up (see [RemoteAction.ALLOW_INSTALLS]). A second tap replaces a window still on its
     * way rather than queueing two.
     */
    suspend fun allowInstallsOn(targetDeviceId: String, minutes: Int) {
        val now = System.currentTimeMillis()
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                commands = SyncEngine.withCommand(
                    s.commands.filterNot { it.deviceId == targetDeviceId && it.action == RemoteAction.ALLOW_INSTALLS },
                    RemoteCommand(
                        UUID.randomUUID().toString(), targetDeviceId, RemoteAction.ALLOW_INSTALLS, now,
                        minutes.toString(),
                    ),
                    now,
                ),
            )
        }
        publishSelf()
    }

    /**
     * Parent: close whatever install window is open on [targetDeviceId], now.
     *
     * Through [RemoteAction.REAPPLY_POLICY], which every child build already obeys by closing any
     * window and putting the block back — so this works on a phone too old to have been OPENED
     * this way. And a window still queued is withdrawn first, or it would reopen what this closes
     * on its way in.
     */
    suspend fun closeInstallsOn(targetDeviceId: String) {
        val now = System.currentTimeMillis()
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                commands = SyncEngine.withCommand(
                    s.commands.filterNot { it.deviceId == targetDeviceId && it.action == RemoteAction.ALLOW_INSTALLS },
                    RemoteCommand(UUID.randomUUID().toString(), targetDeviceId, RemoteAction.REAPPLY_POLICY, now),
                    now,
                ),
            )
        }
        publishSelf()
    }

    /**
     * Parent refuses a child's emergency release: queues the refusal and records it on the feed
     * right away, so the wall shows the decision even before the child acknowledges it.
     */
    suspend fun denyPanicRequest(targetDeviceId: String, requestId: String) {
        val target = syncStore.current().children.firstOrNull { it.deviceId == targetDeviceId }
        sendCommand(targetDeviceId, RemoteAction.DENY_PANIC, arg = requestId)
        // Same tidy-up the shade's own Refuse button does. A parent who refuses from the child's
        // screen has answered the alert just as squarely, and leaving it standing invites them to
        // answer it a second time from a notification whose countdown has already stopped.
        runCatching {
            androidx.core.app.NotificationManagerCompat.from(context)
                .cancel(SyncNotifications.panicNotifId(targetDeviceId))
        }
        if (target != null) {
            syncStore.update { it.plusEvent(event(ParentEvent.TYPE_PANIC_DENIED, target, detail = requestId)) }
        }
    }

    /** Withdraws a pending "locate now" for a device. Best-effort, like [cancelCommand]. */
    suspend fun cancelLocationRequest(targetDeviceId: String) {
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                locationRequests = s.locationRequests.filterNot { it.deviceId == targetDeviceId },
            )
        }
        publishSelf()
    }

    /** Records a stretch of use with Walcott not running (see es.makensi.android.walcott.setup.Downtime) and tells the parent. */
    suspend fun recordDowntime(minutes: Int, atMs: Long) {
        syncStore.update { it.copy(downtimeMinutes = minutes, downtimeAtMs = atMs, childVersion = it.childVersion + 1) }
        runCatching { publishSelf() }
    }

    /**
     * Records the update state [next] makes of the one on record, in one store update: the
     * install receiver writes too, and a read-then-write here overwrote its "waiting for the
     * child to confirm" with the "installing" of the check that caused it.
     */
    suspend fun recordUpdateError(next: (previous: String) -> String) {
        var changed = false
        syncStore.update { s ->
            val value = next(s.updateError)
            changed = value != s.updateError
            if (changed) s.copy(updateError = value) else s
        }
        if (changed) runCatching { publishSelf() }
    }

    /** Records how the last self-update went, so the parent can see why a child is stuck. */
    suspend fun recordUpdateError(error: String) {
        if (syncStore.current().updateError == error) return
        syncStore.update { it.copy(updateError = error) }
        runCatching { publishSelf() }
    }

    /**
     * Records what the rules just did here, for the parent's activity wall (see [ChildEvent]).
     * Published promptly but throttled: a wall entry is worth a message, a burst of them is not.
     */
    suspend fun recordRuleEvents(events: List<ChildEvent>) {
        if (events.isEmpty()) return
        val now = System.currentTimeMillis()
        syncStore.update {
            it.copy(
                ruleEvents = ChildEventLog.plus(it.ruleEvents, events, now),
                childVersion = it.childVersion + 1,
            )
        }
        runCatching { publishHeartbeatIfStale(RULE_EVENT_PUBLISH_MIN_MS) }
    }

    /** Records the heartbeat self-test's result; publishes on change so the parent hears promptly. */
    /** Persists the child's self-repair nudge throttle (see [ChildHealthCheck]). */
    suspend fun recordChildFixNudges(notifiedAt: Map<String, Long>) {
        if (notifiedAt == syncStore.current().childFixNotifiedAt) return
        syncStore.update { it.copy(childFixNotifiedAt = notifiedAt) }
    }

    suspend fun recordEnforcementGap(packages: List<String>) {
        if (syncStore.current().enforcementGaps == packages) return
        syncStore.update { it.copy(enforcementGaps = packages, childVersion = it.childVersion + 1) }
        runCatching { publishSelf() }
    }

    /** Records which device-protection features the phone refused; publishes on change. */
    suspend fun recordRestrictionGaps(keys: Set<String>) {
        val sorted = keys.sorted()
        if (syncStore.current().restrictionGaps == sorted) return
        syncStore.update { it.copy(restrictionGaps = sorted, childVersion = it.childVersion + 1) }
        runCatching { publishSelf() }
    }

    /** Records the phone's other users and profiles (see OtherSpaces); publishes on change. */
    suspend fun recordOtherSpaces(spaces: List<OtherSpace>) {
        if (syncStore.current().otherSpaces == spaces) return
        syncStore.update { it.copy(otherSpaces = spaces, childVersion = it.childVersion + 1) }
        runCatching { publishSelf() }
    }

    /** The parent app's build as last published in its snapshot (0 = unknown/legacy parent). */
    suspend fun parentAppVersionCode(): Int = syncStore.current().parentAppVersionCode

    /**
     * Records a clock-skew measurement (see [ClockGuard]). Persisted only on a meaningful
     * change so per-message jitter (network delay) doesn't churn DataStore; published
     * immediately when the tampered/clean verdict flips so the parent hears promptly.
     */
    /**
     * The family [SyncState.appliedParentVersion] belongs to, or no baseline at all when it is
     * another family's (see [SyncState.appliedParentTopic]).
     */
    private fun appliedBaseline(state: SyncState, id: FamilyIdentity): Long =
        if (state.appliedParentTopic.isNotBlank() && state.appliedParentTopic != id.topic) 0L
        else state.appliedParentVersion

    private fun currentBootCount(): Int = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
    }.getOrDefault(-1)

    private fun autoTimeOn(): Boolean = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 1) != 0
    }.getOrDefault(true)

    /**
     * Child: the relay has just shown the wall clock right, so this is a moment to measure from.
     * Written only when the anchor is worth refreshing — every own echo lands here, and most of
     * them change nothing.
     */
    private suspend fun anchorClockVerified() {
        val s = syncStore.current()
        val nowWall = System.currentTimeMillis()
        val boot = currentBootCount()
        if (boot < 0) return
        val stale = !s.clockAnchorVerified || s.clockAnchorBoot != boot || s.localClockDriftMs != 0L ||
            nowWall - s.clockAnchorWallMs > CLOCK_ANCHOR_REFRESH_MS
        if (!stale) return
        val wasTampered = ClockGuard.isTampered(s.localClockDriftMs)
        syncStore.update {
            it.copy(
                clockAnchorWallMs = nowWall,
                clockAnchorElapsedMs = android.os.SystemClock.elapsedRealtime(),
                clockAnchorBoot = boot,
                clockAnchorVerified = true,
                localClockDriftMs = 0,
                clockDriftAnchorWallMs = nowWall,
                childVersion = if (wasTampered) it.childVersion + 1 else it.childVersion,
            )
        }
        if (wasTampered) {
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "clock verified against the relay; the offline drift is cleared")
            runCatching { publishSelf() }
        }
    }

    /**
     * Child, from the enforcement loop: has the wall clock been moved while nothing was
     * arriving to measure it by? See [ClockGuard.localJumpMs] for the idea and
     * [ClockGuard.jumpIsTampering] for why a jump is not always a hand on the clock.
     *
     * Two things it must never do. Clear a moved clock because the phone rebooted — a new boot
     * has a new monotonic clock, so it starts a new anchor and leaves the verdict where it was
     * until the relay settles it. And write on every tick: this runs every two seconds.
     */
    suspend fun checkLocalClock() {
        checkTimeZone()
        val s = syncStore.current()
        val nowWall = System.currentTimeMillis()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val boot = currentBootCount()
        if (boot < 0) return
        val anchor = s.clockAnchorWallMs.takeIf { it > 0 }?.let {
            ClockGuard.Anchor(it, s.clockAnchorElapsedMs, s.clockAnchorBoot, s.clockAnchorVerified)
        }
        val jump = ClockGuard.localJumpMs(anchor, nowWall, nowElapsed, boot)
        if (jump == null || anchor == null) {
            syncStore.update {
                it.copy(
                    clockAnchorWallMs = nowWall, clockAnchorElapsedMs = nowElapsed,
                    clockAnchorBoot = boot, clockAnchorVerified = false,
                )
            }
            return
        }
        val tampering = ClockGuard.jumpIsTampering(jump, anchor.verified, autoTimeOn())
        if (!tampering && ClockGuard.isTampered(jump)) {
            // Network time put an unverified clock right. The corrected clock is the better one
            // to measure from; whatever verdict stands is the relay's to settle.
            syncStore.update {
                it.copy(clockAnchorWallMs = nowWall, clockAnchorElapsedMs = nowElapsed, clockAnchorVerified = false)
            }
            return
        }
        val stored = s.localClockDriftMs
        // A standing verdict is cleared by a small jump only against the anchor that saw the
        // move: against a newer one, "nothing has moved since" says nothing about the move.
        if (!tampering && ClockGuard.isTampered(stored) && s.clockDriftAnchorWallMs != anchor.wallMs) return
        val flipped = ClockGuard.isTampered(jump) != ClockGuard.isTampered(stored)
        if (!flipped && kotlin.math.abs(jump - stored) < CLOCK_SKEW_RECORD_DELTA_MS) return
        syncStore.update {
            it.copy(localClockDriftMs = jump, clockDriftAnchorWallMs = anchor.wallMs, childVersion = it.childVersion + 1)
        }
        if (flipped) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "clock moved ${jump / 1000}s on the phone itself (tampered=${ClockGuard.isTampered(jump)})")
            runCatching { publishSelf() }
        }
    }

    /**
     * Child, from the enforcement loop: has the time zone been picked by hand? See
     * [ClockGuard.zoneShiftMs] for why the wall clock cannot see it and [ClockGuard.judgeZone] for
     * what moves the reference: only a zone the network changes, coming back to it, or the
     * parent's PIN (see clearClockVerdict) — never automatic zone merely being switched on.
     */
    private suspend fun checkTimeZone() {
        val zone = java.util.TimeZone.getDefault().id
        val s = syncStore.current()
        val verdict = ClockGuard.judgeZone(s.clockAnchorZone, s.clockLastZone, zone, autoZoneOn(), System.currentTimeMillis())
        if (verdict.anchorZone == s.clockAnchorZone && verdict.lastZone == s.clockLastZone && verdict.shiftMs == s.zoneShiftMs) return
        val flipped = ClockGuard.isTampered(verdict.shiftMs) != ClockGuard.isTampered(s.zoneShiftMs)
        syncStore.update {
            it.copy(
                clockAnchorZone = verdict.anchorZone,
                clockLastZone = verdict.lastZone,
                zoneShiftMs = verdict.shiftMs,
                childVersion = if (flipped) it.childVersion + 1 else it.childVersion,
            )
        }
        if (flipped) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "time zone now $zone, ${verdict.shiftMs / 60_000} min from the last one known right")
            runCatching { publishSelf() }
        }
    }

    private fun autoZoneOn(): Boolean = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME_ZONE, 1) != 0
    }.getOrDefault(true)

    private suspend fun recordClockSkew(skewMs: Long) {
        val previous = syncStore.current().clockSkewMs
        val verdictFlipped = ClockGuard.isTampered(skewMs) != ClockGuard.isTampered(previous)
        if (!verdictFlipped && kotlin.math.abs(skewMs - previous) < CLOCK_SKEW_RECORD_DELTA_MS) return
        syncStore.update { it.copy(clockSkewMs = skewMs, childVersion = it.childVersion + 1) }
        if (verdictFlipped) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "clock skew now ${skewMs / 1000}s (tampered=${ClockGuard.isTampered(skewMs)})")
            runCatching { publishSelf() }
        }
    }

    /**
     * Forget a device the parent no longer tracks (orphaned test devices, re-paired phones).
     * Purely local: if the device is still alive and paired it will re-appear on its next
     * publish, which is the honest behavior — removal is for devices that are actually gone.
     */
    suspend fun removeChildDevice(deviceId: String) {
        syncStore.update { s ->
            // The device's own usage ledger goes with it: on the days it was a child's only device
            // the child's ledger already holds the same figures (see UsageLedger.combined).
            val deviceLedgerKey = s.children.firstOrNull { it.deviceId == deviceId }
                ?.let { UsageLedger.deviceKeyOf(it.childId, deviceId) }
            s.copy(
                children = s.children.filterNot { it.deviceId == deviceId },
                // A phone written off cannot keep a migration open for ever.
                relayStranded = s.relayStranded - deviceId,
                lastSeen = s.lastSeen - deviceId,
                staleNotifiedLastSeen = s.staleNotifiedLastSeen - deviceId,
                enforcementNotified = s.enforcementNotified - deviceId,
                usageAccessNotified = s.usageAccessNotified - deviceId,
                mockLocationNotified = s.mockLocationNotified - deviceId,
                lowBatteryNotified = s.lowBatteryNotified - deviceId,
                networkLocationNotified = s.networkLocationNotified - deviceId,
                pinAlertedTotal = s.pinAlertedTotal - deviceId,
                selfTestNotified = s.selfTestNotified - deviceId,
                clockTamperNotified = s.clockTamperNotified - deviceId,
                setupPendingSince = s.setupPendingSince - deviceId,
                setupRemindedAt = s.setupRemindedAt - deviceId,
                diagReports = s.diagReports - deviceId,
                diagHistory = s.diagHistory - deviceId,
                // Only legacy devices ledger under their deviceId; child-keyed history stays.
                usageHistory = s.usageHistory - deviceId - setOfNotNull(deviceLedgerKey),
                usageByApp = s.usageByApp - deviceId - setOfNotNull(deviceLedgerKey),
                blockLedgers = s.blockLedgers - deviceId,
                // What else was kept about that phone. Not size so much as what it is: the
                // messages it received, and its unlock PIN in clear, have no business staying
                // on this phone once the phone itself has gone.
                notificationPages = s.notificationPages - deviceId,
                lastLockPin = s.lastLockPin - deviceId,
                panicAlerted = s.panicAlerted - deviceId,
                policyConfirmedVersion = s.policyConfirmedVersion - deviceId,
                policyConfirmedAtMs = s.policyConfirmedAtMs - deviceId,
                lostModeAsked = s.lostModeAsked - deviceId,
                lastGaspNoted = s.lastGaspNoted - deviceId,
                lowStorageNotified = s.lowStorageNotified - deviceId,
            )
        }
    }

    /**
     * The parent's "remove from this list" for a phone that belongs to nobody in the family: the row
     * goes, and so does everything still queued for that phone (see [withdrawQueued]).
     *
     * If the phone is alive after all it reappears on its next check-in, still applying the family's
     * rules, and can be freed again from its row — which is the reversible way round (see
     * [SyncEngine.withoutDevice]).
     */
    suspend fun forgetChildDevice(deviceId: String) {
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "forgetting $deviceId and withdrawing what was queued for it")
        withdrawQueued(deviceId)
        SyncNotifications.cancelForDevice(context, deviceId)
        removeChildDevice(deviceId)
    }

    /**
     * Withdraws every command and location request still queued for [deviceId], and publishes.
     *
     * Published, not merely dropped from the store: a command already on the relay is withdrawn
     * only by a newer parent snapshot that no longer carries it, and a phone that comes back reads
     * the newest one.
     */
    private suspend fun withdrawQueued(deviceId: String) {
        val before = syncStore.current()
        if (before.commands.none { it.deviceId == deviceId } && before.locationRequests.none { it.deviceId == deviceId }) {
            return
        }
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                commands = SyncEngine.withoutDevice(s.commands, deviceId),
                locationRequests = s.locationRequests.filterNot { it.deviceId == deviceId },
            )
        }
        publishSelf()
    }

    /**
     * Forget a child's earlier phone: the row goes, and with it the alerts and bookkeeping that
     * hang off its deviceId, and whatever was still queued for it (see [withdrawQueued]).
     *
     * Not a release — that is [releaseChildDevice], and it is the other half of the answer when
     * the old phone still exists and is still enforcing. This is for the phone that is gone:
     * broken, sold, stolen, or wiped — and a stolen phone with a release still on its way is the one
     * that must not receive it. The child's usage history is filed under the childId rather than the
     * deviceId (see [UsageLedger.keyOf]), so the replacement keeps it.
     */
    suspend fun retireChildDevice(deviceId: String) {
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "retiring $deviceId: this child has a newer phone")
        withdrawQueued(deviceId)
        SyncNotifications.cancelForDevice(context, deviceId)
        removeChildDevice(deviceId)
        syncStore.update { it.copy(replacementNotified = it.replacementNotified - deviceId) }
    }

    /**
     * Parent frees a supervised phone for good (see [RemoteAction.RELEASE_DEVICE]).
     *
     * Queued like any other command, so a phone that is off or out of coverage is freed when it
     * next comes back rather than never — which matters, because until it does that phone is
     * still enforcing rules nobody is managing any more. The device row is deliberately kept
     * until the child acknowledges: the parent has to be able to see that it is still pending,
     * and the acknowledgement is what removes it (see [applyChildSnapshotLocked]).
     */
    suspend fun releaseChildDevice(targetDeviceId: String) {
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "asking $targetDeviceId to release itself")
        sendCommand(targetDeviceId, RemoteAction.RELEASE_DEVICE)
        // Sent again: an alert saying the previous one ran out unconfirmed has been answered.
        SyncNotifications.cancelReleaseUnconfirmed(context, targetDeviceId)
    }

    /** The devices this family has heard from for [childId] — who a release has to be sent to. */
    suspend fun devicesOfChild(childId: String): List<String> =
        syncStore.current().children.filter { it.childId == childId }.map { it.deviceId }

    /** Parent grants an unsolicited bonus (chores, good behaviour) to a child device. */
    suspend fun giveBonus(targetDeviceId: String, categoryId: String, minutes: Int) {
        val target = syncStore.current().children.firstOrNull { it.deviceId == targetDeviceId }
        syncStore.update { s ->
            s.copy(
                parentVersion = s.parentVersion + 1,
                bonuses = s.bonuses + Bonus(
                    id = UUID.randomUUID().toString(),
                    targetDeviceId = targetDeviceId,
                    categoryId = categoryId,
                    minutes = minutes,
                    epochDay = LocalDate.now().toEpochDay(),
                ),
            ).let { next ->
                if (target == null) next else next.plusEvent(event(ParentEvent.TYPE_BONUS, target, count = minutes))
            }
        }
        publishSelf()
    }

    private var policyPushJob: kotlinx.coroutines.Job? = null

    /**
     * Set by the caller of an edit that is an ACTION rather than a setting — pausing a phone,
     * moving tonight's bedtime — and consumed by the very next [onPolicyEdited], which is the
     * one the edit itself triggers.
     *
     * The hold exists because editing rules is a sitting (see [es.makensi.android.walcott.data.PolicyPush]).
     * Pausing a phone is not: the parent has just said "put it down" and is watching to see
     * whether it worked, and ten seconds of nothing is the whole difference between a feature
     * and a bug report. A stray flag can only ever publish some other edit sooner, which costs
     * one message and breaks nothing.
     */
    @Volatile private var urgentPolicyEdit = false

    /** See [urgentPolicyEdit]: the next rule edit goes out immediately. */
    fun markUrgentPolicyEdit() {
        urgentPolicyEdit = true
    }

    /**
     * A rule was edited: mark it pending and (re)start the hold (see [es.makensi.android.walcott.data.PolicyPush]).
     *
     * The edit is already saved locally — the screens show it, and the child's copy is what lags.
     * Everything here is about WHEN it goes on the wire.
     */
    private suspend fun onPolicyEdited() {
        val now = System.currentTimeMillis()
        val current = syncStore.current()
        // The burst keeps its own start: the ceiling is measured from the oldest edit still
        // waiting, not from this one, or a parent who keeps adjusting would keep moving it.
        val startedAt = if (current.pendingPolicyPush && current.policyHoldStartedAtMs > 0) {
            current.policyHoldStartedAtMs
        } else {
            now
        }
        syncStore.update {
            it.copy(
                pendingPolicyPush = true,
                policyHoldStartedAtMs = startedAt,
                // What the reminder ladder measures a saved backup against: a file older than
                // the last edit is stale and worth nagging about.
                lastPolicyEditAtMs = now,
            )
        }
        val urgent = urgentPolicyEdit.also { urgentPolicyEdit = false }
        val hold = if (urgent) 0L else es.makensi.android.walcott.data.PolicyPush.remainingMs(startedAt, now, now)
        es.makensi.android.walcott.debug.DebugLog.i(TAG, if (urgent) "rule edit published now" else "rule edit held for ${hold / 1000}s")
        policyPushJob?.cancel()
        policyPushJob = scope.launch {
            delay(hold)
            // [publishHeldPolicy], not [flushPolicyPush]: the latter cancels this very job
            // first, and cancelling the coroutine you are running in kills it at its next
            // suspension point — which is the store read on the line after. So the timer
            // aborted before writing anything, every single time, and a parent's rule edit
            // only ever went out when they left the app (setInteractive) or relaunched it.
            // It looked exactly like a slow window; it was a window that never fired.
            runCatching { publishHeldPolicy() }
                .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "publishing the held policy failed", it) }
        }
    }

    /**
     * Stops the timer and publishes whatever is being held, now. For the callers that are not
     * the timer: the parent putting the app away (they have plainly stopped editing), and
     * start-up for a burst interrupted by a process death.
     */
    suspend fun flushPolicyPush() {
        policyPushJob?.cancel()
        policyPushJob = null
        publishHeldPolicy()
    }

    /** The publish itself, with no opinion about the timer that may or may not be running. */
    private suspend fun publishHeldPolicy() {
        val held = syncStore.current()
        if (!held.pendingPolicyPush) return
        // How long the oldest edit in this burst actually waited. The hold is invisible when it
        // works, so "it feels slow" has no evidence behind it either way without this line.
        held.policyHoldStartedAtMs.takeIf { it > 0 }?.let { startedAt ->
            val waited = (System.currentTimeMillis() - startedAt).coerceAtLeast(0)
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "publishing rule edits held for ${waited / 1000}s")
        }
        // Bump the version and clear the flag in ONE write, then publish.
        //
        // The bump is what makes the edit adoptable at all — a child refuses a policy whose
        // version hasn't moved — so once it has happened, even a publish that never leaves the
        // phone is repaired by the next re-emit. That is what makes it safe to stop calling this
        // pending, and stopping is necessary: the publish below is what records the deployed
        // policy, and it only does so once nothing is being held.
        syncStore.update {
            it.copy(
                parentVersion = it.parentVersion + 1,
                pendingPolicyPush = false,
                policyHoldStartedAtMs = 0,
            )
        }
        publishSelf()
    }

    /**
     * A parent whose stored rules cannot be read puts back the last ones it published.
     *
     * Those are what every child is running, and they live in a different file (the sync state's
     * [SyncState.deployedPolicyJson]), so a damaged policy file costs at most the edits still being
     * held when it broke. Run at start-up, before anything that edits the rules — the seeding
     * included, which until this existed was what saved an empty family over the lost one (see
     * [SettingsStore.update]). When the copy cannot be read either, the store stays as it is: the
     * edits are refused, the home says why, and the children keep what they have.
     */
    suspend fun recoverUnreadablePolicy() {
        if (identityStore.current().role != Role.PARENT) return
        if (!settingsStore.current().fallback) return
        val deployed = syncStore.current().deployedPolicyJson
        val policy = deployed.takeIf { it.isNotBlank() }
            ?.let { runCatching { json.decodeFromString(PolicySettings.serializer(), it) }.getOrNull() }
        if (policy == null) {
            es.makensi.android.walcott.debug.DebugLog.e(TAG, "the stored rules cannot be read, and there is no readable copy of the last ones sent")
            return
        }
        settingsStore.update(overUnreadable = true) { policy }
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "the stored rules could not be read; put back the last ones sent to the children")
    }

    // --- Family backup / restore (TODO #1, option (a)) ---

    /**
     * Builds the passphrase-encrypted family backup file. For a legacy family whose signing
     * key is locked in the Keystore (non-exportable), each backup carries a FRESH recovery
     * keypair plus a [RotationCert] minted by the Keystore key — nothing on the wire changes
     * until a restore actually happens. Newer families export their software key directly.
     */
    suspend fun createBackup(passphrase: CharArray): String {
        // PBKDF2 at 600k iterations takes a moment by design; keep it off the caller's thread.
        return withContext(Dispatchers.Default) { FamilyBackup.encrypt(buildBackupPayload(), passphrase) }
    }

    private suspend fun buildBackupPayload(): FamilyBackupPayload {
        val id = identityStore.current()
        check(id.role == Role.PARENT) { "only a parent device can create a family backup" }
        val (publicB64, privateB64, certB64) = if (id.parentPrivateKeyB64.isNotBlank()) {
            // Software key. Any rotation cert rides along: a child that slept through a past
            // restore still trusts the pre-rotation key and needs the hand-over proof.
            Triple(id.parentPublicKeyB64, id.parentPrivateKeyB64, id.rotationCertB64)
        } else {
            recoveryTrio(id)
        }
        val settings = settingsStore.current()
        // An empty stand-in saved as a backup would be written over the good copy in its slot.
        check(!settings.fallback) { "the rules cannot be read; not backing up an empty stand-in" }
        return FamilyBackupPayload(
            familyName = settings.familyName,
            topic = id.topic,
            ntfyServer = id.ntfyServer,
            familyKeyB64 = id.familyKeyB64,
            signingPublicKeyB64 = publicB64,
            signingPrivateKeyB64 = privateB64,
            rotationCertB64 = certB64,
            policyJson = json.encodeToString(PolicySettings.serializer(), settings),
            parentVersion = syncStore.current().parentVersion,
            createdAtMs = System.currentTimeMillis(),
            relayPlan = id.relayPlan.takeIf { it.version > 0 },
        )
    }

    /**
     * Legacy family (Keystore signing key): the recovery keypair + cert embedded in backups,
     * minted on the first backup and REUSED for every later one. If each backup minted its
     * own pair, two old files would rotate children to different keys, and restoring from
     * the second would orphan every child that had followed the first.
     */
    private suspend fun recoveryTrio(id: FamilyIdentity): Triple<String, String, String> {
        if (id.recoveryPrivateKeyB64.isNotBlank()) {
            return Triple(id.recoveryPublicKeyB64, id.recoveryPrivateKeyB64, id.recoveryCertB64)
        }
        val recovery = FamilyCrypto.generateSigningKeyPair()
        val cert = KeyRotation.create(recovery.public, ParentKeystore.privateKey())
        val trio = Triple(
            FamilyCrypto.toB64(recovery.public.encoded),
            FamilyCrypto.toB64(recovery.private.encoded),
            KeyRotation.encode(cert),
        )
        identityStore.save(
            identityStore.current().copy(
                recoveryPublicKeyB64 = trio.first,
                recoveryPrivateKeyB64 = trio.second,
                recoveryCertB64 = trio.third,
            ),
        )
        return trio
    }

    /** Call once the backup file actually reached its destination, so the card can say so. */
    suspend fun recordBackupSaved() {
        syncStore.update { it.copy(lastBackupAtMs = System.currentTimeMillis()) }
    }

    /**
     * Caches the key for the on-device copies, stretched from the parent PIN. Called whenever the
     * PIN is set or successfully entered, which is what lets the nightly write be silent: the PIN
     * itself is never stored, and an existing parent picks this up the next time they unlock
     * without being asked for anything.
     *
     * The PIN is short, so this file is far weaker than a passphrase backup and is not a
     * replacement for one — see [LocalBackupStore] for what it is and isn't for.
     */
    /**
     * Keeps a readable copy of the PIN — on a PARENT device only (see
     * [FamilyIdentity.pinPlain]). The role check is the whole security property, so it is here,
     * once, rather than at each call site: a child device runs this same code on every extra-time
     * and release dialog, and must come out of it holding nothing.
     */
    suspend fun rememberPinIfParent(pin: String) {
        val id = identityStore.current()
        if (id.effectiveMode != DeviceMode.PARENT) return
        if (id.pinPlain == pin) return
        identityStore.save(id.copy(pinPlain = pin))
    }

    /** The readable PIN, or "" when this device has never held it (see [FamilyIdentity.pinPlain]). */
    val readablePin: StateFlow<String> =
        identityStore.identity.map { it.pinPlain }.stateIn(scope, SharingStarted.Eagerly, "")

    /**
     * Turns the nightly on-device copies on, sealed under [passphrase] — a passphrase the parent
     * chose for them, at least [FamilyBackup.MIN_PASSPHRASE_CHARS] long, like the backups they
     * save elsewhere. Parent phones only.
     *
     * The copies used to be sealed with the PIN, and that was the one place this app let a
     * four-digit secret guard the family's signing key: the file sits in shared storage on
     * purpose, and ten thousand candidates against PBKDF2 is minutes on a graphics card. A
     * longer PIN does not fix that — a million candidates is still an afternoon — so the copies
     * are written under a real passphrase or not at all. Every slot is rewritten now, so the
     * PIN-sealed files this install wrote before are replaced rather than left lying next to
     * the new ones.
     */
    suspend fun enableLocalBackups(passphrase: CharArray) {
        require(passphrase.size >= FamilyBackup.MIN_PASSPHRASE_CHARS) { "passphrase too short" }
        // A fresh salt: the stored one belongs to the PIN-derived key it is replacing.
        val salt = FamilyBackup.newSaltB64()
        val key = withContext(Dispatchers.Default) { FamilyBackup.deriveKeyB64(passphrase, salt) }
        syncStore.update {
            it.copy(
                localBackupKeyB64 = key,
                localBackupSaltB64 = salt,
                localBackupKeySource = FamilyBackup.SOURCE_PASSPHRASE,
                localBackupDays = emptyMap(),
            )
        }
        writeDueLocalBackups(java.time.LocalDate.now())
    }

    /** Whether the nightly copies are on: keyed, and keyed by a passphrase rather than the PIN. */
    fun localBackupsOn(state: SyncState): Boolean =
        state.localBackupKeyB64.isNotBlank() && state.localBackupKeySource == FamilyBackup.SOURCE_PASSPHRASE

    /**
     * Rewrites whichever on-device copies are due tonight (see [BackupRotation]). No-op until the
     * PIN has been seen once, and on anything that isn't a parent. Never throws — a failed backup
     * must not take down the worker that called it.
     */
    suspend fun writeDueLocalBackups(today: java.time.LocalDate): Set<BackupRotation.Slot> {
        val s = syncStore.current()
        if (identityStore.current().role != Role.PARENT || !localBackupsOn(s)) return emptySet()
        val lastWritten = s.localBackupDays.mapNotNull { (name, day) ->
            BackupRotation.Slot.entries.firstOrNull { it.name == name }?.to(java.time.LocalDate.ofEpochDay(day))
        }.toMap()
        val due = BackupRotation.due(today, lastWritten)
        if (due.isEmpty()) return emptySet()

        val text = runCatching {
            withContext(Dispatchers.Default) {
                FamilyBackup.encryptWithDerivedKey(
                    buildBackupPayload(), s.localBackupKeyB64, s.localBackupSaltB64,
                    keySource = FamilyBackup.SOURCE_PASSPHRASE,
                )
            }
        }.getOrElse {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "local backup payload failed", it)
            syncStore.update { st -> st.copy(localBackupError = true) }
            return emptySet()
        }

        // One ciphertext for every slot due tonight: they are copies of the same state, and
        // re-sealing per slot would only burn CPU for three different nonces.
        val written = due.mapNotNull { slot ->
            LocalBackupStore.write(context, slot, text, s.localBackupUris[slot.name], familyId)
                ?.let { slot to it.toString() }
        }.toMap()
        // Deliberately does NOT touch lastBackupAtMs: that drives the reminder to set up a backup
        // that lives somewhere else, and a copy on the same phone is no answer to losing the
        // phone. Silencing that nudge here would trade one disaster for another.
        syncStore.update { st ->
            st.copy(
                localBackupDays = st.localBackupDays + written.keys.associate { it.name to today.toEpochDay() },
                localBackupUris = st.localBackupUris + written.mapKeys { it.key.name },
                localBackupError = written.size != due.size,
            )
        }
        return written.keys
    }

    /** Debug harness only: puts this parent back in the state an un-upgraded one is in. */
    suspend fun clearLocalBackupKeyForDebug() {
        syncStore.update {
            it.copy(localBackupKeyB64 = "", localBackupSaltB64 = "", localBackupKeySource = "", localBackupDays = emptyMap())
        }
    }

    /**
     * Resurrects a family from a backup on this (fresh) device: identity, keys, rules and
     * children registry come back, and the first publish re-asserts the rules — children
     * never need to be touched. False when the passphrase is wrong or the file is invalid.
     *
     * [goLive] false stops short of connecting and publishing, leaving a fully restored but
     * SILENT scope. The multi-family path needs that: it can only tell whether this file is for a
     * family the device already holds by opening it, and a device that has already announced
     * itself on that topic cannot take the announcement back (see [es.makensi.android.walcott.FamilyHub]).
     */
    suspend fun restoreBackup(
        fileJson: String,
        passphrase: CharArray,
        goLive: Boolean = true,
        takeover: Boolean = false,
        /**
         * The parent identities this device already publishes under, in its other families: a
         * snapshot of its own is not another phone managing the family (see probeLiveParent), and
         * a file for a family already here is refused by the caller as such, not as a takeover.
         */
        ownInstanceIds: Set<String> = emptySet(),
    ): RestoreResult {
        val payload = withContext(Dispatchers.Default) { FamilyBackup.decrypt(fileJson, passphrase) }
            ?: return RestoreResult.BAD_FILE
        val policy = runCatching { json.decodeFromString(PolicySettings.serializer(), payload.policyJson) }
            .getOrNull() ?: return RestoreResult.BAD_FILE
        // A crafted file must not silently point this device's transport at an arbitrary
        // scheme/host. http stays allowed: self-hosted LAN ntfy servers are legitimate.
        val server = runCatching { java.net.URI(payload.ntfyServer) }.getOrNull()
        if (server?.scheme !in setOf("http", "https") || server?.host.isNullOrBlank()) {
            return RestoreResult.BAD_FILE
        }
        // The key material must actually parse before this device stakes its identity on it.
        // Authenticated encryption rules out tampering, but not a buggy or future writer.
        val materialOk = runCatching {
            check(payload.topic.isNotBlank())
            FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(payload.familyKeyB64))
            FamilyCrypto.publicKeyFromBytes(FamilyCrypto.fromB64(payload.signingPublicKeyB64))
            FamilyCrypto.privateKeyFromBytes(FamilyCrypto.fromB64(payload.signingPrivateKeyB64))
            if (payload.rotationCertB64.isNotBlank()) checkNotNull(KeyRotation.decode(payload.rotationCertB64))
        }.isSuccess
        if (!materialOk) return RestoreResult.BAD_FILE

        // Is somebody already managing this family from another phone? Restoring on top of one
        // that is live is the mistake this check exists for: the leap below would take the
        // children off that phone for good (see noteForeignParent). Asked over plain HTTP
        // BEFORE anything is written, so declining costs nothing.
        //
        // Fail-open on purpose: a probe that cannot reach the relay answers null, and a restore
        // refused for want of a network would break the one case this feature exists for — the
        // parent's phone is gone and this is the replacement.
        val liveElsewhere = if (takeover) null else probeLiveParent(payload, ownInstanceIds)
        if (liveElsewhere != null) {
            es.makensi.android.walcott.debug.DebugLog.w(
                TAG,
                "refusing to restore: another phone is publishing this family at version $liveElsewhere",
            )
            return RestoreResult.ALREADY_MANAGED_ELSEWHERE
        }
        val identity = FamilyIdentity(
            role = Role.PARENT,
            mode = DeviceMode.PARENT,
            deviceId = "parent",
            topic = payload.topic,
            familyKeyB64 = payload.familyKeyB64,
            parentPublicKeyB64 = payload.signingPublicKeyB64,
            parentPrivateKeyB64 = payload.signingPrivateKeyB64,
            rotationCertB64 = payload.rotationCertB64,
            ntfyServer = payload.ntfyServer,
            // The backups and their tokens — the primary's included, without which a restored
            // parent could not even reach a relay that wants an account.
            relayPlan = payload.relayPlan?.sanitized(cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG) ?: RelayPlan(),
        )
        settingsStore.update(overUnreadable = true) { policy }
        // A fresh slate for everything device-local: a stale auto-backup pointer would
        // clobber a previous family's file with this one's data, and ghost children or
        // reminder bookkeeping from a pre-restore life would mislead. Only the version
        // counter carries over, leaping far ABOVE the backup's: children gate rules on
        // version monotonicity (SyncEngine.adoptsPolicy) and the lost phone may have
        // published edits after this backup was taken — a same-key restore carries no
        // rotation to rebase their counter, so the leap must dwarf any realistic edit count.
        // On a takeover, the counter must clear the phone that is live NOW rather than the one
        // the file was written on, or the children would go on following the other phone.
        val seenLive = if (takeover) probeLiveParent(payload, ownInstanceIds) ?: 0L else 0L
        syncStore.update {
            SyncState(
                parentVersion = maxOf(
                    maxOf(it.parentVersion, payload.parentVersion),
                    seenLive,
                ) + SyncEngine.RESTORE_VERSION_LEAP,
                parentSetupAtMs = System.currentTimeMillis(),
            )
        }
        identityStore.save(identity)
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "family restored from backup (created ${payload.createdAtMs})")
        if (goLive) goLiveAfterRestore()
        return RestoreResult.OK
    }

    /**
     * The highest version another phone is publishing this family's rules at right now, or null
     * for "nobody, or we could not find out".
     *
     * Reads the topic's recent backlog over plain HTTP rather than opening the socket, because
     * this runs before this device has an identity to connect with. Only a snapshot that
     * VERIFIES against the backup's signing key counts: the topic is public, and anything else
     * on it is noise or somebody else's mischief, neither of which is a reason to refuse a
     * parent their own family back.
     */
    private suspend fun probeLiveParent(
        payload: FamilyBackupPayload,
        ownInstanceIds: Set<String> = emptySet(),
    ): Long? = withContext(Dispatchers.IO) {
        val familyKey = runCatching {
            FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(payload.familyKeyB64))
        }.getOrNull() ?: return@withContext null
        val parentPublic = runCatching {
            FamilyCrypto.publicKeyFromBytes(FamilyCrypto.fromB64(payload.signingPublicKeyB64))
        }.getOrNull() ?: return@withContext null
        val url = "${payload.ntfyServer.trimEnd('/')}/${payload.topic}/json?poll=1&since=${PROBE_WINDOW}"
        // The relay's credentials, when it wants them: without them a protected relay answers 401,
        // which read as "nobody there" let a restore go ahead over a parent that is alive.
        val token = payload.relayPlan?.tokenFor(payload.ntfyServer).orEmpty()
        val client = es.makensi.android.walcott.net.Http.client.newBuilder()
            .callTimeout(PROBE_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val messages = runCatching {
            client.newCall(RelayBacklog.request(url, token)).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                RelayBacklog.parse(resp.peekBody(PROBE_MAX_BYTES).string())
            }
        }.getOrNull() ?: return@withContext null
        var highest: Long? = null
        var newestAtSec = 0L
        for (message in messages) {
            // A large family's rules travel as a file (see RelayBacklog.resolved), and a probe that
            // could not read them would see no live parent at all — and restore over it.
            val body = RelayBacklog.resolved(message, payload.ntfyServer, client, token)?.body ?: continue
            val decoded = SyncProtocol.decode(body, familyKey, parentPublic) as? IncomingMessage.FromParent
                ?: continue
            if (decoded.snapshot.parentInstanceId.isNotBlank() && decoded.snapshot.parentInstanceId in ownInstanceIds) continue
            // Any verified parent snapshot counts, the original phone's included. Only counting a
            // phone that had already leapt skipped the commonest case of all — the parent phone
            // that is alive and well, restored over by somebody meaning to add a second phone —
            // and the result is a question, not a refusal: a phone that is truly lost is one tap
            // away, with the time it was last heard from to judge by.
            if (highest == null || decoded.snapshot.version > highest!!) highest = decoded.snapshot.version
            newestAtSec = maxOf(newestAtSec, message.timeSec)
        }
        lastLiveParentHeardAtMs = newestAtSec * 1000
        highest
    }

    /**
     * Announces a scope restored with `goLive = false`: connects and publishes.
     *
     * Separate because the first publish is irreversible. It re-asserts the rules on the family's
     * topic at a version a million ahead of the backup's, which is exactly what makes a restore
     * work — and exactly what must not happen on a topic this device is already the parent of
     * under another scope, since the children would follow the doomed scope's counter and stop
     * listening to the real one for ever.
     */
    suspend fun goLiveAfterRestore() {
        val identity = identityStore.current()
        connect(identity)
        publishSelf()
    }

    /** Publish this child's snapshot now (used by the periodic location sampler). */
    suspend fun publishLocationUpdate() = publishSelf()

    /** Slack on the wall-clock sanity bound for a live session, for a slow start or a paused CPU. */
    private val LIVE_SANITY_SLACK_MS = 10 * 60 * 1000L

    /** A low-battery last word is repeated no sooner than this (see [recordLastGasp]). */
    private val LAST_GASP_REPEAT_MS = 6 * 60 * 60 * 1000L

    /** How old a cached fix may be to stand in for a fresh one in a last word. */
    private val LAST_GASP_CACHE_MS = 60 * 1000L

    // --- Close tracking (see LiveTracking) ---

    /**
     * The monotonic deadline of a running close-tracking session, or 0 when none is running.
     * [es.makensi.android.walcott.enforcement.EnforcementService] follows this and holds the wakelock for it.
     */
    val liveTrackingUntilElapsed: StateFlow<Long> =
        syncStore.state.map { liveDeadlineOf(it) }.stateIn(scope, SharingStarted.Eagerly, 0L)

    /**
     * The stored deadline, or 0 when it cannot be believed.
     *
     * Monotonic time restarts from zero at every boot, so a deadline stored before a restart
     * would read as a session with hours left on it. [es.makensi.android.walcott.enforcement.BootReceiver]
     * clears the pair on BOOT_COMPLETED; this is the backstop for the boot that never announced
     * itself, and it fails safe — every ambiguous case is read as "no session", because the
     * mode that must never be left running by accident is this one.
     */
    private fun liveDeadlineOf(state: SyncState): Long {
        if (state.liveUntilElapsedMs <= 0L || state.liveStartedAtMs <= 0L) return 0L
        val age = System.currentTimeMillis() - state.liveStartedAtMs
        val longestPossible = LiveTracking.MAX_MINUTES * 60_000L + LIVE_SANITY_SLACK_MS
        if (age < 0L || age > longestPossible) return 0L
        return state.liveUntilElapsedMs
    }

    // --- Lost mode (see RemoteAction.LOST_MODE) ---

    /** Whether this phone is in lost mode; the enforcement service follows it for its status line. */
    val lostMode: StateFlow<Boolean> =
        syncStore.state.map { it.lostMode }.stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * Child: lost mode on. Locks the screen at once, writes [message] on the lock screen for
     * whoever finds the phone, and starts close tracking with NO battery floor: the floor exists
     * so a session does not kill a phone its family will see again tonight, and a lost phone is
     * the one case where the last fix is worth the last percent (see the service's session loop).
     *
     * Persisted before anything else, so a reboot — the first thing a finder tries — lands the
     * phone straight back here (see [resumeLostModeAfterBoot]). The tracking session publishes.
     */
    suspend fun enableLostMode(message: String) {
        val line = message.trim().take(RemoteAction.LOST_MESSAGE_MAX_CHARS)
        val now = System.currentTimeMillis()
        syncStore.update {
            it.copy(
                lostMode = true,
                lostModeMessage = line,
                lostModeSinceMs = if (it.lostMode && it.lostModeSinceMs > 0) it.lostModeSinceMs else now,
            )
        }
        es.makensi.android.walcott.enforcement.LostMode.apply(context, on = true, message = line)
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "lost mode ON")
        startLiveTracking(LiveTracking.MAX_MINUTES)
    }

    /** Child: lost mode off — the line comes off the lock screen and the tracking stops. Publishes. */
    suspend fun disableLostMode() {
        val wasLost = syncStore.current().lostMode
        syncStore.update { it.copy(lostMode = false, lostModeMessage = "", lostModeSinceMs = 0L) }
        es.makensi.android.walcott.enforcement.LostMode.apply(context, on = false, message = "")
        if (wasLost) es.makensi.android.walcott.debug.DebugLog.w(TAG, "lost mode OFF")
        // Ending the session publishes; with no session to end, say it here instead.
        val running = LiveTracking.isRunning(
            liveDeadlineOf(syncStore.current()),
            android.os.SystemClock.elapsedRealtime(),
        )
        if (running) endLiveTracking(stoppedForBattery = false) else publishSelf()
    }

    /**
     * Child, after a boot: a phone in lost mode goes straight back to reporting where it is. The
     * line on the lock screen survives a reboot on its own (the platform keeps it); the tracking
     * session does not (see [liveDeadlineOf]), and this is what starts it again.
     */
    suspend fun resumeLostModeAfterBoot() {
        val s = syncStore.current()
        if (!s.lostMode) return
        es.makensi.android.walcott.enforcement.LostMode.apply(context, on = true, message = s.lostModeMessage)
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "lost mode resumed after a restart")
        startLiveTracking(LiveTracking.MAX_MINUTES)
    }

    // --- The last word (see LastGasp) ---

    /**
     * Child: the phone is about to go quiet — record why, with the best position it can offer, and
     * say so at once. [freshFix] asks for a new fix (there is time when the battery is merely
     * low); without it the newest recorded position is sent (there is no time on the way to a
     * shutdown). Either way, only for a member whose location the family tracks: a dying phone
     * is no reason to start locating somebody who is not located.
     *
     * A low battery is said once per discharge: the system repeats its broadcast on every
     * level change below the mark, and every repeat would otherwise cost a fix and a publish.
     */
    suspend fun recordLastGasp(kind: String, freshFix: Boolean) {
        val id = identityStore.current()
        if (!id.enforcesLocally) return
        val now = System.currentTimeMillis()
        val previous = syncStore.current().lastGasp
        if (kind == LastGasp.KIND_BATTERY && previous?.kind == LastGasp.KIND_BATTERY &&
            now - previous.atMs < LAST_GASP_REPEAT_MS
        ) {
            return
        }
        val tracked = settingsStore.current().resolveForChild(id.childId).trackingIntervalMinutes > 0
        val fix: LocationPoint? = when {
            !tracked -> null
            freshFix -> runCatching { LocationSampler(context).currentFix(maxCacheAgeMs = LAST_GASP_CACHE_MS) }
                .getOrNull()
                ?.also { repository.recordLocation(it) }
                ?: repository.latestLocation().firstOrNull()
            else -> repository.latestLocation().firstOrNull()
        }
        val gasp = LastGasp(kind = kind, atMs = now, fix = fix, batteryPercent = batteryLevelNow())
        syncStore.update { it.copy(lastGasp = gasp) }
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "last word: $kind at ${gasp.batteryPercent}%, fix=${fix != null}")
        publishSelfOrThrow()
    }

    /**
     * Child: the phone is back to normal — charged past the low mark, or booted — so the last
     * word no longer applies. [kind] limits it to one kind (a charge does not undo a shutdown
     * that is about to happen); null forgets whatever is there.
     */
    suspend fun clearLastGasp(kind: String?) {
        val current = syncStore.current().lastGasp ?: return
        if (kind != null && current.kind != kind) return
        syncStore.update { it.copy(lastGasp = null) }
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "last word withdrawn: the phone is back")
        // Said at once, like the word itself was: the parent's screens read "its battery ran
        // out" off the last snapshot they have until one arrives without it.
        publishSelf()
    }

    /** Child: begin (or extend) a close-tracking session of [minutes]; 0 ends one. */
    suspend fun startLiveTracking(minutes: Int) {
        val clamped = LiveTracking.clampMinutes(minutes)
        if (clamped <= 0) {
            endLiveTracking(stoppedForBattery = false)
            return
        }
        val now = System.currentTimeMillis()
        val level = batteryPercent()
        val extending = LiveTracking.isRunning(
            liveDeadlineOf(syncStore.current()),
            android.os.SystemClock.elapsedRealtime(),
        )
        syncStore.update {
            it.copy(
                liveUntilElapsedMs = android.os.SystemClock.elapsedRealtime() + clamped * 60_000L,
                liveStartedAtMs = now,
                // The cost window opens with the FIRST session and survives every extension of
                // it (see SyncState.liveBatteryStartMs): what a parent wants priced is the whole
                // time they followed the phone, not the last piece they added.
                liveBatteryStartPct = if (extending && it.liveBatteryStartPct >= 0) it.liveBatteryStartPct else level,
                liveBatteryStartMs = if (extending && it.liveBatteryStartMs > 0) it.liveBatteryStartMs else now,
                // And the ordinary-use window closes here without being counted: the minutes on
                // either side of a session belong to neither measurement (see BatteryDrain).
                batteryMarkMs = now,
                batteryMarkPct = level,
                batteryMarkCountable = false,
            )
        }
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "close tracking asked for: $clamped min")
        publishSelf()
    }

    /**
     * Child: end the running session. Called from the session's own `finally`, so it covers the
     * deadline passing, the battery floor, and the parent stopping it early alike.
     *
     * [onlyIfDeadline] is the session the caller believes it is ending; 0 clears whatever is
     * there. The service's session loop passes its own deadline, and it has to: a parent
     * EXTENDING a session writes a new deadline, which cancels the loop watching the old one,
     * whose `finally` would then clear the session that had just been started. The extension
     * would have read as a stop — from the same tap that asked for more.
     */
    suspend fun endLiveTracking(stoppedForBattery: Boolean, onlyIfDeadline: Long = 0L) {
        val state = syncStore.current()
        if (state.liveUntilElapsedMs == 0L && state.liveStartedAtMs == 0L) return
        if (onlyIfDeadline != 0L && state.liveUntilElapsedMs != onlyIfDeadline) {
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "a newer close-tracking session owns this device now")
            return
        }
        val now = System.currentTimeMillis()
        // What this session cost, closed out before the state that measures it is cleared. The
        // guards live in BatteryDrain: too short to survive whole-percent reporting, a charger at
        // either end, or a level that went up all mean this one teaches the parent nothing.
        val level = batteryPercent()
        val ranMinutes = if (state.liveBatteryStartMs > 0) {
            ((now - state.liveBatteryStartMs) / 60_000L).toInt()
        } else {
            0
        }
        val priced = state.liveBatteryStartPct >= 0 &&
            BatteryDrain.measurableSession(ranMinutes, state.liveBatteryStartPct, level, batteryCharging())
        if (priced) {
            es.makensi.android.walcott.debug.DebugLog.i(
                TAG,
                "close tracking cost ${state.liveBatteryStartPct - level}% over $ranMinutes min",
            )
        }
        syncStore.update {
            it.copy(
                liveUntilElapsedMs = 0L,
                liveStartedAtMs = 0L,
                liveBatteryStartPct = -1,
                liveBatteryStartMs = 0L,
                batterySessions = if (priced) {
                    BatteryDrain.plusSession(
                        it.batterySessions,
                        BatteryDrain.Session(
                            startedAtMs = state.liveBatteryStartMs,
                            minutes = ranMinutes,
                            drop = state.liveBatteryStartPct - level,
                        ),
                    )
                } else {
                    it.batterySessions
                },
                // Ordinary use starts measuring again from here, and not from before the session.
                batteryMarkMs = now,
                batteryMarkPct = level,
                batteryMarkCountable = false,
                // A session that gave up early has to say so: a parent watching a map that
                // quietly stopped moving will otherwise draw their own conclusion from it.
                ruleEvents = if (stoppedForBattery) {
                    ChildEventLog.plus(
                        it.ruleEvents,
                        listOf(ChildEvent(UUID.randomUUID().toString(), now, ChildEvent.KIND_LIVE_TRACKING_ENDED)),
                        now,
                    )
                } else {
                    it.ruleEvents
                },
            )
        }
        // Lost mode has no deadline of its own: a session that RAN OUT under it (rather than being
        // stopped by the parent, which passes no deadline) starts again at once.
        if (onlyIfDeadline != 0L && !stoppedForBattery && state.lostMode) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "lost mode: close tracking ran out, starting again")
            startLiveTracking(LiveTracking.MAX_MINUTES)
            return
        }
        publishSelf()
    }

    /**
     * Child: fold the interval since the last mark into the ordinary-use ledger, and open the
     * next one. See [BatteryDrain] for why this is summed rather than averaged.
     *
     * Called from the ~30-minute check-in and nowhere else, and that is the whole design: it is
     * the only wakeup this phone is guaranteed to get with the screen off (the enforcement loop
     * parks without one), so the baseline costs no battery to measure. Measuring the cost of a
     * feature must not become a cost of its own.
     *
     * BOTH ENDS of an interval have to count for it to be ordinary use. Charging, a session, a
     * pause, bedtime and screen-free windows are all excluded — a night asleep drains almost
     * nothing, and a baseline that included one would make close tracking look several times
     * worse than it is.
     */
    suspend fun noteBatteryUse() {
        if (!identityStore.current().enforcesLocally) return
        val now = System.currentTimeMillis()
        val level = batteryPercent()
        val charging = batteryCharging()
        val blocked = runCatching {
            es.makensi.android.walcott.rules.RuleEngine.deviceWideBlock(repository.configNow(), java.time.LocalDateTime.now()) != null
        }.getOrDefault(true) // unreadable rules mean this minute cannot be vouched for
        val state = syncStore.current()
        val live = LiveTracking.isRunning(liveDeadlineOf(state), android.os.SystemClock.elapsedRealtime())
        val countable = !charging && !blocked && !live && level in 0..100
        val minutes = if (state.batteryMarkMs > 0) ((now - state.batteryMarkMs) / 60_000L).toInt() else 0
        val fold = countable && state.batteryMarkCountable &&
            BatteryDrain.measurable(minutes, state.batteryMarkPct, level, charging)
        syncStore.update {
            it.copy(
                batteryDays = if (fold) {
                    BatteryDrain.plusNormal(
                        it.batteryDays,
                        LocalDate.now().toEpochDay(),
                        minutes,
                        state.batteryMarkPct - level,
                    )
                } else {
                    it.batteryDays
                },
                batteryMarkMs = now,
                batteryMarkPct = level,
                batteryMarkCountable = countable,
            )
        }
    }

    /** Parent: ask [targetDeviceId] to track closely for [minutes] (0 stops a running session). */
    suspend fun requestLiveTracking(targetDeviceId: String, minutes: Int) {
        sendCommand(targetDeviceId, RemoteAction.LIVE_TRACKING, arg = LiveTracking.clampMinutes(minutes).toString())
    }

    // --- Idle-earn (token-window model) ---

    /** Minutes earned today, for the child's "earned" display. Reactive to the grant ledger. */
    val earnedTodayMinutes: StateFlow<Int> = syncStore.state.map { s ->
        val zone = java.time.ZoneId.systemDefault()
        val dayStart = LocalDate.now().atStartOfDay(zone).toInstant().toEpochMilli()
        IdleEarnEngine.earnedOnDay(
            s.earnGrants.map { EarnGrant(it.epochMs, it.minutes) }, dayStart, dayStart + 86_400_000L,
        )
    }.stateIn(scope, SharingStarted.Eagerly, 0)

    /**
     * Banks [seconds] of idle time, then converts as much as the caps allow into earned extra
     * for the target category. Called by the enforcement loop (child only). Bounded so a child
     * can't stockpile more than a week's worth of idle while a cap is saturated.
     */
    suspend fun accrueAndConvertIdle(seconds: Long, config: IdleEarnConfig): Int {
        if (seconds > 0) {
            val bankCapSeconds = idleBankCapSeconds(config)
            syncStore.update {
                it.copy(idleEarnBankSeconds = (it.idleEarnBankSeconds + seconds).coerceIn(0, bankCapSeconds))
            }
        }
        val now = System.currentTimeMillis()
        val s = syncStore.current()
        val ledger = s.earnGrants.map { EarnGrant(it.epochMs, it.minutes) }
        val grant = IdleEarnEngine.grantableMinutes(config, ledger, s.idleEarnBankSeconds / 60, now)
        if (grant <= 0) return 0

        // Filed under EARNED rather than with the blanket grants, and that is the whole
        // difference between a promise kept and a number on a screen: a blanket "everyone gets
        // thirty minutes" deliberately cannot blow past a budget set for one app on purpose, so
        // a family with per-app limits was shown "you earned 20 minutes" that bought nothing
        // anywhere. Earned minutes are a standing rule the family wrote, and they reach every
        // budget and the day's total (see ExtraTime.EARNED).
        repository.grantExtraMinutes(es.makensi.android.walcott.rules.ExtraTime.EARNED, grant.toLong())
        val consumedSeconds = IdleEarnEngine.idleConsumedFor(config, grant) * 60
        val pruned = IdleEarnEngine.prune(ledger + EarnGrant(now, grant), now)
            .map { EarnGrantEntry(it.epochMs, it.minutes) }
        syncStore.update {
            it.copy(
                idleEarnBankSeconds = (it.idleEarnBankSeconds - consumedSeconds).coerceAtLeast(0),
                earnGrants = pruned,
            )
        }
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "idle-earn granted $grant min to every app")
        return grant
    }

    /** Idle needed to reach the weekly cap; the bank never exceeds this, so nothing stockpiles. */
    private fun idleBankCapSeconds(config: IdleEarnConfig): Long {
        val reward = config.rewardMinutes.coerceAtLeast(1)
        return config.weeklyCapMinutes.toLong() / reward * config.minutesIdlePerReward * 60L
    }

    /** Publish now because a health signal changed (e.g. usage access toggled). */
    suspend fun publishHealthUpdate() = publishSelf()

    /**
     * Publishes unless something else already published within [minIntervalMs]. This is the
     * Doze-resilient heartbeat: the in-process 15-min re-emit can't fire while the device
     * sleeps, so the watchdog worker (batched by Doze into maintenance windows) and the
     * screen-off checkpoint call this instead — reusing wakeups that happen anyway, and the
     * throttle keeps awake periods from double-publishing.
     */
    suspend fun publishHeartbeatIfStale(minIntervalMs: Long) {
        // Every routine caller passes the routine floor or more; that floor stretches with the
        // number of phones sharing the relay's daily allowance (see FamilyQuota).
        val floor = if (minIntervalMs >= ROUTINE_PUBLISH_MIN_MS && FamilyQuota.sharesAllowance(identityStore.current().ntfyServer)) {
            maxOf(minIntervalMs, FamilyQuota.routineFloorMs(ROUTINE_PUBLISH_MIN_MS, syncStore.current().familyDevices))
        } else {
            minIntervalMs
        }
        // A range, not "less than": a stamp in the future is a clock moved back since, and read as
        // "just published" it kept every heartbeat quiet for as long as the jump.
        if (System.currentTimeMillis() - lastPublishAtMs in 0 until floor) return
        publishSelf()
    }

    /**
     * Parent: says again that somebody pressed the help button, while nobody has dealt with it
     * (see [HelpAsks]). Driven by [ParentCheckAlarm], so it happens with the app closed.
     *
     * Read from the stored state rather than [pendingAsks]: this runs from a broadcast straight
     * after a poll, and an eagerly shared flow may not have caught up with what the poll wrote.
     */
    suspend fun remindUnansweredHelp() {
        if (identityStore.current().effectiveMode != DeviceMode.PARENT) return
        val s = syncStore.current()
        if (s.helpReminders.isEmpty()) return
        val now = System.currentTimeMillis()
        val resolved = s.resolutions.map { it.requestId }.toSet()
        val waiting = s.children.flatMap { child ->
            child.asks
                .filter { it.kind == ChildRequest.KIND_HELP && it.requestId !in resolved }
                .filterNot { SyncEngine.requestExpired(it.createdAtEpochMs, now) }
                .map { child.displayName to it }
        }
        var reminders = s.helpReminders.filterKeys { id -> waiting.any { it.second.requestId == id } }
        for ((name, ask) in waiting) {
            val reminded = reminders[ask.requestId] ?: continue
            if (!HelpAsks.reminderDue(reminded, now)) continue
            SyncNotifications.notifyHelpAsk(
                context, SyncNotifications.who(name, familyLabel()), ask.requestId, reminder = true,
            )
            reminders = reminders + (ask.requestId to reminded.next(now))
        }
        if (reminders != s.helpReminders) syncStore.update { it.copy(helpReminders = reminders) }
    }

    /**
     * Tells the parent, once per release, about every "free this phone" that ran out without the
     * phone confirming it (see [SyncEngine.ReleaseStatus]).
     *
     * Before this the pending line simply left the list after a week, and the phone went on being
     * managed with nobody told — the one outcome of a release the parent must hear about.
     * [registered] is the family's registry: the alert opens a member's page when there is one, and
     * the home, where an orphan's row is, when there is not.
     */
    suspend fun announceUnconfirmedReleases(registered: Set<String>) {
        if (identityStore.current().effectiveMode != DeviceMode.PARENT) return
        val s = syncStore.current()
        val unconfirmed = SyncEngine.releaseStatuses(s.commands, System.currentTimeMillis()).filterValues { it.expired }
        val events = unconfirmed
            .filterValues { it.commandId !in s.releaseUnconfirmedNotified }
            .mapNotNull { (deviceId, _) ->
                // A row the parent has already forgotten has nothing to open and nobody to name.
                val snapshot = s.children.firstOrNull { it.deviceId == deviceId } ?: return@mapNotNull null
                SyncNotifications.notifyReleaseUnconfirmed(
                    context, SyncNotifications.who(snapshot.displayName, familyLabel()), deviceId,
                    snapshot.childId.takeIf { it in registered }.orEmpty(),
                )
                event(ParentEvent.TYPE_RELEASE_UNCONFIRMED, snapshot)
            }
        // Only the releases still unconfirmed: a resent one has a new id and may need saying again.
        val announced = unconfirmed.values.map { it.commandId }.toSet()
        if (announced != s.releaseUnconfirmedNotified) {
            syncStore.update { state ->
                events.fold(state.copy(releaseUnconfirmedNotified = announced)) { acc, e -> acc.plusEvent(e) }
            }
        }
    }

    /** PIN check with escalating brute-force lockout (device-local state). */
    /**
     * Drops everything held in memory because the store refused it (a full phone): asks, receipts,
     * a rescue, commands run and their answer. Belongs to the family it was held for, so a new
     * pairing starts without it, like the stored state it stood in for.
     */
    private fun forgetUnrecorded() {
        unrecordedAsks.value = emptyList()
        unrecordedReceipts.value = emptySet()
        unrecordedRescue.value = 0L to 0L
        rescueFailsUnrecorded = 0
        rescueLockedUntilElapsedUnrecorded = 0
        rescueSlotUnrecorded = Long.MIN_VALUE
        commandsRunUnrecorded = emptySet()
        unrecordedAck = null
    }

    /**
     * What a rescue code did while the store refused to record it — a phone whose storage is full.
     *
     * Both directions are held here rather than lost. A code that was accepted still opens the
     * phone (and its slot stays spent), because this is the door for a phone in trouble. A wrong
     * code still counts towards the lockout, because a child who filled the storage on purpose
     * must not get unlimited guesses for it.
     */
    private val unrecordedRescue = MutableStateFlow(0L to 0L)
    @Volatile private var rescueFailsUnrecorded = 0
    @Volatile private var rescueLockedUntilElapsedUnrecorded = 0L
    @Volatile private var rescueSlotUnrecorded = Long.MIN_VALUE

    /**
     * The two deadlines of a rescue code typed into this phone (wall, monotonic); both 0 when
     * none is running (see [RescueCode]).
     *
     * The DEADLINES rather than a boolean, because a boolean derived here would be computed once
     * when the state changed and then never again — it would go on saying "open" for as long as
     * nothing else happened. Whoever asks brings their own clock.
     */
    val rescueDeadlines: StateFlow<Pair<Long, Long>> =
        kotlinx.coroutines.flow.combine(
            syncStore.state.map { it.rescueUntilWallMs to it.rescueUntilElapsedMs },
            unrecordedRescue,
        ) { stored, inMemory -> if (inMemory.first > stored.first) inMemory else stored }
            .stateIn(scope, SharingStarted.Eagerly, 0L to 0L)

    /** Whether a rescue code is holding this phone open at this instant. */
    fun rescueOpenNow(): Boolean {
        val (wall, elapsed) = rescueDeadlines.value
        return RescueCode.isRunning(
            wall, elapsed, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime(),
        )
    }


    /**
     * Types a rescue code into this phone.
     *
     * The clock is CORRECTED by the skew this device already measured against the server (see
     * [ClockGuard]) before working out which slot it is in, and that is not a nicety: one of the
     * two things that makes a phone fail closed IS a clock the server disagrees with, so the
     * rescue would otherwise be broken in half the cases it exists for. A device that has never
     * measured a skew corrects by zero, which is what it did before.
     */
    suspend fun redeemRescueCode(entered: String): PinResult {
        val s = syncStore.current()
        val nowWall = System.currentTimeMillis()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val boot = bootCount()
        val remaining = PinLockout.remainingMs(
            s.rescueLockedUntilMs, nowWall, s.rescueLockedUntilElapsedMs, nowElapsed,
            sameBoot = boot >= 0 && boot == s.rescueLockBootCount,
        ).coerceAtLeast(rescueLockedUntilElapsedUnrecorded - nowElapsed)
        if (remaining > 0) return PinResult.Locked(remaining)

        val keyB64 = identity.value.familyKeyB64
        // A phone that belongs to no family has no key to check a code against — a different
        // answer from a wrong code, and one the screen can explain instead of counting it as a
        // guess (see PinResult.NotSet).
        if (keyB64.isBlank()) return PinResult.NotSet
        val key = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(keyB64))
        // Bound to this phone: the code was read out for it and for no sibling's (see RescueCode).
        val accepted = RescueCode.verify(
            key, entered, nowWall - s.effectiveClockSkewMs, maxOf(s.rescueLastSlot, rescueSlotUnrecorded),
            deviceId = identity.value.deviceId,
        )
        if (accepted == null) {
            val attempts = maxOf(s.rescueFails, rescueFailsUnrecorded) + 1
            val lockMs = PinLockout.lockoutMs(attempts)
            runCatching {
                syncStore.update {
                    it.copy(
                        rescueFails = attempts,
                        rescueLockedUntilMs = if (lockMs > 0) nowWall + lockMs else it.rescueLockedUntilMs,
                        rescueLockedUntilElapsedMs = if (lockMs > 0) nowElapsed + lockMs else it.rescueLockedUntilElapsedMs,
                        rescueLockBootCount = if (lockMs > 0) boot else it.rescueLockBootCount,
                    )
                }
            }.onFailure {
                es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not record a wrong rescue code; counting it in memory", it)
                rescueFailsUnrecorded = attempts
                if (lockMs > 0) rescueLockedUntilElapsedUnrecorded = nowElapsed + lockMs
            }
            return PinResult.Wrong
        }

        val minutes = RescueCode.grantMinutes(accepted.action)
        // An action this build has never heard of buys nothing rather than a default hour: a
        // newer parent must not be able to talk an older child into opening for longer than it
        // understands (see RescueCode.grantMinutes).
        if (minutes <= 0) return PinResult.Wrong
        val untilWall = nowWall + minutes * 60_000L
        val untilElapsed = nowElapsed + minutes * 60_000L
        rescueFailsUnrecorded = 0
        rescueLockedUntilElapsedUnrecorded = 0
        val recorded = runCatching { syncStore.update {
            it.copy(
                // The slot is burnt whatever the action was, so a code cannot be typed twice.
                rescueLastSlot = accepted.slot,
                rescueFails = 0,
                rescueLockedUntilMs = 0,
                rescueLockedUntilElapsedMs = 0,
                rescueLockBootCount = -1,
                rescueUsedAtMs = nowWall,
                rescueUntilWallMs = if (RescueCode.opensRules(accepted.action)) untilWall else it.rescueUntilWallMs,
                rescueUntilElapsedMs = if (RescueCode.opensRules(accepted.action)) untilElapsed else it.rescueUntilElapsedMs,
                ruleEvents = ChildEventLog.plus(
                    it.ruleEvents,
                    listOf(ChildEvent(UUID.randomUUID().toString(), nowWall, ChildEvent.KIND_RESCUE)),
                    nowWall,
                ),
                childVersion = it.childVersion + 1,
            )
        } }
        if (recorded.isFailure) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not record the rescue; holding it in memory", recorded.exceptionOrNull())
            // Spent in memory only when the store could not spend it: held any longer, it outlived a
            // new pairing in the same process and refused that family's codes for the same slot.
            rescueSlotUnrecorded = maxOf(rescueSlotUnrecorded, accepted.slot)
            if (RescueCode.opensRules(accepted.action)) unrecordedRescue.value = untilWall to untilElapsed
        }
        if (!RescueCode.opensRules(accepted.action)) {
            allowInstallsFor(minutes * 60_000L)
        }
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "rescue code accepted: ${accepted.action} for $minutes min")
        // Best effort, and expected to fail: the whole point of this door is a phone with no
        // channel. It lands whenever one comes back, which is when the parent can read it.
        runCatching { publishSelf() }
        return PinResult.Ok
    }

    /**
     * Ends a running rescue grant now, as its own deadline would.
     *
     * The slot it was bought with stays spent: that is the point of it, and a way to un-spend a
     * code would be a way to use one twice.
     */
    suspend fun clearRescueGrant() {
        unrecordedRescue.value = 0L to 0L
        syncStore.update { it.copy(rescueUntilWallMs = 0, rescueUntilElapsedMs = 0) }
    }

    /**
     * How many times this phone has booted, or -1 where the platform will not say. What tells a
     * lockout measured on the monotonic clock whether that clock has restarted since (see
     * [PinLockout.remainingMs]); -1 never matches, so an unreadable count falls back to the wall
     * clock alone rather than to a lockout that outlives every reboot.
     */
    private fun bootCount(): Int = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
    }.getOrDefault(-1)

    suspend fun verifyPinGuarded(pin: String): PinResult {
        val s = syncStore.current()
        val now = System.currentTimeMillis()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val boot = bootCount()
        // Before anything else: a family with no PIN can't fail a check, it can only fail to
        // have one. Counting these as wrong guesses locked the child out of a door that was
        // never going to open, and reported them to the parent as an attempted break-in.
        if (!repository.hasPin()) return PinResult.NotSet
        val remaining = PinLockout.remainingMs(
            s.pinLockedUntilMs, now, s.pinLockedUntilElapsedMs, nowElapsed,
            sameBoot = boot >= 0 && boot == s.pinLockBootCount,
        )
        if (remaining > 0) return PinResult.Locked(remaining)

        if (repository.verifyPin(pin)) {
            if (s.pinFailedAttempts != 0 || s.pinLockedUntilMs != 0L || s.pinLockedUntilElapsedMs != 0L) {
                syncStore.update {
                    it.copy(pinFailedAttempts = 0, pinLockedUntilMs = 0, pinLockedUntilElapsedMs = 0, pinLockBootCount = -1)
                }
            }
            // The readable reminder: a family whose PIN predates the feature gets it back the
            // next time they type it correctly, with nothing to answer.
            rememberPinIfParent(pin)
            return PinResult.Ok
        }

        val attempts = s.pinFailedAttempts + 1
        val lockMs = PinLockout.lockoutMs(attempts)
        syncStore.update {
            it.copy(
                pinFailedAttempts = attempts,
                pinLockedUntilMs = if (lockMs > 0) now + lockMs else it.pinLockedUntilMs,
                pinLockedUntilElapsedMs = if (lockMs > 0) nowElapsed + lockMs else it.pinLockedUntilElapsedMs,
                pinLockBootCount = if (lockMs > 0) boot else it.pinLockBootCount,
                // Monotonic tally reported to the parent so a brute-force attempt is visible remotely.
                pinWrongTotal = it.pinWrongTotal + 1,
                lastWrongPinMs = now,
            )
        }
        // Surface the failed attempt to the parent promptly; the escalating lockout rate-limits this.
        runCatching { publishSelf() }
        return if (lockMs > 0) PinResult.Locked(lockMs) else PinResult.Wrong
    }

    // --- Publish / receive ---

    /**
     * Publishes this device's snapshot. Never throws: it is called from many fire-and-forget
     * spots (resolve, bonus, command, PIN failure), and a Keystore or encoding hiccup killing
     * those coroutines silently would drop the user's action with no trace. The periodic
     * re-emit retries anything a failed publish missed.
     */
    /**
     * How far a publish goes besides the primary (see [extraTargets]): the usual relays, the
     * family's own backups too (a new plan has to be on them before a child hunts there), or every
     * relay a hunting child may look on (the switch order, and only that).
     */
    private enum class Reach { USUAL, BACKUPS, SWITCH }

    private suspend fun publishSelf(reach: Reach = Reach.USUAL) {
        try {
            publishSelfOrThrow(reach = reach)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            es.makensi.android.walcott.debug.DebugLog.e(TAG, "publish failed", t)
        }
    }

    /**
     * The same snapshot, published and WAITED on: the server second the relay stamped it with, or
     * null if it did not go out. The emergency release is the one caller (see [PanicProtocol]) —
     * everything else is content with fire-and-forget and a re-emit behind it.
     */
    /**
     * This phone has started or stopped ringing: say so now rather than at the next heartbeat.
     *
     * Its own entry point because the ring can end in ways nothing here witnesses — the timeout,
     * an unlock, a tap on the notification — so the publish has to be driven by the ringer's own
     * state and not by the command that started it.
     */
    suspend fun publishRingingChange() = publishSelf()

    /**
     * Publishes [message] on [primary] and waits for its receipt — and, if the primary will not
     * give one, on each of [extras] in turn until one does: a relay's receipt is a relay's clock
     * whichever relay it is, and a child whose primary has died can only reach its parent on a
     * backup. The relays that were not waited on get the message anyway.
     */
    private fun publishForReceiptEverywhere(primary: SyncTransport, extras: List<SyncTransport>, message: String): Long? {
        var receipt = primary.publishForReceipt(message)
        for (extra in extras) {
            if (receipt == null) receipt = extra.publishForReceipt(message) else extra.publish(message)
        }
        return receipt
    }

    private suspend fun publishSelfForReceipt(): Long? = try {
        publishSelfOrThrow(forReceipt = true)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (t: Throwable) {
        es.makensi.android.walcott.debug.DebugLog.e(TAG, "receipted publish failed", t)
        null
    }

    /**
     * Drops the resolutions and bonuses that have stopped meaning anything (see [ParentFit]).
     *
     * Runs on every parent publish, which is the only place that needs them to be small and the
     * only moment guaranteed to happen. Writes only when something actually goes, so a quiet
     * family never touches DataStore for it.
     */
    private suspend fun pruneAnswers() {
        val state = syncStore.current()
        if (state.resolutions.isEmpty() && state.bonuses.isEmpty()) return
        val keptResolutions = ParentFit.keptResolutions(state.resolutions, System.currentTimeMillis())
        val liveBonuses = ParentFit.liveBonuses(state.bonuses, LocalDate.now().toEpochDay())
        if (keptResolutions.size == state.resolutions.size && liveBonuses.size == state.bonuses.size) return
        es.makensi.android.walcott.debug.DebugLog.i(
            TAG,
            "forgot ${state.resolutions.size - keptResolutions.size} old answer(s) and " +
                "${state.bonuses.size - liveBonuses.size} bonus(es) nobody can still apply",
        )
        syncStore.update { it.copy(resolutions = keptResolutions, bonuses = liveBonuses) }
    }

    /**
     * Where this phone's messages go besides the primary (see [extraTransports]): the relay a
     * parent is moving away from; on a child, the relay a switch order was just found on (see
     * [replyAlsoOn]). [Reach.BACKUPS] adds the family's configured backups; [Reach.SWITCH] — the
     * switch order only — every relay a hunting child may look on (see [RelayHunt.candidates]) and
     * the one the order names. Nothing else ever goes to the public mirrors.
     */
    private suspend fun extraTargets(id: FamilyIdentity, reach: Reach = Reach.USUAL): List<SyncTransport> {
        val listening = extraTransports.toMap()
        val chosen = when {
            id.role == Role.CHILD -> listOfNotNull(replyAlsoOn?.url)
            id.role != Role.PARENT -> emptyList()
            reach == Reach.SWITCH -> RelayHunt.candidates(id.relayPlan, id.ntfyServer).map { it.url } + id.relayPlan.primary
            reach == Reach.BACKUPS -> id.relayPlan.backups(id.ntfyServer).map { it.url }
            else -> emptyList()
        }.filter { it.isNotBlank() && it != id.ntfyServer && it !in listening }.distinct()
        val tokenOf = { url: String -> replyAlsoOn?.takeIf { it.url == url }?.token ?: id.relayPlan.tokenFor(url) }
        return listening.values.toList() + chosen.map { url ->
            backupPublishers.getOrPut(url) {
                NtfyTransport(url, id.topic, token = tokenOf(url), primary = false)
            }
        }
    }

    /** The relays [extraTargets] picks, by URL, for the size ceiling (see [ParentFit.messageCeiling]). */
    private fun relayUrlOf(target: SyncTransport): String? =
        extraTransports.entries.firstOrNull { it.value === target }?.key
            ?: backupPublishers.entries.firstOrNull { it.value === target }?.key

    private suspend fun publishSelfOrThrow(forReceipt: Boolean = false, reach: Reach = Reach.USUAL): Long? {
        var receipt: Long? = null
        // Whether this publish waits for the relay's receipt: asked for by the caller, or made so
        // by a help ask still unconfirmed (below). Either way a publish that got no receipt did not
        // happen, and must not count as one.
        var receiptWanted = forReceipt
        val id = identityStore.current()
        val transport = transport ?: return null
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(id.familyKeyB64))
        when (id.role) {
            Role.PARENT -> {
                // Retire the answers that can no longer do anything BEFORE reading the state to
                // publish, so the message and the store shrink together (see ParentFit). Without
                // this both grew for the lifetime of the install, and the message hit the relay's
                // cap — which is not a degraded family, it is a family whose rules stop moving.
                pruneAnswers()
                // Before the state is read: it is part of the snapshot below.
                ensureParentInstanceId()
                val state = syncStore.current()
                // The PIN hash/salt travel with the policy so the parent's PIN also guards
                // enrolled child devices (gate + leaving child mode).
                val settings = settingsStore.current()
                // A stand-in for rules this phone cannot read is not something to send: a child
                // that adopts it — one pairing now, one recovering a broken file of its own — gets
                // a family with no rules. What the children already have travels instead, so
                // commands, answers and bonuses keep moving; with nothing deployed, nothing goes.
                val policyJson = if (settings.fallback) {
                    state.deployedPolicyJson.ifBlank {
                        es.makensi.android.walcott.debug.DebugLog.e(TAG, "the rules cannot be read and none were ever sent; not publishing")
                        return null
                    }
                } else {
                    json.encodeToString(PolicySettings.serializer(), settings)
                }
                // Ask for icons of apps shown in the list that aren't cached yet; empties out.
                // The rotation slides the bounded request window over time, so a package no
                // child can serve can't starve the ones behind it.
                val shownApps = state.children.flatMap { c -> c.apps.map { it.packageName } }
                val nowMs = System.currentTimeMillis()
                val iconRequests = IconSync.toRequest(
                    shownApps,
                    iconStore.cachedAmong(shownApps) + IconSync.suppressed(state.iconsUnrenderable, nowMs),
                    rotation = (nowMs / ICON_REQUEST_ROTATE_MS).toInt(),
                )
                // The rules' own version, which moves only when they do (see
                // SyncEngine.rulesVersion): against the rules last put on the WIRE, held edit or
                // not. A held edit goes out on any bumped publish (a ring) and a child adopts it
                // there; comparing against the deployed copy kept the old stamp, and an edit
                // reverted before the hold ended read as confirmed on a child running the other.
                val policyPrint = SyncEngine.policyFingerprint(policyJson)
                val policyVersion = SyncEngine.policyVersionAt(
                    state.policyVersion,
                    state.parentVersion,
                    contentChanged = state.policyStampPrint != policyPrint,
                )
                val snapshot = ParentSnapshot(
                    version = state.parentVersion,
                    policyVersion = policyVersion,
                    // Only where the phones share one allowance (see FamilyQuota.sharesAllowance).
                    familyDevices = if (FamilyQuota.sharesAllowance(id.ntfyServer)) {
                        FamilyQuota.familyDevices(state.children, state.lastSeen, nowMs)
                    } else {
                        0
                    },
                    policyJson = policyJson,
                    // What travels is only what a child could still apply; the parent goes on
                    // REMEMBERING answers for much longer, so its own screens can still say who
                    // answered what (see ParentFit.RESOLUTION_KEEP_MS).
                    resolutions = ParentFit.liveResolutions(state.resolutions, nowMs),
                    bonuses = state.bonuses,
                    locationRequests = state.locationRequests,
                    commands = state.commands,
                    iconRequests = iconRequests,
                    domainAcks = state.domainAcks,
                    // The parent is the fleet's update canary: children only follow up to this.
                    parentVersionCode = BuildConfig.VERSION_CODE,
                    // Which phone this came from, so this one can tell its own snapshots from
                    // another phone's (see noteForeignParent).
                    parentInstanceId = state.parentInstanceId,
                    // The family's relays, inside the signed snapshot (see RelayPlan), naming the
                    // one this parent publishes on: a child that finds a plan naming another has
                    // found the switch order (see RelayHunt).
                    relayPlan = id.relayPlan.copy(primary = id.relayPlan.primary.ifBlank { id.ntfyServer }),
                )
                val rotation = id.rotationCertB64.takeIf { it.isNotBlank() }?.let { KeyRotation.decode(it) }
                // Measured rather than hoped: an oversized parent message is refused by the relay
                // every single time, so the rules would stop reaching every child at once and
                // nothing would ever say why (see ParentFit).
                // Fitted to the PRIMARY's ceiling: a backup that only takes one ntfy message must
                // not shrink the copy every phone reads — dropping answers and queued commands, a
                // release or a move among them — for as long as it is published to. A relay with a
                // smaller ceiling gets a copy fitted to its own (see below).
                val extras = extraTargets(id, reach)
                val versions = SyncEngine.currentDevices(state.children, state.lastSeen).map { it.appVersionCode }
                // Every phone that reads this: every device heard this week, not only each child's
                // current one (see ParentFit.readers: a second device on an older build is a reader
                // too), and any other parent phone of the family heard this week (its takeover
                // warning depends on reading ours).
                val readers = ParentFit.readers(state.children, state.lastSeen, nowMs)
                val readerVersions = readers.map { it.appVersionCode }
                val otherParents = state.otherParentBuilds.values
                    .filter { nowMs - it.heardAtMs in 0..RelayFailover.HEARD_WINDOW_MS }
                    .map { it.versionCode }
                val sealed = RemoteAction.parentSeals(readerVersions, otherParents)
                fun ceilingOf(url: String) = ParentFit.messageCeiling(id.relayPlan.largeMessages(url), readerVersions)
                val ceiling = ceilingOf(id.ntfyServer)
                val relaysKeepLarge = listOf(id.relayPlan.largeMessages(id.ntfyServer))
                val fitted = ParentFit.encode(snapshot, familyKey, signingKey(id), rotation, maxBytes = ceiling, sealed = sealed)
                fitted.degraded?.let {
                    es.makensi.android.walcott.debug.DebugLog.w(TAG, "parent snapshot did not fit; dropped $it")
                }
                if (fitted.oversize != state.policyTooLarge) {
                    syncStore.update { st -> st.copy(policyTooLarge = fitted.oversize) }
                    // Said out loud the moment it starts: from here on no rule change reaches any
                    // phone, and the only other place that says so is the relay card in settings.
                    // Naming the phones that keep the ceiling low, where updating them is the cure.
                    if (fitted.oversize) {
                        val holdouts = if (relaysKeepLarge.all { it }) ParentFit.holdouts(readers) else emptyList()
                        val names = holdouts.map { d ->
                            d.displayName.ifBlank { d.deviceId.take(8) } +
                                d.deviceModel.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                        }
                        SyncNotifications.notifyPolicyTooLarge(context, familyLabel(), names)
                    }
                }
                if (fitted.oversize) {
                    es.makensi.android.walcott.debug.DebugLog.e(
                        TAG,
                        "these rules are too large for one relay message (${fitted.encoded.length} bytes)",
                    )
                }
                transport.publish(fitted.encoded)
                // And to the relay the family is leaving, while anyone might still be listening
                // there — a phone that was off during the move comes back to the old address and
                // has to find the rules, and the instruction to move, waiting for it — and to the
                // backups where a family phone is listening (see extraTargets).
                val copies = mutableMapOf(ceiling to fitted.encoded)
                for (extra in extras) {
                    val own = relayUrlOf(extra)?.let(::ceilingOf) ?: ceiling
                    val copy = if (fitted.encoded.length <= own) {
                        fitted.encoded
                    } else {
                        copies.getOrPut(own) {
                            ParentFit.encode(snapshot, familyKey, signingKey(id), rotation, maxBytes = own, sealed = sealed).encoded
                        }
                    }
                    extra.publish(copy)
                }
                // What is now on the wire, so the screens can tell an edit that has gone out from
                // one still sitting on this phone (see PolicyDiff). Recorded at publish, not at
                // confirmation: "not yet sent" and "sent but not yet confirmed" are different
                // states with different chips, and this is the boundary between them.
                //
                // Never while a push is being held. The periodic re-emit publishes the current
                // policy WITHOUT bumping the version, so mid-hold it puts an edit on the wire
                // that every child will reject — counting that as deployed would clear the
                // pending chips for a change that has not actually taken anywhere.
                if (!state.pendingPolicyPush && state.deployedPolicyJson != snapshot.policyJson) {
                    syncStore.update {
                        it.copy(deployedPolicyJson = snapshot.policyJson, policyVersion = policyVersion, policyStampPrint = policyPrint)
                    }
                } else if (policyVersion != state.policyVersion || policyPrint != state.policyStampPrint) {
                    syncStore.update { it.copy(policyVersion = policyVersion, policyStampPrint = policyPrint) }
                }
            }
            Role.CHILD -> {
                // Every publish gets its own version, and that is not bookkeeping — it is the
                // invariant the parent's merge rule assumes.
                //
                // [SyncEngine.mergeChild] keeps the incoming snapshot when its version is >= the
                // one on file, so two publishes sharing a version are interchangeable to the
                // parent: whichever arrives LAST wins. The counter used to move only when certain
                // pieces of state changed, and plenty of what travels here is not among them —
                // extra minutes granted, usage, battery, the location trail. So a child could
                // publish "18 600 seconds", have a bonus land, and publish "19 200 seconds" under
                // the same version. The relay replays its backlog from the `since=` cursor on
                // every reconnect, and the moment the older of those two came back around the
                // parent's view of the child rewound — usage going down, a marker jumping to
                // where the phone was twenty minutes ago — until the next publish put it right.
                // Several guards further down deliberately mirror that >= rule to keep replayed
                // snapshots from re-raising alerts; all of them rest on this.
                //
                // The parent's side stays >= rather than >, because a child on an older build
                // still does not do this and its genuine updates must keep landing.
                //
                // The store write is not allowed to stop the publish: on a phone whose storage is
                // full it fails, and when it came first and threw, the phone went silent — no
                // check-in, no help ask, no emergency notice — while the parent saw only "not
                // heard from". While it fails, every publish goes out under the same version, one
                // past the stored one. Not a counter kept in memory: that climbed past what the
                // store holds, and after a restart the phone published below what the parent had
                // on file, which it drops — hours of check-ins ignored. A tie is accepted (the >=
                // above), so the cost is only the replay rewind that rule describes, until the
                // store takes a write again.
                val bumped = runCatching { syncStore.update { it.copy(childVersion = it.childVersion + 1) } }
                    .onFailure { es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not record a new version; publishing anyway", it) }
                    .isSuccess
                val s = syncStore.current()
                val version = if (bumped) s.childVersion else s.childVersion + 1
                val today = LocalDate.now().toEpochDay()
                // Stamped now and remembered with the local clock as it reads at this instant:
                // when this message comes back, those two are what measure the clock.
                val nonce = java.util.concurrent.ThreadLocalRandom.current().nextLong()
                // Capped, with the tail folded into one bucket so the daily totals the parent
                // sums stay exact (see UsageReport). Seven days of per-app rows would otherwise
                // be the biggest thing in the message.
                val history = repository.weeklyUsage().map { (day, usage) ->
                    DayUsage(
                        day,
                        UsageReport.cap(
                            usage.map { UsageEntry(it.key, it.value.seconds) },
                            UsageReport.MAX_PER_HISTORY_DAY,
                        ),
                    )
                }
                val settings = settingsStore.current()
                // Preinstalled apps travel too, flagged, because the parent cannot opt into
                // limiting a browser they are never shown. Ordered so the droppable ones are
                // LAST: when the snapshot will not fit, SnapshotFit halves this list from the
                // tail, and what a squeezed message must never lose is an app with a rule on it
                // — a managed app missing from the list is a limit with no row to govern it.
                val optedIn = settings.resolveForChild(id.childId).toFamilyConfig(emptySet())
                    .managedSystemPackages()
                // PackageManager enumeration is blocking; keep it off the caller's thread.
                val reachOut = withContext(Dispatchers.IO) { repository.inventory.reachOutPackages() }
                val alwaysAvailable = withContext(Dispatchers.IO) { repository.inventory.infrastructurePackages() }
                val apps = withContext(Dispatchers.IO) {
                    repository.inventory.launchableApps()
                        .sortedWith(
                            compareBy(
                                { it.isSystem && it.packageName !in optedIn },
                                { it.label.lowercase() },
                            ),
                        )
                        .map {
                            InstalledAppInfo(
                                it.packageName,
                                it.label,
                                system = it.isSystem,
                                reachOut = it.packageName in reachOut,
                                alwaysAvailable = it.packageName in alwaysAvailable,
                            )
                        }
                }
                // Everything still ungranted on this phone, by the same list its own home screen
                // and its periodic self-check read (see DeviceSetup). The parent cannot fix any
                // of it remotely — that is the point of reporting it: an enrollment nobody
                // finished is invisible from the other side otherwise, because a device missing
                // every permission still pairs, still publishes and still looks alive.
                val setupUnmet = runCatching {
                    es.makensi.android.walcott.setup.DeviceSetup.reportable(
                        es.makensi.android.walcott.setup.DeviceSetup.unmet(es.makensi.android.walcott.setup.DeviceSetupProbe.read(context)),
                    ).map { it.key }
                }.getOrDefault(emptyList())
                // History off (the default) reports only the current position; on, the 48h
                // trail is decimated so it can't push the snapshot past ntfy's message cap.
                val historyOn = settings.resolveForChild(id.childId).locationHistoryEnabled
                val crashes = es.makensi.android.walcott.debug.CrashCounter.current()
                val ledger = PublishLedger.today(id.ntfyServer).on(System.currentTimeMillis())
                // Counts and timestamps only — reading it does not touch the cached lists.
                val blocklistState = withContext(Dispatchers.IO) {
                    es.makensi.android.walcott.net.BlocklistStore.get(context).state.value
                }
                val ringer = es.makensi.android.walcott.enforcement.AudioGuard.read(context)
                // Read, never armed, here: this is the publish path, and arming belongs where the
                // rules are applied (see EnforcementService). A check-in must not be the thing that
                // quietly changes what a device can do.
                val lockState = es.makensi.android.walcott.enforcement.LockScreen.state(
                    context,
                    token = s.lockTokenB64.takeIf { it.isNotBlank() }
                        ?.let { runCatching { FamilyCrypto.fromB64(it) }.getOrNull() },
                )
                val inWindow = if (historyOn) repository.recentLocations() else emptyList()
                val locations = if (historyOn) {
                    LocationTrail.compress(inWindow, System.currentTimeMillis())
                } else {
                    repository.latestLocation()
                }
                // What the map is a sample OF. Sent so a thinned trail can say so rather than
                // implying that what arrived is all this phone ever recorded.
                val locationsTotal = if (historyOn) inWindow.size else locations.size
                val liveUntilElapsed = liveDeadlineOf(s)
                val liveUntilMs = if (liveUntilElapsed > 0L) {
                    System.currentTimeMillis() +
                        LiveTracking.remainingMs(liveUntilElapsed, android.os.SystemClock.elapsedRealtime())
                } else {
                    0L
                }
                val snapshot = ChildSnapshot(
                    deviceId = id.deviceId,
                    displayName = id.displayName,
                    childId = id.childId,
                    version = version,
                    epochDay = today,
                    usage = UsageReport.cap(
                        repository.reportedUsageNow().map { UsageEntry(it.key, it.value.seconds) },
                        UsageReport.MAX_TODAY,
                    ),
                    extra = repository.extraNow().map { UsageEntry(it.key, it.value.seconds) },
                    screenTimeTodaySeconds = es.makensi.android.walcott.rules.ScreenTime.of(repository.usageNow()).seconds,
                    requests = s.pendingRequests,
                    history = history,
                    asks = asksWithUnrecorded(s.pendingAsks, unrecordedAsks.value),
                    apps = apps,
                    locations = locations,
                    locationsTotal = locationsTotal,
                    lastLocateFailedMs = s.lastLocateFailedMs,
                    liveTrackingUntilMs = liveUntilMs,
                    // Reported apart, because they mean opposite things to a parent: one is a
                    // window somebody opened and may have forgotten (and is nagged about), the
                    // other is the scheduled hour in which Play updates what is installed.
                    updatesOpenUntilMs = s.installExemptionUntilMs
                        .takeIf { s.installWindowMaintenance && it > System.currentTimeMillis() } ?: 0L,
                    // Sent only once it says something. An empty summary would put "we measured
                    // nothing" on the parent's screen as though it were a measurement.
                    batteryDrain = BatteryDrain.summarize(s.batteryDays, s.batterySessions)
                        .takeIf { it.hasNormal || it.hasLive },
                    networkLocationOn = LocationSampler(context).networkProviderEnabled(),
                    usageAccessOn = UsageAccess.granted(context),
                    appVersionCode = BuildConfig.VERSION_CODE,
                    appVersionName = BuildConfig.VERSION_NAME,
                    sdkInt = Build.VERSION.SDK_INT,
                    androidRelease = Build.VERSION.RELEASE.orEmpty(),
                    unavailableKeys = es.makensi.android.walcott.enforcement.DeviceRestrictions.unavailableKeys(Build.VERSION.SDK_INT).toList(),
                    downtimeMinutes = s.downtimeMinutes,
                    downtimeAtMs = s.downtimeAtMs,
                    deviceModel = deviceModel(),
                    enforcement = EnforcementBackends.status(context),
                    pinWrongTotal = s.pinWrongTotal,
                    lastWrongPinMs = s.lastWrongPinMs,
                    // Whichever answer is newer: one the store refused, or one it has since taken.
                    lastCommand = listOfNotNull(unrecordedAck, s.lastCommandAck).maxByOrNull { it.completedAtMs },
                    answeredLocationRequestMs = s.appliedLocationRequestMs,
                    appliedPolicyVersion = s.appliedParentVersion,
                    batteryPercent = batteryPercent(),
                    charging = batteryCharging(),
                    storageFreeBytes = storageFreeBytes(),
                    updateError = es.makensi.android.walcott.update.UpdateErrors.forParent(s.updateError, RemoteAction.oldestParentVersion(s.parentPhones, System.currentTimeMillis(), s.parentAppVersionCode)),
                    enforcementGaps = s.enforcementGaps,
                    restrictionGaps = s.restrictionGaps,
                    otherSpaces = s.otherSpaces,
                    clockSkewMs = s.reportedClockSkewMs,
                    panic = s.panic,
                    // The maintenance window is reported as itself and not as an exemption: the
                    // parent's chip and their "you left installs open" reminders both mean a
                    // person opened this, and neither is true of a scheduled hour.
                    installExemptionUntilMs = if (s.installWindowMaintenance) 0L else s.installExemptionUntilMs,
                    domainChunks = DomainDelivery.forPublish(s.domainBatch),
                    // Which clock `epochDay` and the counters beside it were read by, so the
                    // parent doesn't date them with its own while one of them is travelling.
                    tzOffsetMinutes = java.time.OffsetDateTime.now().offset.totalSeconds / 60,
                    publishNonce = nonce,
                    ruleEvents = ChildEventLog.plus(s.ruleEvents, emptyList(), System.currentTimeMillis()),
                    // Asked for versus actually up: the tunnel can be refused, revoked or stolen
                    // by another VPN app, and none of that was visible from the parent's side.
                    webFilterExpected = settings.hasWebFilter(),
                    // Grace-guarded: every process start has the tunnel down for a few seconds
                    // while the service establishes it, and reporting that would alert the parent
                    // after every reboot and every self-update (see VpnStatus.GRACE_MS).
                    webFilterOn = !es.makensi.android.walcott.net.VpnStatus.settledDown(),
                    // And what the filter is made of: the public lists this device has actually
                    // downloaded, plus any it never has (see BlocklistStore). Read from the
                    // store's own state file, so it costs no disk read of the lists themselves.
                    filterListDomains = blocklistState.domainsFor(settings.enabledBlocklists),
                    filterListsPending = blocklistState.pending(settings.enabledBlocklists),
                    // Whether this phone can actually be heard, whether something is still muting
                    // it, and how often it has had to be put right (see AudioGuard). Reported
                    // whatever the rules say: a family that has not turned the guard on still wants
                    // to know that the phone they cannot reach is on silent.
                    ringerAudible = ringer.audible,
                    ringerDndSilencing = ringer.dndSilencing,
                    ringerRestores = s.ringerRestores,
                    // Whether the lock could be reset from the parent's phone RIGHT NOW. Reported
                    // before it is needed on purpose — see LockScreen.
                    lockResetReady = lockState.tokenRegistered && lockState.tokenActive,
                    notificationAccess = !settings.notificationLogEnabled ||
                        NotificationLog.accessGranted(context),
                    crashTotal = crashes.total,
                    lastCrashMs = crashes.lastAtMs,
                    safeModeSinceMs = es.makensi.android.walcott.debug.CrashBreaker.safeModeSinceMs,
                    publishesToday = ledger.sent,
                    publishesUtcDay = ledger.utcDay,
                    relayQuotaUntilMs = ledger.quotaUntilMs,
                    unauthorized = s.unauthorizedApps,
                    setupUnmet = setupUnmet,
                    lostMode = s.lostMode,
                    ringingSeconds = es.makensi.android.walcott.enforcement.Ringer.secondsLeft(System.currentTimeMillis()),
                    rescueUntilMs = if (rescueOpenNow()) rescueDeadlines.value.first else 0L,
                    lastGasp = s.lastGasp,
                    blocks = blockReport(today),
                )
                // Fit-or-degrade: an oversized message would be rejected (HTTP 413) and the
                // child would silently vanish from the parent, which is far worse than a
                // temporarily thinner snapshot.
                val sealed = s.sealsMessages(System.currentTimeMillis())
                val fitted = SnapshotFit.encodeChild(snapshot, familyKey, sealed = sealed)
                if (fitted.degraded != null) {
                    es.makensi.android.walcott.debug.DebugLog.w(TAG, "snapshot over size budget; degraded: ${fitted.degraded}")
                }
                awaitedEcho = nonce to System.currentTimeMillis()
                // A help ask the relay has not confirmed makes EVERY publish a receipted one,
                // whoever asked for it — the button itself, the heartbeat, a re-emit after a
                // reconnect. That is what moves the phone's own screen from "waiting to send" to
                // "sent" the moment a message really leaves, without a retry path of its own to
                // get wrong (see SyncState.askReceipts).
                val confirming = HelpAsks.unconfirmed(
                    asksWithUnrecorded(s.pendingAsks, unrecordedAsks.value),
                    s.askReceipts + unrecordedReceipts.value,
                )
                receiptWanted = forReceipt || confirming.isNotEmpty()
                if (receiptWanted) {
                    // Blocking, so off this caller's thread — and the one place in this class
                    // that finds out whether a message really left the phone (see PanicProtocol).
                    receipt = withContext(Dispatchers.IO) { publishForReceiptEverywhere(transport, extraTargets(id), fitted.encoded) }
                    if (receipt != null && confirming.isNotEmpty()) {
                        // After the message is out, so a store that refuses the write (a full
                        // phone) cannot turn a delivered ask into a reported failure.
                        runCatching { syncStore.update { st -> st.copy(askReceipts = st.askReceipts + confirming) } }
                            .onFailure {
                                es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not record the ask receipt; keeping it in memory", it)
                                unrecordedReceipts.value = unrecordedReceipts.value + confirming
                            }
                    }
                } else {
                    transport.publish(fitted.encoded)
                    extraTargets(id).forEach { it.publish(fitted.encoded) }
                }
                // Count the round only when slices actually went out, and only after the publish
                // succeeded: charging a retry to a message that was never sent would burn the
                // give-up budget on this device's own connectivity rather than on the parent.
                if (snapshot.domainChunks.isNotEmpty() && (!receiptWanted || receipt != null)) {
                    runCatching {
                        syncStore.update { st ->
                            st.copy(domainBatch = st.domainBatch?.let { DomainDelivery.published(it) })
                        }
                    }.onFailure { es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not record the domain batch as sent", it) }
                }
            }
            Role.UNPAIRED -> Unit
        }
        // Otherwise the heartbeat, seeing a fresh publish, would wait out its interval before
        // trying a help ask again that never left the phone.
        if (id.role != Role.UNPAIRED && (!receiptWanted || receipt != null)) {
            lastPublishAtMs = System.currentTimeMillis()
        }
        return receipt
    }

    /**
     * Child: what the filter and the rules blocked, for the snapshot.
     *
     * Flushed first, so the report includes the last minute rather than everything up to the
     * previous flush — a publish is exactly the moment the counts are about to be read. Null
     * when nothing has been blocked at all, which is the normal state of a family that has not
     * turned the filter on and costs the message nothing.
     */
    private suspend fun blockReport(today: Long): BlockReport? {
        runCatching { repository.flushBlockCounters() }
        val report = runCatching {
            val domains = repository.blockCounts(BlockKinds.DOMAIN, today)
            val netApps = repository.blockCounts(BlockKinds.NET_APP, today)
            val ruleApps = repository.blockCounts(BlockKinds.RULE_APP, today)
            BlockReport(
                epochDay = today,
                // Summed from the rows rather than kept as a separate counter: the tail is
                // folded, never dropped, so the rows still add up to the truth.
                netToday = domains.sumOf { it.count },
                ruleToday = ruleApps.sumOf { it.count },
                domains = BlockReports.cap(domains.map { BlockCount(it.key, it.count) }),
                netApps = BlockReports.cap(netApps.map { BlockCount(it.key, it.count) }),
                ruleApps = BlockReports.cap(ruleApps.map { BlockCount(it.key, it.count) }),
                recentDays = recentBlockDays(today),
            )
        }.getOrNull() ?: return null
        return report.takeUnless { it.isEmpty() }
    }

    /** Totals for the days before today this device still has, oldest first. */
    private suspend fun recentBlockDays(today: Long): List<DayBlockTotals> {
        val first = today - BlockReports.MAX_RECENT_DAYS
        val rows = repository.blockTotals(first, today - 1)
        return rows.groupBy { it.epochDay }.entries.sortedBy { it.key }.map { (day, kinds) ->
            DayBlockTotals(
                epochDay = day,
                net = kinds.firstOrNull { it.kind == BlockKinds.DOMAIN }?.total ?: 0L,
                rule = kinds.firstOrNull { it.kind == BlockKinds.RULE_APP }?.total ?: 0L,
            )
        }
    }

    /**
     * Child: render and send a batch of the icons the parent asked for — only apps this child
     * actually has, bounded so rendering stays cheap and one message stays under the size cap.
     * The parent re-requests what's still missing, so the backlog drains over a few messages.
     */
    private suspend fun answerIconRequests(requests: List<String>, id: FamilyIdentity) {
        val transport = transport ?: return
        // Rendered and un-renderable are gathered in one pass, and the limit counts only the
        // ones that WORKED. Taking the first eight requests and then encoding them meant a
        // package whose icon cannot be produced consumed a slot every single cycle — and, once
        // it was the only one left, produced an empty batch that was never sent at all. That
        // is the shape of an icon still missing after days.
        val rendered = mutableListOf<AppIconData>()
        val unavailable = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            for (pkg in requests) {
                if (rendered.size >= ICON_RENDER_LIMIT) break
                val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
                // Not installed here is not this child's answer to give: another child may have
                // it, and this one's app list already says it does not.
                if (info == null) continue
                // Two sources, because they can disagree. The application icon is what an app
                // declares about itself, and an app whose install never registered one (a
                // sideload gone sideways, a package restored by an old installer) has nothing
                // to declare — while its launcher activity, the thing the child actually taps,
                // still carries the icon the launcher draws.
                val drawable = runCatching { pm.getApplicationIcon(info) }.getOrNull()
                    ?: runCatching {
                        pm.getLaunchIntentForPackage(pkg)?.resolveActivityInfo(pm, 0)?.loadIcon(pm)
                    }.getOrNull()
                val encoded = drawable?.let { IconStore.encode(it) }
                if (encoded == null) unavailable += pkg else rendered += AppIconData(pkg, encoded)
            }
        }
        val packed = IconSync.pack(rendered)
        // An icon that packing had to skip is one this message cannot carry; it is not a
        // failure of the child, so it is left for the next cycle rather than declared missing.
        if (packed.isEmpty() && unavailable.isEmpty()) return
        if (unavailable.isNotEmpty()) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "cannot render icons for ${unavailable.joinToString()}")
        }
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(id.familyKeyB64))
        // Fit-or-drop: the pack budget is measured pre-envelope, so verify the real wire size
        // like the snapshot does — an oversized publish would be 413-rejected every cycle and
        // silently jam this icon (and everything queued behind it) forever.
        val sealed = syncStore.current().sealsMessages(System.currentTimeMillis())
        val message = IconFit.encode(IconPayload(id.deviceId, packed, unavailable), familyKey, sealed = sealed)
        if (message == null) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "icon message over size budget even with one icon; dropped")
            return
        }
        transport.publish(message)
        extraTargets(id).forEach { it.publish(message) }
    }

    /**
     * Child: gather and publish the health report a [RemoteAction.DIAGNOSE] asked for. Its
     * own message kind (like icons) so the log tail never bloats the regular snapshot;
     * DiagFit trims the log to keep the message under the ntfy size cap.
     */
    suspend fun publishDiagnostics() {
        val id = identityStore.current()
        val transport = transport ?: return
        val s = syncStore.current()
        val locationManager = context.getSystemService(android.location.LocationManager::class.java)
        val payload = DiagPayload(
            deviceId = id.deviceId,
            atMs = System.currentTimeMillis(),
            enforcement = EnforcementBackends.status(context),
            deviceOwner = es.makensi.android.walcott.enforcement.Enforcer(context).isDeviceOwner(),
            usageAccess = UsageAccess.granted(context),
            gpsOn = runCatching {
                locationManager?.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) == true
            }.getOrDefault(false),
            networkLocationOn = LocationSampler(context).networkProviderEnabled(),
            locationPermission = es.makensi.android.walcott.location.LocationPolicy.hasFineLocation(context),
            batteryPercent = batteryPercent(),
            charging = batteryCharging(),
            updateError = es.makensi.android.walcott.update.UpdateErrors.forParent(s.updateError, RemoteAction.oldestParentVersion(s.parentPhones, System.currentTimeMillis(), s.parentAppVersionCode)),
            suspendFailures = es.makensi.android.walcott.enforcement.Enforcer.recentSuspendFailures,
            databaseRebuilt = es.makensi.android.walcott.data.WalcottDatabase.wasRebuilt,
            storageFreeBytes = storageFreeBytes(),
            appVersionCode = BuildConfig.VERSION_CODE,
            appVersionName = BuildConfig.VERSION_NAME,
            sdkInt = Build.VERSION.SDK_INT,
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            securityPatch = Build.VERSION.SECURITY_PATCH.orEmpty(),
            logLines = es.makensi.android.walcott.debug.DebugLog.tail(DIAG_LOG_LINES),
        )
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(id.familyKeyB64))
        val message = DiagFit.encode(payload, familyKey, sealed = s.sealsMessages(System.currentTimeMillis()))
        transport.publish(message)
        extraTargets(id).forEach { it.publish(message) }
    }

    /**
     * Child: publishes the notification log for the window the parent asked about, newest first.
     *
     * [beforeMs] is the page cursor (0 = start at now), and the window reaches back
     * [NotificationLog.RETAIN_HOURS] because that is all this device kept. Returns how many entries
     * were read, for the command's acknowledgement.
     *
     * The two "there is nothing here and this is why" cases are reported rather than answered with
     * an empty list: a family that switched the log on and never granted notification access would
     * otherwise read a silent phone as a quiet day.
     */
    /**
     * Parent: remembers the PIN this phone is about to set on [deviceId] (see [SyncState.lastLockPin]).
     * Written BEFORE the command goes out, so a phone that dies between the two still knows what it
     * asked for — the opposite order loses the number and leaves somebody locked out.
     */
    suspend fun rememberLockPin(deviceId: String, pin: String) {
        syncStore.update { s ->
            s.copy(
                lastLockPin = if (pin.isBlank()) s.lastLockPin - deviceId else s.lastLockPin + (deviceId to pin),
            )
        }
    }

    /**
     * Child: counts one ringer restore, so "this phone was on silent again" is a number the parent
     * can watch grow rather than a moment nobody was there for.
     */
    suspend fun recordRingerRestore() {
        syncStore.update { it.copy(ringerRestores = it.ringerRestores + 1) }
    }

    /**
     * Child: arms the lock-screen escape hatch, if this device can have one. Called where the rules
     * are applied, so a family that never asked for it never registers a token.
     */
    suspend fun armLockReset() {
        lockToken()
    }

    /**
     * Child: applies the parent's lock-screen change and remembers whether the credential now on
     * this phone is one we put there (see [SyncState.lockPinSetByUs]).
     */
    private suspend fun setLockPin(pin: String): es.makensi.android.walcott.enforcement.LockScreen.Result {
        val result = es.makensi.android.walcott.enforcement.LockScreen.apply(context, pin, lockToken())
        if (result == es.makensi.android.walcott.enforcement.LockScreen.Result.DONE) {
            syncStore.update { it.copy(lockPinSetByUs = pin.isNotBlank()) }
        }
        return result
    }

    /**
     * Child: gives the lock screen back, if the one in force is ours.
     *
     * Part of the emergency release, and it has to run while this device is still Device Owner —
     * afterwards nothing can change the credential. Only a lock WE set is removed: a PIN its owner
     * chose is theirs, and taking it off would hand back an unprotected phone nobody asked for.
     *
     * True when a lock this app set is STILL there afterwards — the one thing a release report
     * must name, because the phone that comes out of it cannot be opened by anyone.
     */
    suspend fun handBackLockScreen(): Boolean {
        if (!syncStore.current().lockPinSetByUs) return false
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "emergency release: removing the lock screen this app set")
        val result = es.makensi.android.walcott.enforcement.LockScreen.apply(context, "", lockToken())
        if (result == es.makensi.android.walcott.enforcement.LockScreen.Result.DONE) {
            syncStore.update { it.copy(lockPinSetByUs = false) }
            return false
        }
        es.makensi.android.walcott.debug.DebugLog.e(TAG, "could not remove the lock screen on release: $result")
        return true
    }

    /**
     * This device's lock-screen reset token, minted and registered on first use (see [LockScreen]).
     *
     * Kept device-local, and registered again only when the system no longer holds an active one
     * (see [es.makensi.android.walcott.enforcement.LockScreen.needsRegistration]) — which covers the failure that
     * matters, a platform that forgot the token, without the one registering every time caused: a
     * working token deactivated until the phone's PIN is next typed, on exactly the phones that
     * have a PIN to forget. Whether the SYSTEM has activated it is reported in the snapshot
     * ([ChildSnapshot.lockResetReady]).
     */
    private suspend fun lockToken(): ByteArray? {
        val stored = syncStore.current().lockTokenB64
        val kept = if (stored.isNotBlank()) runCatching { FamilyCrypto.fromB64(stored) }.getOrNull() else null
        val token = kept ?: es.makensi.android.walcott.enforcement.LockScreen.newToken().also {
            syncStore.update { s -> s.copy(lockTokenB64 = FamilyCrypto.toB64(it)) }
        }
        // Mid-release the token must not be re-registered (see LockScreen.register), but the one
        // already registered is exactly what the handback needs to take the lock off.
        if (es.makensi.android.walcott.enforcement.PanicRelease.inProgress) return token
        val register = es.makensi.android.walcott.enforcement.LockScreen.needsRegistration(
            hasOwnToken = kept != null,
            activeNow = es.makensi.android.walcott.enforcement.LockScreen.isActive(context),
        )
        if (!register) return token
        return if (es.makensi.android.walcott.enforcement.LockScreen.register(context, token)) token else null
    }

    suspend fun publishNotifications(arg: String): Int {
        val id = identityStore.current()
        val transport = transport ?: return 0
        val settings = settingsStore.current()
        val query = NotificationQuery.decode(arg)
        val now = System.currentTimeMillis()
        val before = if (query.beforeMs > 0) query.beforeMs else now + 1
        val since = now - java.util.concurrent.TimeUnit.HOURS.toMillis(NotificationLog.RETAIN_HOURS)
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(id.familyKeyB64))

        val enabled = NotificationLog.enabledBy(settings)
        val access = NotificationLog.accessGranted(context)
        val dao = repository.notifications
        val onePackage = query.pkg.isNotBlank()
        val entries = if (enabled && access) {
            runCatching {
                if (onePackage) dao.pageForApp(query.pkg, since, before, NOTIFICATION_PAGE_ROWS)
                else dao.page(since, before, NOTIFICATION_PAGE_ROWS)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val payload = NotificationPayload(
            deviceId = id.deviceId,
            atMs = now,
            entries = entries.map {
                NotificationEntry(atMs = it.postedAtMs, pkg = it.packageName, title = it.title, text = it.text)
            },
            total = if (enabled && access) {
                runCatching {
                    if (onePackage) dao.countForApp(query.pkg, since, before)
                    else dao.countBetween(since, before)
                }.getOrDefault(entries.size)
            } else {
                0
            },
            sinceMs = since,
            pkg = query.pkg,
            noAccess = enabled && !access,
            notEnabled = !enabled,
        )
        val message = NotificationFit.encode(
            payload, familyKey, sealed = syncStore.current().sealsMessages(System.currentTimeMillis()),
        )
        transport.publish(message)
        extraTargets(id).forEach { it.publish(message) }
        es.makensi.android.walcott.debug.DebugLog.i(TAG, "notification log published: ${entries.size} of ${payload.total}")
        return entries.size
    }

    /** Current battery percentage (0–100), or -1 if the platform won't say. */
    /** What this app can still write (the space Android lets it use), or -1 if the platform won't say. */
    private fun storageFreeBytes(): Long = runCatching { context.filesDir.usableSpace }.getOrDefault(-1L)

    /** "Google Pixel 7", or the model alone when it already starts with the maker's name. */
    private fun deviceModel(): String {
        val maker = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return if (maker.isEmpty() || model.startsWith(maker, ignoreCase = true)) {
            model
        } else {
            "${maker.replaceFirstChar { it.titlecase() }} $model"
        }.take(40)
    }

    private fun batteryPercent(): Int =
        runCatching {
            context.getSystemService(android.os.BatteryManager::class.java)
                ?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        }.getOrDefault(-1)

    private fun batteryCharging(): Boolean =
        runCatching {
            context.getSystemService(android.os.BatteryManager::class.java)?.isCharging ?: false
        }.getOrDefault(false)

    /**
     * The level for a last word, read from the sticky [Intent.ACTION_BATTERY_CHANGED] rather than
     * the capacity property. At the moment a phone reports its battery low, the broadcast that
     * announced it carries the level that crossed the mark, while the HAL property has been seen
     * to lag — and does not move at all on the emulator, where the low-battery broadcast is faked.
     * Falls back to the property, then to -1.
     */
    private fun batteryLevelNow(): Int = runCatching {
        val sticky = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val level = sticky?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) level * 100 / scale else batteryPercent()
    }.getOrDefault(batteryPercent())

    /** The active parent signing key: software (new/restored families) or the legacy Keystore. */
    private fun signingKey(id: FamilyIdentity): java.security.PrivateKey =
        if (id.parentPrivateKeyB64.isNotBlank()) {
            FamilyCrypto.privateKeyFromBytes(FamilyCrypto.fromB64(id.parentPrivateKeyB64))
        } else {
            ParentKeystore.privateKey()
        }

    private suspend fun handleIncoming(raw: String, connectedAs: FamilyIdentity, timeSec: Long, relay: String? = null) {
        val decoded = decodeIncoming(raw, connectedAs) ?: return
        noteHeardOn(relay ?: connectedAs.ntfyServer, decoded.message, connectedAs)
        if (relay == null) noteHeardOnPrimary(decoded.message, connectedAs)
        handleDecoded(decoded, connectedAs, timeSec)
    }

    /**
     * Parent: [message] came from a child on this phone's primary (see
     * [SyncState.heardOnPrimaryAtMs]). A phone heard there after a switch began has arrived,
     * whatever it last answered — and one that said it could not, and got there anyway, is no
     * longer stranded on the old relay (which would otherwise be kept open for it for ever).
     */
    private suspend fun noteHeardOnPrimary(message: IncomingMessage, connectedAs: FamilyIdentity) {
        if (connectedAs.role != Role.PARENT) return
        val deviceId = (message as? IncomingMessage.FromChild)?.snapshot?.deviceId ?: return
        val now = System.currentTimeMillis()
        val state = syncStore.current()
        val last = state.heardOnPrimaryAtMs[deviceId] ?: 0L
        val switch = state.relaySwitch?.takeIf { it.to == connectedAs.ntfyServer }
        val arrival = switch != null && last <= switch.startedAtMs
        val unstrand = switch != null && deviceId in state.relayStranded
        if (!arrival && !unstrand && now - last in 0 until HEARD_WRITE_EVERY_MS) return
        syncStore.update {
            it.copy(
                heardOnPrimaryAtMs = it.heardOnPrimaryAtMs + (deviceId to now),
                relayStranded = if (unstrand) it.relayStranded - deviceId else it.relayStranded,
            )
        }
        if (unstrand) es.makensi.android.walcott.debug.DebugLog.i(TAG, "$deviceId reached ${connectedAs.ntfyServer} after all")
    }

    /**
     * Writes down that the family was heard on [relay] (see [SyncState.relayHeardAtMs]): on a
     * child, the parent; on a parent, a child. Ten minutes is fine enough for decisions measured in
     * hours and days, and keeps a busy relay from writing the store on every message.
     */
    private suspend fun noteHeardOn(relay: String, message: IncomingMessage, connectedAs: FamilyIdentity) {
        val counts = when (connectedAs.role) {
            Role.CHILD -> message is IncomingMessage.FromParent
            Role.PARENT -> message !is IncomingMessage.FromParent
            Role.UNPAIRED -> false
        }
        if (!counts) return
        val now = System.currentTimeMillis()
        val last = syncStore.current().relayHeardAtMs[relay] ?: 0L
        if (now - last in 0 until HEARD_WRITE_EVERY_MS) return
        syncStore.update { it.copy(relayHeardAtMs = it.relayHeardAtMs + (relay to now)) }
    }

    /**
     * A backlog read in one go (see [SyncTransport.connect]): decoded whole, then handled in the
     * relay's order with only the newest parent snapshot from each parent phone among it.
     *
     * The older ones are not lost: a parent snapshot carries everything still meant — the rules,
     * the commands still queued, the answers still travelling — so the newest says all of it, and
     * leaves out only what was taken back. Handling them all, oldest first, is what ran a release
     * the family had cancelled on the way to the snapshot that cancelled it.
     */
    private suspend fun handleBacklog(backlog: List<RelayMessage>, connectedAs: FamilyIdentity, relay: String? = null) {
        // A message the relay kept as a file that could not be fetched is a hole in the batch, and
        // it may be a newer parent snapshot — the one that withdrew a command. A snapshot OLDER
        // than a hole therefore runs no commands: the hole may have taken them back. One newer
        // than every hole does, because nothing it could be contradicted by is missing.
        //
        // It used to be the whole batch. On ntfy.sh a large family's snapshots travel as files,
        // and files are kept three hours against twelve for messages, so a phone that spent the
        // night switched off came back to a hole — an old snapshot whose file had expired —
        // and ran nothing at all: not the "locate", not the "ring", not the refusal of a release.
        val newestHole = backlog.filter { it.attachmentUrl.isNotBlank() }.maxOfOrNull { it.timeSec }
        if (newestHole != null) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "a message in the backlog could not be fetched; no commands from anything older")
        }
        val decoded = backlog.mapNotNull { message ->
            runCatching { decodeIncoming(message.body, connectedAs) }.getOrNull()?.let { it to message.timeSec }
        }
        val kept = SyncEngine.newestParentsOf(decoded) { (it.first.message as? IncomingMessage.FromParent)?.snapshot }
        if (kept.size < decoded.size) {
            es.makensi.android.walcott.debug.DebugLog.i(
                TAG, "backlog of ${backlog.size}: handling the newest parent snapshot, skipping ${decoded.size - kept.size} older",
            )
        }
        decoded.lastOrNull { it.first.message is IncomingMessage.FromParent }?.let { noteHeardOn(relay ?: connectedAs.ntfyServer, it.first.message, connectedAs) }
        decoded.lastOrNull { it.first.message !is IncomingMessage.FromParent }?.let { noteHeardOn(relay ?: connectedAs.ntfyServer, it.first.message, connectedAs) }
        if (relay == null) {
            decoded.map { it.first.message }.filterIsInstance<IncomingMessage.FromChild>()
                .distinctBy { it.snapshot.deviceId }
                .forEach { noteHeardOnPrimary(it, connectedAs) }
        }
        for ((message, timeSec) in kept) {
            val commandsAllowed = newestHole == null || timeSec > newestHole
            runCatching { handleDecoded(message, connectedAs, timeSec, commandsAllowed) }
                .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "handling a backlog message failed", it) }
        }
    }

    /** [raw] opened with this family's keys, or null when it is not a message of this family's. */
    private suspend fun decodeIncoming(raw: String, connectedAs: FamilyIdentity): SyncProtocol.Decoded? {
        // The identity as it is NOW, not as it was when the socket was opened. The one that
        // changes underneath a live socket is the parent's signing key, adopted below: read from
        // the connect-time copy, every message after a rotation failed the direct check, went
        // in through the certificate again and counted as a rotation — which is the one thing
        // that switches the replay gate off (see SyncEngine.adoptsPolicy). [connectedAs] is
        // only the fallback for a store that has nothing yet.
        val id = identityStore.current().takeIf { it.familyKeyB64.isNotBlank() } ?: connectedAs
        val familyKey = FamilyCrypto.familyKeyFromBytes(FamilyCrypto.fromB64(id.familyKeyB64))
        val parentPublic = FamilyCrypto.publicKeyFromBytes(FamilyCrypto.fromB64(id.parentPublicKeyB64))
        return SyncProtocol.decodeVerbose(raw, familyKey, parentPublic)
    }

    private suspend fun handleDecoded(
        decoded: SyncProtocol.Decoded,
        connectedAs: FamilyIdentity,
        timeSec: Long,
        commandsAllowed: Boolean = true,
    ) {
        val id = identityStore.current().takeIf { it.familyKeyB64.isNotBlank() } ?: connectedAs
        val message = decoded.message

        // A restored parent proved a key rotation (see KeyRotation): make the new key this
        // child's trust root. The old key died with the old phone, so this is permanent. Only a
        // key that CHANGES is a rotation; the same key proven again is an ordinary message.
        val rotatedKey = decoded.rotatedParentPublicKeyB64?.takeIf { it != id.parentPublicKeyB64 }
        if (rotatedKey != null && id.role == Role.CHILD) {
            identityStore.save(identityStore.current().copy(parentPublicKeyB64 = rotatedKey))
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "adopted rotated parent signing key (parent restored from backup)")
        }

        // Clock-tamper watch (child only): every message carries the server's clock.
        if (id.role == Role.CHILD && timeSec > 0) {
            val ownSnapshot = (message as? IncomingMessage.FromChild)
                ?.snapshot?.takeIf { it.deviceId == id.deviceId }
            val skew = if (ownSnapshot != null) {
                // Only the echo of the publish we are still waiting for says anything: an older
                // publish of ours, replayed after a reconnect, carries a server stamp from
                // before the outage and would read as a clock hours ahead.
                awaitedEcho?.let { (nonce, publishedAt) ->
                    ClockGuard.skewFromOwnEcho(nonce, publishedAt, ownSnapshot.publishNonce, timeSec)
                        ?.also { awaitedEcho = null }
                }
            } else {
                ClockGuard.measuredSkew(ClockGuard.skewMs(System.currentTimeMillis(), timeSec))
            }
            skew?.let { recordClockSkew(it) }
            // The echo of our own publish, and it says the clock is right: the one moment this
            // phone KNOWS its wall clock, so it is where the offline watch is anchored from.
            if (ownSnapshot != null && skew != null && ClockGuard.clears(skew)) anchorClockVerified()
        }

        when {
            id.role == Role.CHILD && message is IncomingMessage.FromParent ->
                applyParentSnapshot(message.snapshot, rotationAdopted = rotatedKey != null, commandsAllowed = commandsAllowed)
            id.role == Role.PARENT && message is IncomingMessage.FromChild -> applyChildSnapshot(message.snapshot, timeSec)
            // A parent hears parent snapshots: its own, echoed back, and its older ones replayed
            // out of the backlog. Almost always nothing to do — and once in a while the thing
            // this family most needs to be told (see noteForeignParent).
            id.role == Role.PARENT && message is IncomingMessage.FromParent -> {
                noteParentBuild(message.snapshot)
                // Signed by the parent key this family trusts, so its plan is the family's: a
                // second parent phone learns the backups and the tokens — a primary's included,
                // without which it would get nothing but 401s. Only a newer edition, so this
                // phone's own snapshots and older ones out of the backlog change nothing.
                adoptRelayPlan(message.snapshot.relayPlan)
                followParentMove(message.snapshot)
                noteForeignParent(message.snapshot)
            }
            id.role == Role.PARENT && message is IncomingMessage.FromChildIcons -> applyIconPayload(message.payload)
            id.role == Role.PARENT && message is IncomingMessage.FromChildDiag -> applyDiagPayload(message.payload)
            id.role == Role.PARENT && message is IncomingMessage.FromChildNotifications ->
                applyNotificationPayload(message.payload)
        }

        // Nothing about an emergency release rides on an incoming message any more. It used to:
        // a notice was banked when a message ARRIVED, which made the countdown a measure of what
        // the family channel happened to deliver rather than of what this phone managed to send.
        // The notices are now sent on an alarm and counted by the relay's receipts (see
        // PanicAlarm), so a refusal arriving here reaches it the ordinary way, as a command.
    }

    /**
     * Mints this phone's parent identity for this family if it has none yet (see
     * [SyncState.parentInstanceId]). Idempotent, and re-reads under the update so two publishes
     * racing at start-up cannot mint two.
     */
    private suspend fun ensureParentInstanceId() {
        if (syncStore.current().parentInstanceId.isNotBlank()) return
        val minted = UUID.randomUUID().toString().take(8)
        syncStore.update { if (it.parentInstanceId.isBlank()) it.copy(parentInstanceId = minted) else it }
    }

    /**
     * Another phone published this family's rules from a restored backup.
     *
     * This is what happens when a household tries to give a second parent a phone: one of them
     * sends the other the backup file — the app has a button for that — and the other restores
     * it. The restore leaps the version counter a million ahead, every child adopts it, and from
     * that moment the FIRST phone's rule edits are refused by every child for ever, because
     * catching up would take a million edits. Nothing said so: its screens went on reporting
     * "sending the latest rule changes" indefinitely.
     *
     * Publishing is deliberately NOT stopped. This phone's rules are already being ignored, so
     * silence would buy nothing, and its commands — freeing a phone above all — are applied by
     * id rather than by version and still work. What is needed is for somebody to be told, and
     * to be given the one action that fixes it: [takeBackControl].
     */
    /** Set while this phone probes a relay another parent phone moved the family to. */
    private val followingMove = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Parent: another parent phone of this family has moved it to another relay (its snapshot's
     * plan names a primary that is not this phone's). This phone follows — probed first, exactly
     * as a child does — instead of going on publishing, as a parent, on a relay the family has
     * left. Not on this phone's own snapshots coming back, and not on a plan older than the one
     * held or older than a move's window, so a move undone since is not followed from a backlog.
     */
    private fun followParentMove(snapshot: ParentSnapshot) {
        val plan = snapshot.relayPlan ?: return
        scope.launch {
            val id = identityStore.current()
            val state = syncStore.current()
            if (id.role != Role.PARENT || snapshot.parentInstanceId.isBlank() || snapshot.parentInstanceId == state.parentInstanceId) return@launch
            val target = RelayServer.normalize(plan.primary, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG) ?: return@launch
            if (target == id.ntfyServer || plan.version < id.relayPlan.version) return@launch
            if (System.currentTimeMillis() - plan.version > RemoteAction.RELAY_MIGRATION_WINDOW_MS) return@launch
            if (!followingMove.compareAndSet(false, true)) return@launch
            try {
                es.makensi.android.walcott.debug.DebugLog.w(TAG, "another parent phone moved this family to $target; following")
                if (relayCarriesFamily(target)) adoptRelay(target)
            } finally {
                followingMove.set(false)
            }
        }
    }

    /**
     * Parent: writes down the build another parent phone of this family runs (see
     * [SyncState.otherParentBuilds]); this phone's own snapshots coming back are not another phone.
     */
    private suspend fun noteParentBuild(snapshot: ParentSnapshot) {
        val state = syncStore.current()
        if (snapshot.parentInstanceId.isBlank() || snapshot.parentInstanceId == state.parentInstanceId) return
        if (snapshot.parentVersionCode <= 0) return
        val now = System.currentTimeMillis()
        val known = state.otherParentBuilds[snapshot.parentInstanceId]
        if (known != null && known.versionCode == snapshot.parentVersionCode && now - known.heardAtMs in 0 until HEARD_WRITE_EVERY_MS) return
        syncStore.update {
            it.copy(
                otherParentBuilds = (it.otherParentBuilds + (snapshot.parentInstanceId to ParentBuild(snapshot.parentVersionCode, now)))
                    .filterValues { build -> now - build.heardAtMs <= RelayFailover.HEARD_WINDOW_MS },
            )
        }
    }

    private suspend fun noteForeignParent(snapshot: ParentSnapshot) {
        val state = syncStore.current()
        if (!SyncEngine.parentSuperseded(state.parentVersion, state.parentInstanceId, snapshot)) return
        // Said once per takeover, not once per re-emit nor once per edit on the other phone: each
        // of those moves its counter, and this is a notification a parent must not learn to swipe
        // away. Only a phone this one has not already been told about is news (see
        // SyncEngine.newTakeover); the rest only keeps the version to outrank up to date.
        val news = SyncEngine.newTakeover(state.supersededAtMs, state.supersededByInstanceId, state.supersededVersion, snapshot)
        if (!news) {
            val by = state.supersededByInstanceId.ifBlank { snapshot.parentInstanceId }
            if (state.supersededVersion >= snapshot.version && by == state.supersededByInstanceId) return
            syncStore.update {
                it.copy(supersededVersion = maxOf(it.supersededVersion, snapshot.version), supersededByInstanceId = by)
            }
            return
        }
        syncStore.update {
            it.copy(
                supersededAtMs = System.currentTimeMillis(),
                supersededVersion = maxOf(it.supersededVersion, snapshot.version),
                supersededByInstanceId = snapshot.parentInstanceId,
                supersededByChildren = false,
                // A new phone taking over is a new question, even for a parent who left the family
                // with the last one.
                handedOverAtMs = 0,
            )
        }
        es.makensi.android.walcott.debug.DebugLog.w(
            TAG,
            "another phone is publishing this family's rules at version ${snapshot.version}, " +
                "ours is ${state.parentVersion}: this phone's edits no longer reach the children",
        )
        SyncNotifications.notifyFamilyTakenOver(context, familyLabel())
    }

    /**
     * Take this family back from the phone that restored its backup: publish above that phone's
     * counter so the children follow this one again.
     *
     * The other phone finds out the same way this one did — it hears a snapshot a leap above its
     * own and raises its own card — so the two cannot silently disagree about who is in charge.
     * Whoever taps last wins, which is the honest answer when two people share one credential.
     */
    suspend fun takeBackControl() {
        val state = syncStore.current()
        if (state.supersededAtMs == 0L) return
        val version = SyncEngine.takeoverVersion(state.parentVersion, state.supersededVersion)
        syncStore.update {
            // The rules are re-stamped at the new version: a child on the other phone's rules
            // has adopted more than our old stamp and must not read as running ours.
            it.copy(
                parentVersion = version, policyVersion = 0,
                supersededAtMs = 0, supersededVersion = 0, supersededByChildren = false,
                supersededByInstanceId = "", handedOverAtMs = 0,
            )
        }
        es.makensi.android.walcott.debug.DebugLog.w(TAG, "taking this family back at version $version")
        SyncNotifications.cancelFamilyTakenOver(context)
        publishSelf()
    }

    /**
     * Stop the alarm: the family is being managed from the other phone on purpose.
     *
     * The takeover itself is NOT forgotten. Clearing it used to leave this phone looking like the
     * family's manager again: its rule edits went out at a version every child refuses, its
     * screens counted them as confirmed (the children run rules past its counter), and "Take it
     * back" was gone with the card. So this phone is marked as having handed the family over:
     * the screens say so wherever rules are edited, never confirm an edit, and keep the way back.
     */
    suspend fun dismissSupersededNotice() {
        syncStore.update { if (it.supersededAtMs > 0) it.copy(handedOverAtMs = System.currentTimeMillis()) else it }
        SyncNotifications.cancelFamilyTakenOver(context)
    }

    /** Parent: file the health report, newest first, for the child's health-reports screen. */
    private suspend fun applyDiagPayload(payload: DiagPayload) {
        syncStore.update { s ->
            // A report stored by a parent build that only kept the last one still counts as the
            // oldest entry of the new history; filing over it is what retires that field.
            val legacy = s.diagReports[payload.deviceId]?.let { listOf(StoredDiag(it)) }.orEmpty()
            val previous = s.diagHistory[payload.deviceId] ?: legacy
            // The same report twice is one report. ntfy replays its backlog on every reconnect,
            // so a message we already filed comes back around: without this the archive grew a
            // second copy of it, and the screen — which keys its rows by that instant — died on
            // the duplicate key the moment the parent opened it.
            if (previous.any { it.report.atMs == payload.atMs }) return@update s
            // Stamped on arrival — see StoredDiag for why the version row needs the date.
            val filed = StoredDiag(payload, BuildConfig.VERSION_CODE)
            s.copy(
                diagHistory = s.diagHistory +
                    (payload.deviceId to (listOf(filed) + previous).take(MAX_DIAG_HISTORY)),
                diagReports = s.diagReports - payload.deviceId,
            )
        }
    }

    /**
     * Parent: file a page of notifications a device just sent.
     *
     * Pages accumulate rather than replace, because that is what "load older" means — the parent
     * asked for the 24 h window, got what fitted, and asked again for what came before it. Bounded
     * at [MAX_NOTIFICATION_PAGES] and de-duplicated by the instant the page was taken, since the
     * relay replays its backlog on reconnect and a page filed twice would put every notification on
     * the screen twice.
     */
    private suspend fun applyNotificationPayload(payload: NotificationPayload) {
        syncStore.update { s ->
            val previous = s.notificationPages[payload.deviceId].orEmpty()
            if (previous.any { it.atMs == payload.atMs }) return@update s
            s.copy(
                notificationPages = s.notificationPages +
                    (payload.deviceId to (listOf(payload) + previous).take(MAX_NOTIFICATION_PAGES)),
            )
        }
    }

    /**
     * Parent: cache the icons a child just sent. If apps still lack icons, re-publish so the
     * next request goes out promptly — that request→answer→request loop drains the enrollment
     * burst quickly and then falls silent (empty requests cost nothing).
     */
    private suspend fun applyIconPayload(payload: IconPayload) {
        if (payload.unavailable.isNotEmpty()) {
            // Stamped rather than remembered for good: the ask resumes a day later (see
            // IconSync.suppressed). Pruned to what the children still report having, so an app
            // that is uninstalled and put back also gets its chance immediately.
            val shown = syncStore.current().children.flatMap { c -> c.apps.map { it.packageName } }.toSet()
            val nowMs = System.currentTimeMillis()
            syncStore.update { state ->
                val stamped = state.iconsUnrenderable + payload.unavailable.associateWith { nowMs }
                state.copy(iconsUnrenderable = stamped.filterKeys { it in shown })
            }
            // Said out loud on the parent too: the child logs why it failed, but the parent is
            // where the blank icon is actually being looked at.
            es.makensi.android.walcott.debug.DebugLog.w(
                TAG,
                "child cannot render icons for ${payload.unavailable.joinToString()}; asking again in a day",
            )
        }
        var stored = 0
        for (icon in payload.icons) {
            if (iconStore.has(icon.packageName)) continue
            val bytes = IconStore.decodeBase64(icon.webpB64) ?: continue
            // A stored-but-undecodable file would count as "cached" forever (never re-requested,
            // never rendered), so only bytes that actually decode to a bitmap are kept.
            if (IconStore.toBitmap(bytes) == null) continue
            if (iconStore.store(icon.packageName, bytes)) stored++
        }
        if (stored == 0) return
        iconsCached.value = iconsCached.value + 1 // nudge the UI to re-read the cache
        val after = syncStore.current()
        val shown = after.children.flatMap { c -> c.apps.map { it.packageName } }
        val stillMissing = IconSync.toRequest(
            shown,
            iconStore.cachedAmong(shown) + IconSync.suppressed(after.iconsUnrenderable, System.currentTimeMillis()),
        )
        if (stillMissing.isNotEmpty()) publishSelf()
    }

    /** Bumps whenever new icons land, so the app list recomposes and re-reads the disk cache. */
    val iconsCached = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Cached icon bytes for [pkg], or null if not fetched yet (parent-side render). */
    fun iconBytes(pkg: String): ByteArray? = iconStore.read(pkg)

    /**
     * Applied one at a time, because the replay gate below is a read-modify-write.
     *
     * Two parent snapshots arriving close together used to be applied concurrently: both read
     * the same `appliedParentVersion`, both decided they were newer than it, and both wrote —
     * so the LAST WRITE won rather than the highest version. The child could end up enforcing
     * the older policy while reporting it had applied the newer one, and nothing would correct
     * it until the parent next edited a rule.
     *
     * Not a rare shape, either. Every resolution, command and bonus publishes its own snapshot,
     * so a parent answering a request while a rule edit goes out produces two in the same
     * instant — and a child reconnecting with a `since=` cursor is handed the whole backlog at
     * once, which is the common case rather than the exotic one.
     */
    private val parentSnapshotMutex = Mutex()

    private suspend fun applyParentSnapshot(snapshot: ParentSnapshot, rotationAdopted: Boolean, commandsAllowed: Boolean = true) =
        parentSnapshotMutex.withLock { applyParentSnapshotLocked(snapshot, rotationAdopted, commandsAllowed) }

    private suspend fun applyParentSnapshotLocked(
        snapshot: ParentSnapshot,
        rotationAdopted: Boolean,
        commandsAllowed: Boolean = true,
    ) {
        val id = identityStore.current()
        // Replay gate: an old captured envelope is still validly signed, so freshness must
        // come from the version counter (see SyncEngine.adoptsPolicy). Everything below the
        // rules — commands, resolutions, bonuses, icon/locate requests — stays idempotent by
        // its own ids and keeps processing regardless, since re-emits reuse a version.
        // A policy this device couldn't read is an emergency: everything is unclassified, so
        // everything is blocked, and the version gate would reject every re-emit (they reuse
        // the version) until the parent happened to edit a rule. Adopt the next snapshot
        // whatever its version — the parent's copy is the truth we lost.
        val recoveringPolicy = settingsStore.consumeCorruption()
        if (recoveringPolicy) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "local policy was unreadable; re-adopting the parent's")
        }
        val newRulesAdopted = recoveringPolicy || SyncEngine.adoptsPolicy(
            snapshot.version, appliedBaseline(syncStore.current(), id), rotationAdopted,
        )
        // Adopt the parent's rules, flattened to this child's slice. Prefer the parent's
        // PIN; keep the local one while none has synced yet (old parent, or first snapshot
        // not arrived — until then a locally created PIN still guards the gate).
        val incoming = if (newRulesAdopted) {
            runCatching { json.decodeFromString(PolicySettings.serializer(), snapshot.policyJson) }.getOrNull()
        } else {
            null
        }
        if (incoming != null) {
            // Over an unreadable store too: the parent's copy is the truth this device lost.
            settingsStore.update(overUnreadable = true) { local ->
                incoming.resolveForChild(id.childId).copy(
                    pinHash = incoming.pinHash ?: local.pinHash,
                    pinSalt = incoming.pinSalt ?: local.pinSalt,
                )
            }
        }
        // Adopted means DECODED, not merely "newer than what we had".
        //
        // Unknown fields are not the risk — the decoder ignores them, which is what makes a new
        // rule type land harmlessly on an old child. A field whose TYPE changed is, and that is
        // precisely the non-additive change the project rules warn about. When that happens the
        // decode returns null, the rules above are not applied — and the version was recorded as
        // adopted anyway. The child then ran the OLD rules while telling the parent it was on the
        // new version, so the parent's screen said "up to date", every subsequent re-emit was
        // refused by the version gate for reusing a version this device claimed to have, and
        // nothing anywhere said otherwise. Failing to adopt has to look like failing to adopt.
        val rulesAdopted = newRulesAdopted && incoming != null
        if (newRulesAdopted && incoming == null) {
            es.makensi.android.walcott.debug.DebugLog.e(
                TAG,
                "could not read the parent's rules (v${snapshot.version}); staying on the ones we have",
            )
        }

        val deviceId = id.deviceId
        val s = syncStore.current()

        // Whether this snapshot still speaks for the phone that published it. One older than a
        // snapshot already seen from that phone carries commands it has since taken back — a
        // release cancelled, a phone written off as stolen — replayed out of the relay's backlog
        // (see SyncEngine.commandsLive). Written down before anything below acts on it, and only
        // when it moves: a re-emit every fifteen minutes is not worth a rewrite of the store.
        val seen = SyncEngine.seenBaseline(s.parentSeenTopic, id.topic, s.parentSeenVersions)
        val live = commandsAllowed && SyncEngine.commandsLive(snapshot.version, seen[snapshot.parentInstanceId])
        val seenNext = SyncEngine.seenAfter(seen, snapshot.parentInstanceId, snapshot.version, rotationAdopted)
        if (seenNext != s.parentSeenVersions || s.parentSeenTopic != id.topic) {
            syncStore.update { it.copy(parentSeenVersions = seenNext, parentSeenTopic = id.topic) }
        }
        if (!live) {
            es.makensi.android.walcott.debug.DebugLog.i(
                TAG, "parent snapshot v${snapshot.version} is older than one already seen; running none of its commands",
            )
        }
        if (live) {
            // The parent is alive and still speaking for its phone: what the update canary waits on.
            val now = System.currentTimeMillis()
            if (now - s.lastParentSnapshotAtMs !in 0 until HEARD_WRITE_EVERY_MS) {
                syncStore.update { it.copy(lastParentSnapshotAtMs = now) }
            }
            // The family's relays, before the commands: an instruction to move to a relay that
            // needs a token is useless to a phone that does not have the token yet. Only from a
            // snapshot that passes the replay gate, and only a newer edition (see RelayPlan).
            adoptRelayPlan(snapshot.relayPlan)
            // How many phones share the relay's allowance, for the routine floor (see FamilyQuota).
            if (snapshot.familyDevices > 0 && snapshot.familyDevices != s.familyDevices) {
                syncStore.update { it.copy(familyDevices = snapshot.familyDevices) }
            }
        }

        // Track the parent app's build for the update canary. Monotonic max, so a replayed
        // older parent snapshot can't yank a child's already-allowed target back down.
        if (snapshot.parentVersionCode > s.parentAppVersionCode) {
            syncStore.update {
                it.copy(parentAppVersionCode = maxOf(it.parentAppVersionCode, snapshot.parentVersionCode))
            }
        }
        // And per parent phone, for sealing (see RemoteAction.childSeals): only from a snapshot
        // that still speaks for its phone (a replayed old one must not lower what sealing sees),
        // written when the build or the version moves, and otherwise every few minutes at most.
        val heardNow = System.currentTimeMillis()
        val heardBefore = s.parentPhones[snapshot.parentInstanceId]
        if (live && (
                heardBefore == null || snapshot.parentVersionCode > heardBefore.versionCode ||
                    snapshot.version > heardBefore.version ||
                    heardNow - heardBefore.heardAtMs !in 0 until HEARD_WRITE_EVERY_MS
                )
        ) {
            syncStore.update {
                it.copy(
                    parentPhones = RemoteAction.heardParentPhone(
                        it.parentPhones, snapshot.parentInstanceId, snapshot.parentVersionCode, heardNow, snapshot.version,
                    ),
                )
            }
        }

        // Mark off the domain slices the parent confirmed. Doing this before the publishes below
        // means a batch that just completed stops riding the very next message.
        if (snapshot.domainAcks.isNotEmpty() && s.domainBatch != null) {
            syncStore.update { st ->
                st.copy(domainBatch = st.domainBatch?.let { DomainDelivery.acked(it, snapshot.domainAcks) })
            }
            // Send the next slices on the back of the confirmation rather than waiting out the
            // nudge interval: each round moves the batch forward, so a long selection lands in
            // seconds instead of a minute, which is the difference between the parent seeing it
            // while they are still looking and finding it later.
            val next = syncStore.current().domainBatch
            val progressed = (next?.ackedIndexes?.size ?: 0) > s.domainBatch.ackedIndexes.size
            if (progressed && next != null && !next.delivered && !next.abandoned) publishSelf()
        }

        // Remote fixes from the parent (update now, re-apply policy, nudge for permissions).
        // Run before the grants below so a device whose enforcement had lapsed is repaired
        // first; each command publishes its own acknowledgement.
        // Nothing may follow a release: the stores it just wiped would be written back into
        // existence by the bookkeeping below, on a device that is no longer part of any family.
        if (live && applyCommands(snapshot, deviceId)) return

        // On-demand: answer a fresh "locate now" addressed to this device. After the commands, not
        // before: a fix can take forty seconds, and a refusal of an emergency release queued
        // behind it could arrive after the phone had stopped listening for one.
        val locReq = if (live) SyncEngine.freshLocationRequest(snapshot, deviceId, s.appliedLocationRequestMs) else null
        if (locReq != null) {
            // Background location rides entirely on the location-typed foreground service (the
            // background permission is deliberately denied — see LocationPolicy), so a service
            // that is down, or that lost the race for its location type at start-up, is a phone
            // that cannot be found. Ask for both to be repaired before giving up on the fix.
            runCatching { es.makensi.android.walcott.enforcement.EnforcementService.start(context, recheck = true) }
            val sampler = LocationSampler(context)
            // Two tries, because the first one is what warms a cold GPS up. One attempt was the
            // difference between "indoors for a moment" and "this phone cannot be located".
            val fix = sampler.currentFix() ?: sampler.currentFix()
            if (fix != null) repository.recordLocation(fix)
            syncStore.update {
                // The request is marked answered either way, so the parent's pending list can't
                // fossilize on a phone with no sky. But "I tried and there was nothing" must not
                // look identical to "here you are", which until now it did.
                it.copy(
                    appliedLocationRequestMs = locReq.requestedAtMs,
                    lastLocateFailedMs = if (fix == null) System.currentTimeMillis() else it.lastLocateFailedMs,
                )
            }
            if (fix == null) {
                es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not answer a locate request with a fix")
                // The parent is waiting, so the sampler's own backoff (up to sixteen minutes
                // after a run of misses) is the wrong pace for the next try.
                es.makensi.android.walcott.location.LocationAlarm.retrySoon(context)
            }
            publishSelf()
        }

        // Answer the parent's app-icon requests for apps this child has (a bounded trickle).
        if (snapshot.iconRequests.isNotEmpty()) runCatching { answerIconRequests(snapshot.iconRequests, id) }

        // Record which rules version this child now runs, and echo it promptly so the
        // parent's "updating rules…" indicator clears (a re-emit would take minutes). A policy
        // that would not decode leaves this alone deliberately: the indicator stays lit, the
        // next re-emit is retried rather than refused, and the parent can see something is wrong.
        if (rulesAdopted) {
            syncStore.update {
                it.copy(
                    appliedParentVersion =
                        SyncEngine.rebasedPolicyVersion(snapshot.version, appliedBaseline(it, id), rotationAdopted),
                    appliedParentTopic = id.topic,
                    appliedPolicyStamp = snapshot.policyVersion,
                )
            }
        }
        // Echoed at once only when the rules themselves changed (see SyncEngine.echoesAdoption):
        // every ring, locate and answer is a new version too, and an echo from every phone of the
        // family for each was most of what a busy family spent of the relay's daily allowance.
        // A rule set that would not decode, or a broken local copy being recovered, is said at once.
        val echo = newRulesAdopted &&
            (recoveringPolicy || !rulesAdopted || SyncEngine.echoesAdoption(snapshot.policyVersion, s.appliedPolicyStamp))

        // Apply resolutions to our pending requests and asks, idempotently.
        // The asks held only in memory too (a full phone, see unrecordedAsks): an answer to one
        // would otherwise never count as fresh, and "on my way" would never reach the screen.
        val pendingIds = s.pendingRequests.map { it.requestId }.toSet() +
            asksWithUnrecorded(s.pendingAsks, unrecordedAsks.value).map { it.requestId }
        val freshResolutions = SyncEngine.newResolutions(snapshot, pendingIds, s.appliedResolutionIds)
        for (resolution in freshResolutions) {
            if (!resolution.approved) continue
            if (resolution.grantedMinutes > 0) {
                val req = s.pendingRequests.firstOrNull { it.requestId == resolution.requestId }
                if (req != null) repository.grantExtraMinutes(req.categoryId, resolution.grantedMinutes.toLong())
            }
        }

        // Apply bonuses addressed to this device, idempotently.
        val freshBonuses = SyncEngine.newBonuses(
            snapshot, deviceId, s.appliedBonusIds, todayEpochDay = java.time.LocalDate.now().toEpochDay(),
        )
        for (bonus in freshBonuses) {
            if (bonus.minutes > 0) repository.grantExtraMinutes(bonus.categoryId, bonus.minutes.toLong())
        }

        if (freshResolutions.isEmpty() && freshBonuses.isEmpty()) {
            if (echo) publishSelf()
            return
        }
        // The child home tells the child what was answered — a denial or a surprise bonus
        // must not just silently vanish or appear.
        val summary = SyncEngine.latestResolutionSummary(
            freshResolutions, s.pendingRequests, asksWithUnrecorded(s.pendingAsks, unrecordedAsks.value),
        )
        val noticeFromResolution = summary?.let {
            NoticeEntry(
                kind = if (it.categoryId.isNotEmpty()) "time" else it.kind,
                approved = it.approved,
                minutes = it.grantedMinutes,
                categoryId = it.categoryId,
                text = it.text,
                atMs = System.currentTimeMillis(),
            )
        }
        val noticeFromBonus = freshBonuses.lastOrNull { it.minutes > 0 }?.let {
            NoticeEntry(
                kind = "bonus", approved = true, minutes = it.minutes,
                categoryId = it.categoryId, atMs = System.currentTimeMillis(),
            )
        }

        val resolvedIds = freshResolutions.map { it.requestId }.toSet()
        val bonusIds = freshBonuses.map { it.id }.toSet()
        unrecordedAsks.value = unrecordedAsks.value.filterNot { it.requestId in resolvedIds }
        unrecordedReceipts.value = unrecordedReceipts.value - resolvedIds
        syncStore.update {
            it.copy(
                pendingRequests = it.pendingRequests.filterNot { r -> r.requestId in resolvedIds },
                pendingAsks = it.pendingAsks.filterNot { a -> a.requestId in resolvedIds },
                askReceipts = it.askReceipts - resolvedIds,
                appliedResolutionIds = SyncState.rememberApplied(it.appliedResolutionIds, resolvedIds),
                appliedBonusIds = SyncState.rememberApplied(it.appliedBonusIds, bonusIds),
                lastNotice = noticeFromResolution ?: noticeFromBonus ?: it.lastNotice,
            )
        }
        // The pending list shrank (and possibly the rules changed): tell the parent now.
        publishSelf()
    }

    /**
     * The parent's "update now", run outside the command lock and answered twice: "checking" when
     * it starts (see [RemoteAction.DETAIL_UPDATE_CHECKING]) and the outcome here, under the same
     * command id, so the parent's screen goes from the one to the other.
     *
     * It used to run inside [applyCommands], whose lock is held by the single reader of every
     * message from the parent. A download on a weak signal can take ten minutes, and for all of
     * them no rule, no granted minute, no refusal of an emergency release was read — and a release
     * waits only so long to hear one before it goes ahead.
     */
    private suspend fun finishForcedUpdate(command: RemoteCommand) {
        val outcome = runCatching { es.makensi.android.walcott.update.Updater(context).checkAndUpdate(force = true) }
            .onFailure { es.makensi.android.walcott.debug.DebugLog.e(TAG, "forced update failed", it) }
            .getOrDefault(es.makensi.android.walcott.update.UpdateCheckOutcome.TRANSIENT_FAILURE)
        val (ok, detail) = RemoteCommandRunner.updateDetail(outcome)
        val ack = CommandAck(
            id = command.id,
            action = command.action,
            ok = ok,
            detail = detail,
            completedAtMs = System.currentTimeMillis(),
            arg = command.arg,
        )
        // Only over its own first answer: a command run since then has the newer word. Decided
        // inside the write, so a command acknowledged in the meantime cannot be written over.
        fun stillLatest(stored: CommandAck?) =
            listOfNotNull(unrecordedAck, stored).maxByOrNull { it.completedAtMs }?.id == command.id
        var wrote = false
        val stored = runCatching {
            syncStore.update {
                if (!stillLatest(it.lastCommandAck)) {
                    it
                } else {
                    wrote = true
                    it.copy(lastCommandAck = ack, childVersion = it.childVersion + 1)
                }
            }
        }
        when {
            stored.isFailure && stillLatest(runCatching { syncStore.current().lastCommandAck }.getOrNull()) ->
                unrecordedAck = ack
            stored.isSuccess && wrote -> unrecordedAck = null
            else -> return
        }
        runCatching { publishSelf() }
    }

    /**
     * Runs any remote commands addressed to this device. Each is marked applied *before* it
     * runs, so a command that kills the process midway (an update install restarts us) can't
     * loop forever; the parent sees the missing acknowledgement instead.
     *
     * Serialized under [commandMutex] and re-reading the applied set inside it, because every
     * incoming message is handled in its own coroutine: when ntfy replays the backlog after a
     * reconnect, the same parent snapshot can be in flight twice, and a check-then-act on a
     * stale set would run an APK install concurrently with itself.
     */
    /** Returns true when the last thing it did was hand this device back (nothing may follow). */
    private suspend fun applyCommands(snapshot: ParentSnapshot, deviceId: String): Boolean = commandMutex.withLock {
        var forcedUpdate: RemoteCommand? = null
        val runner by lazy {
            RemoteCommandRunner(
                context,
                repository,
                openInstallForPush = { pkg, id, label -> openInstallForPush(pkg, id, label) },
                publishDiagnostics = { publishDiagnostics() },
                denyPanic = { requestId -> denyPanic(requestId) },
                removeApp = { pkg -> removeAppNow(pkg) },
                allowApp = { pkg -> allowAppNow(pkg) },
                setLockPin = { pin -> setLockPin(pin) },
                publishNotifications = { arg -> publishNotifications(arg) },
                setLiveTracking = { minutes -> startLiveTracking(minutes) },
                endInstallWindow = { endInstallExemption() },
                // MediaPlayer and its timers live on the main thread; the command does not.
                ringNow = { seconds ->
                    withContext(Dispatchers.Main) { es.makensi.android.walcott.enforcement.Ringer.start(context, seconds) }
                },
                ringStop = {
                    withContext(Dispatchers.Main) {
                        es.makensi.android.walcott.enforcement.Ringer.stop(context, "the parent asked")
                    }
                },
                setLostMode = { on, message -> if (on) enableLostMode(message) else disableLostMode() },
                allowInstalls = { durationMs -> allowInstallsFor(durationMs) },
                removeOtherSpace = { serial ->
                    es.makensi.android.walcott.enforcement.OtherSpaces.remove(context, serial).also {
                        // Said at once rather than at the next watchdog pass: the card on the
                        // parent's phone is waiting on exactly this.
                        runCatching { recordOtherSpaces(es.makensi.android.walcott.enforcement.OtherSpaces.read(context)) }
                    }
                },
                probeRelay = { server -> relayCarriesFamily(server) },
                // Not inside this lock: the download can take minutes, and the lock is held by the
                // only reader of everything the parent sends (see finishForcedUpdate). Started
                // once its first answer is stored, below, so the outcome can only come after it.
                startUpdate = { command -> forcedUpdate = command },
            )
        }
        val before = syncStore.current()
        // The command's age is judged on the clock the relay vouches for, not the one the child
        // can set: a phone moved half an hour forward refused every lock-screen PIN as expired,
        // and one moved back took last week's ring as fresh (see ClockGuard).
        val nowCorrected = System.currentTimeMillis() - before.effectiveClockSkewMs
        val applied = before.appliedCommandIds + commandsRunUnrecorded
        // A refusal of the emergency release goes first, whatever its place in the queue: the
        // release listens for one only so long (see releaseAfterListening), and a relay probe or
        // anything else slow ahead of it must not use that time up. Stable, so the rest keep
        // their order.
        val queued = SyncEngine.newCommands(snapshot, deviceId, applied, before.appliedCommandMarks)
            .sortedBy { if (it.action == RemoteAction.DENY_PANIC) 0 else 1 }
        for (command in queued) {
            // Re-check under the lock: a concurrent handler may have claimed it since.
            if (command.id in syncStore.current().appliedCommandIds || command.id in commandsRunUnrecorded) continue
            // A phone whose storage is full refuses this write, and when it was allowed to throw
            // no command ran at all — not a release, not an update, not the diagnosis that would
            // have said why. Remembered in memory instead: the cost is a command that may run
            // again if the process restarts before the disk has room, and every command is safe
            // to repeat or expires on its own.
            runCatching {
                syncStore.update {
                    it.copy(
                        appliedCommandIds = SyncState.rememberApplied(it.appliedCommandIds, listOf(command.id)),
                        appliedCommandMarks = SyncEngine.markApplied(it.appliedCommandMarks, command, snapshot.parentInstanceId),
                    )
                }
            }.onFailure {
                es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not record ${command.action} as run; remembering it in memory", it)
                commandsRunUnrecorded = (commandsRunUnrecorded + command.id).toList().takeLast(UNRECORDED_COMMANDS_KEPT).toSet()
            }
            val ack = runner.run(command, nowMs = nowCorrected)
            unrecordedAck = runCatching { syncStore.update { it.copy(lastCommandAck = ack, childVersion = it.childVersion + 1) } }
                .fold(onSuccess = { null }, onFailure = {
                    es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not record the ${command.action} answer; sending it from memory", it)
                    ack
                })
            forcedUpdate?.let { update ->
                forcedUpdate = null
                scope.launch { finishForcedUpdate(update) }
            }
            // The release is run HERE, after its acknowledgement is on the wire, and it is the
            // last thing this device ever does on this channel: the teardown wipes the sync
            // state and closes the transport, so an ack published afterwards would go nowhere
            // and the parent would be left unable to tell a freed phone from a dead one. Waited
            // on, not merely sent: the fire-and-forget publish only hands the message to a socket,
            // and the teardown closes that socket a moment later. No receipt is logged, not
            // obeyed — the parent asked, and freeing the phone does not depend on the channel.
            if (command.action == RemoteAction.RELEASE_DEVICE && ack.ok) {
                if (publishSelfForReceipt() == null) {
                    es.makensi.android.walcott.debug.DebugLog.w(TAG, "the release acknowledgement got no receipt; releasing anyway")
                }
                es.makensi.android.walcott.enforcement.PanicRelease.releaseDevice(context)
                return@withLock true
            }
            publishSelf()
            // Same ordering discipline, milder consequence: the acknowledgement above went out on
            // the relay the parent is still listening to, and only now does this device stop
            // listening to it.
            if (command.action == RemoteAction.SET_RELAY && ack.ok) {
                adoptRelay(command.arg)
            }
        }
        // Older than one of their kind already run from the same phone: not run, but answered, so
        // the parent's queue lets go of them instead of showing them pending for a week. After the
        // live ones: an answer that waits on a receipt must not hold up a refusal of a release.
        for (command in SyncEngine.supersededCommands(snapshot, deviceId, applied, before.appliedCommandMarks)) {
            if (command.id in syncStore.current().appliedCommandIds || command.id in commandsRunUnrecorded) continue
            es.makensi.android.walcott.debug.DebugLog.i(TAG, "${command.action} ${command.id} is older than one already run; answering expired")
            val ack = CommandAck(
                id = command.id, action = command.action, ok = false,
                detail = RemoteAction.DETAIL_EXPIRED, completedAtMs = nowCorrected, arg = command.arg,
            )
            val recorded = runCatching {
                syncStore.update {
                    it.copy(
                        appliedCommandIds = SyncState.rememberApplied(it.appliedCommandIds, listOf(command.id)),
                        lastCommandAck = ack,
                        childVersion = it.childVersion + 1,
                    )
                }
            }.isSuccess
            if (!recorded) {
                commandsRunUnrecorded = (commandsRunUnrecorded + command.id).toList().takeLast(UNRECORDED_COMMANDS_KEPT).toSet()
                unrecordedAck = ack
            }
            publishSelf()
        }
        false
    }

    /** A feed entry for [snapshot]'s child (see [ParentEvent]); recorded beside each alert. */
    private fun event(type: String, snapshot: ChildSnapshot, detail: String = "", count: Int = 0) = ParentEvent(
        id = UUID.randomUUID().toString(),
        atMs = System.currentTimeMillis(),
        type = type,
        childId = snapshot.childId,
        childName = snapshot.displayName,
        detail = detail,
        count = count,
    )

    private suspend fun applyChildSnapshot(snapshot: ChildSnapshot, relayTimeSec: Long = 0) = childSnapshotMutex.withLock {
        applyChildSnapshotLocked(snapshot, relayTimeSec)
    }

    private suspend fun applyChildSnapshotLocked(snapshot: ChildSnapshot, relayTimeSec: Long = 0) {
        val before = syncStore.current()
        // When the phone SAID this, by the relay's clock — not when this phone got round to reading
        // it. A parent reading a night's backlog at breakfast used to stamp a phone that went quiet
        // eleven hours ago as heard from just now, and its "unreachable" alert came a day late.
        val now = System.currentTimeMillis()
        val heardAtMs = if (relayTimeSec > 0) minOf(now, relayTimeSec * 1000) else now
        // Alerts are the only thing that leaves this family's screens, so on a device holding
        // several families they say which one they came from. The feed doesn't need it — each
        // family has its own — and neither does a device with a single family, where the suffix
        // would be pure noise (familyLabel returns null there).
        val family = familyLabel()
        // Naming the device too when the child has more than one: every alert below is about a
        // device (its battery, its filter, its silence), and "Ana" alone does not say which.
        val siblings = before.children.filterNot { it.deviceId == snapshot.deviceId } + snapshot
        val who = SyncNotifications.who(SyncNotifications.deviceOwner(context, snapshot.displayName, snapshot, siblings), family)
        val prevRequestIds = before.children.flatMap { it.requests }.map { it.requestId }.toSet()
        val prevAskIds = before.children.flatMap { it.asks }.map { it.requestId }.toSet()
        // How long since this phone was last heard, so a parent that was off for weeks takes the
        // next snapshot rather than reading its counter as a forgery (see mergeChild).
        val sinceLastHeardMs = before.lastSeen[snapshot.deviceId]
            ?.let { System.currentTimeMillis() - it } ?: 0L
        val merged = SyncEngine.mergeChild(
            before.children.associateBy { it.deviceId }, snapshot, sinceLastHeardMs,
        ).values.toList()
        // A child that acknowledged a command has run it: drop it from the queue so it isn't
        // carried in every subsequent parent snapshot.
        // Only for a command that was actually SENT to this device. Child messages are not
        // signed, so anybody holding the family key can publish as any deviceId — and every
        // child can read every command id out of the parent snapshot it decrypts. Without the
        // deviceId check, one forged message retires another phone's command from the queue:
        // the refusal of an emergency release above all, which the parent's screen then reports
        // as delivered while the child never heard it.
        val ackedId = snapshot.lastCommand?.id
            ?.takeIf { id -> before.commands.none { it.id == id } || before.commands.any { it.id == id && it.deviceId == snapshot.deviceId } }
        // The ack of a command still in the queue is its completion — feed-worthy exactly once.
        // From the device it was sent to, for the same reason as ackedId below: any holder of the
        // family key can publish as any device, and a line on the wall saying another phone's
        // command succeeded is a lie the parent would act on.
        //
        // Not an "update now" that has only started (RemoteAction.DETAIL_UPDATE_CHECKING): that
        // first answer takes the command out of the queue, but the wall waits for the outcome,
        // which comes later under the same id and is recognised by following the "checking" this
        // device last reported. Counted at the first answer, every update read as done — the
        // failed download and the full phone included.
        val previousAck = before.children.firstOrNull { it.deviceId == snapshot.deviceId }?.lastCommand
        val ackCompleted = snapshot.lastCommand?.takeIf { ack ->
            ack.detail != RemoteAction.DETAIL_UPDATE_CHECKING &&
                (
                    before.commands.any { it.id == ack.id && it.deviceId == snapshot.deviceId } ||
                        (previousAck?.id == ack.id && previousAck.detail == RemoteAction.DETAIL_UPDATE_CHECKING)
                    )
        }
        // Whose day is being filed under, and whether this device can believe it. A child's clock
        // can be wrong — or moved deliberately, which is a thing this app blocks apps over — and
        // the reported day is the ANCHOR the ledgers' windows are measured from: believing 2099
        // would drop a month of accumulated history in one write (see UsageLedger.believableDay).
        val parentToday = LocalDate.now().toEpochDay()
        val ledgerDay = UsageLedger.believableDay(snapshot.epochDay, parentToday)
        if (ledgerDay == null) {
            es.makensi.android.walcott.debug.DebugLog.w(
                TAG,
                "${snapshot.deviceId} reports day ${snapshot.epochDay} against our $parentToday; " +
                    "not filing its counters until its clock agrees with a calendar",
            )
        }

        // Fold this snapshot's usage into the per-child daily ledger (see UsageLedger), and into
        // this device's own, which is what lets a child's two devices add up (UsageLedger.combined).
        val ledgerKey = UsageLedger.keyOf(snapshot.childId, snapshot.deviceId)
        val deviceLedgerKey = UsageLedger.deviceKeyOf(snapshot.childId, snapshot.deviceId)
        val deviceLedger = if (deviceLedgerKey == null) null else ledgerDay?.let {
            UsageLedger.merge(
                before.usageHistory[deviceLedgerKey].orEmpty(), snapshot.history, it, snapshot.usage.sumOf { e -> e.seconds },
            )
        }
        val deviceByApp = if (deviceLedgerKey == null) null else ledgerDay?.let {
            UsageLedger.mergeByApp(before.usageByApp[deviceLedgerKey].orEmpty(), snapshot.history, it, snapshot.usage)
        }
        // Untouched rather than merged when the day is not believable: what is already on file is
        // a month of real history, and the alternative to leaving it alone is losing it.
        val ledger = ledgerDay?.let {
            UsageLedger.merge(
                before.usageHistory[ledgerKey].orEmpty(),
                snapshot.history,
                it,
                snapshot.usage.sumOf { entry -> entry.seconds },
            )
        }
        val byApp = ledgerDay?.let {
            UsageLedger.mergeByApp(
                before.usageByApp[ledgerKey].orEmpty(),
                snapshot.history,
                it,
                snapshot.usage,
            )
        }
        // The same for what was blocked. Pruning is part of the merge, so the ledger is trimmed
        // by the act of being written to rather than by a job somebody has to remember to run.
        val blocks = ledgerDay?.let { day ->
            snapshot.blocks?.let {
                BlockLedger.merge(before.blockLedgers[ledgerKey] ?: BlockLedger.Ledger(), it, day)
            }
        }
        // A phone the parent was told had gone quiet has just spoken. Announced here rather than
        // from the hourly worker because this is the moment it happens, and a recovery reported an
        // hour late is one the parent has already gone looking for (see Staleness.recoveryKeys).
        val recoveryKeys = Staleness.recoveryKeys(snapshot.deviceId, snapshot.childId, before.staleNotifiedLastSeen)
        // Null when this child had never reported at all: there is no silence to measure, only a
        // first arrival.
        val silence = before.lastSeen[snapshot.deviceId]
            ?.let { java.time.Duration.ofMillis((System.currentTimeMillis() - it).coerceAtLeast(0)) }
        // A short gap is not news in either direction, so the return of one is not either — the
        // alert is retired quietly and nothing is posted (see Staleness.worthAnnouncingReturn).
        val announceReturn = recoveryKeys.isNotEmpty() && Staleness.worthAnnouncingReturn(silence?.toMillis())
        if (recoveryKeys.isNotEmpty()) {
            es.makensi.android.walcott.debug.DebugLog.i(
                TAG,
                "${snapshot.deviceId} is back after ${silence ?: "never reporting"}" +
                    if (announceReturn) "" else " (too short to be worth saying)",
            )
            // Whether or not it is announced, the alarm it answers goes: the phone is here.
            SyncNotifications.cancelStale(context, snapshot.deviceId)
        }
        if (announceReturn) {
            SyncNotifications.notifyChildBack(
                context, who, silence?.humanizeSilence(), snapshot.deviceId, snapshot.childId,
            )
        }

        // Track when this device's install window was first seen open, so the hourly reminder
        // can count "open for an hour" from reality rather than from worker cadence.
        val installWindowOpen = snapshot.installExemptionUntilMs > System.currentTimeMillis()
        syncStore.update {
            it.copy(
                children = merged,
                lastSeen = it.lastSeen + (snapshot.deviceId to maxOf(it.lastSeen[snapshot.deviceId] ?: 0L, heardAtMs)),
                commands = if (ackedId != null) it.commands.filterNot { c -> c.id == ackedId } else it.commands,
                usageHistory = (if (ledger != null) it.usageHistory + (ledgerKey to ledger) else it.usageHistory)
                    .let { h -> if (deviceLedger != null && deviceLedgerKey != null) h + (deviceLedgerKey to deviceLedger) else h },
                usageByApp = (if (byApp != null) it.usageByApp + (ledgerKey to byApp) else it.usageByApp)
                    .let { h -> if (deviceByApp != null && deviceLedgerKey != null) h + (deviceLedgerKey to deviceByApp) else h },
                blockLedgers = if (blocks != null) it.blockLedgers + (ledgerKey to blocks) else it.blockLedgers,
                installWindowSeen = when {
                    installWindowOpen && snapshot.deviceId !in it.installWindowSeen ->
                        it.installWindowSeen + (snapshot.deviceId to System.currentTimeMillis())
                    !installWindowOpen -> it.installWindowSeen - snapshot.deviceId
                    else -> it.installWindowSeen
                },
                installWindowRemindedAt = if (installWindowOpen) {
                    it.installWindowRemindedAt
                } else {
                    it.installWindowRemindedAt - snapshot.deviceId
                },
                // Dropped here, so the NEXT outage alerts again rather than being deduped
                // against an alert the parent has already been told is over.
                staleNotifiedLastSeen = it.staleNotifiedLastSeen - recoveryKeys,
            ).let { s ->
                // The wall is the durable record behind an alert; an unannounced return has none
                // to be the record of.
                if (announceReturn) s.plusEvent(event(ParentEvent.TYPE_BACK, snapshot)) else s
            }.let { s ->
                if (ackCompleted == null) {
                    s
                } else {
                    s.plusEvent(
                        event(
                            ParentEvent.TYPE_REMOTE_DONE, snapshot,
                            detail = ackCompleted.action, count = if (ackCompleted.ok) 1 else 0,
                        ),
                    )
                }
            }
        }

        // The open-window nag is stateful on screen too: drop it the moment the window closes.
        if (!installWindowOpen && snapshot.deviceId in before.installWindowSeen) {
            SyncNotifications.cancelInstallWindowOpen(context, snapshot.deviceId)
        }

        // A device that could not follow the family to a new relay is written down by id, and kept
        // until it moves: read off its last acknowledgement, it was forgotten the moment any other
        // command was answered, and the old relay — the only one it can hear — was let go.
        val relayAck = snapshot.lastCommand?.takeIf { it.action == RemoteAction.SET_RELAY }
        if (relayAck != null) {
            // Unless it has been heard on this phone's relay since: its last answer is then out of
            // date, not the truth (see noteHeardOnPrimary).
            val arrived = snapshot.deviceId in heardOnSince(syncStore.current(), identityStore.current().ntfyServer)
            val stranded = !relayAck.ok && relayAck.detail == RemoteAction.DETAIL_RELAY_UNREACHABLE && !arrived
            if (stranded != (snapshot.deviceId in before.relayStranded)) {
                syncStore.update {
                    it.copy(relayStranded = if (stranded) it.relayStranded + snapshot.deviceId else it.relayStranded - snapshot.deviceId)
                }
            }
        }
        // A device saying it has moved relay — answering THIS move, not one before it — is written
        // down for good, and may have been the last one the parent was waiting for.
        val movedHere = relayAck?.ok == true && before.commands.any {
            it.id == relayAck.id && it.deviceId == snapshot.deviceId && it.action == RemoteAction.SET_RELAY
        }
        if (movedHere && snapshot.deviceId !in before.relayMoved) {
            syncStore.update { it.copy(relayMoved = it.relayMoved + snapshot.deviceId) }
        }
        if (relayAck?.ok == true) {
            runCatching { closeMigrationIfDone() }
                .onFailure { es.makensi.android.walcott.debug.DebugLog.w(TAG, "could not close the migration", it) }
        }

        // A device that acknowledged its release is already tearing itself down and will never
        // publish again (see RemoteAction.RELEASE_DEVICE). Let it go here, or the parent keeps a
        // row for a phone that was freed on purpose — and starts alerting, days later, that it
        // has not been heard from. The feed entry recorded above is what remains of it.
        // And it has to answer a release THIS parent asked for, of THIS device. One forged
        // message would otherwise drop a sibling's row — the console for a phone that is still
        // fully enforced — along with the alerts that would have said it had gone quiet.
        val releaseAck = snapshot.lastCommand
            ?.takeIf { it.action == RemoteAction.RELEASE_DEVICE && it.ok }
            ?.takeIf { ack ->
                before.commands.any {
                    it.id == ack.id && it.deviceId == snapshot.deviceId &&
                        it.action == RemoteAction.RELEASE_DEVICE
                }
            }
        if (releaseAck != null) {
            es.makensi.android.walcott.debug.DebugLog.w(TAG, "${snapshot.deviceId} confirmed its release; letting it go")
            SyncNotifications.cancelForDevice(context, snapshot.deviceId)
            removeChildDevice(snapshot.deviceId)
            return
        }

        // A second phone for a child this family already has one for. The supported way to
        // enrol is a factory-reset phone, which is exactly when the deviceId cannot be kept —
        // so a replaced phone arrives as a NEW row beside the old one, and every screen and
        // every action would go on addressing the phone that is gone (see
        // SyncEngine.currentDevices). Said once, and only for a child in the registry: an
        // orphan device belongs to nobody and has nothing to replace.
        val replacedDevices = before.children
            .filter { it.childId.isNotBlank() && it.childId == snapshot.childId && it.deviceId != snapshot.deviceId }
        if (replacedDevices.isNotEmpty() && snapshot.deviceId !in before.replacementNotified) {
            SyncNotifications.notifyDeviceReplaced(context, who, snapshot.deviceId, snapshot.childId)
            syncStore.update {
                it.copy(replacementNotified = it.replacementNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_DEVICE_REPLACED, snapshot))
            }
            es.makensi.android.walcott.debug.DebugLog.w(
                TAG,
                "${snapshot.childId} now has ${replacedDevices.size + 1} phones on file; " +
                    "newest is ${snapshot.deviceId}",
            )
        }

        // Alert once when a child reports enforcement is inactive (not Device Owner and no
        // accessibility blocker); clear the flag when it recovers so a later lapse re-alerts.
        val nowInactive = snapshot.enforcement == EnforcementStatus.NONE
        if (nowInactive && snapshot.deviceId !in before.enforcementNotified) {
            SyncNotifications.notifyEnforcementInactive(context, who, snapshot.deviceId, snapshot.childId)
            syncStore.update {
                it.copy(enforcementNotified = it.enforcementNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_UNPROTECTED, snapshot))
            }
        } else if (!nowInactive && snapshot.enforcement != EnforcementStatus.UNKNOWN &&
            snapshot.deviceId in before.enforcementNotified
        ) {
            syncStore.update { it.copy(enforcementNotified = it.enforcementNotified - snapshot.deviceId) }
        }

        // Alert when a child loses full Device Owner protection but a weaker backend remains
        // (the NONE alert above misses that downgrade). The version guard mirrors mergeChild's
        // accept rule so a replayed older snapshot can't fake a transition.
        val prevChild = before.children.firstOrNull { it.deviceId == snapshot.deviceId }

        // A different app than the approved one landed during an install window and was
        // removed on the spot. Loud and specific: the parent sees exactly WHICH app was tried.
        val wrongAppAck = snapshot.lastCommand
            ?.takeIf { it.detail == RemoteAction.DETAIL_WRONG_APP_REMOVED && it.arg.isNotBlank() }
        if (wrongAppAck != null &&
            (prevChild?.lastCommand?.completedAtMs ?: 0L) != wrongAppAck.completedAtMs
        ) {
            SyncNotifications.notifyWrongApp(
                context, who, wrongAppAck.arg, snapshot.deviceId, snapshot.childId,
            )
            syncStore.update {
                it.plusEvent(event(ParentEvent.TYPE_WRONG_APP, snapshot, detail = wrongAppAck.arg))
            }
        }
        // Apps that turned up on the child without approval (see InstallGuard). The child has
        // already suspended them and is already removing them, so this alert is not a request
        // for permission: it names the app, and offers the one call that is the parent's —
        // let it stay. One notification per app, so two offenders don't overwrite each other.
        //
        // Guarded by the same version rule mergeChild accepts on, or a replayed older snapshot
        // would resurrect a case the parent has already answered.
        if (prevChild == null || snapshot.version >= prevChild.version) {
            val quarantinedBefore = prevChild?.unauthorized.orEmpty().map { it.pkg }.toSet()
            for (entry in snapshot.unauthorized) {
                if (entry.pkg in quarantinedBefore) continue
                val name = entry.label.ifBlank { entry.pkg }
                SyncNotifications.notifyUnauthorizedApp(
                    context, who, name, entry.pkg, snapshot.deviceId, snapshot.childId,
                    installer = entry.installer,
                    holdUntilMs = entry.holdUntilMs,
                    systemComponent = entry.systemComponent,
                    // The same gate the extra-time answers use: a family that turned the app
                    // lock on asked for a gate in front of decisions, and "let it stay" is one.
                    quickAnswer = !identityStore.current().appLock,
                )
                syncStore.update {
                    it.plusEvent(event(ParentEvent.TYPE_WRONG_APP, snapshot, detail = name))
                }
            }
            // Case closed on the child (removed, or allowed): take the alert down with it.
            val stillQuarantined = snapshot.unauthorized.map { it.pkg }.toSet()
            for (pkg in quarantinedBefore - stillQuarantined) {
                runCatching {
                    androidx.core.app.NotificationManagerCompat.from(context)
                        .cancel(UnauthorizedAppReceiver.notificationId(snapshot.deviceId, pkg))
                }
            }
        }

        if (prevChild?.enforcement == EnforcementStatus.DEVICE_OWNER &&
            snapshot.enforcement != EnforcementStatus.DEVICE_OWNER &&
            snapshot.enforcement != EnforcementStatus.UNKNOWN &&
            snapshot.version >= prevChild.version
        ) {
            SyncNotifications.notifyEnforcementDegraded(context, who, snapshot.deviceId, snapshot.childId)
            syncStore.update { it.plusEvent(event(ParentEvent.TYPE_PROTECTION_DEGRADED, snapshot)) }
        }

        // The child asked to be released from Walcott (see PanicProtocol). The loudest thing a
        // family can be told: one alert per two-hourly notice — that drum-beat IS the protocol's
        // guarantee that a living parent finds out — each carrying a one-tap refusal. Keyed by
        // request id AND checkpoint so a re-started request alerts again and a re-emitted
        // snapshot doesn't.
        val panic = snapshot.panic
        val panicKey = panic?.let { "${it.id}@${it.checkpoints}" }
        // The same version guard the two branches above carry, and it was missing from the one
        // that matters most: without it a REPLAYED older snapshot — no key needed beyond the
        // family's — took down the alert for a countdown that was still running.
        val panicCurrent = prevChild == null || snapshot.version >= prevChild.version
        if (panic != null && before.panicAlerted[snapshot.deviceId] != panicKey) {
            val released = panic.checkpoints >= PanicProtocol.REQUIRED_CHECKPOINTS
            SyncNotifications.notifyPanicRequest(
                context, who, panic, snapshot.deviceId, snapshot.childId,
            )
            syncStore.update {
                it.copy(panicAlerted = it.panicAlerted + (snapshot.deviceId to panicKey!!))
                    .plusEvent(
                        event(
                            if (released) ParentEvent.TYPE_PANIC_RELEASED else ParentEvent.TYPE_PANIC_REQUEST,
                            snapshot, detail = panic.id, count = PanicProtocol.remainingCheckpoints(panic),
                        ),
                    )
            }
        } else if (panic == null && panicCurrent && snapshot.deviceId in before.panicAlerted) {
            // Withdrawn by the child, refused, or killed by the connectivity rule. Either way
            // the parent deserves the closing line as much as the alarm.
            //
            // And the alarm itself has to go. Only the Refuse button in the shade ever took it
            // down, so every other ending left a standing "asking to be released, 22 h left"
            // alert whose one action now answers `no_request` — the shade insisting a countdown
            // is running against a phone that stopped asking hours ago.
            runCatching {
                androidx.core.app.NotificationManagerCompat.from(context)
                    .cancel(SyncNotifications.panicNotifId(snapshot.deviceId))
            }
            // Said out loud, not just written to the wall. The countdown's whole guarantee is
            // that a living parent finds out, and an alarm that ends by disappearing is the one
            // ending nobody notices — including the ending a forged "no longer asking" message
            // would produce, an hour at a time, against a phone that is still counting down.
            //
            // Except after this parent's own refusal, which is the ending they already know about.
            // Read from this phone's own queue and never from the snapshot: a forged message can
            // claim to have acknowledged a refusal, but it cannot put one in this queue.
            val refusedHere = before.commands.any {
                it.deviceId == snapshot.deviceId && it.action == RemoteAction.DENY_PANIC
            }
            if (!refusedHere) {
                SyncNotifications.notifyPanicStopped(context, who, snapshot.deviceId, snapshot.childId)
            }
            syncStore.update {
                it.copy(panicAlerted = it.panicAlerted - snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_PANIC_CANCELLED, snapshot))
            }
        }

        // Alert once when usage access is off (budgets silently stop counting); re-alert on relapse.
        val usageOff = !snapshot.usageAccessOn
        if (usageOff && snapshot.deviceId !in before.usageAccessNotified) {
            SyncNotifications.notifyUsageAccessLost(context, who, snapshot.deviceId, snapshot.childId)
            syncStore.update {
                it.copy(usageAccessNotified = it.usageAccessNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_USAGE_ACCESS_OFF, snapshot))
            }
        } else if (!usageOff && snapshot.deviceId in before.usageAccessNotified) {
            syncStore.update { it.copy(usageAccessNotified = it.usageAccessNotified - snapshot.deviceId) }
        }

        // An enrollment that stopped at the QR: the device is paired and publishing, and the
        // permissions its rules need were never granted. Only the clock is started here — the
        // reminder itself is the hourly worker's (see SetupReminder), because this runs on every
        // check-in and the parent must not be told every half hour. Recovering clears both, so a
        // phone set up properly is never mentioned again and a later lapse starts fresh.
        val setupPending = snapshot.setupUnmet.isNotEmpty()
        val pendingSince = before.setupPendingSince[snapshot.deviceId] ?: 0L
        if (setupPending && pendingSince == 0L) {
            syncStore.update {
                it.copy(
                    setupPendingSince = it.setupPendingSince + (snapshot.deviceId to System.currentTimeMillis()),
                )
            }
        } else if (!setupPending && pendingSince != 0L) {
            // Worth a line of its own: it is the answer to the reminder, and the only positive
            // confirmation a parent ever gets that the phone in someone else's hands is ready.
            syncStore.update {
                it.copy(
                    setupPendingSince = it.setupPendingSince - snapshot.deviceId,
                    setupRemindedAt = it.setupRemindedAt - snapshot.deviceId,
                ).plusEvent(event(ParentEvent.TYPE_SETUP_DONE, snapshot))
            }
        }

        // A child on rules newer than anything this phone has published refuses every rule this
        // phone sends (see SyncEngine.childAhead) — and every screen here read it as "up to date".
        // Said, once per version, with the same remedy as a takeover: publish above it.
        if (SyncEngine.childAhead(before.parentVersion, snapshot.appliedPolicyVersion) &&
            snapshot.appliedPolicyVersion > before.supersededVersion
        ) {
            val alreadySaid = before.supersededAtMs > 0
            syncStore.update {
                it.copy(
                    supersededAtMs = if (it.supersededAtMs > 0) it.supersededAtMs else System.currentTimeMillis(),
                    supersededVersion = maxOf(it.supersededVersion, snapshot.appliedPolicyVersion),
                    supersededByChildren = if (it.supersededAtMs > 0) it.supersededByChildren else true,
                )
            }
            es.makensi.android.walcott.debug.DebugLog.w(
                TAG,
                "${snapshot.deviceId} runs rules at ${snapshot.appliedPolicyVersion}, above this phone's " +
                    "${before.parentVersion}: this phone's edits no longer reach it",
            )
            if (!alreadySaid) SyncNotifications.notifyFamilyTakenOver(context, familyLabel(), byChildren = true)
        }

        // Behind means behind on the RULES: every action moves the counter, and a child that
        // missed a ring has nothing to catch up on (see SyncEngine.rulesVersion).
        val rulesVersion = SyncEngine.rulesVersion(before.parentVersion, before.policyVersion)
        republishIfBehind(snapshot, rulesVersion)
        noteFamilyRelayQuota()

        // The child has caught up with the parent's rules. Recorded so the detail screen can say
        // "up to date, confirmed at X" instead of leaving the parent to read meaning into the
        // ABSENCE of a warning — which is also what a child that has never reported looks like.
        // Only a version that actually moved forward counts, so a re-emitted snapshot can't
        // restamp the time and make a stale confirmation look fresh.
        val confirmedBefore = before.policyConfirmedVersion[snapshot.deviceId] ?: 0L
        if (snapshot.appliedPolicyVersion > confirmedBefore) {
            // Crossing the current rules, once: a child stepping on through actions that did
            // not touch the rules has nothing new to say on the wall.
            val caughtUp = confirmedBefore < rulesVersion &&
                SyncEngine.rulesConfirmed(snapshot.appliedPolicyVersion, rulesVersion, before.parentVersion)
            syncStore.update {
                it.copy(
                    policyConfirmedVersion =
                        it.policyConfirmedVersion + (snapshot.deviceId to snapshot.appliedPolicyVersion),
                    policyConfirmedAtMs =
                        it.policyConfirmedAtMs + (snapshot.deviceId to System.currentTimeMillis()),
                ).let { s ->
                    // Only worth a line on the wall once they are actually current: a child
                    // stepping through a backlog of versions is one event, not four.
                    if (caughtUp) s.plusEvent(event(ParentEvent.TYPE_RULES_APPLIED, snapshot)) else s
                }
            }
        }

        // The rules ask for a DNS filter and the tunnel isn't up: the blocked domains are
        // resolving normally and nothing else says so — publishing keeps working, the child
        // looks healthy. One alert per outage; the recovery clears it so a relapse re-alerts.
        val filterDown = snapshot.webFilterExpected && !snapshot.webFilterOn
        if (filterDown && snapshot.deviceId !in before.webFilterNotified) {
            SyncNotifications.notifyWebFilterDown(context, who, snapshot.deviceId, snapshot.childId)
            syncStore.update {
                it.copy(webFilterNotified = it.webFilterNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_WEB_FILTER_DOWN, snapshot))
            }
        } else if (!filterDown && snapshot.deviceId in before.webFilterNotified) {
            // Worth a line of its own: "the filter is running again" is the answer to the
            // question the alert asked, and without it the feed only ever records failures.
            syncStore.update {
                it.copy(webFilterNotified = it.webFilterNotified - snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_WEB_FILTER_BACK, snapshot))
            }
        }

        // The phone opened itself because Walcott kept dying on it (see CrashBreaker): every app is
        // open and no rule applies until the next build, or until the parent re-applies them. Said
        // once, loudly, and the closing line when the rules are back.
        val safeMode = snapshot.safeModeSinceMs > 0
        if (safeMode && snapshot.deviceId !in before.safeModeNotified) {
            SyncNotifications.notifySafeMode(context, who, snapshot.deviceId, snapshot.childId)
            syncStore.update {
                it.copy(safeModeNotified = it.safeModeNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_SAFE_MODE, snapshot))
            }
        } else if (!safeMode && snapshot.deviceId in before.safeModeNotified) {
            syncStore.update {
                it.copy(safeModeNotified = it.safeModeNotified - snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_SAFE_MODE_OVER, snapshot))
            }
        }

        // The child app died of an uncaught exception since the last snapshot. Counted
        // cumulatively by the child, so the news is the GROWTH — that needs no reset handshake
        // and a re-emitted snapshot can't raise it twice. The version guard mirrors mergeChild's
        // accept rule so a replayed older snapshot can't manufacture one either. A child seen
        // for the first time raises nothing: its tally is history this parent never lived.
        val newCrashes = if (prevChild == null || snapshot.version < prevChild.version) {
            0
        } else {
            snapshot.crashTotal - prevChild.crashTotal
        }
        if (newCrashes > 0) {
            SyncNotifications.notifyChildCrashed(
                context, who, newCrashes, snapshot.deviceId, snapshot.childId,
            )
            syncStore.update {
                it.plusEvent(event(ParentEvent.TYPE_CHILD_CRASHED, snapshot, count = newCrashes))
            }
        }

        // Alert once when mock (spoofed) fixes appear in the trail; clear when it's clean again.
        val hasMock = snapshot.locations.any { it.mock }
        if (hasMock && snapshot.deviceId !in before.mockLocationNotified) {
            SyncNotifications.notifyMockLocation(context, who, snapshot.deviceId, snapshot.childId)
            syncStore.update {
                it.copy(mockLocationNotified = it.mockLocationNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_MOCK_LOCATION, snapshot))
            }
        } else if (!hasMock && snapshot.deviceId in before.mockLocationNotified) {
            syncStore.update { it.copy(mockLocationNotified = it.mockLocationNotified - snapshot.deviceId) }
        }

        // Low battery: warn once when a child drops below 20% unplugged (it may die and go
        // silent); clear only past the recover mark or once charging, so it can't flap.
        val alreadyLow = snapshot.deviceId in before.lowBatteryNotified
        if (HealthAlerts.shouldAlertLowBattery(snapshot.batteryPercent, snapshot.charging, alreadyLow)) {
            SyncNotifications.notifyLowBattery(
                context, who, snapshot.batteryPercent, snapshot.deviceId, snapshot.childId,
            )
            syncStore.update {
                it.copy(lowBatteryNotified = it.lowBatteryNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_LOW_BATTERY, snapshot, count = snapshot.batteryPercent))
            }
        } else if (alreadyLow && HealthAlerts.clearsLowBattery(snapshot.batteryPercent, snapshot.charging)) {
            syncStore.update { it.copy(lowBatteryNotified = it.lowBatteryNotified - snapshot.deviceId) }
        }

        // Nearly-full storage: the phone can no longer save what it is told (rules, answers,
        // updates), and from here that only ever looked like a child gone quiet. Once per episode.
        val storageAlerted = snapshot.deviceId in before.lowStorageNotified
        if (HealthAlerts.shouldAlertLowStorage(snapshot.storageFreeBytes, storageAlerted)) {
            SyncNotifications.notifyLowStorage(context, who, snapshot.storageFreeBytes, snapshot.deviceId, snapshot.childId)
            syncStore.update {
                it.copy(lowStorageNotified = it.lowStorageNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_LOW_STORAGE, snapshot, count = (snapshot.storageFreeBytes / (1024 * 1024)).toInt()))
            }
        } else if (storageAlerted && HealthAlerts.clearsLowStorage(snapshot.storageFreeBytes)) {
            syncStore.update { it.copy(lowStorageNotified = it.lowStorageNotified - snapshot.deviceId) }
        }

        // The phone's last word before going quiet (see LastGasp): said once per word, however
        // many times the snapshot carrying it is re-emitted, and forgotten once the phone is back.
        val gasp = snapshot.lastGasp
        if (gasp != null && before.lastGaspNoted[snapshot.deviceId] != gasp.atMs) {
            // Only a SHUTDOWN is announced on its own. A battery word arrives alongside the level
            // that produced it, so the low-battery alert below is already telling the parent about
            // that phone in the same breath — two notifications a minute apart about one battery
            // is how an alert stops being read. Nothing announces a phone being switched off,
            // and that is the one a family cannot otherwise tell from a phone that broke.
            if (gasp.kind == LastGasp.KIND_SHUTDOWN) {
                LastGaspText.describe(context, gasp)?.let { word ->
                    SyncNotifications.notifyLastGasp(
                        context, who, word, snapshot.deviceId, snapshot.childId, hasFix = gasp.fix != null,
                    )
                }
            }
            syncStore.update {
                it.copy(lastGaspNoted = it.lastGaspNoted + (snapshot.deviceId to gasp.atMs))
                    .plusEvent(
                        event(
                            ParentEvent.TYPE_LAST_GASP, snapshot,
                            detail = gasp.kind, count = gasp.batteryPercent,
                        ),
                    )
            }
        } else if (gasp == null && snapshot.deviceId in before.lastGaspNoted) {
            syncStore.update { it.copy(lastGaspNoted = it.lastGaspNoted - snapshot.deviceId) }
        }

        // Lost mode as the PHONE reports it. The command's ack says a command ran; this says the
        // phone is locked down (or free again), which is what the wall should record.
        val wasLost = before.children.firstOrNull { it.deviceId == snapshot.deviceId }?.lostMode == true
        if (snapshot.lostMode != wasLost) {
            syncStore.update {
                it.plusEvent(event(ParentEvent.TYPE_LOST_MODE, snapshot, count = if (snapshot.lostMode) 1 else 0))
            }
        }

        // Enforcement self-test gap: the child looked healthy but the OS wasn't actually
        // suspending what the rules block. One alert per outage; clears when a later
        // self-test passes so a relapse re-alerts.
        val hasGap = snapshot.enforcementGaps.isNotEmpty()
        if (hasGap && snapshot.deviceId !in before.selfTestNotified) {
            SyncNotifications.notifyEnforcementGap(
                context, who, snapshot.enforcementGaps.size, snapshot.deviceId, snapshot.childId,
            )
            syncStore.update {
                it.copy(selfTestNotified = it.selfTestNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_ENFORCEMENT_GAP, snapshot, count = snapshot.enforcementGaps.size))
            }
        } else if (!hasGap && snapshot.deviceId in before.selfTestNotified) {
            // The recovery matters as much as the failure on the feed: "blocking works again".
            syncStore.update {
                it.copy(selfTestNotified = it.selfTestNotified - snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_ENFORCEMENT_GAP_CLEARED, snapshot))
            }
        }

        // Clock tamper: the child's clock disagrees with the sync server far beyond drift —
        // the bedtime/budget bypass when the date-time restriction isn't on. One-shot with
        // hysteresis (ClockGuard) so a skew hovering at the threshold can't flap.
        val alreadyClockAlerted = snapshot.deviceId in before.clockTamperNotified
        if (ClockGuard.shouldAlert(snapshot.clockSkewMs, alreadyClockAlerted)) {
            SyncNotifications.notifyClockTamper(
                context, who, snapshot.clockSkewMs, snapshot.deviceId, snapshot.childId,
            )
            syncStore.update {
                it.copy(clockTamperNotified = it.clockTamperNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_CLOCK_TAMPER, snapshot, detail = snapshot.clockSkewMs.toString()))
            }
        } else if (alreadyClockAlerted && ClockGuard.clears(snapshot.clockSkewMs)) {
            syncStore.update { it.copy(clockTamperNotified = it.clockTamperNotified - snapshot.deviceId) }
        }

        // Network (Wi-Fi/cell) location off: indoor tracking silently stops. Alert once,
        // clear when it comes back. Defaults true, so legacy children never false-alarm.
        val netLocOff = !snapshot.networkLocationOn
        if (netLocOff && snapshot.deviceId !in before.networkLocationNotified) {
            SyncNotifications.notifyNetworkLocationOff(context, who, snapshot.deviceId, snapshot.childId)
            syncStore.update {
                it.copy(networkLocationNotified = it.networkLocationNotified + snapshot.deviceId)
                    .plusEvent(event(ParentEvent.TYPE_INDOOR_LOCATION_OFF, snapshot))
            }
        } else if (!netLocOff && snapshot.deviceId in before.networkLocationNotified) {
            syncStore.update { it.copy(networkLocationNotified = it.networkLocationNotified - snapshot.deviceId) }
        }

        // Notify about newly installed apps that have no limit of their own. They are not blocked
        // by being new — an app with no assignment is allowed, subject to the windows and the day's
        // total like every other; the install guard is what blocks one, and it says so itself. The
        // first pass only seeds the seen-set from existing data so updating the app doesn't flood
        // the parent.
        val assignedPackages = settingsStore.current().assignments.keys
        if (!before.seenAppsSeeded) {
            val known = merged.flatMap { it.apps }.map { it.packageName }.toSet() + assignedPackages
            syncStore.update { it.copy(seenAppPackages = it.seenAppPackages + known, seenAppsSeeded = true) }
        } else {
            val newApps = snapshot.apps.filter {
                it.packageName !in before.seenAppPackages && it.packageName !in assignedPackages
            }
            // The install guard has already put its own apps in front of the parent, loudly and
            // with the two buttons that answer them (see notifyUnauthorizedApp above). Telling
            // the same parent "a new app was installed" about the same package is the same news
            // twice — and the switch that would silence the second one is offered only to
            // families that DON'T police installs, which is precisely not this one. Still
            // remembered as seen, so allowing it later isn't announced as a fresh arrival.
            val quarantined = snapshot.unauthorized.map { it.pkg }.toSet()
            val worthTelling = newApps.filterNot { it.packageName in quarantined }
            if (newApps.isNotEmpty()) {
                // Always advance the seen-set (so turning the alert on later doesn't flood);
                // only post the notification when the parent opted to be told. The feed entry
                // is unconditional — an app the family has not decided about is worth a trace.
                if (worthTelling.isNotEmpty() && settingsStore.current().newAppAlerts) {
                    SyncNotifications.notifyNewApp(
                        context, who, worthTelling.first().label, worthTelling.size - 1, snapshot.deviceId,
                    )
                }
                syncStore.update {
                    val seen = it.copy(seenAppPackages = it.seenAppPackages + newApps.map { a -> a.packageName })
                    if (worthTelling.isEmpty()) {
                        seen
                    } else {
                        seen.plusEvent(
                            event(
                                ParentEvent.TYPE_NEW_APP, snapshot,
                                detail = worthTelling.first().label, count = worthTelling.size - 1,
                            ),
                        )
                    }
                }
            }
        }

        // The child's own account of what the rules did (bedtime starting, an app running out).
        // Folded in by id, so a re-emitted snapshot repeats nothing; kinds this build doesn't
        // know are skipped rather than shown as a blank line.
        val knownEventIds = before.events.map { it.id }.toSet()
        val freshRuleEvents = snapshot.ruleEvents.filter { it.id.isNotBlank() && it.id !in knownEventIds }
        // A rescue code opened this phone: every rule off for up to three hours, typed in
        // without a PIN and without the family channel. It was a line on the wall and nothing
        // else — and a line on a wall that a phone left offline for six hours would age out of
        // before anyone read it. It is the one thing a child can do to their own phone that the
        // rules cannot see afterwards, so it is said out loud, once per code.
        for (rescue in freshRuleEvents.filter { it.kind == ChildEvent.KIND_RESCUE }) {
            SyncNotifications.notifyRescueUsed(context, who, snapshot.deviceId, snapshot.childId)
        }
        if (freshRuleEvents.isNotEmpty()) {
            syncStore.update { state ->
                freshRuleEvents.fold(state) { acc, ruleEvent ->
                    val entry = ParentEvent.fromChildEvent(ruleEvent, snapshot.childId, snapshot.displayName)
                    if (entry == null) acc else acc.plusEvent(entry)
                }
            }
        }

        // Alert whenever the child's cumulative wrong-PIN count grows (someone is guessing the PIN).
        val prevPinTotal = before.pinAlertedTotal[snapshot.deviceId] ?: 0
        if (snapshot.pinWrongTotal > prevPinTotal) {
            SyncNotifications.notifyWrongPin(
                context, who, snapshot.pinWrongTotal, snapshot.deviceId, snapshot.childId,
            )
            syncStore.update {
                it.copy(pinAlertedTotal = it.pinAlertedTotal + (snapshot.deviceId to snapshot.pinWrongTotal))
                    .plusEvent(event(ParentEvent.TYPE_WRONG_PIN, snapshot, count = snapshot.pinWrongTotal))
            }
        }

        // Answering from the shade skips the app lock, which is the one thing that stops a child
        // holding the unlocked parent phone from approving their own request. A locked parent app
        // therefore gets a notification that only opens the app, as before.
        val quickAnswer = !identityStore.current().appLock

        val resolved = before.resolutions.map { it.requestId }.toSet()
        val newlyPending = snapshot.requests.map { it.requestId }.toSet() - prevRequestIds - resolved
        if (newlyPending.isNotEmpty()) {
            val req = snapshot.requests.first { it.requestId in newlyPending }
            SyncNotifications.notifyRequest(context, who, req.minutes, req.requestId, quickAnswer)
        }
        for (req in snapshot.requests.filter { it.requestId in newlyPending }) {
            syncStore.update {
                it.plusEvent(event(ParentEvent.TYPE_TIME_REQUEST, snapshot, detail = req.targetLabel, count = req.minutes))
            }
        }

        // Generic asks (app installs, free-form) notify too — they used to be UI-only.
        val newlyAsked = snapshot.asks.map { it.requestId }.toSet() - prevAskIds - resolved
        for (ask in snapshot.asks.filter { it.requestId in newlyAsked }) {
            // Install requests get their own wording — "asks for something" undersells the
            // one ask the parent can answer entirely from the notification shade's tap.
            if (ask.kind == ChildRequest.KIND_INSTALL) {
                SyncNotifications.notifyInstallAsk(context, who, ask.text, ask.pkg, ask.requestId, quickAnswer)
            } else if (ask.kind == ChildRequest.KIND_HELP) {
                // The one ask with no answer to give from the shade — it is a person, not a
                // permission (see notifyHelpAsk).
                SyncNotifications.notifyHelpAsk(context, who, ask.requestId)
                // Timed from THIS phone's notification, never from the asking phone's clock.
                syncStore.update {
                    it.copy(helpReminders = it.helpReminders + (ask.requestId to HelpAsks.Reminded(lastAtMs = System.currentTimeMillis())))
                }
            } else {
                SyncNotifications.notifyAsk(context, who, ask.text, ask.requestId, quickAnswer)
            }
            syncStore.update { it.plusEvent(event(ParentEvent.TYPE_ASK, snapshot, detail = ask.text)) }
        }

        // Domain slices from the child's monitor. Acknowledge every slice — including ones for a
        // batch already answered, which is the only thing that lets the child stop resending —
        // and alert once, when the batch is whole and therefore actionable.
        if (snapshot.domainChunks.isNotEmpty()) {
            val nowMs = System.currentTimeMillis()
            val handledBefore = before.domainsHandled
            val wasComplete = before.domainInbox.filter { it.complete }.map { it.batchId }.toSet()
            syncStore.update {
                it.copy(
                    domainInbox = DomainInbox.merge(
                        inbox = it.domainInbox,
                        incoming = snapshot.domainChunks,
                        deviceId = snapshot.deviceId,
                        childId = snapshot.childId,
                        childName = snapshot.displayName,
                        handled = handledBefore,
                        nowMs = nowMs,
                    ),
                    domainAcks = DomainInbox.withAcks(it.domainAcks, snapshot.domainChunks),
                )
            }
            // Ack promptly: a re-emit is minutes away and the child is nudging every few seconds.
            publishSelf()
            for (entry in syncStore.current().domainInbox) {
                if (!entry.complete || entry.batchId in wasComplete || entry.batchId in handledBefore) continue
                val count = entry.domains()?.size ?: continue
                SyncNotifications.notifyDomainRequest(context, SyncNotifications.who(entry.childName, family), entry.label, count, entry.childId)
                syncStore.update {
                    it.plusEvent(
                        event(ParentEvent.TYPE_DOMAINS, snapshot, detail = entry.label, count = count),
                    )
                }
            }
        }
    }

    // --- Parent: answering a domain request (see DomainInbox) ---

    /**
     * Turn a domain batch into web-filter rules and mark it answered.
     *
     * [familyWide] false scopes the rules to this child alone; [anyApp] false keeps them to the app
     * that resolved them, which is the precise answer the monitor makes possible — the parent knows
     * exactly who asked. Marking it answered is part of the same call: a batch whose rules exist but
     * that still shows as pending would be blocked twice by the next tap.
     */
    suspend fun applyDomainRules(batchId: String, domains: List<String>, familyWide: Boolean, anyApp: Boolean) {
        val entry = syncStore.current().domainInbox.firstOrNull { it.batchId == batchId } ?: return
        val clean = domains.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isNotEmpty()) {
            // Through the repository, not the store: a rule written without bumping the policy
            // version is a rule no child ever hears about.
            val scopeToApp = entry.packageName.takeUnless { anyApp }
            repository.updateSettings { settings ->
                if (familyWide) settings.withFamilyDomainRules(clean, scopeToApp)
                else settings.withChildDomainRules(entry.childId, clean, scopeToApp)
            }
        }
        markDomainBatchHandled(batchId)
    }

    /** Parent: the request is not worth acting on. Gone from the home, and it does not come back. */
    suspend fun discardDomainBatch(batchId: String) = markDomainBatchHandled(batchId)

    private suspend fun markDomainBatchHandled(batchId: String) {
        syncStore.update {
            it.copy(
                domainsHandled = DomainInbox.withHandled(it.domainsHandled, batchId),
                domainInbox = it.domainInbox.filterNot { e -> e.batchId == batchId },
            )
        }
    }

    companion object {
        private const val TAG = "WalcottSync"
        /**
         * Safety cap on the pushed-install window: the window normally closes on the first
         * install (see [closeInstallWindow]), so this only bounds the "nothing installed" case.
         * Kept short to minimize the opportunity to sneak in an alternative app.
         */
        private const val INSTALL_PUSH_EXEMPTION_MS = 5 * 60 * 1000L

        /** Looking for the family on a relay before moving to it (see [relayCarriesFamily]). */
        private const val RELAY_PROBE_ATTEMPTS = 4

        /** Ceiling on one candidate's poll in a hunt round; the candidates are polled at once. */
        private const val HUNT_POLL_TIMEOUT_SEC = 20L

        /** How soon the first round of a hunt goes out, and the shortest wait between alarms. */
        private const val HUNT_FIRST_ROUND_MS = 60_000L

        /** How long a parent may go without publishing before its catch-up alarm publishes. */
        private const val PARENT_QUIET_PUBLISH_MS = 60 * 60 * 1000L

        /** How long after a switch begins the urgent notice about the relay is held back. */
        private const val SWITCH_PROMPT_QUIET_MS = 60 * 60 * 1000L

        /** How often a switch order is published again while a phone has not followed. */
        private const val ORDER_REPUBLISH_MS = 60 * 60 * 1000L

        /** Read-backs of a switch probe, waiting longer each time (some relays cache in batches). */
        private const val PROBE_READ_BACK_TRIES = 4
        private const val PROBE_READ_BACK_GAP_MS = 1_500L

        /** How finely [SyncState.relayHeardAtMs] and [SyncState.lastParentSnapshotAtMs] are kept. */
        private const val HEARD_WRITE_EVERY_MS = 10 * 60 * 1000L
        private const val RELAY_PROBE_GAP_MS = 5_000L
        private const val RELAY_PROBE_TIMEOUT_SEC = 20L

        // Re-emits only heal lost messages: real changes (settings edits, requests,
        // resolutions) publish immediately, so a long interval costs little freshness
        // and saves a lot of radio/battery.
        /**
         * The parent's re-emit. An hour, not the quarter it was: everything time-critical leaves
         * on its own publish the moment it happens, a child that is behind is answered with a
         * publish of its own (see [republishIfBehind]), and what this still heals — a publish the
         * relay lost — can wait an hour. Four an hour from every parent phone were a large share
         * of a home's 250 messages a day on the hosted relay.
         */
        private const val RE_EMIT_MILLIS = 60 * 60 * 1000L

        /**
         * How often a child's ROUTINE publishes may go out — the heartbeat, the watchdog, the
         * screen going off, a phone that has not moved — however many of them come due. Events
         * (a request, a rule biting, an app installed) still go at once.
         *
         * The hosted relay allows 250 messages a day per address, shared by every phone behind
         * one home router, and a child used to spend most of that on its own: a heartbeat every
         * twenty minutes, a watchdog every ten, a re-emit every fifteen, a publish every time the
         * screen went off. Forty-five minutes is about thirty routine messages a day.
         */
        const val ROUTINE_PUBLISH_MIN_MS = 45 * 60 * 1000L

        /** How often the parent republishes for a child it can see is behind (see [republishIfBehind]). */
        private const val BEHIND_REPUBLISH_MIN_MS = 30 * 60 * 1000L

        /** How long after its own publish the parent waits before reading "behind" as "lost". */
        private const val BEHIND_GRACE_MS = 5 * 60 * 1000L

        /** The most often a returning network may re-send an unsent help ask (see flushUnsentHelp). */
        private const val HELP_FLUSH_MIN_INTERVAL_MS = 60_000L

        /**
         * How settled a socket must be before a foreground/background change is allowed to
         * replace it. Someone bouncing between Walcott and another app would otherwise pay a
         * TLS handshake each way, which costs more than the pings the switch is about.
         */
        private const val MODE_SWITCH_MIN_SOCKET_AGE_MS = 30_000L
        /** How many app icons a child renders+sends per parent request (the rest trickle next cycle). */
        private const val ICON_RENDER_LIMIT = 8
        /** How often the bounded icon-request window rotates when more icons are missing than fit it. */
        private const val ICON_REQUEST_ROTATE_MS = 5 * 60 * 1000L
        /** Ignore skew changes smaller than this (network-delay jitter) to spare DataStore. */
        private const val CLOCK_SKEW_RECORD_DELTA_MS = 60_000L
        /** How old a verified clock anchor may get before an echo refreshes it. */
        private const val CLOCK_ANCHOR_REFRESH_MS = 6 * 60 * 60 * 1000L
        /** Log lines offered to the diagnostics report before DiagFit trims to the size cap. */
        private const val DIAG_LOG_LINES = 80

        /**
         * Notifications read for one page before [NotificationFit] trims to the size cap.
         *
         * Generous on purpose: reading them costs a query, and the cap that matters is the message
         * size, which Fit measures rather than guesses. What this bounds is the query, so a phone
         * with a thousand rows does not load them all to send sixty.
         */
        private const val NOTIFICATION_PAGE_ROWS = 200
        /** One backup rewrite per burst of edits (a wizard changes many settings in seconds). */

        /**
         * How often a child re-offers the unconfirmed slices of a domain batch. Aggressive next to
         * [RE_EMIT_MILLIS] because the parent has just handed the phone back and is looking at
         * their own screen: this is the one minute in which the request matters.
         */
        private const val DOMAIN_NUDGE_MS = 20_000L
        /** At most one message a minute for wall entries, however busy the rules get. */
        private const val RULE_EVENT_PUBLISH_MIN_MS = 60_000L
        /**
         * How long a window of the topic's backlog the restore probe reads, and how long it
         * waits. The hosted relay keeps twelve hours, and a parent re-emits only hourly while its
         * process lives — a phone left on a desk overnight may say nothing for many hours and
         * still be the family's manager. At most a day's allowance of messages comes back, which
         * [PROBE_MAX_BYTES] holds with room: cut short, it would lose the NEWEST, at the end.
         */
        private const val PROBE_WINDOW = "12h"
        private const val PROBE_TIMEOUT_SEC = 20L
        private const val PROBE_MAX_BYTES = 4L * 1024 * 1024

        /**
         * When the restore probe last heard a parent of the family it was asked about, by the
         * relay's clock (0 = none). Read by the takeover question, to say how recently that phone
         * spoke; process-wide because the answer is wanted by a screen right after the probe.
         */
        @Volatile var lastLiveParentHeardAtMs: Long = 0L
            private set

        /**
         * The first build whose parent side understands an emergency release. A child refuses
         * to start one against an older parent: that parent would ignore the field entirely,
         * turning a request the family is supposed to see and be able to refuse into a silent
         * 24-hour countdown. Children only self-update up to the parent's build (the canary),
         * so in practice a child new enough to offer this already has a parent new enough.
         */
        const val PANIC_MIN_PARENT_VERSION = 53

        /** Ceiling on the moment a device gives the relay to hand over a refusal before releasing. */
        const val RELEASE_LISTEN_MS = 10_000L

        /** The most the release waits for its last catch-up before listening (see [releaseAfterListening]). */
        private const val RELEASE_CATCH_UP_MS = 35_000L
        /** How many commands [commandsRunUnrecorded] remembers; a parent queues a handful at most. */
        private const val UNRECORDED_COMMANDS_KEPT = 50

        /** [NoticeEntry.kind] for a request that ran out of time unanswered. */
        const val NOTICE_EXPIRED = "expired"

        /**
         * The same, for the help button: two days in which nobody pressed "I've helped" and
         * nothing else closed it (see [HelpAsks] and `AssistedStatusScreen`).
         *
         * Its own kind rather than [NOTICE_EXPIRED] because the screens read these to choose a
         * sentence, and "nobody answered in time" said of a call for help has to offer the button
         * back rather than name what ran out.
         */
        const val NOTICE_HELP_EXPIRED = "help_expired"
    }
}
