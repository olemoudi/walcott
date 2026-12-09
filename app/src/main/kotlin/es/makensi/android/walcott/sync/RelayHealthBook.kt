package es.makensi.android.walcott.sync

import android.content.Context
import es.makensi.android.walcott.debug.DebugLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * What this phone knows about each relay it talks to (see [RelayHealth]), kept across restarts.
 *
 * Fed by everything that talks to a relay — the socket opening, the catch-up and background polls,
 * every publish — and read by the failover ([RelayFailover]), by the parent's outage notice and by
 * the child's "no connection" card. It used to be [PublishHealth] alone: in memory, publishes
 * only, and unable to tell a relay that refuses the family from one that is gone, or from a phone
 * in airplane mode.
 *
 * Per relay rather than per family: whether a relay answers does not depend on the topic asked.
 */
object RelayHealthBook {

    private const val TAG = "WalcottSync"
    private const val FILE_NAME = "relay-health.json"

    /**
     * How stale a proof of life may be before a fresh one is written down. Proofs arrive with every
     * keepalive; the decisions they feed are measured in hours.
     */
    private const val PROOF_WRITE_EVERY_MS = 5 * 60 * 1000L

    @Serializable
    data class Book(
        val relays: Map<String, RelayHealth> = emptyMap(),
        /** The last moment this phone was seen with no working network: silence before it does not count. */
        val lastOfflineMs: Long = 0,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    @Volatile private var file: File? = null
    @Volatile private var networkValidated: () -> Boolean = { true }
    private val mutable = MutableStateFlow(Book())
    val book: StateFlow<Book> = mutable.asStateFlow()

    /** Call once from [android.app.Application.onCreate]. */
    fun init(context: Context) {
        val f = File(context.filesDir, FILE_NAME)
        file = f
        mutable.value = runCatching { json.decodeFromString(Book.serializer(), es.makensi.android.walcott.data.AtomicText.read(f) ?: return@runCatching Book()) }.getOrDefault(Book())
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        networkValidated = {
            runCatching {
                // Any network that has reached the internet, not just the default: on a child with
                // the web filter, the default network is Walcott's own tunnel.
                @Suppress("DEPRECATION")
                connectivity?.allNetworks.orEmpty().any { network ->
                    connectivity?.getNetworkCapabilities(network)?.let { caps ->
                        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                            !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                    } == true
                }
            }.getOrDefault(true)
        }
    }

    fun health(relay: String): RelayHealth = mutable.value.relays[key(relay)] ?: RelayHealth()

    fun lastOfflineMs(): Long = mutable.value.lastOfflineMs

    /** Whether this phone has a network that has reached the internet right now. */
    fun hasNetwork(): Boolean = networkValidated()

    /** [relay] gave a valid ntfy answer. */
    fun recordProof(relay: String, nowMs: Long = System.currentTimeMillis()) {
        val before = health(relay)
        if (before.failure == RelayFailure.NONE && before.lastProofMs > 0 && nowMs - before.lastProofMs in 0 until PROOF_WRITE_EVERY_MS) return
        if (before.failure != RelayFailure.NONE) DebugLog.i(TAG, "$relay answers again (was ${before.failure})")
        update { it.copy(relays = it.relays + (key(relay) to health(relay).proven(nowMs))) }
    }

    /**
     * [relay] took a publish and answered with its clock: proof of life, and the end of any
     * refusal of the family (see [RelayHealth.refusingPublishes]). Always written when it ends one.
     */
    fun recordPublished(relay: String, nowMs: Long = System.currentTimeMillis()) {
        val before = health(relay)
        if (!before.refusingPublishes && before.failure == RelayFailure.NONE &&
            nowMs - before.lastPublishedMs in 0 until PROOF_WRITE_EVERY_MS
        ) {
            return
        }
        if (before.refusingPublishes) DebugLog.i(TAG, "$relay takes publishes again")
        update { it.copy(relays = it.relays + (key(relay) to health(relay).published(nowMs))) }
    }

    /** [relay] answered with [code] (not a success). Bodies are read for the daily-quota code only. */
    fun recordHttpFailure(relay: String, code: Int, body: String = "", nowMs: Long = System.currentTimeMillis()) {
        val kind = RelayOutcome.ofHttp(code, body) ?: return
        recordFailure(relay, kind, nowMs)
    }

    /** A request to [relay] got no answer at all: a relay failure only if this phone had a network. */
    fun recordUnanswered(relay: String, nowMs: Long = System.currentTimeMillis()) {
        recordFailure(relay, RelayOutcome.ofException(networkValidated()), nowMs)
    }

    /** Forgets that [relay] refused this family's credentials: there are new ones to try. */
    fun forgetRefusal(relay: String) {
        val before = health(relay)
        if (before.failure != RelayFailure.AUTH) return
        update {
            it.copy(relays = it.relays + (key(relay) to before.copy(failure = RelayFailure.NONE, failuresInRow = 0, authRefusalsInRow = 0, lastRefusedMs = 0, refusingSinceMs = 0, refusalsSincePublish = 0)))
        }
    }

    /** This phone has no working network right now (see [Book.lastOfflineMs]). */
    fun noteOffline(nowMs: Long = System.currentTimeMillis()) {
        if (nowMs - mutable.value.lastOfflineMs < PROOF_WRITE_EVERY_MS) return
        update { it.copy(lastOfflineMs = nowMs) }
    }

    /** Checks the network and notes it if there is none; true when there is one. */
    fun checkNetwork(nowMs: Long = System.currentTimeMillis()): Boolean =
        networkValidated().also { if (!it) noteOffline(nowMs) }

    private fun recordFailure(relay: String, kind: RelayFailure, nowMs: Long) {
        if (kind == RelayFailure.NO_NETWORK) {
            noteOffline(nowMs)
            return
        }
        val before = health(relay)
        if (before.failure != kind) DebugLog.w(TAG, "$relay failing: $kind")
        update { it.copy(relays = it.relays + (key(relay) to health(relay).failed(kind, nowMs))) }
    }

    private fun key(relay: String): String = relay.trimEnd('/')

    @Synchronized
    private fun update(transform: (Book) -> Book) {
        val next = transform(mutable.value)
        mutable.value = next
        runCatching { file?.let { es.makensi.android.walcott.data.AtomicText.write(it, json.encodeToString(Book.serializer(), next)) } }
            .onFailure { DebugLog.w(TAG, "could not write relay health: ${it.javaClass.simpleName}") }
    }
}
