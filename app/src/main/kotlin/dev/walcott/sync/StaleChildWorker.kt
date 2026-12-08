package dev.walcott.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import dev.walcott.FamilyScope
import dev.walcott.WalcottApplication
import dev.walcott.ui.format.humanize
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Parent-side watchdog: notifies when a child device hasn't checked in for a long time
 * (device off, offline, or protection tampered with). Local reads only — no network,
 * negligible battery. No-op on non-parent devices.
 *
 * Runs over EVERY family this device manages, not just the one on screen: a child going quiet
 * matters exactly as much in the family the parent isn't currently looking at.
 */
class StaleChildWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val app = context as? WalcottApplication ?: return Result.success()
        if (app.identityStore.current().effectiveMode != DeviceMode.PARENT) return Result.success()

        val multi = app.hub.isMultiNow()
        for (family in app.hub.allNow()) {
            runCatching { checkFamily(context, family, multi) }
                .onFailure { dev.walcott.debug.DebugLog.w(TAG, "stale check failed for ${family.id}", it) }
        }
        return Result.success()
    }

    private suspend fun checkFamily(context: Context, family: FamilyScope, multi: Boolean) {
        val syncStore = family.syncStore
        val state = syncStore.current()
        val settings = family.settingsStore.current()
        val now = System.currentTimeMillis()
        val registry = settings.children
        val label = settings.familyName.takeIf { multi && it.isNotBlank() }

        val events = mutableListOf<ParentEvent>()
        fun feedEvent(type: String, childId: String, name: String, detail: String = "", count: Int = 0) {
            events += ParentEvent(
                id = java.util.UUID.randomUUID().toString(),
                atMs = now, type = type, childId = childId, childName = name, detail = detail, count = count,
            )
        }

        // The relay itself down, and every phone gone quiet with it: one notice about the relay,
        // and none of the per-phone "may be unprotected" alerts, which would each be telling the
        // wrong story — the phones are still enforcing, it is the channel that is gone. They are
        // only held back, not marked as sent, so a phone still silent once the relay is back
        // alerts then.
        val outage = relayOutage(family, state, now)
        if ((outage?.name ?: "") != state.relayOutageNotified) {
            if (outage != null) {
                SyncNotifications.notifyRelayOutage(context, label, refused = outage == RelayOutage.Reason.REFUSED)
            } else {
                SyncNotifications.cancelRelayOutage(context)
            }
            syncStore.update { it.copy(relayOutageNotified = outage?.name ?: "") }
        }
        val toAlert = if (outage != null) emptyMap() else Staleness.devicesToAlert(state.lastSeen, state.staleNotifiedLastSeen, now)
        for ((deviceId, seenMs) in toAlert) {
            val snapshot = state.children.firstOrNull { it.deviceId == deviceId }
            val name = registry.firstOrNull { it.childId == snapshot?.childId && it.childId.isNotBlank() }?.name
                ?: snapshot?.displayName
                ?: deviceId
            val silence = Duration.ofMillis(now - seenMs)
            val owner = SyncNotifications.deviceOwner(context, name, snapshot, state.children)
            SyncNotifications.notifyStaleChild(
                context, SyncNotifications.who(owner, label), silence.humanize(), deviceId,
                snapshot?.childId.orEmpty(),
                lastWord = snapshot?.lastGasp?.let { LastGaspText.describe(context, it) },
            )
            feedEvent(ParentEvent.TYPE_STALE, snapshot?.childId.orEmpty(), owner, detail = silence.toMillis().toString())
        }

        // A registered child that never checked in at all (botched enrollment) used to be invisible.
        val reportedChildIds = state.children.map { it.childId }.toSet()
        val neverReported = Staleness.childrenNeverReported(
            registeredSince = registry.associate { it.childId to it.addedAtMs },
            reportedChildIds = reportedChildIds,
            alreadyNotified = state.staleNotifiedLastSeen,
            nowMs = now,
        )
        for (childId in neverReported) {
            val name = registry.firstOrNull { it.childId == childId }?.name ?: childId
            SyncNotifications.notifyNeverReported(context, SyncNotifications.who(name, label), childId)
            feedEvent(ParentEvent.TYPE_NEVER_REPORTED, childId, name)
        }

        // An install window still open on a child device after its first hour: nag hourly with
        // a one-tap re-block, until the parent acts or the child re-arms itself at the 8 h mark
        // (see InstallWindowReminder). Short windows expire before the first nag is due.
        val reminded = mutableMapOf<String, Long>()
        for (snapshot in state.children) {
            val due = InstallWindowReminder.shouldRemind(
                untilMs = snapshot.installExemptionUntilMs,
                firstSeenMs = state.installWindowSeen[snapshot.deviceId] ?: 0L,
                lastReminderMs = state.installWindowRemindedAt[snapshot.deviceId] ?: 0L,
                nowMs = now,
            )
            if (!due) continue
            val name = registry.firstOrNull { it.childId == snapshot.childId && it.childId.isNotBlank() }?.name
                ?: snapshot.displayName
            val remaining = Duration.ofMillis(snapshot.installExemptionUntilMs - now).humanize()
            SyncNotifications.notifyInstallWindowOpen(
                context, SyncNotifications.who(name, label), remaining, snapshot.deviceId, snapshot.childId,
                watching = dev.walcott.enforcement.AppUpdates.modeOf(settings.installMode) ==
                    dev.walcott.enforcement.AppUpdates.MODE_GUARDED,
            )
            feedEvent(ParentEvent.TYPE_INSTALL_WINDOW, snapshot.childId, name)
            reminded[snapshot.deviceId] = now
        }

        // A child's phone whose enrollment never got past the QR: paired, publishing, and
        // missing settings only the person holding it can grant. The parent is the one who has
        // to go and finish it, and nothing else on their phone would ever say so — the device
        // looks alive from every other angle. Repeated while it lasts (see SetupReminder),
        // because this is precisely the kind of half-done job that is meant to be dealt with
        // "later" and never is.
        val setupReminded = mutableMapOf<String, Long>()
        for (snapshot in state.children) {
            if (snapshot.setupUnmet.isEmpty()) continue
            val due = SetupReminder.shouldRemind(
                pendingSinceMs = state.setupPendingSince[snapshot.deviceId] ?: 0L,
                lastReminderMs = state.setupRemindedAt[snapshot.deviceId] ?: 0L,
                nowMs = now,
            )
            if (!due) continue
            val name = registry.firstOrNull { it.childId == snapshot.childId && it.childId.isNotBlank() }?.name
                ?: snapshot.displayName
            SyncNotifications.notifySetupPending(
                context, SyncNotifications.who(name, label), snapshot.setupUnmet.size,
                snapshot.deviceId, snapshot.childId,
            )
            feedEvent(ParentEvent.TYPE_SETUP_PENDING, snapshot.childId, name, count = snapshot.setupUnmet.size)
            setupReminded[snapshot.deviceId] = now
        }

        if (toAlert.isEmpty() && neverReported.isEmpty() && reminded.isEmpty() && setupReminded.isEmpty()) return
        syncStore.update {
            events.fold(
                it.copy(
                    staleNotifiedLastSeen = it.staleNotifiedLastSeen + toAlert +
                        neverReported.associateWith { Staleness.NEVER },
                    installWindowRemindedAt = it.installWindowRemindedAt + reminded,
                    setupRemindedAt = it.setupRemindedAt + setupReminded,
                ),
            ) { state, event -> state.plusEvent(event) }
        }
    }

    /**
     * Whether this family's primary relay is down as far as this phone can tell (see
     * [RelayOutage.parentVerdict]) AND no phone of the family has been heard for as long, on any
     * relay — a backup carrying the family is not an outage anybody needs to hear about.
     */
    private suspend fun relayOutage(family: FamilyScope, state: SyncState, nowMs: Long): RelayOutage.Reason? {
        val id = family.identityStore.current()
        if (!id.isPaired) return null
        RelayHealthBook.checkNetwork(nowMs)
        val verdict = RelayOutage.parentVerdict(
            RelayHealthBook.health(id.ntfyServer), RelayHealthBook.lastOfflineMs(), nowMs,
        ) ?: return null
        val current = SyncEngine.currentDevices(state.children, state.lastSeen)
        if (current.isEmpty()) return null
        val allQuiet = current.all { nowMs - (state.lastSeen[it.deviceId] ?: 0L) >= RelayFailover.SILENCE_MS }
        return verdict.takeIf { allQuiet }
    }

    companion object {
        private const val TAG = "WalcottSync"
        private const val PERIODIC = "walcott-stale-child"

        /** Idempotent hourly check. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<StaleChildWorker>(1, TimeUnit.HOURS).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
