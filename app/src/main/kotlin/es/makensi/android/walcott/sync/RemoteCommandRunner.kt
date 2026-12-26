package es.makensi.android.walcott.sync

import android.content.Context
import es.makensi.android.walcott.data.WalcottRepository
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.enforcement.AppUpdateWindowAlarm
import es.makensi.android.walcott.enforcement.DeviceRestrictions
import es.makensi.android.walcott.enforcement.EnforcementService
import es.makensi.android.walcott.enforcement.UsageAccess
import es.makensi.android.walcott.install.PlayIntents
import es.makensi.android.walcott.location.LocationPolicy
import es.makensi.android.walcott.location.LocationSampler
import es.makensi.android.walcott.update.UpdateCheckOutcome
import es.makensi.android.walcott.update.Updater
import kotlinx.coroutines.flow.first

/**
 * Runs the parent's remote fixes on the child device.
 *
 * Only failures a parent can actually repair from a distance live here. Permissions that
 * require someone to tap through a system screen (usage access, network location) can't be
 * granted remotely at all, so [RemoteAction.REQUEST_PERMISSIONS] raises a guided notification
 * on the child instead of pretending to fix them.
 *
 * Every action returns a [CommandAck] rather than throwing: the parent needs to see that a
 * command failed just as much as that it succeeded.
 */
class RemoteCommandRunner(
    private val context: Context,
    private val repository: WalcottRepository,
    /** Opens the tight, self-closing install window for a parent-pushed install. */
    private val openInstallForPush: suspend (pkg: String, commandId: String, label: String) -> Unit =
        { _, _, _ -> },
    /** Publishes the health report a [RemoteAction.DIAGNOSE] asks for. */
    private val publishDiagnostics: suspend () -> Unit = {},
    /** Refuses the child's pending emergency release (see [RemoteAction.DENY_PANIC]). */
    private val denyPanic: suspend (requestId: String) -> Pair<Boolean, String> = { false to "unsupported" },
    /** Removes an app and keeps retrying until it is gone (see [RemoteAction.UNINSTALL_APP]). */
    private val removeApp: suspend (pkg: String) -> Boolean = { false },
    /** Lets a quarantined app stay (see [RemoteAction.ALLOW_APP]). */
    private val allowApp: suspend (pkg: String) -> Boolean = { false },
    /** Sets or clears this device's unlock PIN (see [RemoteAction.SET_LOCK_PIN]). */
    private val setLockPin: suspend (pin: String) -> es.makensi.android.walcott.enforcement.LockScreen.Result =
        { es.makensi.android.walcott.enforcement.LockScreen.Result.REFUSED },
    /** Publishes the notification log a [RemoteAction.NOTIFICATION_LOG] asks for (see [NotificationQuery]). */
    private val publishNotifications: suspend (arg: String) -> Int = { 0 },
    /** Starts or stops a close-tracking session (see [RemoteAction.LIVE_TRACKING]). */
    private val setLiveTracking: suspend (minutes: Int) -> Unit = { },
    /** Ends any open install window (see [RemoteAction.REAPPLY_POLICY]). */
    private val endInstallWindow: suspend () -> Unit = { },
    /** Rings this phone for N seconds (see [RemoteAction.RING_NOW]); false when nothing could play. */
    private val ringNow: suspend (seconds: Int) -> Boolean = { false },
    /** Stops a ring that is running (see [RemoteAction.RING_STOP]). */
    private val ringStop: suspend () -> Unit = {},
    /** Puts this phone into, or takes it out of, lost mode (see [RemoteAction.LOST_MODE]). */
    private val setLostMode: suspend (on: Boolean, message: String) -> Unit = { _, _ -> },
    /** Opens the blanket install window for this long (see [RemoteAction.ALLOW_INSTALLS]). */
    private val allowInstalls: suspend (durationMs: Long) -> Unit = { },
    /** Removes one of the phone's other users or profiles (see [RemoteAction.REMOVE_SPACE]); the ack detail. */
    private val removeOtherSpace: suspend (serial: Long) -> String = { RemoteAction.DETAIL_SPACE_REFUSED },
    /** Whether this family can be heard on the relay at [server] (see [RemoteAction.SET_RELAY]). */
    private val probeRelay: suspend (server: String) -> Boolean = { true },
    /**
     * Runs a forced update without holding the caller, which answers the outcome itself (see
     * [RemoteAction.DETAIL_UPDATE_CHECKING]). Null runs it here and waits for it.
     */
    private val startUpdate: ((RemoteCommand) -> Unit)? = null,
) {

    /**
     * Runs [command]. [nowMs] is the moment its age is judged at — the caller's clock corrected
     * by the skew measured against the relay (see ClockGuard), so a moved clock neither refuses
     * a fresh command nor admits a stale one.
     *
     * Every action has a life (see [RemoteAction.expired]) and it is checked here, once. The one
     * exception is a close-tracking STOP, obeyed however old it is: the worst a late one can do
     * is end something that has already ended, and refusing it would strand a running session.
     */
    suspend fun run(command: RemoteCommand, nowMs: Long = System.currentTimeMillis()): CommandAck {
        DebugLog.i(TAG, "running remote command ${command.action} (${command.id})")
        val trackingStop = command.action == RemoteAction.LIVE_TRACKING && command.arg.toIntOrNull() == 0
        if (!trackingStop && RemoteAction.expired(command.action, command.issuedAtMs, nowMs)) {
            DebugLog.w(TAG, "ignoring a ${command.action} that is too old to still be meant")
            return CommandAck(
                id = command.id,
                action = command.action,
                ok = false,
                detail = RemoteAction.DETAIL_EXPIRED,
                completedAtMs = System.currentTimeMillis(),
                arg = command.arg,
            )
        }
        val result = runCatching {
            when (command.action) {
                RemoteAction.UPDATE_NOW -> updateNow(command)
                RemoteAction.REAPPLY_POLICY -> reapplyPolicy()
                RemoteAction.REQUEST_PERMISSIONS -> requestPermissions()
                RemoteAction.INSTALL_APP -> installApp(command.arg, command.id, command.label)
                RemoteAction.UNINSTALL_APP -> uninstallApp(command.arg)
                RemoteAction.ALLOW_APP -> allowQuarantined(command.arg)
                RemoteAction.DIAGNOSE -> diagnose()
                RemoteAction.DENY_PANIC -> denyPanic(command.arg)
                RemoteAction.SET_LOCK_PIN -> setLock(command)
                RemoteAction.LOCK_NOW -> lockNow()
                RemoteAction.NOTIFICATION_LOG -> notificationLog(command.arg)
                RemoteAction.RELEASE_DEVICE -> release(command)
                RemoteAction.SET_RELAY -> setRelay(command.arg)
                RemoteAction.LIVE_TRACKING -> liveTracking(command)
                RemoteAction.RING_NOW -> ringNow(command)
                RemoteAction.RING_STOP -> ringStop(command)
                RemoteAction.LOST_MODE -> lostMode(command)
                RemoteAction.ALLOW_INSTALLS -> allowInstallsFor(command, nowMs)
                RemoteAction.REMOVE_SPACE -> removeSpace(command.arg)
                // Forward compatibility: a newer parent may know actions this build doesn't.
                else -> false to "unsupported"
            }
        }.getOrElse { error ->
            DebugLog.e(TAG, "remote command ${command.action} threw", error)
            false to (error.javaClass.simpleName)
        }
        DebugLog.i(TAG, "remote command ${command.action} -> ok=${result.first} ${result.second}")
        return CommandAck(
            id = command.id,
            action = command.action,
            ok = result.first,
            detail = result.second,
            completedAtMs = System.currentTimeMillis(),
            arg = command.arg,
        )
    }

    /**
     * The parent's "let this phone install anything for a while", for setting a phone up.
     *
     * The same window as the PIN typed on this phone, so what is installed in it is the family's
     * and the guard judges none of it. It ends when the parent meant it to: a command that spent
     * twenty minutes reaching a phone asked for thirty opens ten, not another thirty.
     */
    private suspend fun allowInstallsFor(command: RemoteCommand, nowMs: Long): Pair<Boolean, String> {
        if (RemoteAction.allowInstallsMinutes(command.arg) == null) return false to RemoteAction.DETAIL_INVALID
        val remaining = RemoteAction.allowInstallsRemainingMs(command.arg, command.issuedAtMs, nowMs)
            ?: return false to RemoteAction.DETAIL_EXPIRED
        allowInstalls(remaining)
        return true to RemoteAction.DETAIL_INSTALLS_OPEN
    }

    /** Deletes the user or profile the parent named by its serial (see [RemoteAction.REMOVE_SPACE]). */
    private suspend fun removeSpace(arg: String): Pair<Boolean, String> {
        val serial = arg.trim().toLongOrNull()?.takeIf { it >= 0 } ?: return false to RemoteAction.DETAIL_INVALID
        val detail = removeOtherSpace(serial)
        return (detail == RemoteAction.DETAIL_SPACE_REMOVED) to detail
    }

    /**
     * Forces the self-update. Reports the outcome verbatim so a child stuck on an old build
     * is diagnosable from the parent's phone (network failure vs a rejected install).
     */
    private suspend fun updateNow(command: RemoteCommand): Pair<Boolean, String> {
        startUpdate?.let { start ->
            start(command)
            return true to RemoteAction.DETAIL_UPDATE_CHECKING
        }
        // force=true: a parent explicitly asking to update now overrides the Wi-Fi-only
        // policy AND the canary gate (so WAITING_FOR_PARENT can't actually occur here).
        return updateDetail(Updater(context).checkAndUpdate(force = true))
    }

    /**
     * Re-asserts everything enforcement depends on: the location grant, the Device Owner
     * restrictions, and the service itself. This is the fix for a child that stopped
     * enforcing after a crash, a forced stop, or an OEM battery-saver kill.
     *
     * It is also the parent's "re-block installs now" / "resume watching" button (see
     * [InstallReminderReceiver]), and that is why the window is ended in STATE and not only by
     * re-applying the restrictions with no exemption. Doing only the latter half-worked at best
     * and did nothing at worst:
     *
     *  - with the block armed, the block did come back — and the child went on reporting the
     *    window as open, so the hourly nag returned for ever and the child's own screen still
     *    said installs were allowed;
     *  - in the guarded mode, where the platform is never told about installs at all, there is
     *    no restriction to re-arm. The whole of "resume watching" was the stored deadline, and
     *    the guard stayed paused for the remaining eight hours. The button did nothing.
     */
    private suspend fun reapplyPolicy(): Pair<Boolean, String> {
        // The parent's way to put the rules back on a phone that opened itself because this app
        // kept dying on it (see CrashBreaker) — after reading the crash reports, or simply because
        // they would rather try again than wait for the next build.
        es.makensi.android.walcott.debug.CrashBreaker.leave("the parent re-applied the rules")
        LocationPolicy.ensureEnforced(context)
        endInstallWindow()
        repository.settingsFlow.first().restrictionKeysToApply()?.let { restrictions ->
            DeviceRestrictions.apply(context, restrictions, installExemptUntilMs = 0)
        }
        EnforcementService.start(context)
        // And the nightly update hour, which this has just closed along with everything else.
        // It is an alarm, so a force-stop is exactly the thing that loses it — re-arming it is
        // part of re-asserting what enforcement depends on, and if this moment is inside tonight's
        // window it is opened again rather than costing the phone a night of security fixes.
        runCatching { AppUpdateWindowAlarm.sync(context) }
        return true to "reapplied"
    }

    /**
     * Assisted Play install: opens the tight install window, puts the child in front of the
     * app's Play page and leaves one thing to do — tap Install.
     *
     * Play cannot be driven silently by anyone who isn't a managed-Play EMM, so that last tap
     * is the honest ceiling. What CAN be removed is the part where the child has to work out
     * that Play is where to go: the page opens by itself when the phone is in someone's hands
     * ([openPlayNow]), and the notification stays as the way back when it isn't.
     *
     * "opened" only means the prompt reached the device; a second "installed" ack follows from
     * [SyncManager.closeInstallWindow] when the package actually lands, and anything else that
     * lands instead is quarantined by [SyncManager.reconcileInstalls].
     */
    private suspend fun installApp(pkg: String, commandId: String, label: String): Pair<Boolean, String> {
        if (pkg.isBlank()) return false to "no_package"
        if (runCatching { context.packageManager.getApplicationInfo(pkg, 0) }.isSuccess) {
            // Already here — and possibly here under a quarantine, which is the interesting
            // half. A parent pushing an install of an app the guard suspended is answering the
            // guard's question with a yes, by the most natural route there is (share it from
            // Play again). Acking "already installed" and walking away left the app suspended,
            // being retried for removal, with the case still open on the parent's own screen.
            return if (allowApp(pkg)) true to RemoteAction.DETAIL_ALLOWED
            else true to RemoteAction.DETAIL_ALREADY_INSTALLED
        }
        openInstallForPush(pkg, commandId, label)
        InstallPromptNotifications.notify(context, pkg, label)
        openPlayNow(pkg)
        return true to RemoteAction.DETAIL_INSTALL_OPENED
    }

    /**
     * Opens the app's Play page right now, if there is anyone there to see it.
     *
     * Only with the screen on and unlocked: an activity launched into a locked phone is a
     * window nobody saw, sitting on top of whatever the child opens next. As Device Owner the
     * background start is allowed; when it isn't, the notification and the home card are the
     * fallback and nothing is lost.
     */
    private fun openPlayNow(pkg: String) {
        val power = context.getSystemService(android.os.PowerManager::class.java)
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
        if (power?.isInteractive != true || keyguard?.isKeyguardLocked != false) return
        runCatching { context.startActivity(PlayIntents.storePage(context, pkg)) }
            .onFailure { DebugLog.w(TAG, "could not open Play for $pkg: ${it.javaClass.simpleName}") }
    }

    /**
     * Removes an app from this device. The removal is not confirmed here: a Device Owner
     * uninstall is silent but asynchronous, and it can be refused — so the app is quarantined
     * (suspended, hence unusable immediately) and retried until it is really gone.
     */
    private suspend fun uninstallApp(pkg: String): Pair<Boolean, String> {
        if (pkg.isBlank()) return false to "no_package"
        return if (removeApp(pkg)) true to RemoteAction.DETAIL_REMOVING
        else true to RemoteAction.DETAIL_NOT_INSTALLED
    }

    /** Lets a quarantined app stay: un-suspends it and closes its case. */
    private suspend fun allowQuarantined(pkg: String): Pair<Boolean, String> {
        if (pkg.isBlank()) return false to "no_package"
        return if (allowApp(pkg)) true to RemoteAction.DETAIL_ALLOWED else false to "not_quarantined"
    }

    /** Publishes the health report; the report itself travels as its own message kind. */
    private suspend fun diagnose(): Pair<Boolean, String> {
        publishDiagnostics()
        return true to "diag_sent"
    }

    /**
     * Sets the unlock PIN, or removes the lock when the arg is empty.
     *
     * Its short life is enforced in [run]: a replayed "set 1234" arriving next week would lock
     * somebody out of their own phone with a number nobody remembers telling them. The ack
     * distinguishes "the token was not armed" from "the platform said no", because those are
     * different things for the parent to do next.
     */
    private suspend fun setLock(command: RemoteCommand): Pair<Boolean, String> {
        val pin = command.arg
        if (pin.isNotEmpty() && !es.makensi.android.walcott.enforcement.LockScreen.isValidPin(pin)) {
            return false to RemoteAction.DETAIL_LOCK_REFUSED
        }
        return when (setLockPin(pin)) {
            es.makensi.android.walcott.enforcement.LockScreen.Result.DONE ->
                true to if (pin.isEmpty()) RemoteAction.DETAIL_LOCK_CLEARED else RemoteAction.DETAIL_LOCK_SET
            es.makensi.android.walcott.enforcement.LockScreen.Result.NOT_ARMED ->
                false to RemoteAction.DETAIL_LOCK_NOT_ARMED
            es.makensi.android.walcott.enforcement.LockScreen.Result.REFUSED ->
                false to RemoteAction.DETAIL_LOCK_REFUSED
        }
    }

    /**
     * Accepts (or refuses) the parent's release. The teardown itself is deliberately NOT run here:
     * it wipes this device's sync state and closes the channel, so the acknowledgement has to be
     * published first or the parent would never learn that the phone it freed was actually freed.
     * [SyncManager.applyCommands] runs it immediately after publishing this ack.
     *
     * Its life is enforced in [run], and for a sharper version of the lock-screen reason: freeing
     * a phone a week after the family thought better of it cannot be undone without
     * factory-resetting it.
     */
    private fun release(command: RemoteCommand): Pair<Boolean, String> {
        DebugLog.w(TAG, "the parent asked this device to be released")
        return true to RemoteAction.DETAIL_RELEASING
    }

    /**
     * Accepts the parent's move to another relay. Like the release, the switch itself is NOT done
     * here: this acknowledgement has to go out on the relay the parent is still listening to, and
     * only then can this device change where it is listening (see [SyncManager.applyCommands]).
     *
     * Validated rather than trusted: the address arrives inside a signed envelope, so it is the
     * parent's, but a typo would point this phone at nothing and it would have no way back.
     */
    private suspend fun setRelay(server: String): Pair<Boolean, String> {
        val normalized = es.makensi.android.walcott.sync.RelayServer.normalize(server, cleartextAllowed = es.makensi.android.walcott.BuildConfig.DEBUG)
        if (normalized == null) {
            DebugLog.w(TAG, "refusing to move to an address that is not a relay: $server")
            return false to RemoteAction.DETAIL_RELAY_REFUSED
        }
        // Looked at before leaving, because leaving is for good: this phone only ever hears the
        // parent on the relay it is on, so a move to an address it cannot reach — a typo, a home
        // server that only answers on the parent's own Wi-Fi, one that is down — left it hearing
        // nobody, the emergency release included. Staying put costs nothing: the parent keeps
        // listening on the old relay while any phone has not moved, and is told this one could not.
        if (!probeRelay(normalized)) {
            DebugLog.w(TAG, "could not find the family on $normalized; staying where it is")
            return false to RemoteAction.DETAIL_RELAY_UNREACHABLE
        }
        return true to RemoteAction.DETAIL_RELAY_MOVED
    }

    /**
     * Starts (or stops) close tracking for the number of minutes in the arg.
     *
     * A start has a short life, enforced in [run]: this mode is *about* right now, and an hour of
     * minute-by-minute GPS beginning tomorrow morning is not a late version of what the parent
     * meant — it is a phone flattening its battery for an audience that stopped watching
     * yesterday. A stop is obeyed however old it is.
     */
    private suspend fun liveTracking(command: RemoteCommand): Pair<Boolean, String> {
        val minutes = command.arg.toIntOrNull() ?: return false to "bad_duration"
        setLiveTracking(minutes)
        return true to if (minutes > 0) LiveTracking.DETAIL_STARTED else LiveTracking.DETAIL_STOPPED
    }

    /**
     * Rings the phone. Its short life is enforced in [run]: a ring that lands tomorrow is a phone
     * going off in a classroom, not a late version of what was wanted.
     */
    private suspend fun ringNow(command: RemoteCommand): Pair<Boolean, String> {
        val seconds = RemoteAction.ringSeconds(command.arg) ?: return false to "bad_duration"
        return if (ringNow(seconds)) true to RemoteAction.DETAIL_RINGING else false to RemoteAction.DETAIL_RING_REFUSED
    }

    /**
     * Stops the ring, and says so whether or not one was running.
     *
     * Idempotent on purpose: the commonest way this arrives is a parent tapping "stop" on a
     * phone that has already stopped by itself, and answering that with a failure would put a
     * red mark on the one screen that is telling the truth.
     */
    private suspend fun ringStop(command: RemoteCommand): Pair<Boolean, String> {
        ringStop()
        return true to RemoteAction.DETAIL_RING_STOPPED
    }

    /** Lost mode on or off; lives as long as the parent's queue does (see [RemoteAction.LOST_MODE]). */
    private suspend fun lostMode(command: RemoteCommand): Pair<Boolean, String> = when (command.arg) {
        RemoteAction.LOST_ON -> {
            setLostMode(true, command.label)
            true to RemoteAction.DETAIL_LOST_ON
        }
        RemoteAction.LOST_OFF -> {
            setLostMode(false, "")
            true to RemoteAction.DETAIL_LOST_OFF
        }
        else -> false to "bad_arg"
    }

    private fun lockNow(): Pair<Boolean, String> {
        es.makensi.android.walcott.enforcement.LockScreen.lockNow(context)
        return true to "locked"
    }

    /** Publishes the notification log for the app and page the parent asked about ([NotificationQuery]). */
    private suspend fun notificationLog(arg: String): Pair<Boolean, String> {
        val sent = publishNotifications(arg)
        return true to "sent_$sent"
    }

    /**
     * Nudges the child through the permissions only they can grant. Reports which ones were
     * actually missing so the parent sees "nothing to fix" rather than a silent success.
     */
    private suspend fun requestPermissions(): Pair<Boolean, String> {
        // The same list the child's own home screen and its periodic self-check use, so a parent
        // tapping "Ask to fix" can't be told about a different set of problems than the ones the
        // child is looking at. It used to check three of them, with its own idea of each.
        val missing = es.makensi.android.walcott.setup.DeviceSetup.reportable(
            es.makensi.android.walcott.setup.DeviceSetup.unmet(es.makensi.android.walcott.setup.DeviceSetupProbe.read(context)),
        )
        if (missing.isEmpty()) return true to "nothing_missing"
        missing.forEach { ChildFixNotifications.notify(context, it) }
        return true to missing.joinToString(",") { it.key }
    }

    companion object {
        private const val TAG = "WalcottSync"

        /** What a forced update's [outcome] tells the parent, as (ok, detail). */
        fun updateDetail(outcome: UpdateCheckOutcome): Pair<Boolean, String> = when (outcome) {
            UpdateCheckOutcome.UP_TO_DATE -> true to "up_to_date"
            UpdateCheckOutcome.INSTALL_STARTED -> true to "installing"
            // Never the answer to a forced update, which does not wait; it is on its way regardless.
            UpdateCheckOutcome.WAITING_FOR_SCREEN -> true to "installing"
            UpdateCheckOutcome.TRANSIENT_FAILURE -> false to "download_failed"
            UpdateCheckOutcome.UNREACHABLE -> false to es.makensi.android.walcott.update.UpdateErrors.UNREACHABLE
            // A forced update overrides the wait, so this is for completeness.
            UpdateCheckOutcome.BACKING_OFF -> false to es.makensi.android.walcott.update.UpdateErrors.BACKING_OFF
            UpdateCheckOutcome.INSTALL_FAILURE -> false to "install_failed"
            UpdateCheckOutcome.NO_SPACE -> false to "no_space"
            UpdateCheckOutcome.WAITING_FOR_PARENT -> true to "waiting_parent"
            UpdateCheckOutcome.WAITING_FOR_WIFI -> true to "waiting_wifi"
            // Another check was already running, so this one stood aside rather than fighting
            // it for the same session. Reported as itself: acking "up_to_date" for a device
            // that is nothing of the sort is exactly what makes a stuck child undiagnosable.
            UpdateCheckOutcome.BUSY -> false to "busy"
        }
    }
}
