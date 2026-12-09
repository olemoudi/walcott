package es.makensi.android.walcott.sim

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The family's relay, running on this machine.
 *
 * Walcott's phones talk through ntfy: publishing is a POST of the body to `<server>/<topic>`,
 * subscribing is a WebSocket to `<server>/<topic>/ws` that streams JSON events, and a `since=`
 * cursor replays what was published while a socket was down. That is the whole contract, and
 * it is small enough to stand up locally — which is worth doing for three reasons:
 *
 *  - **Determinism.** The public relay rate-limits, reorders under load and occasionally drops.
 *    A test that fails for those reasons teaches nothing, and one that passes despite them
 *    proves less than it looks like it does.
 *  - **Observability.** Every envelope the child publishes is kept here, in order, so a
 *    scenario can assert on what actually went over the wire rather than on what a screen says
 *    afterwards.
 *  - **Ability to be cruel.** Dropping messages, holding them back, replaying an old one — the
 *    failure modes the sync layer is *designed* for — can only be exercised by a relay that
 *    takes instructions. See [dropNext] and [replay].
 *
 * The emulator reaches this through its host loopback alias, so [emulatorUrl] — not
 * [localUrl] — is what belongs in a pairing payload. Debug builds already permit cleartext to
 * exactly that address (see app/src/debug/res/xml/network_security_config.xml).
 */
class MockRelay(
    /**
     * The relay's clock, in unix seconds. Injectable because ntfy's cursor has one-second
     * resolution, so any test about `since=` is really a test about which second a message
     * landed in — and asking the wall clock that means sleeping past a boundary and hoping.
     * A test that needs two distinct seconds should be able to say so.
     */
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
) {

    /**
     * One published message, as the relay would hand it back. [id] is what a `since=` can name to
     * mean "everything after this one", which is how the app picks the socket up exactly where its
     * catch-up poll left off.
     */
    data class Message(
        val body: String,
        val timeSec: Long,
        val id: String = "",
        /**
         * The real body when it was too long to be a message, as ntfy keeps it: [body] is then
         * the placeholder sentence and this is served at `/file/<id>.txt` (see [MESSAGE_LIMIT]).
         */
        val attachment: String? = null,
    )

    private val nextMessageId = java.util.concurrent.atomic.AtomicLong()

    private class Topic {
        val messages = CopyOnWriteArrayList<Message>()
        val sockets = CopyOnWriteArrayList<WebSocket>()

        /** The parent sim's own subscription, which [pauseSubscribers] leaves alone (see [PARENT_MARK]). */
        val parentSockets = CopyOnWriteArrayList<WebSocket>()

        /**
         * Held while a subscriber is being taken on, and while a message is going out.
         *
         * Concurrent collections make each individual operation safe and say nothing about the
         * pair that matters: replaying a backlog and joining the broadcast list have to happen
         * with no gap between them, or a message published in that gap reaches neither — it is
         * too late for the replay and too early for the broadcast. Real ntfy does not have this
         * problem because it is one server holding one list; the double has to be told.
         */
        val gate = Any()
    }

    private val server = MockWebServer()
    private val topics = ConcurrentHashMap<String, Topic>()

    /**
     * Whether the relay is refusing to take anything at all right now.
     *
     * A different failure from [dropNext], and the one the emergency release turns on: there the
     * sender is TOLD, and the whole countdown hangs on being told (see PanicProtocol). Answering
     * 503 rather than cutting the socket on purpose — pulling `adb reverse` out from under the
     * device does not work, because OkHttp keeps the pooled connection and the already-open
     * route carries on serving publishes as if nothing had happened.
     */
    @Volatile private var refusing = false

    /** Makes every publish fail with a 503 until [acceptPublishes]. */
    fun refusePublishes() {
        refusing = true
    }

    /** Takes messages again, however it had stopped. */
    fun acceptPublishes() {
        refusing = false
        captivePortal = false
    }

    /**
     * Whether publishes are being answered the way something that is NOT this relay would.
     *
     * The third kind of failure, and the one nothing here could express before: a captive portal
     * at a hotel or an airport, a carrier's block page, a corporate proxy. Every one of them
     * answers a POST with a cheerful 200 and a page of HTML, and swallows the message. A sender
     * that reads "200" as "delivered" has been told a lie by something that is not its relay —
     * which for the emergency release means banking a notice the family never received.
     */
    @Volatile private var captivePortal = false

    /** Answers every publish 200 with a body that is not this relay's, and stores nothing. */
    fun answerLikeCaptivePortal() {
        captivePortal = true
    }

    /**
     * How many of the next publishes to accept-and-discard, per topic. The relay still answers
     * 200, because the interesting case is the one the sender cannot see: a message that was
     * taken and never arrived, which is exactly what the periodic re-emit exists to heal.
     */
    private val dropCounts = ConcurrentHashMap<String, Int>()

    @Volatile private var started = false

    /** How often a port that is not free yet is re-probed (see [start]). */
    private val PORT_RETRY_MS = 500L

    /**
     * How long [stop] waits for subscribers to answer the close frame.
     *
     * A live subscriber answers in milliseconds; the budget is only there for one that has
     * already gone away without saying so, which cannot be told apart from a slow one.
     */
    private val CLOSE_HANDSHAKE_MS = 1_000L

    /** Blocks until [port] can be bound, or throws what the last attempt threw. */
    private fun awaitFreePort(port: Int, waitMs: Long) {
        val deadline = System.currentTimeMillis() + waitMs
        while (true) {
            val failure = runCatching { java.net.ServerSocket(port).close() }.exceptionOrNull() ?: return
            if (System.currentTimeMillis() >= deadline) throw failure
            Thread.sleep(PORT_RETRY_MS)
        }
    }

    /**
     * Starts listening, optionally on a CHOSEN [port].
     *
     * The port matters for one thing and it is worth the parameter: a relay that goes away and
     * comes back has to come back at the same address, or what is being tested is a family being
     * told where to go rather than a phone reconnecting on its own (see OutageScenarioTest).
     */
    fun start(port: Int = 0, waitForPortMs: Long = 0): MockRelay {
        if (started) return this
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = route(request)
        }
        if (port <= 0) {
            server.start()
        } else {
            // A port a server has just released is not free the instant it says so: the kernel
            // holds it for a moment and the bind comes back "address already in use". The wait
            // has to happen BEFORE the server is started, not around it — MockWebServer refuses a
            // second start() even when the first one failed to bind, so a retry loop turns one
            // clear error into a confusing one.
            awaitFreePort(port, waitForPortMs)
            server.start(port)
        }
        started = true
        return this
    }

    /**
     * Stops listening, after telling every subscriber that it is going.
     *
     * Answers how many of them never acknowledged that, which is a number worth having rather
     * than assuming: closing a WebSocket only ENQUEUES the frame, and shutting the server down
     * in the same breath closes the socket underneath it. A peer that is never told is left
     * holding a connection that merely stopped — not what a relay going down looks like to it,
     * and something it only discovers a whole keepalive interval later (see OutageScenarioTest).
     */
    fun stop(waitMs: Long = CLOSE_HANDSHAKE_MS): Int {
        if (!started) return 0
        val subscribers = topics.values.sumOf { it.sockets.size }
        topics.values.forEach { topic -> topic.sockets.forEach { it.close(1000, "bye") } }
        val stranded = awaitSocketsClosed(waitMs)
        println("relay ${server.port}: stopping; $subscribers subscriber(s) told, $stranded never answered")
        // Throws "Gave up waiting for queue to shut down" when a subscriber's writer never went
        // idle — which is the same stranded socket [stranded] already reports, said less clearly
        // and at the cost of failing the caller mid-scenario.
        runCatching { server.shutdown() }

        started = false
        return stranded
    }

    /**
     * Blocks until every subscriber has answered its close frame, or [waitMs] runs out.
     * Answers how many never did — the server-side listener drops a socket from the topic when
     * the other end answers, so an empty list is the acknowledgement.
     */
    private fun awaitSocketsClosed(waitMs: Long): Int {
        val deadline = System.currentTimeMillis() + waitMs
        while (true) {
            val left = topics.values.sumOf { it.sockets.size }
            if (left == 0 || System.currentTimeMillis() >= deadline) return left
            Thread.sleep(20)
        }
    }

    /** Base URL as seen from this machine (the parent sim's side). */
    val localUrl: String get() = "http://127.0.0.1:${server.port}"

    /** Base URL as seen from inside the emulator, where the host is 10.0.2.2. */
    val emulatorUrl: String get() = "http://10.0.2.2:${server.port}"

    /** The port this is listening on, for `adb reverse`. */
    val port: Int get() = server.port

    /**
     * Base URL for a device that has this port reversed onto its own loopback.
     *
     * Preferred over [emulatorUrl] for scenarios: `adb reverse` carries the connection over the
     * adb transport rather than the emulator's network stack, and that stack is exactly what
     * disappears under a long run — the interface vanishes from the guest kernel and every
     * socket fails while adb goes on working perfectly.
     */
    val loopbackUrl: String get() = "http://127.0.0.1:${server.port}"

    /** Everything published to [topic] so far, oldest first. */
    fun published(topic: String): List<Message> = topics[topic]?.messages?.toList().orEmpty()

    /**
     * Waits until [topic] holds more than [moreThan] messages, and answers whether it did.
     *
     * Counting at the relay is the only way to ask "did that device put anything on the wire",
     * separately from whether it decoded to something a test recognises. A scenario that only
     * ever waited on decoded snapshots cannot tell a silent device from a malformed message.
     */
    fun awaitPublished(topic: String, moreThan: Int, timeoutMs: Long = 15_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (published(topic).size > moreThan) return true
            Thread.sleep(50)
        }
        return published(topic).size > moreThan
    }

    /**
     * Topics whose subscribers are being kept away: their sockets are closed and every attempt to
     * read the topic — the socket or the catch-up poll — is refused, while publishes are still
     * taken and kept. A phone that is off, or out of coverage, as seen from the relay: what is
     * published meanwhile waits for it, which is exactly the backlog [resumeSubscribers] hands it.
     */
    private val pausedTopics = ConcurrentHashMap.newKeySet<String>()

    /**
     * Cuts [topic]'s subscribers off and keeps them off until [resumeSubscribers] — the phones, not
     * the parent sim, which marks its own subscription (see [PARENT_MARK]): a scenario about a phone
     * that was away still needs the parent to hear it come back.
     */
    fun pauseSubscribers(topic: String) {
        pausedTopics += topic
        topics[topic]?.let { state ->
            synchronized(state.gate) {
                state.sockets.filterNot { it in state.parentSockets }.forEach { it.close(1000, "paused") }
            }
        }
    }

    /** Lets [topic]'s subscribers back in; they read what they missed on their next connection. */
    fun resumeSubscribers(topic: String) {
        pausedTopics -= topic
    }

    /** Swallows the next [count] publishes to [topic] (see [dropCounts]). */
    fun dropNext(topic: String, count: Int = 1) {
        dropCounts[topic] = (dropCounts[topic] ?: 0) + count
    }

    /**
     * Delivers an already-published message again, as a relay replaying its backlog would. The
     * anti-replay gates (policy version, applied-command ids, snapshot version) are all written
     * against this happening, and none of them had a way to be exercised against a real device.
     */
    fun replay(topic: String, index: Int) {
        val state = topics[topic] ?: return
        val message = state.messages.getOrNull(index) ?: return
        // Same gate as a first delivery: a replay landing half-way through a subscription would
        // reach a socket that is about to receive the backlog containing it, or none at all.
        synchronized(state.gate) { state.sockets.forEach { it.send(eventJson(message)) } }
    }

    /** Publishes [body] to [topic] as any client would. Used by the parent sim. */
    fun publish(topic: String, body: String) {
        val state = topics.computeIfAbsent(topic) { Topic() }
        // What ntfy does with a body over its message limit: keeps it as a file, answers 200, and
        // leaves a sentence where the body was. A relay double that delivered it inline would
        // hide the one failure that matters about large rules (see the app's RelayBacklog).
        val id = "m${nextMessageId.incrementAndGet()}"
        val message = if (body.length > MESSAGE_LIMIT) {
            Message(ATTACHMENT_PLACEHOLDER, nowSec(), id, attachment = body)
        } else {
            Message(body, nowSec(), id)
        }
        val toDrop = dropCounts[topic] ?: 0
        if (toDrop > 0) {
            dropCounts[topic] = toDrop - 1
            return
        }
        synchronized(state.gate) {
            state.messages += message
            state.sockets.forEach { it.send(eventJson(message)) }
        }
    }

    private fun route(request: RecordedRequest): MockResponse {
        // "/<topic>", "/<topic>/ws", "/<topic>/json" — with the query still attached.
        val path = (request.path ?: "/").substringBefore('?').trim('/')
        val query = (request.path ?: "").substringAfter('?', "")
        val segments = path.split('/').filter { it.isNotBlank() }
        if (segments.firstOrNull() == "file" && request.method == "GET") {
            val wanted = segments.getOrNull(1)?.substringBefore('.') ?: return MockResponse().setResponseCode(404)
            val kept = topics.values.flatMap { it.messages }.firstOrNull { it.id == wanted }?.attachment
                ?: return MockResponse().setResponseCode(404)
            return MockResponse().setResponseCode(200).setBody(kept)
        }
        val topic = segments.firstOrNull() ?: return MockResponse().setResponseCode(404)
        val endpoint = segments.getOrNull(1)

        return when {
            endpoint == null && request.method == "POST" -> {
                if (refusing) {
                    MockResponse().setResponseCode(503).setBody("relay refusing publishes")
                } else if (captivePortal) {
                    // Taken nowhere, and answered the way a portal answers everything.
                    MockResponse().setResponseCode(200)
                        .setBody("<html><body>Sign in to continue</body></html>")
                } else {
                    publish(topic, request.body.readUtf8())
                    MockResponse().setResponseCode(200).setBody("""{"id":"sim","time":${nowSec()}}""")
                }
            }
            (endpoint == "ws" || endpoint == "json") && topic in pausedTopics && PARENT_MARK !in query ->
                MockResponse().setResponseCode(503).setBody("subscribers paused")
            endpoint == "ws" -> webSocketFor(topic, query)
            // Every app catch-up reads its backlog here in one go before opening the socket, and
            // the parent polls it when its socket has been down.
            endpoint == "json" -> {
                val state = topics.computeIfAbsent(topic) { Topic() }
                val body = backlog(state, query).joinToString("\n") { eventJson(it) }
                MockResponse().setResponseCode(200).setBody(body)
            }
            else -> MockResponse().setResponseCode(404)
        }
    }

    /**
     * Upgrades to a WebSocket and, before anything new arrives, replays what [since] asks for.
     * The replay happens inside onOpen so it cannot race a message published a moment later:
     * the socket is not in the broadcast list until its backlog has gone out.
     */
    private fun webSocketFor(topicName: String, query: String): MockResponse {
        val state = topics.computeIfAbsent(topicName) { Topic() }
        return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                synchronized(state.gate) {
                    backlog(state, query).forEach { webSocket.send(eventJson(it)) }
                    state.sockets += webSocket
                    if (PARENT_MARK in query) state.parentSockets += webSocket
                }
                // Sent LAST, and that is what makes it usable as a signal: a subscriber that has
                // seen this frame is in the broadcast list, so a test (or the sim) can publish
                // straight after it without racing its own subscription. The client's own onOpen
                // fires on the handshake, which is strictly earlier and proves nothing.
                webSocket.send("""{"event":"open","topic":"$topicName"}""")
                println("relay ${server.port}: subscriber joined $topicName (${state.sockets.size} now)")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                state.sockets -= webSocket
                state.parentSockets -= webSocket
                println("relay ${server.port}: subscriber left $topicName (${state.sockets.size} now)")
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                state.sockets -= webSocket
                state.parentSockets -= webSocket
                println("relay ${server.port}: subscriber lost on $topicName: ${t.javaClass.simpleName}")
            }
        })
    }

    /**
     * What a `since=` asks for, the three ways ntfy accepts it: `all`, a unix-seconds cursor
     * (inclusive of that second), or a message id (everything after it). No `since=` at all asks
     * for nothing. An id the relay no longer holds answers everything it has, which is the safe
     * reading for a client that only wanted to miss nothing.
     */
    private fun backlog(state: Topic, query: String): List<Message> {
        val raw = query.split('&').firstOrNull { it.startsWith("since=") }?.removePrefix("since=")
            ?: return emptyList()
        val messages = state.messages.toList()
        if (raw == "all") return messages
        raw.toLongOrNull()?.let { since -> return if (since > 0) messages.filter { it.timeSec >= since } else emptyList() }
        val index = messages.indexOfFirst { it.id == raw }
        return if (index < 0) messages else messages.drop(index + 1)
    }


    /** The event shape NtfyTransport parses: kind, server-side time, and the body. */
    private fun eventJson(message: Message): String {
        val escaped = message.body
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
        val attachment = message.attachment?.let {
            ""","attachment":{"name":"attachment.txt","size":${it.length},"url":"http://127.0.0.1:${server.port}/file/${message.id}.txt"}"""
        }.orEmpty()
        return """{"id":"${message.id}","event":"message","time":${message.timeSec},"message":"$escaped"$attachment}"""
    }

    companion object {
        /** The query mark the parent sim's subscription carries, so a pause can tell it from a phone's. */
        const val PARENT_MARK = "sim=parent"

        /** ntfy's message limit: a longer body is kept as a file. */
        const val MESSAGE_LIMIT = 4_096

        /** What ntfy leaves where such a body was (measured on ntfy.sh). */
        const val ATTACHMENT_PLACEHOLDER = "You received a file: attachment.txt"
    }
}
