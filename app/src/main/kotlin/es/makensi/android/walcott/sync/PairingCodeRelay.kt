package es.makensi.android.walcott.sync

import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Carries a [PairingCode] envelope over the relays: the parent leaves it, the phone that typed the
 * code picks it up.
 *
 * A phone that belongs to no family knows no relay but the ones built into the app, so that is
 * where the envelope goes — the hosted relay and every public mirror — whatever relay the family
 * itself uses. Several copies are what let a code work on the day ntfy.sh is down or blocked on
 * the child's network.
 */
object PairingCodeRelay {

    private const val TAG = "PairingCode"
    private const val CALL_TIMEOUT_SEC = 15L
    private const val RETRY_DELAY_MS = 2_000L

    private val client by lazy { Http.client.newBuilder().callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS).build() }

    /** The relays a phone outside any family can look on, in the order it looks. */
    fun relays(): List<String> = listOf(RelayServer.DEFAULT) + RelayServer.PUBLIC_MIRRORS.map { it.url }

    /** What looking for a code came to. */
    sealed interface Lookup {
        data class Found(val payload: PairingPayload) : Lookup

        /** Some relay answered, and none holds a fresh envelope this code opens. */
        data object NotFound : Lookup

        /** No relay answered at all: the network, not the code. */
        data object Unreachable : Lookup
    }

    /** Leaves [payload] under [code] on every relay in [relays]; answers how many took it. */
    suspend fun publish(payload: PairingPayload, code: String, relays: List<String> = relays()): Int =
        withContext(Dispatchers.IO) {
            val rendezvous = PairingCode.rendezvous(code)
            val sealed = PairingCode.sealWith(payload, rendezvous.key)
            coroutineScope {
                // One retry each: a relay that drops one POST is usually there a moment later, and
                // the phone typing the code can only find what actually landed.
                relays.map { relay ->
                    async {
                        post(relay, rendezvous.topic, sealed) || run {
                            delay(RETRY_DELAY_MS)
                            post(relay, rendezvous.topic, sealed)
                        }
                    }
                }.awaitAll()
            }.count { it }
        }

    /** Looks for [code]'s envelope on [relays]; the first relay in the list that has it wins. */
    suspend fun lookup(code: String, relays: List<String> = relays()): Lookup = withContext(Dispatchers.IO) {
        val rendezvous = PairingCode.rendezvous(code)
        val answers = coroutineScope { relays.map { relay -> async { poll(relay, rendezvous) } }.awaitAll() }
        answers.firstNotNullOfOrNull { it as? Lookup.Found }
            ?: if (answers.any { it == Lookup.NotFound }) Lookup.NotFound else Lookup.Unreachable
    }

    private fun post(relay: String, topic: String, sealed: String): Boolean {
        val request = Request.Builder().url("${relay.trimEnd('/')}/$topic").post(sealed.toByteArray().toRequestBody()).build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                // A 200 from a captive portal is not a relay taking the message: ntfy answers with its stamp.
                response.isSuccessful && RelayBacklog.stampedTime(response.body?.string().orEmpty()) != null
            }
        }.onFailure { DebugLog.w(TAG, "could not leave the code on $relay: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
            .also { if (!it) DebugLog.w(TAG, "$relay did not take the code") }
    }

    private fun poll(relay: String, rendezvous: PairingCode.Rendezvous): Lookup {
        val request = Request.Builder().url(RelayBacklog.pollUrl(relay, rendezvous.topic, "all")).build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                val body = if (response.isSuccessful) response.peekBody(RelayBacklog.MAX_BYTES).string() else null
                if (body == null || !RelayBacklog.isPollAnswer(body)) return@use Lookup.Unreachable
                // The relay's own clock, from the answer's Date header: this phone's may be years
                // off straight after a factory reset.
                val relayNowSec = (response.headers.getDate("Date")?.time ?: System.currentTimeMillis()) / 1000
                val posted = RelayBacklog.parse(body)
                    .mapNotNull { RelayBacklog.resolved(it, relay, client) }
                    .map { PairingCode.Posted(it.body, it.timeSec) }
                PairingCode.find(posted, rendezvous, relayNowSec)?.let { Lookup.Found(it) } ?: Lookup.NotFound
            }
        }.onFailure { DebugLog.w(TAG, "could not read $relay: ${it.javaClass.simpleName}") }
            .getOrDefault(Lookup.Unreachable)
    }
}
