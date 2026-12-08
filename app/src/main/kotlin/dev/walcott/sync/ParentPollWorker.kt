package dev.walcott.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.walcott.WalcottApplication
import dev.walcott.debug.DebugLog
import java.util.concurrent.TimeUnit

/**
 * Parent-side catch-up: the ntfy WebSocket only lives while the app process does, so with the
 * app closed the parent would miss children's requests, tamper alerts and check-ins. Polls each
 * family's topic with the persisted `since=` cursor and replays anything missed through the same
 * apply path as the socket — snapshot-diff notifications fire from there, and every apply is
 * idempotent, so socket/poll overlap is harmless. No-op on non-parent devices.
 *
 * Driven from two places on purpose: [ParentPollWorker] (survives reboots by itself, deferred by
 * Doze) and [ParentCheckAlarm] (needs re-arming after a reboot, but Doze honours it).
 */
object ParentPoll {

    private const val TAG = "WalcottSync"

    suspend fun pollAll(context: Context) {
        val app = context.applicationContext as? WalcottApplication ?: return
        if (app.identityStore.current().effectiveMode != DeviceMode.PARENT) return
        // One poll per family: each has its own topic, cursor and apply path.
        for (family in app.hub.allNow()) {
            runCatching { pollFamily(family) }
                .onFailure { DebugLog.w(TAG, "poll failed for ${family.id}", it) }
        }
    }

    private suspend fun pollFamily(family: dev.walcott.FamilyScope) {
        val id = family.identityStore.current()
        if (!id.isPaired) return
        // Polled whatever the network check says: some networks are never marked validated and
        // still reach the relay. The check only labels a failure as this phone's rather than the
        // relay's, and pauses the relay's silence count (see RelayFailover.Quiet).
        RelayHealthBook.checkNetwork()
        val client = dev.walcott.net.Http.client.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()

        val since = family.syncStore.current().ntfySinceSec
        val messages = poll(client, id.ntfyServer, id.topic, if (since > 0) since.toString() else "all", id.relayPlan.tokenFor(id.ntfyServer))
        for (message in messages) family.syncManager.applyIncoming(message.body, message.timeSec)
        if (messages.isNotEmpty()) DebugLog.i(TAG, "poll applied ${messages.size} message(s) to ${family.id}")

        // The family's backups, on the same cadence: a cheap GET each, and the only way a parent
        // hears a child that has switched to one (see RelayFailover). A backup never read before
        // is read from the same window a child's first connection reads.
        for (backup in id.relayPlan.backups(id.ntfyServer)) {
            val cursor = family.syncManager.relayCursor(backup.url)
            val from = if (cursor > 0) cursor else System.currentTimeMillis() / 1000 - NtfyTransport.MAX_BACKLOG_SEC
            val fromBackup = poll(client, backup.url, id.topic, from.toString(), backup.token)
            for (message in fromBackup) family.syncManager.applyIncoming(message.body, message.timeSec, relay = backup.url)
            if (fromBackup.isNotEmpty()) DebugLog.i(TAG, "poll applied ${fromBackup.size} message(s) from ${backup.url}")
        }
        family.syncManager.tickPrimaryQuiet()
    }

    /** One poll of [topic] on [server] from [since], with what it says about the relay written down. */
    private fun poll(client: okhttp3.OkHttpClient, server: String, topic: String, since: String, token: String): List<RelayMessage> =
        runCatching {
            client.newCall(RelayBacklog.request(RelayBacklog.pollUrl(server, topic, since), token)).execute().use { resp ->
                val body = resp.peekBody(RelayBacklog.MAX_BYTES).string()
                if (!resp.isSuccessful) {
                    DebugLog.w(TAG, "poll of $server rejected: HTTP ${resp.code}")
                    RelayHealthBook.recordHttpFailure(server, resp.code, body.take(2_048))
                    return@runCatching emptyList()
                }
                if (RelayBacklog.isPollAnswer(body)) RelayHealthBook.recordProof(server)
                RelayBacklog.parse(body).mapNotNull { RelayBacklog.resolved(it, server, client, token) }
            }
        }.onFailure {
            DebugLog.w(TAG, "poll of $server failed", it)
            RelayHealthBook.recordUnanswered(server)
        }.getOrDefault(emptyList())
}

/** The WorkManager half of [ParentPoll]: survives reboots on its own, but Doze defers it. */
class ParentPollWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        ParentPoll.pollAll(applicationContext)
        return Result.success() // best-effort: the next periodic run retries anyway
    }

    companion object {
        private const val PERIODIC = "walcott-parent-poll"

        /**
         * How often the worker polls. Two hours, and deliberately far slower than the alarm.
         *
         * These two were spaced apart on purpose — a worker on the same cadence as the alarm
         * spends a wakeup making a request the alarm just made — and 0.46 took the alarm from
         * thirty minutes to ten without moving this, putting them back in lockstep and costing
         * a parent's phone about ninety-six wakeups a day to learn nothing.
         *
         * The worker is not the thing that keeps latency down; the alarm is, because Doze
         * honours it. What this is for is the case the alarm cannot cover — a chain that never
         * got re-armed — and a backstop does not need to be frequent, it needs to exist.
         */
        private const val PERIOD_HOURS = 2L

        /** Idempotent backstop poll; only runs with a network connection. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<ParentPollWorker>(PERIOD_HOURS, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                // UPDATE, not KEEP: with KEEP a release that changes the period or the
                // constraints never reaches the installs that already have this scheduled, which
                // is every install. The cadence would be frozen at whatever first shipped.
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
