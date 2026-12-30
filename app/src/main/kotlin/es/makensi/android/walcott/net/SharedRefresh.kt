package es.makensi.android.walcott.net

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps an answer that many callers ask for at once from being worked out more than once per
 * [ttlMs], and never lets a caller leave with the old one while the new one is being worked out.
 *
 * The second half is the reason this is a class and not a timestamp. Marking the answer as fresh
 * BEFORE computing it does stop the work being repeated, but every caller that arrives during the
 * computation then reads the answer it was meant to replace.
 *
 * [key] is whatever else the answer depends on: a change in it makes the answer old at any age.
 */
internal class SharedRefresh<K : Any>(private val ttlMs: Long, private val now: () -> Long) {

    private class Stamp<K>(val key: K, val at: Long)

    @Volatile private var stamp: Stamp<K>? = null
    private val refreshing = Mutex()

    /** Returns once the answer for [key] is current, running [refresh] only if nobody else has. */
    suspend fun ensureFresh(key: K, refresh: suspend () -> Unit) {
        if (isFresh(key)) return
        refreshing.withLock {
            if (isFresh(key)) return
            refresh()
            // Stamped when it ends: a refresh slower than the TTL would otherwise be old on
            // arrival, and everyone who waited for it would run it again, one after another.
            stamp = Stamp(key, now())
        }
    }

    private fun isFresh(key: K): Boolean = stamp?.let { it.key == key && now() - it.at <= ttlMs } ?: false
}
