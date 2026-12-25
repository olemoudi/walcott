package es.makensi.android.walcott.data

import es.makensi.android.walcott.rules.FamilyConfig
import es.makensi.android.walcott.sync.LocationPoint
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.time.Duration
import java.time.LocalDate

/**
 * Single facade over persistence (Room + DataStore) and inventory. The UI consumes reactive
 * flows; the enforcement service uses the snapshot functions (`*Now`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WalcottRepository(
    /**
     * The database, asked for on each use: `WalcottDatabase.get` is a cached singleton, so this
     * costs a null check, and it lets the process open (or rebuild) the file off the main
     * thread at start-up instead of on it (see WalcottApplication.onCreate).
     */
    private val dbProvider: () -> WalcottDatabase,
    private val settingsStore: SettingsStore,
    val inventory: AppInventory,
    private val ownPackage: String,
) {
    private val db: WalcottDatabase get() = dbProvider()

    private fun today(): Long = LocalDate.now().toEpochDay()

    /**
     * Apps no rule of ours may ever touch: Walcott itself, the phone and contacts, and what the
     * phone runs on — its home screen, keyboards and alarm clocks.
     *
     * Reaching a person is not a convenience — a child has to be able to call at any hour,
     * including the middle of bedtime, and especially to call the parent who set the rules;
     * and a number they cannot look up is a call they cannot make. Both are asked of the
     * system (see [AppInventory.alwaysReachablePackages]) rather than assumed to be system
     * apps, so a device where either is an ordinary installed app is covered too. The same holds
     * for the rest (see [AppInventory.infrastructurePackages]): a keyboard from Play is how the
     * phone is typed on, and limiting it limited every app on the phone at once.
     */
    private val essentials: Set<String>
        get() = setOf(ownPackage) + inventory.alwaysReachablePackages() + inventory.infrastructurePackages()

    val settingsFlow: Flow<PolicySettings> = settingsStore.settings

    /**
     * The notification log's table, for the listener that writes it and the publisher that answers
     * a request for it (see [es.makensi.android.walcott.notifications.NotificationLog]). Exposed rather than
     * wrapped: everything worth saying about those rows is said in one place, and it is not here.
     */
    val notifications: NotificationDao get() = db.notifications()

    /** The apps that reach a person (see [AppInventory.reachOutPackages]); cached like essentials. */
    private val reachOut: Set<String>
        get() = inventory.reachOutPackages()

    val familyConfigFlow: Flow<FamilyConfig> =
        settingsFlow.map { it.toFamilyConfig(essentials, reachOut) }

    /**
     * The current epoch day, re-checked once a minute. On an always-on child device the
     * process lives across midnight, so anything keyed to "today" must re-subscribe when
     * the day changes — a flow pinned to the construction-time day would show yesterday's
     * usage forever after the first rollover.
     */
    private val todayFlow: Flow<Long> = flow {
        while (true) {
            emit(LocalDate.now().toEpochDay())
            delay(DAY_CHECK_MILLIS)
        }
    }.distinctUntilChanged()

    /**
     * Today's counters exactly as stored — per-app package counters included — reactive across
     * midnight rollovers.
     *
     * What the enforcement loop watches instead of querying. It used to call [usageNow] and
     * [extraNow] on every tick, which is two database reads every two seconds while a child is
     * using a limited app; Room's invalidation tracker pushes the same numbers for free the
     * moment they change, and the loop's own writes are what change them.
     */
    val usageTodayAllFlow: Flow<Map<String, Duration>> get() = usageByDayFlow.map { it.second }

    /**
     * [usageTodayAllFlow] with the day each emission belongs to.
     *
     * The day is re-checked once a minute of AWAKE time ([todayFlow] runs on `delay`), so for the
     * first minute a phone is used after midnight this is still yesterday's query — and Room
     * re-emits it on every write. Laid over today's counters, that blocked an app that had used up
     * YESTERDAY's budget on the first switch of the morning. Consumers that decide with these
     * numbers drop emissions for a day that is no longer today (see EnforcementService).
     */
    val usageByDayFlow: Flow<Pair<Long, Map<String, Duration>>> = todayFlow.flatMapLatest { day ->
        db.usage().observeDay(day)
            .map { rows -> day to rows.associate { it.categoryId to Duration.ofSeconds(it.seconds) } }
    }

    // usageTodayFlow used to sit here: the same map with every key containing a dot removed,
    // which since limits went per app in 0.35 meant every counter there was. It was left over
    // from the category era and read like a reasonable default, so it quietly caught two
    // callers that needed the opposite — the child's own home (which then showed time left it
    // was not counting down) and the accessibility blocker (whose budgets therefore never
    // fired at all). Deleted rather than fixed: there is no caller that wants usage with the
    // usage taken out, and leaving it would only wait for a third.

    val extraTodayFlow: Flow<Map<String, Duration>> get() = extraByDayFlow.map { it.second }

    /** [extraTodayFlow] with the day each emission belongs to (see [usageByDayFlow]). */
    val extraByDayFlow: Flow<Pair<Long, Map<String, Duration>>> = todayFlow.flatMapLatest { day ->
        db.usage().observeExtraDay(day)
            .map { rows -> day to rows.associate { it.categoryId to Duration.ofSeconds(it.seconds) } }
    }

    /**
     * Total extra applied to budgets today. Idle-earned time is granted straight into
     * [extraTodayFlow] by the enforcement service (see [es.makensi.android.walcott.sync.SyncManager]), so this
     * is simply the granted extra — no separate earn recomputation, no double counting.
     */
    val effectiveExtraTodayFlow: Flow<Map<String, Duration>> = extraTodayFlow

    // --- Snapshots for the service (always recompute "today") ---

    suspend fun configNow(): FamilyConfig =
        settingsStore.current().toFamilyConfig(essentials, reachOut)

    /**
     * Whether the stored rules could not be read, so [configNow] is an empty stand-in (see
     * [PolicySettings.fallback]): nothing should be opened, judged or forgiven on its word.
     */
    suspend fun policyUnreadable(): Boolean = settingsStore.current().fallback

    /** The idle-earn config right now, or null when the feature is off. */
    suspend fun idleEarnConfigNow(): es.makensi.android.walcott.rules.IdleEarnConfig? =
        settingsStore.current().idleEarn?.toConfig()

    /**
     * All of today's usage counters, keyed by categoryId AND by package (per-app budgets are
     * counted under the package name — which always contains a dot, so it never collides with a
     * category id). The enforcement engine needs both; reports to the parent use [reportedUsageNow].
     */
    suspend fun usageNow(): Map<String, Duration> =
        db.usage().getDay(today()).associate { it.categoryId to Duration.ofSeconds(it.seconds) }

    /**
     * Today's counters as reported to the parent.
     *
     * This used to strip every key containing a dot, which was right while counters were keyed by
     * CATEGORY: it removed the per-app detail and left the category totals. When limits became
     * per app the counters started being keyed by package name — and package names always contain
     * a dot — so the same filter stopped removing the detail and started removing everything. The
     * parent has been shown, and has been accumulating into its ledger, nothing but zeros since.
     */
    suspend fun reportedUsageNow(): Map<String, Duration> = es.makensi.android.walcott.rules.ScreenTime.apps(usageNow())

    suspend fun extraNow(): Map<String, Duration> =
        db.usage().getExtraDay(today()).associate { it.categoryId to Duration.ofSeconds(it.seconds) }

    /** Extra applied to budgets (manual grants + idle-earned, which is granted into extra_time). */
    suspend fun effectiveExtraNow(): Map<String, Duration> = extraNow()

    /** Usage for the last 7 days: epochDay -> (package -> duration). */
    suspend fun weeklyUsage(): Map<Long, Map<String, Duration>> = usageBetween(today() - 6, today())

    /**
     * Usage per day between two epoch days, inclusive: epochDay -> (package -> duration).
     *
     * Room keeps ninety days on this device, so a month of app-by-app history is a query rather
     * than something to accumulate — the child's own numbers never left their phone.
     */
    suspend fun usageBetween(startDay: Long, endDay: Long): Map<Long, Map<String, Duration>> {
        return db.usage().getRange(startDay, endDay)
            .groupBy { it.epochDay }
            .mapValues { (_, rows) ->
                // Apps only: the shared-screen counter is a correction to the day's total, not an
                // app anybody used (see ScreenTime.OVERLAP).
                rows.filter { it.categoryId != es.makensi.android.walcott.rules.ScreenTime.OVERLAP }
                    .associate { it.categoryId to Duration.ofSeconds(it.seconds) }
            }
    }


    /**
     * Every user-installed app on this device — with no categories, they are all managed — plus
     * the preinstalled ones the family asked for by name (see [FamilyConfig.managedSystemPackages]).
     *
     * The rules are read here rather than passed in because every caller of this already means
     * "what may this phone close right now", and the opt-in is part of that answer: a managed
     * set built without it is one the enforcement loop would use to give an app back.
     */
    suspend fun managedPackagesNow(): Set<String> =
        inventory.managedPackages(configNow().managedSystemPackages())

    /** What screen time is counted for — wider than the managed set (see [AppInventory.trackedPackages]). */
    suspend fun trackedPackagesNow(): Set<String> = inventory.trackedPackages()

    suspend fun addUsageSeconds(categoryId: String, seconds: Long) =
        db.usage().addSeconds(categoryId, today(), seconds)

    /** The same, filed under [epochDay]: a batch flushed after midnight belongs to the day it was spent. */
    suspend fun addUsageSeconds(categoryId: String, epochDay: Long, seconds: Long) =
        db.usage().addSeconds(categoryId, epochDay, seconds)

    suspend fun grantExtraMinutes(categoryId: String, minutes: Long) =
        db.usage().addExtraSeconds(categoryId, today(), minutes * 60)

    // --- Location history (child device only) ---

    /** Stores a fix and prunes anything older than the retention window. */
    suspend fun recordLocation(point: LocationPoint) {
        db.locations().insert(
            LocationPointEntity(
                epochMs = point.epochMs, lat = point.lat, lng = point.lng, accuracyM = point.accuracyM, mock = point.mock,
            ),
        )
        db.locations().deleteOlderThan(System.currentTimeMillis() - LOCATION_RETENTION_MS)
    }

    /**
     * The fixes the parent's map is built from, oldest first: the publish window, not the whole
     * retained history. [es.makensi.android.walcott.sync.LocationTrail] would drop anything older anyway, and
     * reading a week to throw away five days of it costs the check-in for nothing.
     */
    suspend fun recentLocations(): List<LocationPoint> =
        db.locations().getSince(System.currentTimeMillis() - es.makensi.android.walcott.sync.LocationTrail.WINDOW_MS)
            .map { it.toPoint() }

    /**
     * Just the current position, for children whose parent hasn't enabled location history.
     * History is always retained locally, so switching the option on shows the past 48h
     * immediately instead of starting from empty.
     */
    suspend fun latestLocation(): List<LocationPoint> =
        listOfNotNull(db.locations().getLatestSince(System.currentTimeMillis() - LOCATION_RETENTION_MS)?.toPoint())

    private fun LocationPointEntity.toPoint() =
        LocationPoint(lat = lat, lng = lng, epochMs = epochMs, accuracyM = accuracyM, mock = mock)

    /** One-time: turn the recommended anti-tamper restrictions on by default (parent edits sync down). */
    suspend fun seedHardeningIfNeeded() {
        val current = settingsStore.current()
        if (!current.hardeningSeeded) {
            updateSettings { it.seedRestrictions(es.makensi.android.walcott.enforcement.DeviceRestrictions.RECOMMENDED_DEFAULTS) }
        }
        if (!current.hardeningSeededV2) {
            updateSettings { it.seedRestrictionsV2(es.makensi.android.walcott.enforcement.DeviceRestrictions.RECOMMENDED_SINCE_107) }
        }
    }

    /** One-time: adults already enrolled stop inheriting the family's rules (see PolicySettings.separateAdultRules). */
    suspend fun separateAdultRulesIfNeeded() {
        if (!settingsStore.current().adultRulesSeparated) updateSettings { it.separateAdultRules() }
    }

    // --- Parent PIN ---

    suspend fun hasPin(): Boolean = settingsStore.current().pinHash != null

    // PBKDF2 at 120k iterations takes long enough to freeze a frame or twenty — always
    // derive off the main thread; the PIN screens show a progress state meanwhile.
    suspend fun setPin(pin: String) {
        val hashed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Pin.hash(pin) }
        // Through updateSettings, so the policy version bumps. The hash travels to the children
        // inside the policy (they verify the emergency release locally), and a child only adopts
        // a snapshot strictly newer than the one it applied (SyncEngine.adoptsPolicy) — written
        // straight to the store, a changed PIN would silently never reach them.
        updateSettings { it.copy(pinHash = hashed.hash, pinSalt = hashed.salt) }
    }

    suspend fun verifyPin(pin: String): Boolean {
        val s = settingsStore.current()
        val hash = s.pinHash ?: return false
        val salt = s.pinSalt ?: return false
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Pin.verify(pin, hash, salt) }
    }

    // --- Rule editing (parent mode) ---

    suspend fun updateSettings(transform: (PolicySettings) -> PolicySettings) {
        // Every rule change bumps the version (relevant for Phase 2 sync). The holiday mirror
        // keeps the wire's HOLIDAY slot equal to WEEKEND on every write — the UI only edits
        // weekdays/weekends, and calendar special days behave like weekends (see
        // withHolidayMirroringWeekend for why the key itself must keep travelling).
        try {
            settingsStore.update { current ->
                transform(current).withHolidayMirroringWeekend().copy(version = current.version + 1)
            }
        } catch (e: PolicyUnreadableException) {
            // Not saved, on purpose (see SettingsStore.update): the edit would have been made to an
            // empty policy and published to every child. The home says so (PolicyUnreadableCard).
            es.makensi.android.walcott.debug.DebugLog.e("WalcottRepo", "rule edit not saved: the stored rules cannot be read", e)
        }
    }

    /**
     * Debug harness only: forgets every minute of extra time ever granted on this device.
     *
     * Extra time lives in Room until midnight and outlives a re-pairing, so a scenario that
     * grants an hour to a fixture leaves every later scenario that expects a zero-minute budget
     * to bite with an hour of allowance nobody in that scenario granted. Each scenario starts
     * from nothing instead (see `DeviceScenario.pairFreshFamily`).
     */
    suspend fun clearExtraTimeForDebug() {
        db.usage().deleteExtraBefore(Long.MAX_VALUE)
    }

    /** Drops usage/extra counters older than [USAGE_RETENTION_DAYS] (see [WatchdogWorker]). */
    suspend fun pruneOldUsage() {
        val cutoff = today() - USAGE_RETENTION_DAYS
        db.usage().deleteUsageBefore(cutoff)
        db.usage().deleteExtraBefore(cutoff)
        db.blocks().deleteBefore(today() - BLOCK_RETENTION_DAYS)
    }

    // --- Block counters (child side) ---

    /**
     * Writes what the DNS and enforcement loops have counted since the last flush.
     *
     * Called on a timer and before every publish, never per event: see [BlockCounters] for why
     * the hot path stays in memory. Compaction runs here too, so a day that saw an unusual
     * number of distinct domains is folded back under its cap at the first opportunity rather
     * than at the end of the day, when the rows already exist.
     */
    suspend fun flushBlockCounters() {
        val drained = BlockCounters.drain()
        if (drained.isEmpty()) return
        val day = today()
        for ((slot, count) in drained) {
            db.blocks().add(day, slot.first, slot.second, count)
        }
        for (kind in drained.keys.mapTo(mutableSetOf()) { it.first }) {
            if (db.blocks().keyCount(day, kind) > BlockKinds.MAX_KEYS_PER_DAY) compactBlocks(day, kind)
        }
    }

    /**
     * Folds everything past the [BlockKinds.KEEP_ON_COMPACT] biggest keys of a (day, kind) into
     * one OTHER row. The day's total is unchanged by construction — the tail is added up, not
     * discarded — so only the breakdown loses its long tail, which is the part nobody reads.
     */
    private suspend fun compactBlocks(day: Long, kind: String) {
        val rows = db.blocks().getDayKind(day, kind)
        val tail = rows.filterNot { it.key == BlockKinds.OTHER }.drop(BlockKinds.KEEP_ON_COMPACT)
        if (tail.isEmpty()) return
        db.blocks().add(day, kind, BlockKinds.OTHER, tail.sumOf { it.count })
        db.blocks().deleteKeys(day, kind, tail.map { it.key })
    }

    /** One day's counters for [kind], biggest first. */
    suspend fun blockCounts(kind: String, day: Long = today()): List<BlockCounterEntity> =
        db.blocks().getDayKind(day, kind)

    /** Per-day totals over a closed range of days, for the catch-up a report carries. */
    suspend fun blockTotals(from: Long, to: Long): List<BlockDayTotal> = db.blocks().totalsBetween(from, to)

    /**
     * Emergency release ([es.makensi.android.walcott.enforcement.PanicRelease]): forgets the rules and every
     * local record they produced (usage, extra time, location trail), so what's left looks
     * like a fresh install rather than a device that was once enrolled.
     */
    suspend fun wipeLocalData() {
        settingsStore.update(overUnreadable = true) { PolicySettings() }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.clearAllTables()
        }
    }

    companion object {
        /**
         * Location history retention shown on the parent map. Matches the trail window the
         * child publishes, so the timeline never runs past the data it has.
         */
        /**
         * How long fixes are kept ON THIS DEVICE — deliberately longer than the 48h
         * [es.makensi.android.walcott.sync.LocationTrail.WINDOW_MS] the parent's map is published over.
         *
         * They used to be the same constant, which quietly tied two things with nothing in
         * common. Publishing is bounded by what fits in one 4 KB relay message and is genuinely
         * scarce. Local retention is a row of about forty bytes in SQLite: a four-hour
         * close-tracking session at a fix a minute is 240 rows, roughly ten kilobytes, and a
         * week of ordinary five-minute sampling is under a hundred. Throwing that away at 48h
         * bought nothing and made a session unreviewable the moment it aged out.
         */
        const val LOCATION_RETENTION_MS = 7 * 24 * 60 * 60 * 1000L
        /** How often the "today" flows re-check the date (cheap; rollover lands within a minute). */
        private const val DAY_CHECK_MILLIS = 60_000L

        /**
         * How many days of per-day counters to keep. The weekly report reads 7; the rest is
         * kept as slack for a device whose clock jumped around, and pruned so an enrollment
         * that lasts years doesn't grow a row per app per day without end.
         */
        private const val USAGE_RETENTION_DAYS = 90L

        /**
         * How many days of block counters the child keeps. Short on purpose: the parent is where
         * the history lives (see BlockLedger), and this only has to cover today plus the days a
         * report carries for a device that was offline.
         */
        private const val BLOCK_RETENTION_DAYS = 10L
    }
}
