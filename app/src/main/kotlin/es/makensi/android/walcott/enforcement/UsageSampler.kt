package es.makensi.android.walcott.enforcement

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.SystemClock

/**
 * Determines what is on screen by reading recent UsageStats events, folded by [VisibleApps]: the
 * app in front, and every other app with a window showing (picture-in-picture, split screen, an
 * OEM's floating window). Keeps what it knows to cover intervals with no new events.
 */
class UsageSampler(context: Context) {

    /** What one sample saw: the app in front, and every package with something on screen. */
    data class Sample(val primary: String?, val visible: Set<String>) {
        companion object {
            val NOTHING = Sample(null, emptySet())
        }
    }

    private val usm = context.getSystemService(UsageStatsManager::class.java)

    /**
     * Where the first query starts. Far enough back that an app already open when this process
     * started is found by its own RESUMED event rather than by the next switch; the events are
     * complete, so folding hours of them still ends in what is on screen now.
     */
    private var lastQuery = System.currentTimeMillis() - FIRST_LOOKBACK_MS
    private val visible = VisibleApps()

    /**
     * When the event query last WORKED, on the monotonic clock. Not when an event last arrived:
     * events only fire on transitions, so a child reading one app for an hour produces none at
     * all — and treating that silence as staleness would stop the very budget that hour is
     * spending. What is not survivable is the query itself failing, which is why only that is
     * timed.
     */
    private var lastGoodQueryAt = SystemClock.elapsedRealtime()

    fun sample(): Sample {
        val usm = usm ?: return current()
        val now = System.currentTimeMillis()
        // 10s overlap so we don't miss events between queries; folding one twice changes nothing.
        val begin = minOf(lastQuery, now - 10_000)
        // Returns nothing (not throws) without usage access, but be defensive across OEMs.
        val events = runCatching { usm.queryEvents(begin, now) }.getOrNull()
            ?: return lastKnownWhileQueriesFail()
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            translate(event)?.let(visible::apply)
        }
        lastQuery = now
        lastGoodQueryAt = SystemClock.elapsedRealtime()
        return current()
    }

    private fun current() = Sample(visible.primary, visible.packages)

    /**
     * What to report while the query keeps failing: what was last known for a short grace period
     * — an OEM hiccup shouldn't interrupt a budget mid-count — and then nothing.
     *
     * "Nothing" is the honest answer, and it matters because the caller credits elapsed time to
     * whatever this returns whenever the same package comes back twice running. A sampler that
     * kept naming one app for ever would spend that app's whole daily budget while the child was
     * somewhere else entirely, or asleep.
     */
    private fun lastKnownWhileQueriesFail(): Sample {
        if (SystemClock.elapsedRealtime() - lastGoodQueryAt > STALE_AFTER_MS) visible.clear()
        return current()
    }

    private companion object {
        /** Grace period for a failing query before the last known app stops being reported. */
        const val STALE_AFTER_MS = 60_000L

        /** How far back the first query of a new process reads (see [lastQuery]). */
        const val FIRST_LOOKBACK_MS = 3 * 60 * 60 * 1000L

        /**
         * `UsageEvents.Event.ACTIVITY_DESTROYED`, hidden from the SDK. An activity torn down
         * without a stop first (a crash while in front) is off the screen too.
         */
        const val ACTIVITY_DESTROYED = 24

        /** The platform's event, in [VisibleApps]'s terms; null for one that says nothing about the screen. */
        fun translate(event: UsageEvents.Event): VisibleApps.Event? {
            val pkg = event.packageName ?: return null
            val cls = event.className.orEmpty()
            val kind = when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> VisibleApps.Kind.RESUMED
                UsageEvents.Event.ACTIVITY_PAUSED -> VisibleApps.Kind.PAUSED
                UsageEvents.Event.ACTIVITY_STOPPED, ACTIVITY_DESTROYED -> VisibleApps.Kind.STOPPED
                // The screen going off stops every activity anyway; clearing here also lets go of
                // anything whose stop was lost, so nothing can be charged across a night.
                UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                UsageEvents.Event.DEVICE_SHUTDOWN,
                -> VisibleApps.Kind.CLEARED
                else -> return null
            }
            return VisibleApps.Event(kind, pkg, cls)
        }
    }
}
