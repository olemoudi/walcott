package es.makensi.android.walcott.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.PrivateKey
import java.security.PublicKey

// --- Payloads (the plaintext that travels inside the encrypted envelope) ---

@Serializable
data class UsageEntry(val categoryId: String, val seconds: Long)

@Serializable
data class ExtraTimeRequest(
    val requestId: String,
    /**
     * The extra-time target key: a category id, a package name (single app), or the
     * "all apps" sentinel (ExtraTime.ALL_APPS). Named for history; it is the generic key the
     * grant is applied under.
     */
    val categoryId: String,
    val minutes: Int,
    val reason: String = "",
    val createdAtEpochMs: Long,
    /** Human label when the target is an app or "all apps"; "" for a category (resolved by id). */
    val targetLabel: String = "",
)

@Serializable
data class Resolution(
    val requestId: String,
    val approved: Boolean,
    val grantedMinutes: Int,
    val resolvedAtEpochMs: Long,
)

/**
 * A child asking for something. [kind] is an open set: "app" (approval opens a timed
 * install window on the child's device) or "other" (free-form; resolving it is just an
 * acknowledgement — the actual conversation happens off-app).
 */
@Serializable
data class ChildRequest(
    val requestId: String,
    val kind: String,
    val text: String,
    val createdAtEpochMs: Long,
    /** The Play package for [KIND_INSTALL] (text carries the human label); "" otherwise. */
    val pkg: String = "",
) {
    companion object {
        const val KIND_APP = "app"
        const val KIND_OTHER = "other"

        /** Domains an app was seen resolving, sent for the parent to block (see [DomainAsk]). */
        const val KIND_DOMAINS = "domains"

        /**
         * One concrete app, shared from the Play Store on the child's phone. Approval pushes
         * an install of exactly [pkg] (the tight single-app window), never a blanket window.
         */
        const val KIND_INSTALL = "install"

        /**
         * "I need help with this phone", from the one button on an assisted device's screen.
         *
         * Its own kind rather than a [KIND_OTHER] with a fixed sentence, because it is the only
         * ask that is about the PERSON rather than about an app: it is what an adult being helped
         * has instead of a phone call they cannot always make, and the parent's side treats it as
         * the most urgent thing on the screen.
         */
        const val KIND_HELP = "help"
    }
}

/**
 * One slice of a batch of domains a child is handing the parent.
 *
 * Every slice carries the shape of the whole batch ([chunks]), so it is its own manifest: the
 * parent learns what to expect from whichever slice arrives first, in any order, and no handshake
 * can wedge waiting for one. A slice is confirmed by its [DomainDelivery.ackId] appearing in
 * [ParentSnapshot.domainAcks]; anything still unconfirmed is simply sent again.
 */
@Serializable
data class DomainChunk(
    val batchId: String,
    val packageName: String,
    val label: String,
    val index: Int,
    val chunks: Int,
    val domains: List<String>,
)

/**
 * Splitting a selection of domains across messages, and putting it back together.
 *
 * The channel carries one small message at a time with no delivery guarantee, and a child
 * snapshot that outgrows the cap is rejected whole — which takes the child off the air
 * entirely, not just its domains (see [SnapshotFit]). So a selection travels in slices small
 * enough that a snapshot carrying a couple still fits, each resent until the parent confirms it.
 *
 * Pure, because "no domain lost, none duplicated, whatever order they arrive in" is the whole
 * promise being made to a parent who just ticked forty boxes.
 */
object DomainDelivery {

    /** Domains per slice. Ten plus the header is a few hundred bytes on the wire. */
    const val DOMAINS_PER_CHUNK = 10

    /** How many unconfirmed slices one snapshot offers to carry. */
    const val CHUNKS_PER_MESSAGE = 2

    /**
     * How many publishes in a row may go unconfirmed before the child stops trying. With the
     * nudge interval the child uses after a send, that is a couple of minutes — long past the
     * moment the parent is still holding the phone, and short enough that an undeliverable batch
     * can't resend for the rest of the day. Giving up is reported on the child's screen, not
     * swallowed: a selection that never arrived has to be visibly worth doing again.
     *
     * Counted *since the last confirmed slice*, not over the batch's life. A batch only offers
     * [CHUNKS_PER_MESSAGE] slices per publish, so a big selection legitimately needs many more
     * publishes than this to finish; a total-attempt bound would abandon it half-delivered on a
     * perfectly healthy channel.
     */
    const val MAX_ATTEMPTS = 8

    fun giveUp(roundsWithoutAck: Int): Boolean = roundsWithoutAck >= MAX_ATTEMPTS

    fun ackId(batchId: String, index: Int): String = "$batchId#$index"

    /** [domains] as slices, in order. An empty selection produces no slices. */
    fun chunk(batchId: String, packageName: String, label: String, domains: List<String>): List<DomainChunk> {
        val clean = domains.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return emptyList()
        val slices = clean.chunked(DOMAINS_PER_CHUNK)
        return slices.mapIndexed { index, slice ->
            DomainChunk(batchId, packageName, label, index, slices.size, slice)
        }
    }

    /**
     * The batch's domains once every slice has arrived, or null while any is missing — so a
     * parent is never shown half a request as though it were the whole of it.
     */
    fun assemble(received: Collection<DomainChunk>): List<String>? {
        val expected = received.firstOrNull()?.chunks ?: return null
        val byIndex = received.associateBy { it.index }
        if (byIndex.size != expected || (0 until expected).any { it !in byIndex }) return null
        return (0 until expected).flatMap { byIndex.getValue(it).domains }.distinct()
    }

    /** The batch to start for [domains], or null when there is nothing worth sending. */
    fun start(batchId: String, packageName: String, label: String, domains: List<String>): DomainBatch? =
        chunk(batchId, packageName, label, domains)
            .takeIf { it.isNotEmpty() }
            ?.let { DomainBatch(batchId, packageName, label, it) }

    /**
     * The slices to attach to the next publish: the oldest unconfirmed ones, bounded so the
     * snapshot still fits. Empty once the batch is delivered or abandoned, which is what stops
     * a finished batch from riding every message for the rest of the day.
     */
    fun forPublish(batch: DomainBatch?): List<DomainChunk> =
        if (batch == null || batch.delivered || batch.abandoned) emptyList()
        else batch.pending.take(CHUNKS_PER_MESSAGE)

    /** [batch] after a publish that carried slices — one more round with nothing confirmed yet. */
    fun published(batch: DomainBatch): DomainBatch = batch.copy(roundsWithoutAck = batch.roundsWithoutAck + 1)

    /**
     * [batch] with whatever [acks] confirms marked off. Any new confirmation resets the give-up
     * counter: the channel just proved it works, so the remaining slices deserve a full run of
     * attempts rather than inheriting the impatience built up before it recovered.
     */
    fun acked(batch: DomainBatch, acks: Collection<String>): DomainBatch {
        val confirmed = batch.slices
            .map { it.index }
            .filter { ackId(batch.batchId, it) in acks }
            .toSet()
        val fresh = confirmed - batch.ackedIndexes
        if (fresh.isEmpty()) return batch
        return batch.copy(ackedIndexes = batch.ackedIndexes + fresh, roundsWithoutAck = 0)
    }
}

/**
 * A batch of domains as the sending child tracks it: every slice, which ones the parent has
 * confirmed, and how many publishes have gone by since the last confirmation.
 *
 * Lives here rather than in the app's sync state because "when is this delivered, and when do we
 * stop trying" is exactly the logic that must not be discovered by tapping through an emulator.
 */
@Serializable
data class DomainBatch(
    val batchId: String,
    val packageName: String,
    val label: String,
    val slices: List<DomainChunk>,
    val ackedIndexes: Set<Int> = emptySet(),
    /** Publishes carrying slices since the last one the parent confirmed (see [DomainDelivery.MAX_ATTEMPTS]). */
    val roundsWithoutAck: Int = 0,
) {
    val pending: List<DomainChunk> get() = slices.filterNot { it.index in ackedIndexes }

    val delivered: Boolean get() = pending.isEmpty()

    /** Out of retries with slices still unconfirmed: the child stops, and says so. */
    val abandoned: Boolean get() = !delivered && DomainDelivery.giveUp(roundsWithoutAck)

    val domainCount: Int get() = slices.sumOf { it.domains.size }
}

/**
 * The summary line of a [ChildRequest.KIND_DOMAINS] ask, in the request's existing text field so
 * that a parent running an older build still reads a sentence instead of an empty request. The
 * domains themselves travel as [DomainChunk]s, which is what a selection of any size needs.
 *
 * Format: `Label (package): a.com, b.com`. Pure and symmetrical, because the parent's blocking
 * actions depend on getting the package back out intact.
 */
object DomainAsk {

    data class Parsed(val label: String, val packageName: String, val domains: List<String>)

    fun encode(label: String, packageName: String, domains: List<String>): String =
        "$label ($packageName): " + domains.joinToString(", ")

    /** The payload, or null when [text] isn't one — an ask of another kind, or a mangled one. */
    fun decode(text: String): Parsed? {
        val split = text.lastIndexOf("): ")
        if (split <= 0) return null
        val head = text.substring(0, split)
        val open = head.lastIndexOf(" (")
        if (open <= 0) return null
        val packageName = head.substring(open + 2)
        if (packageName.isEmpty() || '(' in packageName) return null
        val domains = text.substring(split + 3)
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (domains.isEmpty()) return null
        return Parsed(head.substring(0, open), packageName, domains)
    }
}

/** An unsolicited reward the parent grants to a specific child (chores, good behaviour…). */
@Serializable
data class Bonus(
    val id: String,
    val targetDeviceId: String,
    val categoryId: String,
    val minutes: Int,
    val epochDay: Long,
)

/** One day of usage, for the weekly report. */
@Serializable
data class DayUsage(val epochDay: Long, val usage: List<UsageEntry> = emptyList())

/** A user app installed on a child device, reported so the parent can classify it. */
@Serializable
data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    /**
     * Whether this app SHIPPED WITH THE PHONE rather than being installed by the family.
     *
     * Reported because the parent's answer to it differs: an app the family installed is
     * managed as a matter of course, and a preinstalled one is only managed if they ask for it
     * by name (see `AppPolicy.manageSystemApp`) — so a screen that cannot tell them apart is a
     * screen offering a limit it may have no way to keep.
     *
     * False on a child too old to say, which is the reading that was already being assumed.
     */
    val system: Boolean = false,
    /**
     * Whether this is an app the child reaches a PERSON with — the phone, contacts, the
     * messaging app.
     *
     * Reported because the parent's screens judge apps with the same engine the child's phone
     * does, and the engine exempts these from the limits nobody wrote about them (see
     * `FamilyConfig.reachOutPackages` and `essentialPackages`). Without the flag the parent's
     * "what is stopping them" would list the phone as out of time under a family default, on a
     * device that would never have blocked it.
     */
    val reachOut: Boolean = false,
    /**
     * Whether this is an app the phone itself runs on — its home screen, a keyboard, an alarm
     * clock — which that phone never limits by anything (see `AppInventory.infrastructurePackages`).
     *
     * Reported for the same reason as [reachOut], only stronger: a limit the parent sets on one of
     * these is not applied at all, and the parent is owed that on the screen where they set it.
     * Older children never send it, so it reads false for them, which is what they enforce.
     */
    val alwaysAvailable: Boolean = false,
)

/**
 * The apps on this list the phone that reported it can actually be asked to close: everything
 * the family installed, plus the preinstalled ones they named (see
 * [es.makensi.android.walcott.rules.FamilyConfig.managedSystemPackages]).
 *
 * The parent's screens compute verdicts from the rules and this list, so they need the same
 * answer the child's enforcement loop reaches from `AppInventory.managedPackages` — otherwise a
 * screen counts down to "Blocked" over a browser that goes on opening perfectly well, which is
 * a screen contradicting the phone it is describing on exactly the apps a day disappears into.
 */
fun List<InstalledAppInfo>.managedUnder(config: es.makensi.android.walcott.rules.FamilyConfig): List<InstalledAppInfo> {
    val optedIn = config.managedSystemPackages()
    return filter { !it.system || it.packageName in optedIn }
}

/**
 * A child's pending emergency-release request (see [PanicProtocol]). Travels in every
 * [ChildSnapshot] while it is alive, so the parent sees it on any check-in — not only on the
 * hourly notice — and can refuse it with [RemoteAction.DENY_PANIC].
 */
@Serializable
data class PanicRequest(
    val id: String,
    /** Server second when the child started it (the local clock is never trusted here). */
    val startedAtSec: Long,
    /**
     * Server second the relay stamped on the last notice it took — the clock the twelve hours
     * are counted on, and the reason moving the device's own clock buys nothing.
     */
    val lastCheckpointSec: Long,
    /** Notices the relay has taken; [PanicProtocol.REQUIRED_CHECKPOINTS] releases the device. */
    val checkpoints: Int = 0,
    /**
     * Local wall clock when that notice went out. Scheduling only — an alarm understands no
     * other clock, and a device with no network has no other clock either.
     *
     * It is also what the final three minutes are measured from, so they survive a process death:
     * a phone killed between the twelfth notice and its own release comes back knowing how much
     * of the parent's last chance is left, instead of starting the pause again or skipping it.
     */
    val lastNoticeAtMs: Long = 0,
)

/**
 * Something the rules did on the child device, reported so the parent's activity wall can show
 * the everyday rhythm — "Ana ran out of Roblox", "bedtime started" — and not only the alarms.
 *
 * Carries its own [id] so the parent can fold it in exactly once however many times the snapshot
 * is re-emitted, and its own [label], because the parent may never have heard of the package
 * (an app installed and used before its list next travelled).
 *
 * Deliberately tiny and few: this rides in every snapshot until it ages out, and a snapshot that
 * outgrows the message cap takes the whole child off the air (see [SnapshotFit]).
 */
@Serializable
data class ChildEvent(
    val id: String,
    val atMs: Long,
    /** One of the KIND_* constants; a parent skips kinds it doesn't know (forward compat). */
    val kind: String,
    val pkg: String = "",
    val label: String = "",
) {
    companion object {
        /** One app's daily limit ran out. [pkg]/[label] name it. */
        const val KIND_BUDGET_OUT = "budget_out"

        /** Bedtime began: everything went quiet at once, so it is one line, not one per app. */
        const val KIND_BEDTIME = "bedtime"

        /** A family screen-free window began. Same reasoning as bedtime. */
        const val KIND_SCREEN_FREE = "screen_free"

        /**
         * A close-tracking session stopped itself before the parent's deadline (see
         * [LiveTracking.BATTERY_FLOOR_PERCENT]). Reported because the alternative is a parent
         * watching a map that quietly stopped moving and drawing their own conclusion from it.
         */
        const val KIND_LIVE_TRACKING_ENDED = "live_tracking_ended"

        /**
         * An app kept going for minutes inside a window that had shut the phone, and lost its
         * connection for the rest of it (see `Curfew`). [pkg]/[label] name it.
         *
         * Worth a line precisely because it is an app the suspension could not reach — a system
         * package, or one the OS refused to suspend. The phone answered it on its own; what the
         * parent gets is the name, which is what a limit would have to be set against.
         */
        const val KIND_CURFEW_CUT = "curfew_cut"

        /**
         * A rescue code was typed into this phone and opened it (see [RescueCode]).
         *
         * On the wall because it has to be: the parent read the code out over a phone line to a
         * device with no network, so this is the only record that anything happened — and a
         * rescue that opened a phone for three hours is exactly the kind of thing a parent
         * should be able to find again a week later.
         */
        const val KIND_RESCUE = "rescue"
    }
}

/**
 * The child's short-lived log of [ChildEvent]s waiting to be seen by the parent.
 *
 * Bounded twice on purpose. By count, because this rides inside every snapshot and a snapshot
 * over the message cap takes the child off the air entirely. By age, because there is no
 * acknowledgement to wait for — the parent folds each event in by id and ignores repeats, so an
 * event that nobody collected in [RETENTION_MS] has had every chance it is going to get.
 */
object ChildEventLog {

    /** How many events ride in a snapshot at once. Small: they are one line each on a wall. */
    const val MAX = 8

    /**
     * How long an uncollected event keeps travelling.
     *
     * Two days, not the six hours it was. The bound is meant to cover a phone that could not
     * reach the family, and six hours does not: an evening with the data off outlives it, which
     * is exactly the evening whose events a parent most wants — a rescue code redeemed, a curfew
     * cut. The cost of the longer window is nothing in steady state, because [MAX] is what
     * actually bounds the payload and events are collected within seconds of the phone having a
     * network.
     */
    const val RETENTION_MS = 48 * 60 * 60 * 1000L

    /** [existing] plus [fresh], oldest first, pruned to the two bounds. */
    fun plus(existing: List<ChildEvent>, fresh: List<ChildEvent>, nowMs: Long): List<ChildEvent> =
        (existing + fresh)
            .filter { nowMs - it.atMs <= RETENTION_MS }
            .takeLast(MAX)
}

/** A GPS fix reported by a child device (WGS84). */
@Serializable
data class LocationPoint(
    val lat: Double,
    val lng: Double,
    val epochMs: Long,
    val accuracyM: Float = 0f,
    /** True if the fix came from a mock provider (possible spoofing). */
    val mock: Boolean = false,
)

/** Parent asks a specific device to report its current location on its next check-in. */
@Serializable
data class LocationRequest(val deviceId: String, val requestedAtMs: Long)

/**
 * A phone's last word before it goes quiet: it is about to die, or it is being switched off.
 *
 * The twelve-hour silence alert only ever said "not heard from"; this is what lets it say "its
 * battery ran out at 17:42, here" instead, which is the difference between a parent who knows
 * where to look and one who does not. Carried in every snapshot until the phone is back to
 * normal (charged past the low mark, or rebooted), so a parent who missed the message still
 * reads it off the last snapshot they have.
 *
 * [fix] is the newest position the phone could offer — a fresh one when there was time for it,
 * the last recorded one when there was not — and null when location is off for this member: a
 * dying phone is not a reason to start tracking somebody who is not tracked.
 */
@Serializable
data class LastGasp(
    /** One of [KIND_BATTERY] / [KIND_SHUTDOWN]; a parent skips a kind it does not know. */
    val kind: String,
    val atMs: Long,
    val fix: LocationPoint? = null,
    val batteryPercent: Int = -1,
) {
    companion object {
        /** The battery fell to the system's low mark while unplugged. */
        const val KIND_BATTERY = "battery"
        /** The phone was being switched off (a deliberate act, or a battery already at zero). */
        const val KIND_SHUTDOWN = "shutdown"
    }
}

/**
 * A one-shot instruction the parent sends to a specific child device, acknowledged in
 * [ChildSnapshot.lastCommand]. Applied idempotently by [id], like bonuses and resolutions, so a
 * replayed parent snapshot can't run it twice.
 *
 * Applied when the child RECEIVES the parent's snapshot, which over its open relay socket is
 * about a second after the parent taps — not at some later check-in of the child's own. (This
 * said "on the next check-in" for a long time, which is the wrong mental model and the source of
 * a reasonable but mistaken belief that the parent's actions sit in a queue waiting for a poll.
 * The child does not poll. What is periodic on the child is what the child ORIGINATES: its
 * ~30-minute heartbeat and its update check.) A command only waits when the socket is down, and
 * then it is replayed from the `since=` cursor the moment the socket is back.
 */
@Serializable
data class RemoteCommand(
    val id: String,
    val deviceId: String,
    /** One of [RemoteAction]; unknown actions are ignored so old children degrade cleanly. */
    val action: String,
    val issuedAtMs: Long,
    /** Action payload (e.g. the package name for [RemoteAction.INSTALL_APP]); "" when unused. */
    val arg: String = "",
    /**
     * Human name for [arg] when the child can't resolve one itself: an app it is being asked to
     * install isn't installed yet, so its own package manager has nothing but the package name
     * to show. "" on legacy parents, and the child falls back to the package.
     */
    val label: String = "",
)

/**
 * One user or profile on a child's phone besides the one Walcott runs in (see
 * [ChildSnapshot.otherSpaces]).
 */
@Serializable
data class OtherSpace(
    /**
     * The platform's serial number for it, which is what [RemoteAction.REMOVE_SPACE] names; -1
     * when the phone would not give one, and then it cannot be removed from a distance.
     */
    val serial: Long = -1,
    /** [KIND_PROFILE] for one that shares this phone's apps screen (clones, work), [KIND_USER] otherwise. */
    val kind: String = "",
    /** The labels of the apps it can open, as far as the phone lets them be listed; capped. */
    val apps: List<String> = emptyList(),
) {
    companion object {
        const val KIND_PROFILE = "profile"
        const val KIND_USER = "user"

        /** Most app labels one space reports: enough to recognise it, small enough for every snapshot. */
        const val MAX_APPS = 12
    }
}

/** Actions a parent can trigger remotely on a child device. */
object RemoteAction {
    /** Run the self-update now (silent install on a Device Owner child). */
    const val UPDATE_NOW = "update_now"
    /** Re-grant location, re-apply device restrictions and restart the enforcement service. */
    const val REAPPLY_POLICY = "reapply_policy"
    /**
     * Ask the child device to show a guided notification for a permission only its user can
     * grant (usage access, network location). Nothing else can fix those remotely.
     */
    const val REQUEST_PERMISSIONS = "request_permissions"

    /**
     * Assisted install of a Play app ([RemoteCommand.arg] = package). The child opens a tight,
     * self-closing install window and prompts the user to tap Install in Play. Play cannot be
     * driven silently, so one tap on the child is unavoidable.
     */
    const val INSTALL_APP = "install_app"

    /**
     * Ask the child to publish a [DiagPayload] health report (its own message kind, so the
     * log lines never ride in the regular snapshot). The ack only confirms it was sent.
     */
    const val DIAGNOSE = "diagnose"

    /**
     * Refuse the child's pending emergency release ([ChildSnapshot.panic]): the request dies
     * and the child can't ask again for [PanicProtocol.DENIAL_COOLDOWN_SEC]. [RemoteCommand.arg]
     * carries the [PanicRequest.id] being refused, so a command that arrives after the child
     * already cancelled can't silently punish the next, unrelated request.
     */
    const val DENY_PANIC = "deny_panic"

    /**
     * Remove an app from the child device ([RemoteCommand.arg] = package). A Device Owner
     * uninstalls silently; the app stays quarantined ([ChildSnapshot.unauthorized]) until it
     * is actually gone, so a refused or interrupted removal is retried rather than lost.
     */
    const val UNINSTALL_APP = "uninstall_app"

    /**
     * Let a quarantined app stay ([RemoteCommand.arg] = package): the parent looked at what
     * slipped in and decided it is fine. Drops it from the quarantine and un-suspends it.
     */
    const val ALLOW_APP = "allow_app"

    /**
     * [CommandAck.detail] lifecycle of an [INSTALL_APP]: "opened" means the prompt reached the
     * child (nothing installed yet); a second ack with "installed" follows when the pushed
     * package actually lands. "already_installed" short-circuits both.
     */
    const val DETAIL_INSTALL_OPENED = "opened"
    const val DETAIL_INSTALLED = "installed"
    const val DETAIL_ALREADY_INSTALLED = "already_installed"

    /**
     * Set this device's unlock PIN to [RemoteCommand.arg] (4–8 digits), or remove the lock screen
     * when the arg is empty. Needs a reset token the device armed in advance — see `LockScreen`,
     * and [ChildSnapshot.lockResetReady] for whether it can work at all right now.
     *
     * The one command with a SHORT life ([LOCK_PIN_TTL_MS]): every other action is harmless when it
     * lands late, and this one would change somebody's PIN days after they were told a different
     * one. The ack says what happened ([DETAIL_LOCK_SET], [DETAIL_LOCK_NOT_ARMED]).
     */
    const val SET_LOCK_PIN = "set_lock_pin"

    /** Lock the screen now — the phone left on a café table. Takes nothing away, needs no token. */
    const val LOCK_NOW = "lock_now"

    /**
     * Track this device closely for [RemoteCommand.arg] minutes, or stop when the arg is "0"
     * (see [LiveTracking]). The child holds the CPU awake and samples every minute for the stated
     * length of time, then stops by itself.
     *
     * The duration travels rather than an end time, and the child turns it into a MONOTONIC
     * deadline of its own: a wall-clock instant would be defeated by winding the phone's clock
     * forward, and this is the one feature a child has an obvious reason to want ended early.
     *
     * TTL'd like [SET_LOCK_PIN]: "follow this phone closely for an hour" delivered tomorrow is
     * not a stale version of what the parent meant, it is a different and unwanted thing.
     */
    const val LIVE_TRACKING = "live_tracking"

    /**
     * Make this phone ring out loud for [RemoteCommand.arg] seconds — the phone down the side
     * of the sofa, or the one its owner cannot hear. It plays over the ALARM stream at full
     * volume whatever the ringer is set to (silent and vibrate are exactly the states this is
     * for, and alarms are the one sound Do Not Disturb lets through by default), stops by itself
     * when the time is up, and stops early when the phone is unlocked or its holder taps "Found
     * it". A blank arg rings for [RING_DEFAULT_SECONDS]; see [ringSeconds].
     *
     * TTL'd like [LIVE_TRACKING]: a ring delivered tomorrow morning is not a late version of
     * what the parent wanted, it is a phone going off in a classroom.
     */
    const val RING_NOW = "ring_now"

    /**
     * Stop a ring that is running (see [RING_NOW]).
     *
     * Its own action rather than a zero-second ring, because the two are different requests and
     * one of them must never be mistaken for the other: [ringSeconds] coerces a number into a
     * legal duration, so a "0" would arrive as the shortest ring there is.
     *
     * Carries the same TTL as the ring itself, deliberately. A stop with a shorter life could
     * expire while the ring it was meant to cancel is still deliverable — a phone that came back
     * online after ten minutes would take the ring, refuse the stop, and go off in somebody's
     * bag with the parent's only way of stopping it already thrown away.
     */
    const val RING_STOP = "ring_stop"

    /**
     * Lost mode, on or off: [RemoteCommand.arg] is [LOST_ON] or [LOST_OFF], and for "on" the
     * line to put on the lock screen — a way to reach the family — travels in
     * [RemoteCommand.label]. The child locks the screen at once, writes the line, and keeps
     * reporting where it is until told otherwise (see `LostMode`).
     *
     * Only the general life every command has (see [expired]): a phone that was off for two
     * days and comes back should still lock itself and still say whose it is, and an "off" must
     * land after a week in a drawer — but the parent's own queue keeps nothing longer than that,
     * so a "lost" arriving after it can only be a replay of one the family has already ended.
     */
    const val LOST_MODE = "lost_mode"
    const val LOST_ON = "on"
    const val LOST_OFF = "off"

    /** Longest lock-screen line: the platform shows about two lines of it, and a finder reads one. */
    const val LOST_MESSAGE_MAX_CHARS = 140

    /**
     * Publish the notifications this device received (see `NotificationLog`), newest first.
     * [RemoteCommand.arg] carries the query — which app, and where to page from (see
     * [NotificationQuery]).
     */
    const val NOTIFICATION_LOG = "notification_log"

    /**
     * Hand this device back for good: unsuspend every app, give back every setting and stop being
     * Device Owner (see `PanicRelease`). The parent's side of the door the child already has under
     * the parent PIN — for the phone that is no longer supervised, or the child being removed.
     *
     * Irreversible on the device: re-enrolling a released phone means factory-resetting it, which
     * is why the parent app asks before sending it. The child acknowledges BEFORE tearing itself
     * down, since a moment later there is no channel left to answer on.
     *
     * TTL'd like [SET_LOCK_PIN] and for the same reason: every other action is harmless when it
     * lands late, and this one would free a phone days after the family changed their mind.
     */
    const val RELEASE_DEVICE = "release_device"

    /**
     * Move this device to another relay ([RemoteCommand.arg] = its base URL, see `RelayServer`).
     *
     * The escape hatch from a relay that has stopped working for a family — blocked on their
     * network, gone, or refusing their traffic. Without it the relay is decided once, in the
     * pairing QR, and can never be changed again: the parent would move and every child would be
     * left listening to a server nobody publishes on, with no way to be told where everyone went.
     * On a Device Owner child, recovering from that is a factory reset.
     *
     * Only the general life every command has (see [expired]): a phone that was in a drawer for
     * a week is exactly the phone that still needs to be told, and the parent's own queue keeps
     * the instruction for that long — anything older arriving is a replay pointing this phone at
     * a relay the family has since left.
     */
    const val SET_RELAY = "set_relay"

    /** [SET_RELAY] outcomes. "moved" is acknowledged on the OLD relay, before the switch. */
    const val DETAIL_RELAY_MOVED = "relay_moved"
    const val DETAIL_RELAY_REFUSED = "relay_refused"
    const val DETAIL_RELAY_SAME = "relay_same"

    /**
     * The phone could not find the family on the relay it was sent to, and stayed where it was.
     * Moving anyway left a phone on an address that reached nobody — no rules, no commands, no
     * emergency release — with no way back.
     */
    const val DETAIL_RELAY_UNREACHABLE = "relay_unreachable"

    /**
     * How long the parent keeps the OLD relay alive after a migration.
     *
     * A migration is not an instant: a phone that is off, abroad or in a drawer has to be able to
     * come back to where it last knew to look and find the instruction waiting. The parent
     * therefore publishes to both relays for this long, or until every device it knows about has
     * confirmed the move — whichever comes first. Matched to [SyncEngine.COMMAND_TTL_MS], since a
     * command the parent has already dropped from its queue cannot be delivered by keeping a
     * socket open for it.
     */
    const val RELAY_MIGRATION_WINDOW_MS = SyncEngine.COMMAND_TTL_MS

    /** The first child build that understands [SET_RELAY]; older ones cannot be migrated. */
    const val RELAY_MIN_CHILD_VERSION = 122

    /** Whether a child reporting [childAppVersionCode] can be moved to another relay at all. */
    fun canMigrateRelay(childAppVersionCode: Int): Boolean =
        childAppVersionCode >= RELAY_MIN_CHILD_VERSION

    /**
     * The first child build that reads [RelayPlan] — and so the only one that can reach a relay
     * needing a token: an older one ignores the plan, asks without the token, is refused, and stays
     * behind for good. A move to such a relay, or a token for the current one, waits for it.
     */
    const val PLAN_MIN_CHILD_VERSION = 170

    /** Whether a child on [childAppVersionCode] can follow the family to [target] (see [PLAN_MIN_CHILD_VERSION]). */
    fun canFollowRelay(childAppVersionCode: Int, target: RelaySpec): Boolean =
        canMigrateRelay(childAppVersionCode) && (target.token.isEmpty() || childAppVersionCode >= PLAN_MIN_CHILD_VERSION)

    /**
     * The first build that reads the envelope with its metadata inside the ciphertext (see
     * [SyncProtocol.encodeParent]'s `sealed`). A sender uses it only once every phone that has to
     * read it is on this build or newer; until then it keeps the old one, which every build reads.
     */
    const val SEALED_MIN_VERSION = 170

    /**
     * Parent: whether every phone that reads its snapshots opens the sealed envelope — every
     * current child, and every other parent phone of the family heard lately ([otherParentVersionCodes]).
     */
    fun parentSeals(childAppVersionCodes: List<Int>, otherParentVersionCodes: List<Int> = emptyList()): Boolean =
        childAppVersionCodes.isNotEmpty() &&
            (childAppVersionCodes + otherParentVersionCodes).all { it >= SEALED_MIN_VERSION }

    /**
     * Child: whether EVERY parent phone of the family reads the sealed envelope.
     *
     * Not the newest parent build: a family with two parent phones, one updated and one not, has a
     * phone that cannot open a sealed message, and a child that sealed because the other one could
     * would go silent on it — no check-ins, no requests, no call for help. So each parent phone is
     * judged on its own build, and only the ones heard within [PARENT_PHONE_LIVE_MS] count: a phone
     * that was replaced or wiped must not hold the family on the old envelope for ever. With none
     * heard that recently, every phone on file counts. Nothing on file at all means no.
     */
    fun childSeals(parentPhones: Map<String, ParentPhone>, nowMs: Long, appliedVersion: Long = 0): Boolean {
        // An old build whose newest snapshot is below the rules this child runs is not the phone
        // managing the family: a phone handed over, or an old signed snapshot the relay replayed
        // under a key this child had forgotten. Letting it count would let anyone who can replay
        // one switch sealing off for a week. The cost, accepted: a handed-over phone still on an
        // old build stops reading the children until it updates itself.
        val managing = parentPhones.values.filterNot {
            appliedVersion > 0 && it.versionCode < SEALED_MIN_VERSION && it.version < appliedVersion
        }
        val recent = managing.filter { nowMs - it.heardAtMs <= PARENT_PHONE_LIVE_MS }
        val counted = recent.ifEmpty { managing }
        return counted.isNotEmpty() && counted.all { it.versionCode >= SEALED_MIN_VERSION }
    }

    /**
     * [parentPhones], or — on a child that has none on file yet, having been updated from a build
     * that kept only the highest parent build — that build, as one phone last heard at
     * [lastHeardMs] publishing the rules this child runs ([appliedVersion]). So a child that was
     * already sealing does not stop until it hears its parents again.
     */
    fun parentPhonesOrSeed(
        parentPhones: Map<String, ParentPhone>,
        highestBuild: Int,
        lastHeardMs: Long,
        appliedVersion: Long,
    ): Map<String, ParentPhone> =
        if (parentPhones.isNotEmpty() || highestBuild <= 0) {
            parentPhones
        } else {
            mapOf("" to ParentPhone(highestBuild, lastHeardMs, appliedVersion))
        }

    /**
     * The OLDEST build among the parent phones that must still understand this child: the ones
     * heard within [PARENT_PHONE_LIVE_MS] (all on file when none was), or [fallback] (the highest
     * build ever heard, from before 170 children kept one per phone) when there are none. What a
     * child may say to its parents is bounded by the oldest of them, never the newest.
     */
    fun oldestParentVersion(parentPhones: Map<String, ParentPhone>, nowMs: Long, fallback: Int): Int {
        val recent = parentPhones.values.filter { nowMs - it.heardAtMs <= PARENT_PHONE_LIVE_MS }
        return recent.ifEmpty { parentPhones.values.toList() }.minOfOrNull { it.versionCode } ?: fallback
    }

    /** How long a parent phone that has gone quiet still counts in [childSeals]: a week. */
    const val PARENT_PHONE_LIVE_MS = 7 * 24 * 60 * 60 * 1000L

    /**
     * [parentPhones] after hearing [instanceId] publish from build [versionCode] at [nowMs], a
     * snapshot at [snapshotVersion].
     *
     * The build and the version only rise (a replayed older snapshot cannot take it back down), and the map is
     * bounded at [SyncEngine.MAX_SEEN_PARENTS] by forgetting the phone heard from longest ago —
     * never the one just heard. A blank [instanceId] is a parent build older than that field, and
     * is kept under "" like any other phone.
     */
    fun heardParentPhone(
        parentPhones: Map<String, ParentPhone>,
        instanceId: String,
        versionCode: Int,
        nowMs: Long,
        snapshotVersion: Long = 0,
    ): Map<String, ParentPhone> {
        val before = parentPhones[instanceId]
        val phone = ParentPhone(
            versionCode = maxOf(before?.versionCode ?: 0, versionCode),
            heardAtMs = maxOf(before?.heardAtMs ?: 0L, nowMs),
            version = maxOf(before?.version ?: 0L, snapshotVersion),
        )
        val updated = parentPhones + (instanceId to phone)
        if (updated.size <= SyncEngine.MAX_SEEN_PARENTS) return updated
        val dropped = updated.filterKeys { it != instanceId }.minByOrNull { it.value.heardAtMs }?.key
        return updated - setOfNotNull(dropped)
    }

    /** How long a [RELEASE_DEVICE] stays valid after the parent issued it. */
    const val RELEASE_TTL_MS = 7 * 24 * 60 * 60 * 1000L

    /**
     * The first child build that understands [RELEASE_DEVICE]. Older ones answer "unsupported"
     * and stay exactly as enrolled as they were, so the parent is told BEFORE they offer to free
     * a phone rather than after — the same shape of gate the emergency release already uses in
     * the other direction (`SyncManager.PANIC_MIN_PARENT_VERSION`).
     */
    const val RELEASE_MIN_CHILD_VERSION = 117

    /** Whether a child reporting [childAppVersionCode] can be freed remotely at all. */
    fun canRelease(childAppVersionCode: Int): Boolean = childAppVersionCode >= RELEASE_MIN_CHILD_VERSION

    /** [RELEASE_DEVICE] outcomes: the teardown starts right after this ack goes out. */
    const val DETAIL_RELEASING = "releasing"

    /**
     * Whether a command has waited too long to still be meant.
     *
     * Four actions have a short life, and all for the same reason: they act on the phone itself
     * rather than on the app. A lock-screen PIN landing next week locks somebody out with a
     * number nobody remembers being told; a release landing next week frees a phone the family
     * thought better of, and re-enrolling it means a factory reset; a close-tracking session
     * or a ring is by definition about right now.
     *
     * Everything else lives exactly as long as the parent keeps it queued
     * ([SyncEngine.COMMAND_TTL_MS]). That costs nothing a child was right to run after a week
     * offline — the parent could not have delivered it either — and it closes the replay: a
     * captured envelope carrying a "lost mode on" or a "move to this relay" from last month is
     * refused, rather than obeyed because its id had long since left the applied ledger.
     */
    fun expired(action: String, issuedAtMs: Long, nowMs: Long): Boolean = when (action) {
        SET_LOCK_PIN -> nowMs - issuedAtMs > LOCK_PIN_TTL_MS
        RELEASE_DEVICE -> nowMs - issuedAtMs > RELEASE_TTL_MS
        LIVE_TRACKING -> nowMs - issuedAtMs > LIVE_TRACKING_TTL_MS
        RING_NOW, RING_STOP -> nowMs - issuedAtMs > RING_TTL_MS
        ALLOW_INSTALLS -> nowMs - issuedAtMs > ALLOW_INSTALLS_TTL_MS
        else -> nowMs - issuedAtMs > SyncEngine.COMMAND_TTL_MS
    }

    /**
     * How long a [LIVE_TRACKING] stays valid. Generous enough for a phone that was in a tunnel
     * or briefly off to still start the session the parent is waiting on, short enough that one
     * never begins long after everybody stopped looking.
     */
    const val LIVE_TRACKING_TTL_MS = 15 * 60 * 1000L

    /** How long a [RING_NOW] stays worth running (see there). */
    const val RING_TTL_MS = 15 * 60 * 1000L

    /** Longest ring a parent can ask for: long enough to walk to it, short enough to stop being one. */
    const val RING_MAX_SECONDS = 120

    /** Shortest; below this the tone has not finished once. */
    const val RING_MIN_SECONDS = 5

    /** What a blank [RING_NOW] arg means. */
    const val RING_DEFAULT_SECONDS = 60

    /** The seconds a [RING_NOW] asks for, or null when the arg is not a number at all. */
    fun ringSeconds(arg: String): Int? {
        if (arg.isBlank()) return RING_DEFAULT_SECONDS
        return arg.trim().toIntOrNull()?.coerceIn(RING_MIN_SECONDS, RING_MAX_SECONDS)
    }

    /**
     * When a ring a child reported is due to end, on the READER's clock: the moment its message
     * arrived, plus the seconds it said were left (see [ChildSnapshot.ringingSeconds]). Null when
     * it is not ringing, or when this phone has never heard from it at all.
     *
     * Capped at [RING_MAX_SECONDS] because the answer governs a button that offers to stop a
     * noise: a child reporting a nonsense remainder — a bug, an older build, a hostile one —
     * would otherwise pin that button to a parent's home screen for as long as it liked.
     */
    fun ringEndsAt(ringingSeconds: Int, arrivedAtMs: Long?): Long? {
        if (ringingSeconds <= 0 || arrivedAtMs == null) return null
        return arrivedAtMs + ringingSeconds.coerceAtMost(RING_MAX_SECONDS) * 1000L
    }

    /** The first child build that can ring on request and enter lost mode. */
    const val FIND_MIN_CHILD_VERSION = 150

    /**
     * The first child build that can manage an app that ships with the phone, and the first
     * that says which of its apps those are.
     *
     * Gated on the parent's side because the failure is silent otherwise: an older child takes
     * the policy, ignores the flag it does not know, and goes on letting the browser open — so
     * the parent would be looking at a limit that is real on one phone in the family and
     * decorative on another, with nothing on any screen to say which.
     */
    const val MANAGE_SYSTEM_MIN_CHILD_VERSION = 151

    /**
     * The first child build that understands a daily screen TOTAL
     * (`FamilyConfig.dailyScreenBudget`).
     *
     * Gated on the parent's side for the same reason the preinstalled opt-in is: an older child
     * takes the policy, ignores the field it has never heard of, and goes on letting every app
     * run — a ceiling that is real on one phone in the family and decorative on another.
     */
    const val SCREEN_BUDGET_MIN_CHILD_VERSION = 152

    /**
     * The first child build that reads a NEGATIVE `bedtimeDelayMinutes` as "bedtime earlier
     * tonight". Older ones read it as no change at all — a bedtime the parent moved and a phone
     * that did not, which is the wrong way for this to fail.
     */
    const val EARLIER_BEDTIME_MIN_CHILD_VERSION = 152

    /** Whether a child reporting [childAppVersionCode] can bring tonight's bedtime forward. */
    fun canBedtimeEarlier(childAppVersionCode: Int): Boolean =
        childAppVersionCode >= EARLIER_BEDTIME_MIN_CHILD_VERSION

    /** Whether a child reporting [childAppVersionCode] can keep a daily screen total. */
    fun canScreenBudget(childAppVersionCode: Int): Boolean =
        childAppVersionCode >= SCREEN_BUDGET_MIN_CHILD_VERSION

    /**
     * The first child build that honours an app's "always available" (the app's
     * `AppPolicyDto.alwaysAvailable`). An older one ignores the field — the forward-compatible
     * decoder drops it — and goes on limiting the app like any other.
     */
    const val ALWAYS_AVAILABLE_MIN_CHILD_VERSION = 168

    /** Whether a child reporting [childAppVersionCode] keeps an "always available" app out of every rule. */
    fun honoursAlwaysAvailable(childAppVersionCode: Int): Boolean =
        childAppVersionCode >= ALWAYS_AVAILABLE_MIN_CHILD_VERSION

    /** Whether a child reporting [childAppVersionCode] can manage its preinstalled apps. */
    fun canManageSystemApps(childAppVersionCode: Int): Boolean =
        childAppVersionCode >= MANAGE_SYSTEM_MIN_CHILD_VERSION

    /** Whether a child reporting [childAppVersionCode] can be rung and put into lost mode. */
    fun canFind(childAppVersionCode: Int): Boolean = childAppVersionCode >= FIND_MIN_CHILD_VERSION

    /** [CommandAck.detail] outcomes of [RING_NOW], [RING_STOP] and [LOST_MODE]. */
    const val DETAIL_RINGING = "ringing"
    const val DETAIL_RING_STOPPED = "ring_stopped"
    const val DETAIL_RING_REFUSED = "ring_refused"
    const val DETAIL_LOST_ON = "lost_on"
    const val DETAIL_LOST_OFF = "lost_off"

    /** How long a [SET_LOCK_PIN] stays valid after the parent issued it. */
    const val LOCK_PIN_TTL_MS = 30 * 60 * 1000L

    /** [SET_LOCK_PIN] outcomes. */
    const val DETAIL_LOCK_SET = "lock_set"
    const val DETAIL_LOCK_CLEARED = "lock_cleared"
    const val DETAIL_LOCK_NOT_ARMED = "lock_not_armed"
    const val DETAIL_LOCK_REFUSED = "lock_refused"
    const val DETAIL_EXPIRED = "expired"

    /**
     * An [UPDATE_NOW] that has started. The child answers this at once and the outcome later,
     * as a second answer with the same command id: a download can take minutes on a weak signal,
     * and waiting for it held up every other message the parent sent in the meantime.
     */
    const val DETAIL_UPDATE_CHECKING = "update_checking"

    /** [UNINSTALL_APP]/[ALLOW_APP] outcomes. "removing" = the uninstall was handed to the OS. */
    const val DETAIL_REMOVING = "removing"
    const val DETAIL_NOT_INSTALLED = "not_installed"
    const val DETAIL_ALLOWED = "allowed"

    /**
     * A different app than the approved one landed during the window; it was removed.
     *
     * No longer produced: the quarantine ledger ([ChildSnapshot.unauthorized]) reports this
     * now, with retries and the parent's two answers. Still read, because a parent can be
     * updated while a child still runs a build that acks this way.
     */
    const val DETAIL_WRONG_APP_REMOVED = "wrong_app_removed"

    /**
     * Lift the install block for a while, from the parent's phone: the same blanket window a
     * parent opens by typing their PIN on the child's (`SyncManager.allowInstallsFor`), so
     * whatever is installed in it stays and nothing is quarantined. [RemoteCommand.arg] is the
     * number of minutes. For setting a phone up, when a child has a dozen apps to install and
     * the parent is not going to approve each one.
     *
     * Closed early by [REAPPLY_POLICY], which every build already understands.
     */
    const val ALLOW_INSTALLS = "allow_installs"

    /**
     * How old an [ALLOW_INSTALLS] may be and still be obeyed. A window is asked for by someone
     * standing next to the phone; one arriving an hour later, on a phone that was off, is not
     * that request any more.
     */
    const val ALLOW_INSTALLS_TTL_MS = 30 * 60 * 1000L

    /** The longest window a command may ask for. */
    const val ALLOW_INSTALLS_MAX_MINUTES = 240

    /** The first build that understands [ALLOW_INSTALLS]; an older one answers "unsupported". */
    const val ALLOW_INSTALLS_MIN_CHILD_VERSION = 162

    fun canAllowInstalls(childAppVersionCode: Int): Boolean =
        childAppVersionCode >= ALLOW_INSTALLS_MIN_CHILD_VERSION

    /** The minutes an [ALLOW_INSTALLS] asks for, or null when the argument is not a sane number. */
    fun allowInstallsMinutes(arg: String): Int? =
        arg.trim().toIntOrNull()?.takeIf { it in 1..ALLOW_INSTALLS_MAX_MINUTES }

    /**
     * How long the window should stay open when an [ALLOW_INSTALLS] issued at [issuedAtMs] is run
     * at [nowMs]: it ends when the parent meant it to, not that long after it happened to arrive.
     * Never longer than was asked for, even when the parent's clock is ahead. Null when there is
     * nothing left of it, or nothing sane was asked.
     */
    fun allowInstallsRemainingMs(arg: String, issuedAtMs: Long, nowMs: Long): Long? {
        val asked = (allowInstallsMinutes(arg) ?: return null) * 60_000L
        return (issuedAtMs + asked - nowMs).coerceAtMost(asked).takeIf { it > 0 }
    }

    const val DETAIL_INSTALLS_OPEN = "installs_open"
    const val DETAIL_INVALID = "invalid"

    /**
     * Delete one of the phone's other users or profiles ([RemoteCommand.arg] = its
     * [OtherSpace.serial]) and everything in it — the dual or cloned apps a child set up where
     * none of the rules reach. A device owner may remove any user but the phone's own.
     *
     * Irreversible, so the parent's app asks first. Only the general life every command has: a
     * phone that comes back after a week still has the space, and the parent still wants it gone.
     */
    const val REMOVE_SPACE = "remove_space"

    /** [REMOVE_SPACE] outcomes. */
    const val DETAIL_SPACE_REMOVED = "space_removed"
    const val DETAIL_SPACE_NOT_FOUND = "space_not_found"
    const val DETAIL_SPACE_REFUSED = "space_refused"

    /** The first child build that reports [ChildSnapshot.otherSpaces] and understands [REMOVE_SPACE]. */
    const val SPACES_MIN_CHILD_VERSION = 170

    /** Whether a child reporting [childAppVersionCode] can remove one of its other spaces on request. */
    fun canRemoveSpaces(childAppVersionCode: Int): Boolean = childAppVersionCode >= SPACES_MIN_CHILD_VERSION

    /**
     * The first parent build with words for a child's newer update states (installing, waiting
     * for confirmation, refused, backing off, unreachable). An older parent is sent the closest
     * code it already renders (see the app's UpdateErrors.forParent).
     */
    const val UPDATE_CODES_MIN_PARENT_VERSION = 170
}

/**
 * An app that appeared on the child device without being approved, and what has been done
 * about it. Quarantined means suspended right now: reversible, instant, and it survives a
 * failed uninstall — which is the whole reason the removal isn't the only answer.
 */
@Serializable
data class UnauthorizedApp(
    val pkg: String,
    /** The app's own label, resolved on the child where it is installed; "" if unknown. */
    val label: String = "",
    /** When it was first noticed (child wall clock). */
    val atMs: Long = 0,
    /** Whether the OS accepted the suspension. False is a real gap, and says so on screen. */
    val suspended: Boolean = false,
    /**
     * Who installed it, as the platform reports it ("com.android.vending" for Play), or "".
     *
     * The one fact that makes this notification decidable. Play installs components on its own
     * account — services a preinstalled app suddenly needs, a split it decided to fetch — and
     * those arrive looking exactly like a child downloading a game. The parent is asked either
     * way; this is what tells them which question they are being asked.
     */
    val installer: String = "",
    /** How many times removal has been attempted, so a stuck one is visible rather than silent. */
    val removalAttempts: Int = 0,
    /**
     * Until when the app is kept — suspended, not removed — waiting for the parent's answer; 0
     * means it is being removed. Only the "watched" install mode holds (see
     * [InstallGuard.HOLD_MS]): there the child installed it from Play in plain sight, and the
     * parent's "let it stay" used to arrive to an app already gone. 0 is also what every build
     * before this field reads and writes, and they remove — which is what they always did.
     */
    val holdUntilMs: Long = 0,
    /**
     * No launcher icon, and installed by Play or a maker's store: a component the store fetched
     * on its own account (see [InstallGuard.isSystemComponent]). Still suspended and asked about,
     * but never removed unless the parent says so — removing what the store will put back, or
     * what another app needs, is not something to do on a timer.
     */
    val systemComponent: Boolean = false,
)

/**
 * A parent phone as a child last heard it: its app build, when, and the newest snapshot version it
 * published (see [RemoteAction.childSeals]). [version] 0 = not recorded.
 */
@Serializable
data class ParentPhone(val versionCode: Int, val heardAtMs: Long, val version: Long = 0)

/** How a child device says a [RemoteCommand] went, echoed back in its snapshot. */
@Serializable
data class CommandAck(
    val id: String,
    val action: String,
    val ok: Boolean,
    val detail: String = "",
    val completedAtMs: Long,
    /** The command's [RemoteCommand.arg] echoed back (the package for an install); "" if none. */
    val arg: String = "",
)

/** Published by each child device; the parent aggregates the latest per device. */
@Serializable
data class ChildSnapshot(
    val deviceId: String,
    val displayName: String,
    val version: Long,
    val epochDay: Long,
    val usage: List<UsageEntry> = emptyList(),
    val extra: List<UsageEntry> = emptyList(),
    /**
     * Today's screen time as the phone counts it against a daily total, in seconds; -1 from a
     * child too old to say. Not the sum of [usage]: two apps sharing the screen (a video in
     * picture-in-picture over a game) each spend their own time while the phone is used once,
     * and [usage] can be capped. Whatever compares today with the phone's limit reads this.
     */
    val screenTimeTodaySeconds: Long = -1,
    val requests: List<ExtraTimeRequest> = emptyList(),
    val history: List<DayUsage> = emptyList(),
    /** Registry id from the per-child enrollment QR; "" for legacy/anonymous children. */
    val childId: String = "",
    /** Pending generic asks (resolved through the same [Resolution] channel). */
    val asks: List<ChildRequest> = emptyList(),
    /**
     * Slices of domain batches still waiting to be confirmed. Bounded per message and resent
     * until acknowledged; see [DomainDelivery].
     */
    val domainChunks: List<DomainChunk> = emptyList(),
    /** User apps installed on this device, so the parent classifies the real list. */
    val apps: List<InstalledAppInfo> = emptyList(),
    /** Recent GPS fixes (last 48h) for the parent's map, newest last. */
    val locations: List<LocationPoint> = emptyList(),
    /**
     * How many fixes this device actually held in the publish window, before [LocationTrail]
     * and [SnapshotFit] thinned them down to what fitted.
     *
     * Sent so the map can say "120 of 613" instead of implying that what arrived is all there
     * ever was. The trail is the first thing a squeezed snapshot sacrifices, and until now that
     * happened in silence: a parent whose child has a long app list could be shown a single pin,
     * with history switched on, and had no way to tell that from a phone that had not moved.
     * 0 = legacy child that doesn't report it.
     */
    val locationsTotal: Int = 0,
    /**
     * Wall-clock ms of the most recent "locate now" this device could NOT answer with a fix.
     *
     * The request is still marked answered ([answeredLocationRequestMs]) so the parent's pending
     * list doesn't fossilize, but "I tried and there was no signal" and "here you are" must not
     * look the same. 0 = never failed / legacy child.
     */
    val lastLocateFailedMs: Long = 0,
    /**
     * Wall-clock ms at which the running close-tracking session ends, or 0 when none is running
     * (see [LiveTracking]). Wall clock HERE, and only here, because it exists to be shown to a
     * person — the deadline the session is actually enforced against is monotonic and never
     * leaves the device.
     */
    val liveTrackingUntilMs: Long = 0,
    /**
     * Whether the network location provider (Wi-Fi/cell) is enabled on this device. A Device
     * Owner can't force it on (it's the GMS "Google Location Accuracy" setting), so when it's
     * off the parent is warned that indoor tracking won't work. Defaults true so legacy children
     * that don't report it don't raise a false alarm.
     */
    val networkLocationOn: Boolean = true,
    /**
     * Whether usage access (screen-time counting) is granted on this device. When false,
     * budget-based limits silently stop counting, so the parent must be told. Defaults true
     * so legacy children raise no false alarm.
     */
    val usageAccessOn: Boolean = true,
    /** The child app's build (BuildConfig versionCode/Name); 0/"" = unknown/legacy. */
    val appVersionCode: Int = 0,
    val appVersionName: String = "",
    /**
     * What the device is, in the maker's words ("Google Pixel 7", "samsung SM-X200"), so a parent
     * whose child has a phone AND a tablet can tell which row is which — [displayName] is the
     * child's name on both. "" on a legacy child.
     */
    val deviceModel: String = "",
    /**
     * The phone's Android: its API level and its release name ("16"). 0/"" from a child before
     * 170 — unknown, never "old". What the parent says a switch cannot do on this phone, and the
     * ringer card's account of Do Not Disturb, depend on it.
     */
    val sdkInt: Int = 0,
    val androidRelease: String = "",
    /**
     * Device-protection keys (from `DeviceRestrictions`) this phone's Android cannot honour at
     * all — the default-apps lock before Android 14 — so the parent's switch can say so instead
     * of looking like it works. Empty from a child before 170.
     */
    val unavailableKeys: List<String> = emptyList(),
    /**
     * Screen-on minutes during which Walcott was not running on this phone, last time it happened,
     * and when that was measured (0 = never): what a maker's app killer, or an "autostart" switch
     * turned off, leaves behind (see `Downtime` in the app). From 170.
     */
    val downtimeMinutes: Int = 0,
    val downtimeAtMs: Long = 0,
    /** Active enforcement backend on this device: "device_owner" | "accessibility" | "none". */
    val enforcement: String = EnforcementStatus.UNKNOWN,
    /** Cumulative wrong parent-PIN attempts on this device, and the last one's wall-clock time. */
    val pinWrongTotal: Int = 0,
    val lastWrongPinMs: Long = 0,
    /** Result of the most recent [RemoteCommand] this device ran, so the parent sees it landed. */
    val lastCommand: CommandAck? = null,
    /**
     * requestedAtMs of the newest "locate now" this device has answered, so the parent can tell
     * a pending location request from a fulfilled one. 0 = legacy child that doesn't report it.
     */
    val answeredLocationRequestMs: Long = 0,
    /**
     * [ParentSnapshot.version] of the newest rules this device has adopted, so the parent can
     * tell "rule change still in flight" from "received". 0 = legacy child that doesn't report it.
     */
    val appliedPolicyVersion: Long = 0,
    /** Battery level 0–100, or -1 when unknown/legacy. Lets the parent be warned before a child dies. */
    val batteryPercent: Int = -1,
    /**
     * Bytes this app can still write on the phone, or -1 when unknown/legacy.
     *
     * A full phone is a silent failure otherwise: nothing it is told can be saved, so rules stop
     * being adopted and updates stop downloading, and from the parent's side it only looks quiet.
     * See [HealthAlerts.shouldAlertLowStorage].
     */
    val storageFreeBytes: Long = -1,
    /**
     * Until when the nightly update window is open on this phone, or 0.
     *
     * Its own field rather than an install exemption, because the two mean opposite things: an
     * exemption is a person at the phone (and is nagged about until it closes), while this is the
     * scheduled hour in which Play may update what is already installed. Nothing is forgiven in
     * it — see `AppUpdates` and the install guard.
     */
    val updatesOpenUntilMs: Long = 0,
    /**
     * What this phone measured close tracking to cost IT, against its own ordinary use.
     *
     * Null on a child too old to measure it, and on a new one until there is enough to say. The
     * summary travels rather than the ledger behind it: four numbers make the sentence a parent
     * reads before tapping, and the fifteen days they come from would not fit beside the rules.
     */
    val batteryDrain: BatteryDrain.Summary? = null,
    /** Whether the device is plugged in / charging (a low level while charging is not worth alerting). */
    val charging: Boolean = false,
    /**
     * Why this device's last self-update attempt failed, or "" when the last check was clean.
     * Makes a child stuck on an old build diagnosable without touching the phone.
     */
    val updateError: String = "",
    /**
     * Packages the heartbeat self-test found NOT actually suspended although the rules say
     * they should be (capped — the child's debug log has the full list). Empty = the last
     * self-test passed (or the backend can't measure suspension). Catches the scariest
     * failure: everything looks healthy but the OS isn't blocking.
     */
    val enforcementGaps: List<String> = emptyList(),
    /**
     * Device-protection features (keys from `DeviceRestrictions`) that are on in the policy and
     * that the phone does NOT report in force after they were applied — an OEM refusing a
     * restriction, measured rather than assumed. Empty when everything asked for is held, or
     * on a child too old to measure it.
     */
    val restrictionGaps: List<String> = emptyList(),
    /**
     * The other users and profiles on this phone — a manufacturer's dual or cloned apps (Xiaomi's
     * Dual Apps, Samsung's Dual Messenger, OPPO's App Cloner), Android's clone profile, a second
     * user, a work profile — none of which Walcott's rules reach: an app in one runs as another
     * user, so it is neither suspended nor counted. Empty when there are none, or on a child too
     * old to look (before [RemoteAction.SPACES_MIN_CHILD_VERSION]).
     */
    val otherSpaces: List<OtherSpace> = emptyList(),
    /**
     * Local clock minus the sync server's clock, in ms, as last measured by [ClockGuard].
     * 0 = in sync / legacy child. A large skew means the child moved the device clock
     * (walking past bedtime or daily budgets).
     */
    val clockSkewMs: Long = 0,
    /**
     * A fresh random stamped on every publish, for the publishing device alone: when the
     * message comes back over the topic, this is what tells it apart from an OLDER publish of
     * its own being replayed after a reconnect — the difference between measuring the clock and
     * inventing a 21-minute skew out of a network outage (see [ClockGuard.skewFromOwnEcho]).
     * Nobody else reads it; 0 on children that don't stamp it.
     */
    val publishNonce: Long = 0,
    /**
     * The child's pending emergency-release request, or null when there is none. Null on every
     * legacy child, so an old device can never look like it is asking for one.
     */
    val panic: PanicRequest? = null,
    /**
     * Wall-clock ms until which app installs are temporarily allowed on this device (a PIN
     * window or an approved install), so the parent can see — and be reminded about — a
     * window that is still open. 0 = closed / legacy child that doesn't report it.
     */
    val installExemptionUntilMs: Long = 0,
    /**
     * The device's UTC offset in minutes when it published (Madrid in winter = 60). [epochDay]
     * and every counter beside it are keyed to the child's OWN calendar day, which stops being
     * the parent's the moment either of them flies somewhere: read with the parent's clock, a
     * travelling child's usage silently reads as zero for up to a day.
     *
     * Null on legacy children that don't report it, and the parent falls back to its own clock —
     * the right answer whenever the family shares a timezone, which is nearly always.
     */
    val tzOffsetMinutes: Int? = null,
    /**
     * What the rules have just done on this device (see [ChildEvent]), newest last. Bounded and
     * short-lived: it is the parent's activity wall that keeps them, not the snapshot.
     */
    val ruleEvents: List<ChildEvent> = emptyList(),
    /**
     * What the filter and the rules blocked here (see [BlockReport]). Null on a legacy child and
     * on the first publish of a day with nothing blocked yet, which costs the message nothing.
     */
    val blocks: BlockReport? = null,
    /**
     * Whether the rules ask this device for a DNS filter, and whether the tunnel is actually up.
     *
     * They are different questions. Only one VPN can be active on Android at a time, consent can
     * be withdrawn, another app can take the tun, and a device-policy call can be refused — every
     * one of those ends with `establish()` returning null and the filter quietly off. Until now
     * only "filtering is configured" reached the parent, so a child could show a healthy web
     * filter while nothing at all was being filtered.
     *
     * The defaults say "nothing expected, nothing wrong", so a legacy child raises no alarm.
     */
    val webFilterExpected: Boolean = false,
    val webFilterOn: Boolean = true,
    /**
     * Domains this device has DOWNLOADED for the family's public blocklists, and the lists it has
     * not managed to download at all.
     *
     * The lists travel as ids and are expanded locally, so until now the parent could only see
     * what they had switched on — never whether the child actually got it. That gap is the one
     * that matters: a family switching "Adult content" on believes they are filtering half a
     * million domains, and a phone that has never completed the download is filtering the fifty
     * in its APK. Both numbers are the child's own, so they are reported rather than assumed.
     *
     * 0 and empty on a legacy child, and on a family that uses no lists — neither of which is a
     * problem to report, because the parent's screen only asks the question when the rules do.
     */
    val filterListDomains: Int = 0,
    val filterListsPending: List<String> = emptyList(),
    /**
     * Whether a call would actually be HEARD on this device, and whether something is still
     * muting it (see `AudioGuard`).
     *
     * The reason this is worth a field: a phone on silent is, from the other end, exactly a phone
     * that is off, out of battery, or being ignored — and its owner does not know. [ringerAudible]
     * answers it directly. [ringerDndSilencing] separates "we put the ringer back" from "Do Not
     * Disturb is filtering calls on this phone right now" — which the guard could not undo,
     * whether because the permission was never granted or because the phone ignored it. Both are
     * sentences the parent has to be able to read, and the device says WHICH by what else it
     * reports missing (`DND_ACCESS` in [setupUnmet]). It used to be reported only in the first
     * case, so a phone that had the permission and stayed silent anyway said "a call would be
     * heard".
     *
     * [ringerRestores] counts how many times this device has had to put its own ringer back — the
     * difference between a one-off and a person who silences their phone every single day, which is
     * a conversation rather than a bug. Cumulative like [pinWrongTotal]: the parent reads growth.
     *
     * Defaults say "audible, nothing wrong", so a legacy child raises no alarm.
     */
    val ringerAudible: Boolean = true,
    val ringerDndSilencing: Boolean = false,
    val ringerRestores: Int = 0,
    /**
     * Whether this device could actually have its unlock PIN changed remotely right now: a reset
     * token registered AND activated by its owner unlocking the phone once (see `LockScreen`).
     *
     * Reported continuously and not on demand, because the whole value of the escape hatch is
     * knowing it is armed BEFORE somebody is locked out. False on every legacy child and on every
     * device that is not Device Owner.
     */
    val lockResetReady: Boolean = false,
    /**
     * Whether the phone's owner has granted notification access, when the rules ask this device to
     * keep a notification log (see `NotificationLog`). Defaults true so a family that never turned
     * the log on is never told about a permission it does not need.
     */
    val notificationAccess: Boolean = true,
    /**
     * Uncaught exceptions this install has died of, and when the last one happened.
     *
     * Cumulative, like [pinWrongTotal], on purpose: the parent alerts on GROWTH between two
     * snapshots, which needs no reset handshake, cannot double-count a re-emitted snapshot, and
     * cannot be confused by one that was lost on the way. 0 = legacy child, or one that has
     * never crashed.
     */
    val crashTotal: Int = 0,
    val lastCrashMs: Long = 0,
    /**
     * When this phone opened itself because Walcott kept dying on it before it could enforce
     * anything — every app given back, no rule in force until the next build or until the parent
     * re-applies them (the app's `CrashBreaker`). 0 = enforcing normally, or a legacy child.
     */
    val safeModeSinceMs: Long = 0,
    /**
     * Messages this phone has published on the relay's day [publishesUtcDay] (days since the epoch,
     * UTC — the day the hosted relay counts its quota by), and until when the relay has refused it
     * for the rest of that day (0 = it has not). What lets a family see how close the phones
     * behind one home connection are to the hosted relay's daily limit, before they reach it.
     */
    val publishesToday: Int = 0,
    val publishesUtcDay: Long = 0,
    val relayQuotaUntilMs: Long = 0,
    /**
     * Apps that appeared here without approval, quarantined and awaiting the parent's answer
     * (see [UnauthorizedApp]). Empty on a healthy device and on every legacy child, so it costs
     * nothing on the wire until it matters. Capped by [InstallGuard.MAX_QUARANTINE] (plus
     * [InstallGuard.MAX_COMPONENTS] store components).
     */
    val unauthorized: List<UnauthorizedApp> = emptyList(),
    /**
     * Everything this phone still needs switched on, as stable requirement keys (the app's
     * `DeviceRequirement.key`: "usage_access", "notifications", "battery_optimization"…).
     *
     * The parent already learns about two of these from fields of their own ([usageAccessOn],
     * [webFilterOn]), but not about the rest — notifications, the location permission, the
     * battery exemption — and those are exactly what a half-finished enrollment leaves behind:
     * a device that publishes happily and is silently missing the permission its rules need.
     * The whole list travels so the parent can say "three settings left" and name them.
     *
     * Keys rather than an enum on purpose: the sync layer stays agnostic of the app's
     * requirement list, and a parent on an older build simply skips a key it doesn't know.
     * Empty means "nothing missing" — which is also what every legacy child reports, so an old
     * device never looks unfinished.
     */
    val setupUnmet: List<String> = emptyList(),
    /**
     * Whether this phone is in lost mode right now (see [RemoteAction.LOST_MODE]). The parent's
     * card reads the truth from here, not from what it asked: a command still in the queue is a
     * phone that is not yet locked.
     */
    val lostMode: Boolean = false,
    /**
     * Seconds of ringing still to run when this snapshot was written; 0 = not ringing.
     *
     * Sent as a REMAINDER rather than as a deadline on this phone's clock, so the parent can
     * work out when the noise ends from its own clock and the moment the message arrived
     * (`SyncState.lastSeen`). Two phones do not agree about the time closely enough to place a
     * two-minute window, and a parent whose "stop" button is governed by the other phone's clock
     * is a parent whose button is missing exactly when the phone is ringing.
     *
     * The field is also the whole version gate for stopping a ring remotely: a child too old to
     * report it never appears to be ringing, so the button it could not obey is never offered.
     */
    val ringingSeconds: Int = 0,
    /**
     * When a rescue code opened this phone until, on the phone's own clock; 0 = none running.
     *
     * Reported so the parent's screens can say the phone is open and until when — a code they
     * read out over a bad line, into a phone with no network, otherwise leaves them with no way
     * of knowing it was even typed. It arrives late by definition: the phone had no channel when
     * it mattered, so this lands whenever one comes back.
     */
    val rescueUntilMs: Long = 0,
    /** The phone's last word before going quiet, while it still applies (see [LastGasp]). */
    val lastGasp: LastGasp? = null,
)

/** Enforcement backend a child reports so the parent knows if blocking is actually active. */
object EnforcementStatus {
    const val DEVICE_OWNER = "device_owner"
    const val ACCESSIBILITY = "accessibility"
    const val NONE = "none"
    const val UNKNOWN = "unknown"
}

/**
 * Published by the parent. Carries the rules as an opaque JSON blob (the app owns the
 * concrete type; the sync layer stays agnostic) plus resolutions and bonuses.
 */
@Serializable
data class ParentSnapshot(
    val version: Long,
    val policyJson: String,
    val resolutions: List<Resolution> = emptyList(),
    val bonuses: List<Bonus> = emptyList(),
    /** Pending "locate now" asks, at most one per target device. */
    val locationRequests: List<LocationRequest> = emptyList(),
    /** Pending remote fixes, applied once per [RemoteCommand.id] by the target device. */
    val commands: List<RemoteCommand> = emptyList(),
    /**
     * Packages whose icons the parent still wants (shown in the app list but not cached yet).
     * Bounded and empty in steady state, so it costs the parent message nothing once caught up.
     * Any child that has one of these answers with a [IconPayload]. See [IconSync].
     */
    val iconRequests: List<String> = emptyList(),
    /**
     * The parent app's own build ([versionCode]), making the parent the fleet's update canary:
     * a child only self-updates up to the version the parent is already running, so one bad
     * build can't take down every child at once. 0 = legacy parent (children don't wait).
     */
    val parentVersionCode: Int = 0,
    /**
     * Slice ids ([DomainDelivery.ackId]) the parent has taken in, so the child stops resending
     * them. Bounded to the recent ones: a slice whose ack has aged out is simply delivered again,
     * and reassembly is idempotent.
     */
    val domainAcks: List<String> = emptyList(),
    /**
     * Which parent phone published this, so a parent can tell its own snapshot coming back off
     * the relay from one another phone put there. Random per parent scope, minted on the first
     * publish and never sent anywhere else; it identifies a PHONE, not a family or a person.
     *
     * Empty from a parent build older than this field. That is not the same as "ours": the
     * comparison that uses it (see [SyncEngine.parentSuperseded]) also demands a version a
     * whole restore-leap above our own, which our own older snapshots replayed out of the
     * relay's backlog can never have.
     */
    val parentInstanceId: String = "",
    /**
     * The family's relays besides the primary, and the credentials for any of them (see
     * [RelayPlan]). Inside the signed, encrypted snapshot so no relay sees the list or the tokens;
     * a child takes it only when its version is newer than the one it holds. Null from a parent
     * that has never had a plan, and from builds older than this field.
     */
    val relayPlan: RelayPlan? = null,
    /**
     * The [version] at which the rules in [policyJson] were first sent: it moves only when the
     * rules do, while [version] moves with every action. A child echoes an adoption only when this
     * changes (see [SyncEngine.echoesAdoption]), and the parent counts a child as up to date once
     * it has adopted at least this ([SyncEngine.rulesVersion]). 0 from a parent build older than
     * the field, whose children echo every adoption as they always did.
     */
    val policyVersion: Long = 0,
    /**
     * How many phones the family has (see [FamilyQuota.familyDevices]), so each child can slow its
     * routine check-ins in step ([FamilyQuota.routineFloorMs]): on the hosted relay they all share
     * one daily allowance. 0 from a parent build older than the field.
     */
    val familyDevices: Int = 0,
)

/** One app icon, compressed small (WebP) and base64'd, sent child→parent on request. */
@Serializable
data class AppIconData(val packageName: String, val webpB64: String)

/**
 * A trickle of app icons a child sends in reply to [ParentSnapshot.iconRequests], in its own
 * message so the (already large) [ChildSnapshot] never carries image bytes. Bounded per
 * message so the initial burst at enrollment spreads across the channel politely.
 */
@Serializable
data class IconPayload(
    val deviceId: String,
    val icons: List<AppIconData> = emptyList(),
    /**
     * Packages this child HAS but cannot turn into an icon — a drawable that refuses to render,
     * or one that will not fit the size cap even at the smallest rendition.
     *
     * Without this the parent has no way to tell "not yet" from "never": it asked on every
     * publish for ever, the child produced nothing every time, and the app sat behind a blank
     * grey square for days. Saying so once ends both. Additive, so a child on an older build
     * simply never says it and the parent keeps its old patience.
     */
    val unavailable: List<String> = emptyList(),
)

/**
 * What a request for the notification log is asking for: one app or all of them, and where to
 * start.
 *
 * Two parameters in one [RemoteCommand.arg] rather than a new wire field, encoded as `k=v;k=v` so
 * an unrecognised key is skipped instead of shifting the meaning of the next one — the same
 * forgiving shape as everything else that crosses between two builds here.
 *
 * The per-app query is the one a family actually makes. "Show me everything that happened
 * yesterday" is a lot of somebody's private messages to read in order to answer "did the message
 * from the clinic arrive?"; asking for one app is both a smaller message and a smaller intrusion.
 */
object NotificationQuery {

    data class Query(
        /** Package to answer for, or "" for every app. */
        val pkg: String = "",
        /** Answer only with notifications older than this epoch-ms; 0 starts at now. */
        val beforeMs: Long = 0,
    )

    fun encode(pkg: String = "", beforeMs: Long = 0): String = buildList {
        if (pkg.isNotBlank()) add("pkg=$pkg")
        if (beforeMs > 0) add("before=$beforeMs")
    }.joinToString(";")

    fun decode(arg: String): Query {
        // A bare number is what the first cut of this sent, before the per-app query existed.
        arg.trim().toLongOrNull()?.let { return Query(beforeMs = it) }
        var pkg = ""
        var before = 0L
        for (part in arg.split(';')) {
            val key = part.substringBefore('=', "").trim()
            val value = part.substringAfter('=', "").trim()
            when (key) {
                "pkg" -> pkg = value
                "before" -> before = value.toLongOrNull() ?: 0L
            }
        }
        return Query(pkg, before)
    }
}

/**
 * One notification a device received, on its way to the person supporting it.
 *
 * Deliberately the same shape the device stored: package, title, text, when. The parent's screen
 * resolves the app's human name from the list that child already publishes, so the wire does not
 * repeat "WhatsApp" four hundred times.
 */
@Serializable
data class NotificationEntry(
    val atMs: Long,
    val pkg: String,
    val title: String = "",
    val text: String = "",
)

/**
 * A device's answer to "show me the notifications" ([RemoteAction.NOTIFICATION_LOG]).
 *
 * Its own message kind rather than a field on the snapshot, for the same reason the diagnostics
 * report is: it is large, it is asked for, and it must never take room from the check-in that says
 * a child is alive.
 *
 * [total] is how many the device HAS in the window it was asked about, against [entries] which is
 * how many fitted in one message. The pair is what lets the parent's screen say "the 40 most recent
 * of 137" instead of quietly showing 40 and letting a family believe that was all of it — and
 * [oldestAtMs] is the cursor they page backwards from.
 */
@Serializable
data class NotificationPayload(
    val deviceId: String,
    val atMs: Long,
    /** Newest first. */
    val entries: List<NotificationEntry> = emptyList(),
    val total: Int = 0,
    /** [atMs] of the oldest entry included, or 0 when none. The cursor for "load older". */
    val oldestAtMs: Long = 0,
    /** The window this answers for, as the parent asked: entries older than this were not read. */
    val sinceMs: Long = 0,
    /**
     * The app this page answers for, or "" for all of them (see [NotificationQuery]).
     *
     * Carried back rather than assumed, because the parent's screen keeps pages per device and a
     * page about one app must not be folded into the list that claims to be everything — that
     * would answer "what arrived yesterday?" with a filtered subset.
     */
    val pkg: String = "",
    /** True when the device has no notification access and therefore recorded nothing. */
    val noAccess: Boolean = false,
    /** True when the family's rules do not ask this device for a log at all. */
    val notEnabled: Boolean = false,
)

/**
 * A child's health report, sent on request ([RemoteAction.DIAGNOSE]) in its own message kind
 * (like [IconPayload]) so the log lines never bloat the regular [ChildSnapshot]. Everything a
 * parent needs to diagnose a misbehaving device without physically holding it.
 */
@Serializable
data class DiagPayload(
    val deviceId: String,
    /** Wall-clock ms when the report was taken. */
    val atMs: Long,
    /** Active enforcement backend, one of [EnforcementStatus]. */
    val enforcement: String = EnforcementStatus.UNKNOWN,
    val deviceOwner: Boolean = false,
    val usageAccess: Boolean = false,
    val gpsOn: Boolean = false,
    val networkLocationOn: Boolean = false,
    val locationPermission: Boolean = false,
    val batteryPercent: Int = -1,
    val charging: Boolean = false,
    /** Why the last self-update attempt failed; "" = clean. */
    val updateError: String = "",
    /** Packages the OS recently refused to suspend (a real enforcement gap). */
    val suspendFailures: List<String> = emptyList(),
    /** The local database could not be opened and was started over in this run: that day's counters were lost. */
    val databaseRebuilt: Boolean = false,
    /** See [ChildSnapshot.storageFreeBytes]. */
    val storageFreeBytes: Long = -1,
    val appVersionCode: Int = 0,
    val appVersionName: String = "",
    /** The phone's Android: API level, release ("16") and security patch date; 0/"" before 170. */
    val sdkInt: Int = 0,
    val androidRelease: String = "",
    val securityPatch: String = "",
    /** Tail of the child's debug log, oldest first, trimmed to fit the message cap. */
    val logLines: List<String> = emptyList(),
)

// --- Envelope on the wire ---

@Serializable
private data class Envelope(
    val kind: String, // "parent" | "child"
    val senderId: String,
    val version: Long,
    val ciphertext: String, // base64url of AES-GCM(familyKey, payloadJson)
    val signature: String? = null, // base64url of ECDSA(privateKey, ciphertext bytes)
    /**
     * Present after a parent restore whose signing key differs from the one children trust:
     * a [RotationCert] minted by the old key. See [SyncProtocol.decodeVerbose].
     */
    val rotation: RotationCert? = null,
)

/**
 * The sealed envelope: nothing but the box. What [Envelope] says in the clear — what kind of
 * message this is, which phone sent it, its version, a key rotation — is inside [e], so a relay
 * sees a topic, a size and a time and nothing that tells one family's app from any other bytes.
 */
@Serializable
private data class SealedEnvelope(val e: String)

/** What a [SealedEnvelope] carries, gzipped, under the family key (see [Sealed]). */
@Serializable
private data class SealedInner(
    val k: String,
    val s: String,
    val v: Long,
    val r: RotationCert? = null,
    val p: kotlinx.serialization.json.JsonElement,
)

sealed interface IncomingMessage {
    data class FromParent(val snapshot: ParentSnapshot) : IncomingMessage
    data class FromChild(val snapshot: ChildSnapshot) : IncomingMessage
    data class FromChildIcons(val payload: IconPayload) : IncomingMessage
    data class FromChildDiag(val payload: DiagPayload) : IncomingMessage
    data class FromChildNotifications(val payload: NotificationPayload) : IncomingMessage
}

/**
 * Encodes/decodes envelopes. Parent messages are signed so a child (who holds the family
 * key) can read them but cannot forge them. Payloads are gzipped before encryption so a
 * full child snapshot (app list + locations + history) stays under ntfy's message size cap;
 * decode transparently accepts both gzipped and legacy uncompressed payloads.
 */
/**
 * Encoding and decoding of everything that travels over the family's ntfy topic.
 *
 * ## Who is authenticated, and how
 *
 * Two different guarantees, deliberately not the same in both directions:
 *
 * - **Family boundary, both directions.** Every message body is AES-GCM under the shared
 *   `familyKey`. That is an AEAD, so a stranger who merely knows the topic name cannot produce
 *   anything that decrypts. They *can* publish arbitrary bytes to it — the topic is a bearer
 *   secret in a URL with no ntfy account behind it — which is why [decodeVerbose] treats every
 *   step as hostile input and returns null rather than throwing (see ProtocolHostileTest).
 *
 * - **Parent → child, additionally signed.** ECDSA over the ciphertext, verified against the
 *   parent's public key from the pairing QR. Children hold the family key but never the parent's
 *   private key, so a child cannot mint rules for itself. This is the direction where a forgery
 *   would be a control bypass, and it is closed.
 *
 * **Child → parent carries no per-child signature, and that is a decision, not an oversight.**
 * Any holder of the family key can emit a child message with any `senderId`, so one enrolled
 * device can impersonate another to the parent. Per-child signing keys were considered and
 * rejected, because they buy less than they look like they do:
 *
 *  - Nothing a child sends *commands* another device. Resolutions, bonuses and remote commands
 *    all originate in [ParentSnapshot] and are signed. A forged child message only ever misinforms
 *    the parent — a lie about usage, a request in a sibling's name, a fake health report.
 *  - Signing would not stop the case that actually matters. A device compromised enough to forge
 *    would hold its own private key and would sign its lies just as validly. Per-child keys stop
 *    a sibling impersonating a sibling; they do nothing about a child lying about itself.
 *  - Reaching the family key at all needs root on a Device Owner device whose seeded restrictions
 *    already block clearing app data and sideloading, and where unlocking the bootloader wipes
 *    userdata — taking the key with it. A child who has got that far has defeated the enforcement
 *    outright and has no need to forge anything.
 *
 * Revisit this if a child message ever starts *driving* an action on another device rather than
 * informing the parent, or if the topic is ever shared beyond the family.
 */
object SyncProtocol {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * What a sealed parent signature is made over, ahead of the body: a signature made for an
     * envelope can never be passed off as anything else this family signs (see [RepointCode]).
     */
    private val SEALED_CONTEXT = "walcott-envelope2:".toByteArray()

    /**
     * Every encode below writes one of two envelopes.
     *
     * The original ([Envelope]) says in the clear what kind of message it is, which phone sent it
     * and its version — enough for a relay to tell this app's traffic apart and refuse it, and to
     * follow a family's phones by their ids. [sealed] puts all of that inside the ciphertext
     * ([SealedEnvelope]). A sender chooses it only once every phone that must read the message is
     * on [RemoteAction.SEALED_MIN_VERSION] (see [RemoteAction.parentSeals] and
     * [RemoteAction.childSeals]); an older build cannot parse it and drops it, cleanly, as it drops
     * anything else it cannot read.
     */
    private fun envelope(
        kind: String,
        senderId: String,
        version: Long,
        payloadJson: String,
        familyKey: javax.crypto.SecretKey,
        signingKey: PrivateKey?,
        rotation: RotationCert?,
        sealed: Boolean,
    ): String {
        if (sealed) {
            val inner = SealedInner(kind, senderId, version, rotation, json.parseToJsonElement(payloadJson))
            val body = gzip(json.encodeToString(SealedInner.serializer(), inner).toByteArray())
            val box = Sealed.seal(familyKey, body, signingKey, SEALED_CONTEXT)
            return json.encodeToString(SealedEnvelope.serializer(), SealedEnvelope(FamilyCrypto.toB64(box)))
        }
        val ciphertext = FamilyCrypto.encrypt(familyKey, gzip(payloadJson.toByteArray()))
        val signature = signingKey?.let { FamilyCrypto.toB64(FamilyCrypto.sign(it, ciphertext)) }
        return json.encodeToString(
            Envelope.serializer(),
            Envelope(kind, senderId, version, FamilyCrypto.toB64(ciphertext), signature, rotation = rotation),
        )
    }

    fun encodeParent(
        snapshot: ParentSnapshot,
        familyKey: javax.crypto.SecretKey,
        parentPrivateKey: PrivateKey,
        rotation: RotationCert? = null,
        sealed: Boolean = false,
    ): String = envelope(
        "parent", "parent", snapshot.version,
        json.encodeToString(ParentSnapshot.serializer(), snapshot),
        familyKey, parentPrivateKey, rotation, sealed,
    )

    fun encodeChildIcons(payload: IconPayload, familyKey: javax.crypto.SecretKey, sealed: Boolean = false): String =
        envelope(
            "icons", payload.deviceId, 0, json.encodeToString(IconPayload.serializer(), payload),
            familyKey, null, null, sealed,
        )

    fun encodeChildDiag(payload: DiagPayload, familyKey: javax.crypto.SecretKey, sealed: Boolean = false): String =
        envelope(
            "diag", payload.deviceId, 0, json.encodeToString(DiagPayload.serializer(), payload),
            familyKey, null, null, sealed,
        )

    fun encodeChildNotifications(
        payload: NotificationPayload,
        familyKey: javax.crypto.SecretKey,
        sealed: Boolean = false,
    ): String = envelope(
        "notif", payload.deviceId, 0, json.encodeToString(NotificationPayload.serializer(), payload),
        familyKey, null, null, sealed,
    )

    fun encodeChild(snapshot: ChildSnapshot, familyKey: javax.crypto.SecretKey, sealed: Boolean = false): String =
        envelope(
            "child", snapshot.deviceId, snapshot.version, json.encodeToString(ChildSnapshot.serializer(), snapshot),
            familyKey, null, null, sealed,
        )

    /** [decodeVerbose]'s result: the message, plus the rotated parent key when one was adopted. */
    data class Decoded(val message: IncomingMessage, val rotatedParentPublicKeyB64: String? = null)

    /** Returns null if the message can't be decrypted or a parent signature doesn't verify. */
    fun decode(envelopeJson: String, familyKey: javax.crypto.SecretKey, parentPublicKey: PublicKey): IncomingMessage? =
        decodeVerbose(envelopeJson, familyKey, parentPublicKey)?.message

    /**
     * Like [decode], but also reports a verified parent-key rotation. A parent envelope whose
     * signature fails against [parentPublicKey] is still accepted when it carries a
     * [RotationCert] signed by that trusted key AND its own signature verifies against the
     * cert's new key — the restored-parent case. The caller must then persist the returned
     * key as the new trust root, since the old key is gone with the old phone.
     *
     * Reads both envelopes: the sealed one from builds on [RemoteAction.SEALED_MIN_VERSION], and
     * the original from everything older, which a family keeps sending for as long as any of its
     * phones has not updated.
     */
    fun decodeVerbose(envelopeJson: String, familyKey: javax.crypto.SecretKey, parentPublicKey: PublicKey): Decoded? {
        val fields = runCatching { json.parseToJsonElement(envelopeJson) as? kotlinx.serialization.json.JsonObject }
            .getOrNull() ?: return null
        return if ("e" in fields && "kind" !in fields) {
            decodeSealed(envelopeJson, familyKey, parentPublicKey)
        } else {
            decodeOriginal(envelopeJson, familyKey, parentPublicKey)
        }
    }

    /**
     * Opens a [SealedEnvelope]. The order is the point: the family key first — AES-GCM
     * authenticates, so what comes out was sealed by a holder of the key — and only then the kind
     * inside, which says whether a signature is required, and the rotation certificate, which says
     * which key may have made it. The signature covers everything inside, kind and sender included.
     */
    private fun decodeSealed(envelopeJson: String, familyKey: javax.crypto.SecretKey, parentPublicKey: PublicKey): Decoded? {
        val wire = runCatching { json.decodeFromString(SealedEnvelope.serializer(), envelopeJson) }.getOrNull() ?: return null
        val blob = runCatching { FamilyCrypto.fromB64(wire.e) }.getOrNull() ?: return null
        val opened = Sealed.open(familyKey, blob) ?: return null
        val text = runCatching { gunzipIfNeeded(opened.body) }.getOrNull()?.let { String(it) } ?: return null
        val inner = runCatching { json.decodeFromString(SealedInner.serializer(), text) }.getOrNull() ?: return null

        var rotatedKeyB64: String? = null
        if (inner.k == "parent" && !opened.verifiedBy(parentPublicKey, SEALED_CONTEXT)) {
            val cert = inner.r ?: return null
            val rotatedKey = KeyRotation.verify(cert, parentPublicKey) ?: return null
            if (!opened.verifiedBy(rotatedKey, SEALED_CONTEXT)) return null
            rotatedKeyB64 = FamilyCrypto.toB64(rotatedKey.encoded)
        }
        val message = runCatching { messageOf(inner.k) { serializer -> json.decodeFromJsonElement(serializer, inner.p) } }
            .getOrNull() ?: return null
        return Decoded(message, rotatedKeyB64)
    }

    private fun decodeOriginal(envelopeJson: String, familyKey: javax.crypto.SecretKey, parentPublicKey: PublicKey): Decoded? {
        val envelope = runCatching { json.decodeFromString(Envelope.serializer(), envelopeJson) }.getOrNull() ?: return null
        val ciphertext = runCatching { FamilyCrypto.fromB64(envelope.ciphertext) }.getOrNull() ?: return null

        var rotatedKeyB64: String? = null
        if (envelope.kind == "parent") {
            val sig = envelope.signature?.let { runCatching { FamilyCrypto.fromB64(it) }.getOrNull() } ?: return null
            if (!FamilyCrypto.verify(parentPublicKey, ciphertext, sig)) {
                val cert = envelope.rotation ?: return null
                val rotatedKey = KeyRotation.verify(cert, parentPublicKey) ?: return null
                if (!FamilyCrypto.verify(rotatedKey, ciphertext, sig)) return null
                rotatedKeyB64 = FamilyCrypto.toB64(rotatedKey.encoded)
            }
        }
        val decrypted = runCatching { FamilyCrypto.decrypt(familyKey, ciphertext) }.getOrNull() ?: return null
        val plaintext = runCatching { gunzipIfNeeded(decrypted) }.getOrNull() ?: return null
        val text = String(plaintext)
        val message = runCatching { messageOf(envelope.kind) { serializer -> json.decodeFromString(serializer, text) } }
            .getOrNull() ?: return null
        return Decoded(message, rotatedKeyB64)
    }

    /** The message of [kind], its payload read by [read]; null for a kind this build does not know. */
    private fun messageOf(
        kind: String,
        read: (kotlinx.serialization.KSerializer<*>) -> Any?,
    ): IncomingMessage? = when (kind) {
        "parent" -> IncomingMessage.FromParent(read(ParentSnapshot.serializer()) as ParentSnapshot)
        "child" -> IncomingMessage.FromChild(read(ChildSnapshot.serializer()) as ChildSnapshot)
        "icons" -> IncomingMessage.FromChildIcons(read(IconPayload.serializer()) as IconPayload)
        "diag" -> IncomingMessage.FromChildDiag(read(DiagPayload.serializer()) as DiagPayload)
        "notif" -> IncomingMessage.FromChildNotifications(read(NotificationPayload.serializer()) as NotificationPayload)
        else -> null
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    /**
     * Gunzips if the payload carries the gzip magic (0x1f 0x8b); passes legacy uncompressed
     * JSON through untouched (JSON starts with '{' = 0x7b, so there is no ambiguity).
     */
    /**
     * The most a message is allowed to inflate to.
     *
     * A relay message is capped at [SnapshotFit.MAX_BYTES] on the way out, and DEFLATE reaches
     * about a thousand to one, so a few kilobytes of crafted input can ask for megabytes of heap
     * — per message, on every phone in the family, replayed out of the backlog on each
     * reconnect. Getting there needs the family key, which every child has, so "only a family
     * member could do this" is not a bound. A hundred times the cap is far above anything this
     * app produces (a full snapshot gzips to well under it) and far below anything that hurts.
     */
    private const val MAX_INFLATED_BYTES = SnapshotFit.MAX_BYTES * 100

    /** Null when the payload claims to be larger than [MAX_INFLATED_BYTES]. */
    private fun gunzipIfNeeded(bytes: ByteArray): ByteArray? {
        val gzipped = bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        if (!gzipped) return bytes
        return java.util.zip.GZIPInputStream(bytes.inputStream()).use { stream ->
            // Read one byte past the ceiling: reaching it is what says the stream is bigger,
            // and stopping there is what keeps the memory bounded.
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_INFLATED_BYTES) return null
            }
            out.toByteArray()
        }
    }
}
