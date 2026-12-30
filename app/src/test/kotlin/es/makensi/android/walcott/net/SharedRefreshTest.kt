package es.makensi.android.walcott.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SharedRefreshTest {

    private var clock = 0L
    private var refreshes = 0
    private val shared = SharedRefresh<Boolean>(ttlMs = 1_000) { clock }

    private suspend fun ask(key: Boolean = false) = shared.ensureFresh(key) { refreshes++ }

    @Test
    fun `whoever asks during a refresh waits for it instead of reading the old answer`() = runBlocking {
        var answer = "old"
        val computed = CompletableDeferred<Unit>()
        val refresh: suspend () -> Unit = { refreshes++; computed.await(); answer = "new" }
        // Undispatched: all three are past the freshness check before the refresh can finish.
        val askers = List(3) {
            async(start = CoroutineStart.UNDISPATCHED) { shared.ensureFresh(false, refresh); answer }
        }
        computed.complete(Unit)

        assertEquals(listOf("new", "new", "new"), askers.awaitAll())
        assertEquals(1, refreshes, "one refresh serves everyone who waited for it")
    }

    @Test
    fun `an answer is kept for its time and no longer`() = runBlocking {
        ask()
        clock = 1_000
        ask()
        assertEquals(1, refreshes)
        clock = 1_001
        ask()
        assertEquals(2, refreshes)
    }

    @Test
    fun `a change of key does not wait for the time to run out`() = runBlocking {
        ask(key = false)
        ask(key = true)
        assertEquals(2, refreshes)
    }

    @Test
    fun `a refresh slower than the time it is kept for is not repeated by those who waited`() = runBlocking {
        val computed = CompletableDeferred<Unit>()
        val askers = List(3) {
            async(start = CoroutineStart.UNDISPATCHED) {
                shared.ensureFresh(false) { refreshes++; computed.await(); clock += 5_000 }
            }
        }
        computed.complete(Unit)
        askers.awaitAll()
        assertEquals(1, refreshes)
    }

    @Test
    fun `a refresh cut short leaves the next one to be done`() = runBlocking {
        val abandoned = launch(start = CoroutineStart.UNDISPATCHED) {
            shared.ensureFresh(false) { CompletableDeferred<Unit>().await() }
        }
        abandoned.cancel()
        abandoned.join()
        ask()
        assertEquals(1, refreshes)
    }
}
