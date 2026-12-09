package es.makensi.android.walcott.setup

/** A screen transition as UsageStats records it: on (interactive) or off, at [atMs]. */
data class ScreenEvent(val atMs: Long, val interactive: Boolean)

/**
 * How long this phone was in use while Walcott was not running — the trace a maker's app killer
 * leaves, or an "autostart" switch somebody turned off (see OemPowerSettings). Nothing reads that
 * switch, so the effect is measured instead: at each process start, the screen-on time between
 * when Walcott could last have been running and now.
 *
 * Conservative by construction, because a false alarm here accuses a child of something: the
 * window opens no earlier than [BOOT_GRACE_MS] after boot (a normal start-up after a reboot
 * takes a minute or two, part of it on the lock screen), screen state that cannot be told is
 * taken as off, and less than [REPORT_AFTER_MS] of use is not reported at all. Pure, so it is
 * tested on the JVM; the reading of the system is DowntimeCheck.
 */
object Downtime {

    /** After a boot, how long the app may take to start before the time counts. */
    const val BOOT_GRACE_MS = 3 * 60_000L

    /** Screen-on time below which nothing is said. */
    const val REPORT_AFTER_MS = 5 * 60_000L

    /** How long the parent's card shows a report. */
    const val SHOWN_FOR_MS = 7 * 24 * 60 * 60_000L

    /**
     * Where the window of "not running" opens, or null when it cannot be told.
     *
     * The latest of: when Walcott was last seen running ([lastAliveMs], see AliveMark), when its
     * previous process ended ([lastExitMs], Android 11+, 0 when unknown), and this boot and this
     * build's install or update ([installedAtMs]), each plus the grace a start-up takes. Null
     * without [lastAliveMs] — a phone that has never recorded one says nothing rather than
     * measure from the boot, which on Android 10 turned an ordinary restart days later into
     * hundreds of minutes of "not running".
     */
    fun windowStart(bootWallMs: Long, lastAliveMs: Long, lastExitMs: Long = 0, installedAtMs: Long = 0): Long? {
        if (lastAliveMs <= 0) return null
        return maxOf(maxOf(bootWallMs, installedAtMs) + BOOT_GRACE_MS, lastAliveMs, lastExitMs)
    }

    /**
     * Screen-on time inside [fromMs]..[toMs] given the screen transitions in it. The state at
     * [fromMs] is read off the first transition — an "off" first means it was on — and is taken
     * as off when there is none.
     */
    fun interactiveMs(events: List<ScreenEvent>, fromMs: Long, toMs: Long): Long {
        if (toMs <= fromMs) return 0
        val inside = events.filter { it.atMs in fromMs..toMs }.sortedBy { it.atMs }
        var on = inside.firstOrNull()?.interactive == false
        var since = fromMs
        var total = 0L
        for (event in inside) {
            if (on && !event.interactive) total += event.atMs - since
            if (!on && event.interactive) since = event.atMs
            on = event.interactive
        }
        if (on) total += toMs - since
        return total
    }

    /** The whole minutes worth telling the parent about, or null below [REPORT_AFTER_MS]. */
    fun reportableMinutes(interactiveMs: Long): Int? =
        if (interactiveMs >= REPORT_AFTER_MS) (interactiveMs / 60_000L).toInt() else null

    /** Whether a report made at [atMs] is still worth showing at [nowMs]. */
    fun shown(atMs: Long, nowMs: Long): Boolean = atMs > 0 && nowMs - atMs in 0 until SHOWN_FOR_MS
}
