package es.makensi.android.walcott.sync

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One idle-earn grant (extra minutes earned at a moment), for the rolling-window caps. */
@Serializable
data class EarnGrantEntry(val epochMs: Long, val minutes: Int)

/**
 * What the child home shows about the parents' latest answer (approval, denial, bonus).
 * Kept until the child dismisses it, so an answer that arrives while the phone is in a
 * drawer is still seen.
 */
@Serializable
data class NoticeEntry(
    /** "time" | ChildRequest.KIND_APP | ChildRequest.KIND_OTHER | "bonus". */
    val kind: String,
    val approved: Boolean,
    val minutes: Int = 0,
    val categoryId: String = "",
    val text: String = "",
    val atMs: Long,
)

/**
 * One entry of the parent's activity feed — the durable record behind every alert that
 * otherwise only exists as a dismissable notification. Raw data only (no localized text):
 * the UI renders each [type] in the device's current locale.
 */
@Serializable
data class ParentEvent(
    /** Unique id for list keys and dedup ("" on legacy entries). */
    val id: String = "",
    val atMs: Long,
    /** One of the TYPE_* constants; the UI skips types it doesn't know (forward compat). */
    val type: String,
    val childId: String = "",
    /** Display name at record time; the UI prefers the current registry name by [childId]. */
    val childName: String = "",
    /** Type-specific payload (app label, ask text, command action, skew/silence ms…). */
    val detail: String = "",
    /** Type-specific number (gap count, minutes, battery percent…). */
    val count: Int = 0,
) {
    companion object {
        const val TYPE_UNPROTECTED = "unprotected"
        const val TYPE_PROTECTION_DEGRADED = "protection_degraded"
        const val TYPE_USAGE_ACCESS_OFF = "usage_access_off"
        const val TYPE_MOCK_LOCATION = "mock_location"
        const val TYPE_LOW_BATTERY = "low_battery"
        const val TYPE_LOW_STORAGE = "low_storage"
        const val TYPE_ENFORCEMENT_GAP = "enforcement_gap"
        const val TYPE_ENFORCEMENT_GAP_CLEARED = "enforcement_gap_cleared"
        const val TYPE_CLOCK_TAMPER = "clock_tamper"
        const val TYPE_RULES_APPLIED = "rules_applied"
        const val TYPE_WEB_FILTER_DOWN = "web_filter_down"
        const val TYPE_WEB_FILTER_BACK = "web_filter_back"
        const val TYPE_CHILD_CRASHED = "child_crashed"

        /** A phone opened itself because Walcott kept dying on it (see CrashBreaker), and its end. */
        const val TYPE_SAFE_MODE = "safe_mode"
        const val TYPE_SAFE_MODE_OVER = "safe_mode_over"
        const val TYPE_INDOOR_LOCATION_OFF = "indoor_location_off"
        const val TYPE_NEW_APP = "new_app"
        const val TYPE_WRONG_PIN = "wrong_pin"
        const val TYPE_STALE = "stale"
        const val TYPE_NEVER_REPORTED = "never_reported"

        /**
         * A device the parent was told had gone quiet has checked in again. Only ever recorded
         * after a [TYPE_STALE] or [TYPE_NEVER_REPORTED], so the wall reads as a pair of lines
         * rather than as news about every phone that ever slept (see [Staleness.recoveryKeys]).
         */
        const val TYPE_BACK = "back_online"

        /**
         * A phone's last word before going quiet (see [LastGasp]): [detail] is the kind,
         * [count] the battery level it reported with it.
         */
        const val TYPE_LAST_GASP = "last_gasp"

        /** Lost mode switched on ([count] = 1) or off (0) on a member's phone. */
        const val TYPE_LOST_MODE = "lost_mode"
        const val TYPE_TIME_REQUEST = "time_request"
        const val TYPE_ASK = "ask"
        const val TYPE_REQUEST_APPROVED = "request_approved"
        const val TYPE_REQUEST_DENIED = "request_denied"
        const val TYPE_BONUS = "bonus"
        const val TYPE_REMOTE_DONE = "remote_done"
        const val TYPE_PANIC_REQUEST = "panic_request"
        const val TYPE_PANIC_RELEASED = "panic_released"
        const val TYPE_PANIC_DENIED = "panic_denied"
        const val TYPE_PANIC_CANCELLED = "panic_cancelled"

        /** An install window has been open on a child device past its first hour. */
        const val TYPE_INSTALL_WINDOW = "install_window"

        /**
         * A child's phone is still missing settings only the person holding it can grant
         * ([count] = how many), and the closing line when the last one is finally granted.
         */
        const val TYPE_SETUP_PENDING = "setup_pending"
        const val TYPE_SETUP_DONE = "setup_done"

        /** A different app than the approved one was installed during a window; [detail] = its package. */
        const val TYPE_WRONG_APP = "wrong_app"

        /** A child sent a selection of domains to block; [detail] is the app, [count] how many. */
        const val TYPE_DOMAINS = "domains"

        /** A child checked in from a phone this family had not seen before (a replacement). */
        const val TYPE_DEVICE_REPLACED = "device_replaced"

        /** A release ran out without the phone confirming it, so it is still managed (see SyncEngine.ReleaseStatus). */
        const val TYPE_RELEASE_UNCONFIRMED = "release_unconfirmed"

        /**
         * The everyday rhythm, reported by the child itself (see [ChildEvent]): one app's daily
         * limit ran out ([detail] names it), bedtime began, a screen-free window began. No
         * notification goes with these — they are what the wall is for.
         */
        const val TYPE_APP_TIME_OUT = "app_time_out"
        const val TYPE_BEDTIME = "bedtime"
        const val TYPE_SCREEN_FREE = "screen_free"

        /** A close-tracking session gave up early (see [LiveTracking.BATTERY_FLOOR_PERCENT]). */
        const val TYPE_LIVE_TRACKING_ENDED = "live_tracking_ended"

        /**
         * An app the suspension could not reach kept going inside a closed window and lost its
         * connection ([detail] names it; see [es.makensi.android.walcott.rules.Curfew]).
         */
        const val TYPE_CURFEW_CUT = "curfew_cut"

        /** A rescue code was typed into a phone and opened it (see [es.makensi.android.walcott.sync.RescueCode]). */
        const val TYPE_RESCUE = "rescue"

        /**
         * The wall entry for something the child reported its rules doing, or null when this
         * build doesn't know the kind (a newer child; skipped rather than shown as a blank
         * line). The event keeps its own id, which is what makes folding it in idempotent
         * however many times the snapshot is re-emitted.
         */
        fun fromChildEvent(event: ChildEvent, childId: String, childName: String): ParentEvent? {
            val type = when (event.kind) {
                ChildEvent.KIND_BUDGET_OUT -> TYPE_APP_TIME_OUT
                ChildEvent.KIND_BEDTIME -> TYPE_BEDTIME
                ChildEvent.KIND_SCREEN_FREE -> TYPE_SCREEN_FREE
                ChildEvent.KIND_LIVE_TRACKING_ENDED -> TYPE_LIVE_TRACKING_ENDED
                ChildEvent.KIND_CURFEW_CUT -> TYPE_CURFEW_CUT
                ChildEvent.KIND_RESCUE -> TYPE_RESCUE
                else -> return null
            }
            return ParentEvent(
                id = event.id,
                atMs = event.atMs,
                type = type,
                childId = childId,
                childName = childName,
                // The child named the app for us: the parent may never have heard of it.
                detail = event.label.ifBlank { event.pkg },
            )
        }

        /**
         * Collapses runs of identical consecutive entries (same type, child, detail and count)
         * into the run's first element plus how many it stands for. The feed can legitimately
         * repeat itself — two equal bonuses in a row are two grants — but N identical adjacent
         * lines read as noise, so the UI shows one line with a ×N mark instead.
         */
        fun collapseRepeats(events: List<ParentEvent>): List<Pair<ParentEvent, Int>> {
            val collapsed = mutableListOf<Pair<ParentEvent, Int>>()
            for (event in events) {
                val last = collapsed.lastOrNull()
                if (last != null && last.first.type == event.type && last.first.childId == event.childId &&
                    last.first.detail == event.detail && last.first.count == event.count
                ) {
                    collapsed[collapsed.size - 1] = last.copy(second = last.second + 1)
                } else {
                    collapsed += event to 1
                }
            }
            return collapsed
        }
    }
}

/** How many health reports the parent keeps per child device. */
const val MAX_DIAG_HISTORY = 10

/**
 * How many pages of a device's notification log a parent's phone keeps (see
 * [SyncState.notificationPages]).
 *
 * Six is about a day of paging backwards on a busy phone, and the point of the ceiling is not
 * memory: it is that this is somebody's messages sitting on another person's phone, and it should
 * age out on its own rather than only when a family thinks to clear it.
 */
const val MAX_NOTIFICATION_PAGES = 6

/**
 * A health report as the parent filed it: what the child sent, plus what the parent knew at
 * that moment. [seenAtVersionCode] exists because a report is dated: judging its app-version
 * row against whatever the parent runs *today* would turn every release into a retroactive
 * black mark on reports that were perfectly up to date when they were taken. 0 = filed before
 * this was recorded, which has to read as "can't tell", never as "outdated".
 */
@Serializable
data class StoredDiag(val report: DiagPayload, val seenAtVersionCode: Int = 0)

/** Persistent sync bookkeeping, separate from the rules ([es.makensi.android.walcott.data.PolicySettings]). */
@Serializable
data class SyncState(
    // Child side
    /**
     * Which publish this is, incremented on every one (see `SyncManager.publishSelfOrThrow`).
     *
     * A PUBLISH counter, not a change counter, and the difference matters:
     * [es.makensi.android.walcott.sync.SyncEngine.mergeChild] keeps the incoming snapshot when its version is >=
     * the one the parent holds, so two publishes sharing a version are interchangeable over there
     * and whichever lands last wins. The relay replays its backlog from the `since=` cursor on
     * every reconnect, so the last to land is regularly the older of the two.
     *
     * It used to move only when particular pieces of state changed, on the reasoning that the
     * counter should mark when the child has something to say. The payload outgrew that —
     * usage, battery and the location trail differ on nearly every publish, and a bonus landing
     * changed the reported extra minutes without touching this at all — so the parent's view of
     * a child could rewind to an older snapshot until the next publish put it right.
     */
    val childVersion: Long = 0,
    val pendingRequests: List<ExtraTimeRequest> = emptyList(),
    val pendingAsks: List<ChildRequest> = emptyList(),
    /**
     * CHILD: the asks the relay has confirmed it took. Only a help ask is waited on (see
     * [HelpAsks.unconfirmed]): "sent" on the one button an adult being helped has must mean sent,
     * not "written down on this phone" — which is all it meant while the phone was offline.
     */
    val askReceipts: Set<String> = emptySet(),
    /**
     * Ids of answers already applied, so a re-emitted parent snapshot cannot grant the same
     * minutes twice. Bounded (see [SyncState.rememberApplied]): the parent retires an answer long
     * before it could fall out of a list this long, and an unbounded set on a phone enrolled for
     * years is a DataStore blob that grows for ever and is rewritten on every check-in.
     */
    val appliedResolutionIds: Set<String> = emptySet(),
    val appliedBonusIds: Set<String> = emptySet(),
    /** Until when app installs are temporarily allowed on this device (PIN gate or approval). */
    val installExemptionUntilMs: Long = 0,
    /**
     * Whether the open window is the nightly one that lets Play update what is installed, rather
     * than a person standing at the phone (see [es.makensi.android.walcott.enforcement.AppUpdates]).
     *
     * The difference is not cosmetic. A window a parent opened forgives every install in it, by
     * definition — they are doing the installing. A maintenance window forgives nothing: the
     * install guard goes on judging arrivals, because an update does not change the set of
     * installed packages and anything that DOES is not an update. It also stays out of the
     * parent's "you left a window open" reminders, which exist for a forgotten PIN and not for
     * a scheduled hour at four in the morning.
     *
     * Only meaningful while [installExemptionUntilMs] is in the future, which is why nothing
     * clears it: reading it always asks both.
     */
    val installWindowMaintenance: Boolean = false,
    /**
     * Whether the open window is a BLANKET one: a person at this phone with the parent PIN
     * entered, installing whatever they came to install (see [SyncManager.allowInstallsFor]).
     *
     * Stored rather than inferred, and the inference it replaces is worth naming: "no pushed
     * install is pending" was read as "this window is somebody's own". A pushed install stays
     * pending until it lands — on purpose, so the child can tap the card an hour later — so one
     * nobody ever acted on sits on file for good, and while it did, the parent's own PIN window
     * was judged as that push's window: every app they installed in it was suspended and
     * silently uninstalled while they stood there (see [InstallGuard.blanketOpen]).
     *
     * Like [installWindowMaintenance], only meaningful while [installExemptionUntilMs] is in the
     * future, which is why nothing clears it.
     */
    val installWindowBlanket: Boolean = false,
    /**
     * Deadline of a running close-tracking session, on the MONOTONIC clock (see [LiveTracking]).
     * 0 = no session.
     *
     * `SystemClock.elapsedRealtime`, not wall clock, because this is the one feature a child has
     * an obvious motive to end early and the wall clock is a thing phones let you edit. (The
     * family's recommended restrictions block that anyway — see `DeviceRestrictions.KEY_DATETIME`
     * — but a guard that only works when another setting is on is not a guard.)
     *
     * Monotonic time restarts from zero at boot, so a stored deadline would look valid again on
     * the other side of a restart; [es.makensi.android.walcott.enforcement.BootReceiver] clears both fields, and
     * [liveStartedAtMs] is the coarse backstop for the boot that never announced itself.
     */
    val liveUntilElapsedMs: Long = 0,
    /** Wall-clock ms the session began: shown to the parent, and a sanity bound on the above. */
    val liveStartedAtMs: Long = 0,
    /**
     * A rescue code typed into this phone (see [es.makensi.android.walcott.sync.RescueCode]): when the grant
     * ends, on both clocks. 0 = none running.
     *
     * Both, because each covers the other's blind spot — a wall clock the child can edit, and a
     * monotonic one that restarts at zero on every boot. The rescue ends at whichever comes
     * first (see [RescueCode.isRunning]).
     */
    val rescueUntilWallMs: Long = 0,
    val rescueUntilElapsedMs: Long = 0,
    /**
     * The newest slot a rescue code has been accepted from, and what makes a code single-use.
     * [Long.MIN_VALUE] on a device that has never taken one, so the first code is not refused
     * for being "not newer" than a zero that means nothing.
     */
    val rescueLastSlot: Long = Long.MIN_VALUE,
    /** Consecutive wrong codes, and the lockout they have earned (see [es.makensi.android.walcott.data.PinLockout]). */
    val rescueFails: Int = 0,
    val rescueLockedUntilMs: Long = 0,
    /** The same lockout on the monotonic clock, and the boot it was measured in (see PinLockout). */
    val rescueLockedUntilElapsedMs: Long = 0,
    val rescueLockBootCount: Int = -1,
    /** Wall-clock ms of the last accepted code, for the parent's wall. 0 = never. */
    val rescueUsedAtMs: Long = 0,
    /**
     * The battery level when the running session started, so its cost can be closed out when it
     * ends (see [es.makensi.android.walcott.sync.BatteryDrain]). -1 = not measured.
     *
     * Kept across an EXTENSION on purpose: extending writes a new deadline, and re-marking here
     * would charge the session only for its last leg — the half-hour a parent added would look
     * like the whole cost of following a phone for three hours.
     */
    val liveBatteryStartPct: Int = -1,
    /**
     * When the running session's cost measurement began — its own field rather than
     * [liveStartedAtMs], which an extension deliberately restarts (it is the sanity bound on the
     * monotonic deadline). Charging a three-hour session for its last half hour would be the
     * cheerful end of a wrong answer.
     */
    val liveBatteryStartMs: Long = 0,
    /**
     * Where the last ordinary-use measurement stopped: when, at what level, and whether that
     * moment counted at all (awake, off charge, no session, outside bedtime and screen-free
     * windows). Both ends of an interval have to count for the interval to be attributed to
     * ordinary use, which is what makes the flag worth storing rather than recomputing.
     */
    val batteryMarkMs: Long = 0,
    val batteryMarkPct: Int = -1,
    val batteryMarkCountable: Boolean = false,
    /** Ordinary use per day, newest last, pruned to [BatteryDrain.RETENTION_DAYS]. */
    val batteryDays: List<BatteryDrain.Day> = emptyList(),
    /** The last [BatteryDrain.KEEP_SESSIONS] close-tracking sessions, oldest first. */
    val batterySessions: List<BatteryDrain.Session> = emptyList(),
    /** Wall-clock ms of the last "locate now" this device could not answer with a fix. */
    val lastLocateFailedMs: Long = 0,
    /**
     * Child: lost mode (see [RemoteAction.LOST_MODE]) — whether it is on, the line on the lock
     * screen, and since when. Persisted so a reboot puts the phone straight back into it: a
     * restart is one of the first things a finder tries.
     */
    val lostMode: Boolean = false,
    val lostModeMessage: String = "",
    val lostModeSinceMs: Long = 0,
    /**
     * Child: the last word this phone managed before going quiet, carried in every snapshot until
     * it is back to normal (see [LastGasp]). Cleared on boot and once the battery recovers.
     */
    val lastGasp: LastGasp? = null,
    /**
     * The parent-pushed installs approved and not landed yet, each with its own window (see
     * [PendingPush], [SyncManager.openInstallForPush], [SyncManager.closeInstallWindow]).
     */
    val pendingPushes: List<PendingPush> = emptyList(),
    /**
     * The single approval builds before [pendingPushes] kept. Read only through
     * [InstallGuard.migratedPushes], and cleared by the first write that touches the approvals.
     */
    val pendingInstallPackage: String = "",
    val pendingInstallCommandId: String = "",
    val pendingInstallLabel: String = "",
    /**
     * The last window's target and when it closed, so an approved app that lands late is still
     * recognised as approved (see [InstallGuard.LATE_LANDING_GRACE_MS]).
     */
    val lastWindowPackage: String = "",
    val lastWindowClosedAtMs: Long = 0,
    /**
     * Non-system packages as of the last reconciliation — the baseline anything new is judged
     * against (see [InstallGuard]). [installBaselineSeeded] separates "nothing installed yet"
     * from "never looked": without it the first pass after an update would report every app on
     * the phone as an unauthorized install.
     */
    val knownPackages: Set<String> = emptySet(),
    val installBaselineSeeded: Boolean = false,
    /** Whether the apps archived when this build first ran are in [knownPackages] (see [InstallGuard.seedArchived]). */
    val archivedBaselineSeeded: Boolean = false,
    /** Open quarantine cases: apps that appeared unapproved, suspended until the parent answers. */
    val unauthorizedApps: List<UnauthorizedApp> = emptyList(),
    /** requestedAtMs of the newest location request this child has already answered. */
    val appliedLocationRequestMs: Long = 0,
    /** Version of the newest parent snapshot whose rules this child has adopted. */
    val appliedParentVersion: Long = 0,
    /**
     * The [ParentSnapshot.policyVersion] of the rules this child runs: an adoption that does not
     * change it is not echoed (see [SyncEngine.echoesAdoption]). 0 = none yet, or a legacy parent.
     */
    val appliedPolicyStamp: Long = 0,
    /** How many phones the parent says share the relay (see [ParentSnapshot.familyDevices]); 0 = not told. */
    val familyDevices: Int = 0,
    /**
     * The family [appliedParentVersion] belongs to, by topic. Pairing writes the identity and
     * this baseline to two separate stores, and a process death between the two left a phone in
     * a NEW family holding the OLD family's version — refusing every rule its new parent sent,
     * for as long as that parent's counter stayed below the old one's, while looking healthy.
     * A mismatch now reads as "no baseline". Blank on installs that predate it: treated as the
     * current family, so an update cannot open a one-off window for a replayed older snapshot.
     */
    val appliedParentTopic: String = "",
    /**
     * The newest parent snapshot version this child has seen, per parent phone
     * ([ParentSnapshot.parentInstanceId]), whatever became of its rules. A snapshot older than
     * this runs no commands: the parent has published since, and anything it left out of that
     * later snapshot was taken back (see [SyncEngine.commandsLive]). [parentSeenTopic] ties it to
     * a family the way [appliedParentTopic] ties the rules' baseline.
     */
    val parentSeenVersions: Map<String, Long> = emptyMap(),
    val parentSeenTopic: String = "",
    /** The parents' latest answer (approval/denial/bonus), shown until the child dismisses it. */
    val lastNotice: NoticeEntry? = null,
    /** Consecutive wrong-PIN attempts and the lockout deadline (brute-force protection). */
    val pinFailedAttempts: Int = 0,
    val pinLockedUntilMs: Long = 0,
    /** The same lockout on the monotonic clock, and the boot it was measured in (see PinLockout). */
    val pinLockedUntilElapsedMs: Long = 0,
    val pinLockBootCount: Int = -1,
    /** Monotonic tally of wrong PINs (never reset), reported to the parent, and the last one's time. */
    val pinWrongTotal: Int = 0,
    val lastWrongPinMs: Long = 0,
    /**
     * Ids of remote commands this device already ran, so a replayed snapshot can't re-run them.
     * Bounded like the other two applied sets ([SyncState.rememberApplied]); the parent drops a
     * command from its queue after [SyncEngine.COMMAND_TTL_MS], well inside the cap.
     */
    val appliedCommandIds: Set<String> = emptySet(),
    /** The newest `issuedAtMs` applied per action — the replay line (see SyncEngine.newCommands). */
    val appliedCommandMarks: Map<String, Long> = emptyMap(),
    /** Banked idle seconds not yet converted into earned extra time (idle-earn model). */
    val idleEarnBankSeconds: Long = 0,
    /** Idle-earn grants over the last week, for the rolling-window and weekly caps. */
    val earnGrants: List<EarnGrantEntry> = emptyList(),
    /** Result of the most recent remote command, echoed to the parent in the next snapshot. */
    val lastCommandAck: CommandAck? = null,
    /** Why the last self-update attempt failed ("" = the last check was clean). */
    val updateError: String = "",
    /** The last time this phone was in use while Walcott was not running (see ChildSnapshot.downtimeMinutes). */
    val downtimeMinutes: Int = 0,
    val downtimeAtMs: Long = 0,
    /** Blocked-but-not-suspended packages from the last heartbeat self-test (capped; [] = passed). */
    val enforcementGaps: List<String> = emptyList(),
    /** Device-protection keys the phone refused (see ChildSnapshot.restrictionGaps). */
    val restrictionGaps: List<String> = emptyList(),
    /** The phone's other users and profiles, as last looked at (see ChildSnapshot.otherSpaces). */
    val otherSpaces: List<OtherSpace> = emptyList(),
    /** Local minus server clock in ms, as last measured by [ClockGuard]; 0 until measured. */
    val clockSkewMs: Long = 0,
    /**
     * How far this phone's wall clock has moved against its monotonic clock, measured on the phone
     * with no network (see [es.makensi.android.walcott.sync.ClockGuard.localJumpMs]); 0 when nothing has moved.
     * The rules believe the worse of this and [clockSkewMs] ([effectiveClockSkewMs]).
     */
    val localClockDriftMs: Long = 0,
    /** The anchor [localClockDriftMs] was measured against, so a new anchor cannot clear it. */
    val clockDriftAnchorWallMs: Long = 0,
    /** When the wall and monotonic clocks were last read together (see ClockGuard.Anchor). */
    val clockAnchorWallMs: Long = 0,
    val clockAnchorElapsedMs: Long = 0,
    val clockAnchorBoot: Int = -1,
    /** Whether that anchor was taken just after the relay showed the clock right. */
    val clockAnchorVerified: Boolean = false,
    /**
     * The time zone the local clock was last known right in ("" = not yet seen), and how far a
     * zone picked by hand since then has moved the local clock (see ClockGuard.zoneShiftMs).
     * Kept apart from the drift above: that one corrects wall-clock arithmetic, and a zone moves
     * only the local clock the rules are read on.
     */
    val clockAnchorZone: String = "",
    val zoneShiftMs: Long = 0,
    /** The zone seen on the last look, so a zone the network changes is told from one standing still. */
    val clockLastZone: String = "",
    /**
     * What the rules have just done here, waiting to be seen by the parent (see [ChildEvent]).
     * Bounded by [ChildEventLog]; there is no acknowledgement, the parent folds each in by id.
     */
    val ruleEvents: List<ChildEvent> = emptyList(),
    /** The parent app's build, from its snapshots; the child only self-updates up to it (canary). */
    val parentAppVersionCode: Int = 0,
    /**
     * Each parent phone's build and when this child last heard it, by `parentInstanceId`: what
     * decides whether this phone may seal its messages (see [RemoteAction.childSeals]). The max in
     * [parentAppVersionCode] stays for the update canary, which wants exactly that.
     */
    val parentPhones: Map<String, ParentPhone> = emptyMap(),
    /** Wall-clock ms of the last message received over the channel (proof it works end to end). */
    val lastChannelOkMs: Long = 0,
    /** This device's pending emergency-release request (see [PanicProtocol]); null = none. */
    val panic: PanicRequest? = null,
    /**
     * The domain selection this device is delivering to the parent, or the last one it tried:
     * kept after it lands (or runs out of retries) so the monitor screen can say which it was.
     * Replaced wholesale by the next send — one batch at a time is all a parent standing over
     * the phone ever produces. See [DomainDelivery].
     */
    val domainBatch: DomainBatch? = null,
    /**
     * Server second until which a parent's refusal blocks a new request. Counted in server
     * time, like the request itself, so moving the device clock can't wait out the lockout.
     */
    val panicBlockedUntilSec: Long = 0,
    /**
     * How many real seconds one "hour" of an emergency release lasts on this device.
     *
     * [PanicProtocol.CHECKPOINT_INTERVAL_SEC] — a real hour — in every build anyone can install.
     * Nothing in the release build can write anything else here: the only writer is the debug
     * source set's seed receiver, which does not exist in a release APK. It is here rather than
     * in a constant because the twelve-hour window is the one behaviour whose end-to-end test
     * would otherwise take twelve hours to run, and a rule nobody can afford to exercise is a
     * rule nobody exercises.
     */
    val panicIntervalSec: Long = PanicProtocol.CHECKPOINT_INTERVAL_SEC,
    /**
     * A notice has been counted but the relay has not taken it yet (see [PanicProtocol]).
     *
     * The count goes up before the message leaves, because the notice IS that message and the
     * number on it is what the parent is being told. That left two things wrong for as long as
     * the retry ladder ran — about four and a half minutes on a real hour. The child's screen
     * said the notice had been DELIVERED and that the next one was an hour away, at the one
     * moment when the truth is that nothing is going out and the request is minutes from dying;
     * and a process killed anywhere in that window left the claim on disk with nothing to say it
     * had never been acknowledged, so the countdown carried on having banked a notice the parent
     * never received.
     *
     * This is what makes the claim provisional: the screens subtract it until it lands, and a
     * step that finds it still set knows the ladder it belongs to never finished.
     */
    val panicNoticeUnconfirmed: Boolean = false,
    // Parent side
    val parentVersion: Long = 0,
    /**
     * This phone's identity as the parent of this family, minted on its first publish. It rides
     * in every [es.makensi.android.walcott.sync.ParentSnapshot] so this phone can recognise its own snapshots
     * coming back off the relay, and so it can recognise one that is NOT its own (see
     * [es.makensi.android.walcott.sync.SyncEngine.parentSuperseded]). Device-local: never in a backup, so a
     * restore — on this phone or another — always starts a new one.
     */
    val parentInstanceId: String = "",
    /**
     * When another phone was seen managing this family (0 = never). It is set by restoring this
     * family's backup somewhere else, which is how a household tries to give a second parent a
     * phone — and, until this was noticed, the way it silently stopped this one's rule edits
     * from ever reaching a child again.
     */
    val supersededAtMs: Long = 0,
    /** The version that other phone published at, so taking the family back can outrank it. */
    val supersededVersion: Long = 0,
    /**
     * Whether what [supersededAtMs] reports was learned from the CHILDREN — a child running rules
     * newer than this phone's counter (see [SyncEngine.childAhead]) — rather than from another
     * phone's own snapshot. The same remedy, told differently: there may be no other phone at all,
     * only this one's history lost.
     */
    val supersededByChildren: Boolean = false,
    /** Which phone took over ([ParentSnapshot.parentInstanceId]); "" when unknown (see [SyncEngine.newTakeover]). */
    val supersededByInstanceId: String = "",
    /**
     * When this phone's parent chose "Leave it with them": the family is managed from the other
     * phone on purpose. [supersededAtMs] stays set, so "Take it back" stays possible; the screens
     * read this as "this phone no longer manages the family". 0 = not handed over.
     */
    val handedOverAtMs: Long = 0,
    val resolutions: List<Resolution> = emptyList(),
    val bonuses: List<Bonus> = emptyList(),
    /** Pending "locate now" asks, at most one per target device. */
    val locationRequests: List<LocationRequest> = emptyList(),
    /** Remote fixes queued for child devices, cleared as they are acknowledged. */
    val commands: List<RemoteCommand> = emptyList(),
    val children: List<ChildSnapshot> = emptyList(),
    /** deviceId -> wall-clock ms of the last message received from that child. */
    val lastSeen: Map<String, Long> = emptyMap(),
    /** PARENT: requestId -> how often an unanswered help ask has been announced here (see [HelpAsks]). */
    val helpReminders: Map<String, HelpAsks.Reminded> = emptyMap(),
    /** deviceId -> the lastSeen value we already alerted about (one alert per outage). */
    val staleNotifiedLastSeen: Map<String, Long> = emptyMap(),
    /**
     * deviceIds announced as a child's NEW phone, so the "this member has two phones" alert is
     * said once per replacement rather than on every check-in.
     */
    val replacementNotified: Set<String> = emptySet(),
    /**
     * Ids of the releases already announced as never confirmed (see
     * [SyncManager.announceUnconfirmedReleases]), so each is said once rather than every catch-up.
     */
    val releaseUnconfirmedNotified: Set<String> = emptySet(),
    /** deviceIds already alerted for having enforcement inactive (cleared when it recovers). */
    val enforcementNotified: Set<String> = emptySet(),
    /** deviceId -> the child's pinWrongTotal we already alerted about (one alert per new failure). */
    val pinAlertedTotal: Map<String, Int> = emptyMap(),
    /** deviceIds already alerted for missing usage access (cleared when it recovers). */
    val usageAccessNotified: Set<String> = emptySet(),
    /** deviceIds already alerted for mock-GPS fixes (cleared when the trail is clean again). */
    val mockLocationNotified: Set<String> = emptySet(),
    /** deviceIds already alerted for low battery (cleared when charged/plugged in — see HealthAlerts). */
    val lowBatteryNotified: Set<String> = emptySet(),
    /** PARENT: devices already alerted for nearly-full storage (cleared once they free some up). */
    val lowStorageNotified: Set<String> = emptySet(),
    /** deviceId -> the [LastGasp.atMs] already announced, so a re-emitted snapshot says it once. */
    val lastGaspNoted: Map<String, Long> = emptyMap(),
    /**
     * deviceId -> the lock-screen line this phone asked to be put on that device, while lost mode
     * is asked for. What the device has actually done is read from its snapshot ([ChildSnapshot.lostMode]).
     */
    val lostModeAsked: Map<String, String> = emptyMap(),
    /** deviceIds already alerted for network location off (cleared when it recovers). */
    val networkLocationNotified: Set<String> = emptySet(),
    /** deviceIds already alerted for a failed enforcement self-test (cleared when it passes). */
    val selfTestNotified: Set<String> = emptySet(),
    /** deviceIds already alerted for clock tampering (cleared once the skew is back to normal). */
    val clockTamperNotified: Set<String> = emptySet(),
    /**
     * Packages a child has told us it cannot turn into an icon (see [IconPayload.unavailable]),
     * each mapped to when it last said so. Left out of icon requests until the entry ages out
     * ([IconSync.suppressed]), so a drawable that will not render stops being asked for on every
     * publish — without the "not now" hardening into "not ever", which is what left one app
     * behind a monogram permanently while every other icon arrived.
     *
     * Replaces the old `iconsUnavailable` set, and deliberately under a new key: the old one is
     * dropped as an unknown key on first read, so every package a parent had blacklisted for
     * good gets asked for again on the next publish. That re-ask IS the migration.
     */
    val iconsUnrenderable: Map<String, Long> = emptyMap(),
    /**
     * A rule edit is written locally but not yet published (see [es.makensi.android.walcott.data.PolicyPush]).
     *
     * PERSISTED, and that is the point rather than a detail: a child refuses a policy whose
     * version has not gone up (the replay gate), so a held edit lost to a process death would
     * never be adopted — the periodic re-emit would keep publishing it under the old version and
     * every child would keep rejecting it, for ever. The flag is what lets the next start-up
     * notice and push.
     */
    val pendingPolicyPush: Boolean = false,
    /**
     * When the edit still waiting was first made (0 = nothing waiting). The ceiling in
     * [es.makensi.android.walcott.data.PolicyPush] is measured from here, so a sitting that goes on and on
     * cannot keep pushing its own earliest change further into the future.
     */
    val policyHoldStartedAtMs: Long = 0,
    /** The policy as last put on the wire, so the screens can say which settings are still local. */
    val deployedPolicyJson: String = "",
    /**
     * The [parentVersion] at which [deployedPolicyJson] first went out (see
     * [ParentSnapshot.policyVersion]): a child that has adopted at least this runs this phone's
     * current rules. 0 = not stamped yet, and a takeover resets it so it is stamped afresh.
     */
    val policyVersion: Long = 0,
    /** Which rules [policyVersion] was stamped for, as last put on the wire ([SyncEngine.policyFingerprint]). */
    val policyStampPrint: String = "",
    /**
     * Parent: the end of the latest relay refusal a child reported and this phone said out loud,
     * and the relay day it last warned of the family's allowance running low (see
     * `SyncManager.noteFamilyRelayQuota`).
     */
    val relayQuotaNotifiedUntilMs: Long = 0,
    val relayNearLimitWarnedDay: Long = 0,
    /**
     * True when this family's rules no longer fit in one relay message even stripped of
     * everything else (see [ParentFit]). Every publish is then refused, so no child hears any
     * rule change again — a failure that must be said out loud rather than left to a debug log.
     */
    val policyTooLarge: Boolean = false,
    /** deviceId -> the parent version that child has confirmed, and when it did. */
    val policyConfirmedVersion: Map<String, Long> = emptyMap(),
    val policyConfirmedAtMs: Map<String, Long> = emptyMap(),
    /**
     * deviceIds already alerted for a web filter that the rules ask for but that isn't running
     * (cleared when the tunnel comes back, so a later lapse alerts again).
     */
    val webFilterNotified: Set<String> = emptySet(),
    /**
     * Devices that tried to follow a relay move and could not find the family there (see
     * [RemoteAction.DETAIL_RELAY_UNREACHABLE]). The old relay stays open while any is listed;
     * a device leaves the list by moving, or by being removed.
     */
    val relayStranded: Set<String> = emptySet(),
    /** Devices already alerted for being in safe mode (see the child's CrashBreaker); cleared when they leave it. */
    val safeModeNotified: Set<String> = emptySet(),
    /**
     * Child-side throttle for the self-repair nudges: fix key -> wall-clock ms of the last
     * notification. Lives here rather than in memory because the check runs from an alarm whose
     * process may not have survived since the previous one (see [es.makensi.android.walcott.sync.ChildHealthCheck]).
     */
    val childFixNotifiedAt: Map<String, Long> = emptyMap(),
    /**
     * deviceId -> the last health report, as parents before [diagHistory] stored it. Kept only
     * so those reports survive the update: the first new report for a device migrates it into
     * the history and clears this. Never written any more.
     */
    val diagReports: Map<String, DiagPayload> = emptyMap(),
    /**
     * deviceId -> its recent health reports, newest first, capped at [MAX_DIAG_HISTORY]. A
     * report is a snapshot of one moment, not a live status, so they accumulate instead of
     * overwriting: "it was already failing on Tuesday" is the question a single report can't
     * answer. Live status comes from the child's check-in ([ChildSnapshot]).
     */
    val diagHistory: Map<String, List<StoredDiag>> = emptyMap(),
    /**
     * PARENT, device-local: deviceId -> the notification pages that device has sent, newest page
     * first (see [NotificationPayload]).
     *
     * Never in the policy and never in a backup: this is somebody's messages, it belongs to the
     * phone that asked for it, and a family restoring a backup on a new phone should start from a
     * blank page rather than inherit a log they cannot even ask that device to confirm.
     */
    val notificationPages: Map<String, List<NotificationPayload>> = emptyMap(),
    /**
     * PARENT, device-local: deviceId -> the unlock PIN this phone last set on that device.
     *
     * Held in the clear on purpose, and only here. Setting a PIN remotely is useless if the person
     * supporting cannot then read it back down the phone — "I have changed it, but I do not know to
     * what" is not help. Same reasoning, and the same boundaries, as the family PIN a parent can
     * reveal ([FamilyIdentity.pinPlain]): device-local, never on the wire, never in the backup.
     */
    val lastLockPin: Map<String, String> = emptyMap(),
    /**
     * CHILD, device-local: this device's lock-screen reset token, base64. Never travels — it is the
     * thing that would let anybody holding it change the lock (see [es.makensi.android.walcott.enforcement.LockScreen]).
     */
    val lockTokenB64: String = "",
    /**
     * CHILD: this device's unlock credential is one WALCOTT set, not one its owner chose.
     *
     * Recorded so the emergency release can hand the lock screen back along with everything else.
     * A release that leaves a parent-set PIN behind hands over a phone whose owner may never have
     * been told the number — and with Device Owner gone there is nothing left that can reset it,
     * so the only way in is the factory reset this whole feature exists to avoid. Cleared when the
     * lock is removed again, so a credential the owner has since chosen for themselves is never
     * mistaken for ours.
     */
    val lockPinSetByUs: Boolean = false,
    /** CHILD: how many times this device has had to put its own ringer back. Cumulative. */
    val ringerRestores: Int = 0,
    /**
     * deviceId -> "requestId@checkpoints" of the emergency release already alerted about, so
     * each two-hourly notice raises exactly one alert and a re-started request alerts again.
     */
    val panicAlerted: Map<String, String> = emptyMap(),
    /**
     * Pending-operation ids the parent dismissed from the home (a delivered install the child
     * never finished). Bounded; the op itself expires with its 7-day TTL anyway.
     */
    val dismissedOpIds: List<String> = emptyList(),
    /**
     * deviceId -> wall-clock ms when the parent FIRST saw that device's install window open
     * (from [ChildSnapshot.installExemptionUntilMs]), and when it last reminded about it.
     * Cleared when the window closes; drives the hourly "installs are still allowed" nag
     * (see [InstallWindowReminder]).
     */
    val installWindowSeen: Map<String, Long> = emptyMap(),
    val installWindowRemindedAt: Map<String, Long> = emptyMap(),
    /**
     * deviceId -> wall-clock ms when the parent first saw that child reporting settings nobody
     * had granted ([ChildSnapshot.setupUnmet]), and when it last reminded about them. Cleared
     * the moment the device reports clean, so a device set up properly is never mentioned again
     * and a later relapse starts a fresh clock (see [SetupReminder]).
     */
    val setupPendingSince: Map<String, Long> = emptyMap(),
    val setupRemindedAt: Map<String, Long> = emptyMap(),
    /** When the parent last saved a family backup file (0 = never), for the backup card. */
    val lastBackupAtMs: Long = 0,
    /** When this device first ran as a parent (0 = not yet); anchors the backup reminders. */
    val parentSetupAtMs: Long = 0,
    /** Last policy edit on this parent — a backup older than this is stale (see BackupReminder). */
    val lastPolicyEditAtMs: Long = 0,
    /** Last backup reminder shown, so the escalation ladder doesn't repeat a step. */
    val lastBackupReminderAtMs: Long = 0,
    /**
     * KDF output for the on-device copies in shared storage ([LocalBackupStore]), derived from the
     * parent PIN the last time it was set or entered. Empty until then, which is what keeps the
     * nightly rewrite silent: no prompt, and the PIN itself is never stored.
     */
    val localBackupKeyB64: String = "",
    val localBackupSaltB64: String = "",
    /**
     * What [localBackupKeyB64] was derived from: `FamilyBackup.SOURCE_PASSPHRASE` for a key the
     * parent chose, blank for one derived from the PIN by builds before 0.107. The PIN-derived
     * key is never used again: a four-digit PIN sealing the family's signing key in shared
     * storage was an offline brute force away from the whole family, so the copies are only
     * written under a passphrase now.
     */
    val localBackupKeySource: String = "",
    /** Epoch day each rotation slot was last written on, keyed by [BackupRotation.Slot] name. */
    val localBackupDays: Map<String, Long> = emptyMap(),
    /**
     * The document each slot writes into, keyed by slot name. Remembered because a reinstalled app
     * cannot find the previous install's files again, and inserting over their MediaStore rows
     * fails outright — see [LocalBackupStore.write].
     */
    val localBackupUris: Map<String, String> = emptyMap(),
    /** True while the last nightly write failed, so the backup card can say so. */
    val localBackupError: Boolean = false,
    /** Domain batches arriving from children, complete or still missing slices (see [DomainInbox]). */
    val domainInbox: List<DomainInboxEntry> = emptyList(),
    /** Slice acknowledgements echoed to children so they stop resending; bounded, newest last. */
    val domainAcks: List<String> = emptyList(),
    /**
     * Batch ids the parent has already answered — applied or discarded. Slices keep arriving for
     * a short while after either (an ack takes a round trip), and without this a discarded
     * request would reappear on the home with the next nudge.
     */
    val domainsHandled: List<String> = emptyList(),
    /** Every app package ever seen across children, to notify only on genuinely new installs. */
    val seenAppPackages: Set<String> = emptySet(),
    /** True once [seenAppPackages] was seeded from existing data (prevents a first-run flood). */
    val seenAppsSeeded: Boolean = false,
    /** The activity feed, oldest first, capped at [EVENT_LOG_MAX] (see [ParentEvent]). */
    val events: List<ParentEvent> = emptyList(),
    /**
     * Per-child daily screen-time totals (childId, or deviceId for legacy devices ->
     * epochDay -> seconds), accumulated from snapshots. A snapshot only carries a 7-day
     * window, so this ledger is what makes longer averages possible on the parent.
     */
    val usageHistory: Map<String, Map<Long, Long>> = emptyMap(),
    /**
     * The same ledger keeping WHICH apps the days went to: child key -> day -> package ->
     * seconds (see [UsageLedger.mergeByApp]). Beside the totals rather than replacing them,
     * so the averages every parent already has on file keep working.
     */
    val usageByApp: Map<String, Map<Long, Map<String, Long>>> = emptyMap(),
    /**
     * What each child's filter and rules blocked, keyed the same way (see [BlockLedger]). Its
     * size does not depend on how long the family has been running Walcott: a bounded window of
     * days plus a bounded archive of everything older, which is what makes "all time" a number
     * this phone can keep answering in three years.
     */
    val blockLedgers: Map<String, BlockLedger.Ledger> = emptyMap(),
    // Both sides
    /**
     * ntfy `time` (unix seconds) of the newest message this device has processed. Used as the
     * `since=` cursor so WebSocket reconnects and background polls replay missed messages
     * instead of losing them.
     */
    val ntfySinceSec: Long = 0,
    /** The same cursor for each relay other than the primary this phone listens to, by URL. */
    val relayCursors: Map<String, Long> = emptyMap(),
    /**
     * When the family was last heard on each relay, by URL: on a child, a parent snapshot; on a
     * parent, a message from a child. What decides where a parent publishes besides the primary,
     * and when a child may stop listening to its backups (see [RelayFailover]).
     */
    val relayHeardAtMs: Map<String, Long> = emptyMap(),
    /**
     * Parent: how long its primary relay has gone without answering, counted over this phone's
     * online time and ticked on its catch-up alarm (see [RelayFailover.Quiet]).
     */
    val primaryQuiet: RelayFailover.Quiet = RelayFailover.Quiet(),
    /** Child: its watch over the primary, and the hunt for the parent's switch order (see [RelayHunt]). */
    val hunt: RelayHunt.Hunt = RelayHunt.Hunt(),
    /** Parent: the switch of relay in progress, or the last one finished; null when none (see [RelaySwitchState]). */
    val relaySwitch: RelaySwitchState? = null,
    /**
     * Child: when the parent was last heard — a parent snapshot that still spoke for its phone.
     * What lets a child stop waiting on the update canary for a parent it cannot hear (see
     * [es.makensi.android.walcott.update.PARENT_UNHEARD_MAX_MS]). 0 until the first one, and counted from the
     * first start of this build when there was none.
     */
    val lastParentSnapshotAtMs: Long = 0,
    /**
     * Parent: the devices that have confirmed the relay move in flight. A set of its own rather
     * than each row's last command, which the next command — any command — overwrote, leaving the
     * old relay fed for the whole week of the window.
     */
    val relayMoved: Set<String> = emptySet(),
    /**
     * Parent: the builds of the family's OTHER parent phones, by their [ParentSnapshot.parentInstanceId],
     * with when each was last heard — so this one does not start sealing envelopes a second
     * parent phone on an older build cannot open (see [RemoteAction.parentSeals]).
     */
    val otherParentBuilds: Map<String, ParentBuild> = emptyMap(),
    /**
     * Parent: when each device was last heard on this phone's primary — not on a relay being left
     * behind. What tells a switch that a phone has arrived, whatever it answered (see
     * SyncManager.movedDevices).
     */
    val heardOnPrimaryAtMs: Map<String, Long> = emptyMap(),
    /** Parent: the relay outage last told about, by [RelayOutage.Reason] name; "" while none stands. */
    val relayOutageNotified: String = "",
) {
    /**
     * Child: whether this phone seals what it sends (see [RemoteAction.childSeals]), judged against
     * the rules it runs, and seeded from [parentAppVersionCode] on a child updated from a build that
     * kept no per-phone record ([RemoteAction.parentPhonesOrSeed]).
     */
    fun sealsMessages(nowMs: Long): Boolean = RemoteAction.childSeals(
        RemoteAction.parentPhonesOrSeed(parentPhones, parentAppVersionCode, lastParentSnapshotAtMs, appliedParentVersion),
        nowMs,
        appliedParentVersion,
    )

    /**
     * This state with a "Leave it with them" chosen on a build before [handedOverAtMs] read as what
     * it was. Those builds answered it by clearing [supersededAtMs] and kept [supersededVersion],
     * which nothing else leaves behind (taking the family back clears both); read as a fresh
     * phone, the next snapshot from the phone that took over raised the urgent alert once more.
     * The instants are unknown, and only ever compared with 0.
     */
    fun withLegacyHandover(): SyncState =
        if (supersededAtMs == 0L && supersededVersion > 0 && handedOverAtMs == 0L) {
            copy(supersededAtMs = 1L, handedOverAtMs = 1L)
        } else {
            this
        }

    /** The clock skew the rules act on (see [es.makensi.android.walcott.sync.ClockGuard.effectiveSkew]). */
    val effectiveClockSkewMs: Long
        get() = es.makensi.android.walcott.sync.ClockGuard.effectiveSkew(clockSkewMs, localClockDriftMs)

    /**
     * Whether the clock the rules are read on is provably wrong: the wall clock (see
     * [effectiveClockSkewMs]) or the time zone, picked by hand (see [zoneShiftMs]).
     */
    val clockTampered: Boolean
        get() = es.makensi.android.walcott.sync.ClockGuard.isTampered(effectiveClockSkewMs) ||
            es.makensi.android.walcott.sync.ClockGuard.isTampered(zoneShiftMs)

    /** The move the parent is told about: whichever of the two is larger. */
    val reportedClockSkewMs: Long
        get() = es.makensi.android.walcott.sync.ClockGuard.effectiveSkew(effectiveClockSkewMs, zoneShiftMs)

    /** The feed with [event] appended, dropping whatever fell out of the retention window. */
    fun plusEvent(event: ParentEvent): SyncState = copy(events = pruneEvents(events + event, event.atMs))

    companion object {
        /** Feed cap: bounded so DataStore stays small however busy the family is. */
        const val EVENT_LOG_MAX = 120

        /**
         * How many applied ids a child remembers per kind.
         *
         * Idempotence only has to outlive the sender: the parent retires resolutions and bonuses
         * within days ([es.makensi.android.walcott.sync.ParentFit]) and commands after a week, so an id that
         * falls off the end here can no longer arrive to be re-applied. What it buys is a set
         * that stops growing — on a phone enrolled for years the alternative was thousands of
         * UUIDs re-serialized into DataStore on every single check-in.
         */
        const val APPLIED_IDS_MAX = 200

        /**
         * [current] plus [fresh], newest last, capped at [APPLIED_IDS_MAX].
         *
         * Insertion order is the whole mechanism, so the set must stay a LinkedHashSet — which is
         * what `+` on a Set produces, and what kotlinx.serialization reads back.
         */
        fun rememberApplied(current: Set<String>, fresh: Collection<String>): Set<String> {
            val merged = current + fresh
            if (merged.size <= APPLIED_IDS_MAX) return merged
            return merged.toList().takeLast(APPLIED_IDS_MAX).toSet()
        }

        /**
         * How far back the feed goes. "Recent activity" that shows something from three weeks
         * ago isn't recent, and on a quiet family the count cap alone would never bite.
         */
        const val EVENT_RETENTION_MS = 7 * 24 * 60 * 60 * 1000L

        /** Events worth keeping at [nowMs]: inside the window, and at most [EVENT_LOG_MAX]. */
        fun pruneEvents(events: List<ParentEvent>, nowMs: Long): List<ParentEvent> =
            events.filter { nowMs - it.atMs <= EVENT_RETENTION_MS }.takeLast(EVENT_LOG_MAX)
    }
}

/**
 * Parent: a switch of the family's relay — the order sent, where to, and how the phones follow.
 * The phones that have moved are the migration's (see [SyncState.relayMoved]); [ignored] are the
 * ones the parent chose not to wait for. [doneAtMs] once every other current phone has moved.
 */
@Serializable
data class RelaySwitchState(
    val to: String,
    val from: String,
    val startedAtMs: Long,
    val lastOrderAtMs: Long,
    val ignored: Set<String> = emptySet(),
    val doneAtMs: Long = 0,
    /** Ended by running out of time (see [es.makensi.android.walcott.sync.RemoteAction.RELAY_MIGRATION_WINDOW_MS]), not by every phone moving. */
    val expired: Boolean = false,
)

/** Another parent phone's build, and when it was last heard (see [SyncState.otherParentBuilds]). */
@Serializable
data class ParentBuild(val versionCode: Int, val heardAtMs: Long)

/**
 * One family's sync bookkeeping. [familyId] picks the file; a parent holding several families
 * keeps their children, feeds and alert state strictly apart (see [es.makensi.android.walcott.data.FamilyIds]).
 */
class SyncStore(context: Context, familyId: String = es.makensi.android.walcott.data.FamilyIds.DEFAULT) {

    private val dataStore = es.makensi.android.walcott.data.WalcottDataStores.get(
        context,
        es.makensi.android.walcott.data.WalcottDataStores.fileName(FILE, familyId),
    )
    private val key = stringPreferencesKey("sync_json")

    /** Where a blob this build could not read is set aside, once, before anything is written over it. */
    private val unreadableKey = stringPreferencesKey("sync_json_unreadable")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = SyncState.serializer()

    /**
     * The last state that decoded in this process — what a read answers while the stored one
     * cannot be read, rather than a blank one.
     *
     * A blank one is not harmless here. It used to be what any unreadable blob decoded to, and the
     * next write saved it: on a parent that is the version counter back to zero, and every child
     * — which only adopts rules newer than the last it applied — refusing every edit from then on
     * while the screens said "up to date"; on a child, the ledger of commands already run.
     */
    @Volatile private var lastGood: SyncState? = null

    private fun strict(raw: String): SyncState? =
        runCatching { json.decodeFromString(serializer, raw) }.getOrNull()?.withLegacyHandover()?.also { lastGood = it }

    private fun decode(raw: String?): SyncState {
        if (raw == null) return SyncState()
        return strict(raw) ?: run {
            es.makensi.android.walcott.debug.DebugLog.e("WalcottSync", "stored sync state is unreadable; keeping the last good one")
            lastGood ?: SyncState()
        }
    }

    val state: Flow<SyncState> = with(es.makensi.android.walcott.data.WalcottDataStores) { dataStore.data.map { decode(it[key]) }.retryingReads() }

    suspend fun current(): SyncState = dataStore.data.map { decode(it[key]) }.first()

    suspend fun update(transform: (SyncState) -> SyncState) {
        dataStore.edit { prefs ->
            val raw = prefs[key]
            val parsed = raw?.let { strict(it) }
            // Set aside before it is written over, once: what was lost is then still on the phone
            // for whoever comes to look, instead of gone with the first write after a bad update.
            if (raw != null && parsed == null && prefs[unreadableKey] == null) prefs[unreadableKey] = raw
            val current = parsed ?: if (raw == null) SyncState() else decode(raw)
            prefs[key] = json.encodeToString(serializer, transform(current))
        }
    }

    private companion object {
        const val FILE = "walcott_sync"
    }
}
