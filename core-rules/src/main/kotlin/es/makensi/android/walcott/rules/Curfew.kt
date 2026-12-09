package es.makensi.android.walcott.rules

/**
 * What loses the network while the whole phone is supposed to be shut — by bedtime, a
 * screen-free window or a pause, and by a day's total that is spent (see
 * [RuleEngine.shutForUnmanaged]).
 *
 * Bedtime suspends every app this device MANAGES, and the managed set is the non-system apps
 * (see `AppInventory.managedPackages`) — which on most phones leaves out the browser, because a
 * browser ships bundled and is therefore a system package. So the rule worked and the evening
 * went on anyway: everything the child had installed went dark at nine, and the thing already on
 * the phone opened at nine-oh-one. Anything with a WebView inside it is the same hole.
 *
 * Suspending system packages is not the answer — a Device Owner can be refused, and some of them
 * the phone genuinely needs — so what is taken away is the part that makes them worth opening: a
 * browser with no DNS resolves nothing at all, which is the wildcard "block every destination"
 * applied to one app.
 *
 * Two lists, because they are noticed differently:
 *
 *  - **The browsers**, cut off for the whole window on sight. There is nothing to observe first:
 *    a browser at bedtime is the case this exists for.
 *  - **Whatever else outstays [LINGER_SECONDS]**, which is the honest way to catch the ones
 *    nobody can enumerate — an OEM's news feed, a store, a video app, anything holding a WebView.
 *    Two minutes inside a shut phone is not a glance at the clock; it is the evening carrying on.
 *
 * Everything here is derived, and nothing is written down: the window closing is what lifts it,
 * and a device that reboots or loses its enforcement loop comes back with nothing cut off. That
 * direction is deliberate. A curfew that outlived its window would be a phone whose browser
 * stopped working at three in the afternoon with nothing anywhere to explain it.
 *
 * Pure, so what a child's phone stops resolving is unit-tested rather than reasoned about.
 */
object Curfew {

    /**
     * Foreground time, inside one window, after which an app is cut off.
     *
     * Cumulative rather than continuous, and that is the whole difference between a rule and a
     * game: two minutes of one app, or a minute each of two and back again, is the same evening.
     * Two minutes is also comfortably past every innocent reason to be in a system app while the
     * phone is shut — reading the time, silencing an alarm, answering a call (the phone app is
     * spared outright anyway).
     */
    const val LINGER_SECONDS = 120L

    /**
     * How many apps one window watches at once. A bedtime is hours long and this map lives in a
     * loop that never restarts, so it gets a ceiling like everything else here; an evening spent
     * opening thirty-three different system apps has already been answered by the first thirty-two.
     */
    const val MAX_WATCHED = 32

    /**
     * Foreground seconds accrued inside the current window, per package.
     *
     * Returns nothing at all once the window is over, which is what "when the period ends the
     * blocks are lifted" means here: there is no expiry to run and nothing to remember to undo.
     * A package that has already reached [LINGER_SECONDS] stops counting — it is cut off, and
     * how far past the line it went is not a fact anybody needs.
     */
    fun accrue(
        current: Map<String, Long>,
        foreground: String?,
        seconds: Long,
        windowOpen: Boolean,
    ): Map<String, Long> {
        if (!windowOpen) return emptyMap()
        if (foreground.isNullOrEmpty() || seconds <= 0) return current
        val soFar = current[foreground] ?: 0L
        if (soFar >= LINGER_SECONDS) return current
        val next = current.toMutableMap()
        // A new arrival into a full map displaces the app furthest from the line, which is the
        // one whose case is weakest and which will simply start again if it is still there.
        if (soFar == 0L && next.size >= MAX_WATCHED) {
            next.minByOrNull { it.value }?.let { next.remove(it.key) }
        }
        next[foreground] = (soFar + seconds).coerceAtMost(LINGER_SECONDS)
        return next
    }

    /**
     * The half of the curfew that needs no observing: every browser, whenever a window is
     * running, decided from the rules and the clock alone.
     *
     * Its own entry point because of who has to be able to ask it. The enforcement loop computes
     * the whole curfew, but the loop is not always there — and the case where it is not is
     * exactly the case that matters. A phone rebooted at midnight comes back with its always-on
     * VPN restored (a device policy; it survives), so the tunnel is up within seconds while the
     * enforcement service can be a watchdog period behind it. A curfew that only the loop could
     * compute was therefore a curfew a child could reboot their way out of, for up to fifteen
     * minutes, with the filter running the whole time and filtering nothing.
     *
     * So the filter answers this itself, from the clock, every time it is asked. That is also
     * what keeps the lift exact: there is no stored deadline to honour, because the question is
     * asked again.
     */
    fun standing(
        config: FamilyConfig,
        browsers: Set<String>,
        now: java.time.LocalDateTime,
        /**
         * A rescue code is running on this phone (see `RescueCode`). It opens EVERYTHING, and a
         * browser that resolves nothing would be the one thing it left shut — so no window is
         * standing while it runs, and with it the observed half is lifted too (see [Standing.with]).
         */
        rescued: Boolean = false,
        /**
         * Today's counters and extra time, for the one closing that is not about the clock: a
         * spent day's total (see [RuleEngine.shutForUnmanaged]). Empty — the default — asks
         * about the clock alone.
         */
        usageToday: Map<String, java.time.Duration> = emptyMap(),
        extraTime: Map<String, java.time.Duration> = emptyMap(),
        /** The phone's maps and navigation apps, spared when only the total is spent (see RuleEngine.unmanagedExemptions). */
        navigation: Set<String> = emptySet(),
    ): Standing {
        val windowOpen = !rescued && RuleEngine.shutForUnmanaged(config, now, usageToday, extraTime) != null
        val exempt = if (windowOpen) {
            RuleEngine.unmanagedExemptions(config, now, usageToday, extraTime, navigation)
        } else {
            emptySet()
        }
        return Standing(
            windowOpen = windowOpen,
            packages = cutOff(
                windowOpen = windowOpen,
                browsers = browsers,
                lingering = emptySet(),
                // What the window itself leaves open is spared, and this is the half of an
                // allow-list that would be silently missing without it: a homework window that
                // permits the dictionary and then takes its DNS away has permitted nothing.
                // The messaging app too: the curfew is not a rule written about it by name, and a
                // text that cannot resolve its server is a message home that does not leave.
                spared = spared(config, exempt),
            ),
            exempt = exempt,
        )
    }

    /**
     * Who is never cut off while [exempt] is what the running rule leaves open: the phone and
     * contacts, the messaging app, and those. One definition, because the loop's observed half
     * and this standing half drifted apart once already (see EnforcementService).
     */
    fun spared(config: FamilyConfig, exempt: Set<String>): Set<String> =
        config.essentialPackages + config.reachOutPackages + exempt

    /**
     * What the clock alone says at one instant: whether a window is running at all, and who it
     * cuts off without anybody having to watch the screen.
     *
     * The flag is not a detail, and it is not the same as [packages] being empty — a window with
     * no browser on the phone runs and cuts off nobody. It is what expires the OTHER half of the
     * curfew, the one only the enforcement loop can know (see [with]).
     */
    data class Standing(
        val windowOpen: Boolean,
        val packages: Set<String>,
        /**
         * What the running window leaves open (see [TimeWindow.allowedPackages]).
         *
         * Carried so the OTHER half of the curfew — the apps the enforcement loop watches
         * outstay their welcome — is spared too: an app the family allowed cannot be cut off
         * for having been used, which is the only thing the loop is watching for.
         */
        val exempt: Set<String> = emptySet(),
    ) {

        /**
         * The whole curfew: this half plus whatever the enforcement loop observed lingering —
         * and nothing at all once the window is over, whoever observed what.
         *
         * That last clause is the point. The observed half is pushed in by a loop, so it is only
         * as current as the loop is alive; a service an OEM killed mid-bedtime, or a device the
         * parent released, leaves its last set behind in memory with nobody to clear it. Asked
         * for it at ten the next morning, the filter would still be refusing every lookup that
         * app made, for a window that ended hours ago and with no rule on any screen to explain
         * it — the one failure this feature promises it cannot have. So the lift is derived here
         * too, from the same clock, rather than trusted to arrive.
         */
        fun with(observed: Set<String>): Set<String> = when {
            !windowOpen -> emptySet()
            observed.isEmpty() -> packages
            packages.isEmpty() -> observed - exempt
            else -> packages + (observed - exempt)
        }
    }

    /** The packages that have outstayed [LINGER_SECONDS] in this window. */
    fun lingering(accrued: Map<String, Long>): Set<String> =
        accrued.filterValues { it >= LINGER_SECONDS }.keys

    /**
     * Everything cut off from the network right now: the browsers plus whatever outstayed its
     * welcome, minus the apps that are never limited by anything ([spared] — the phone and
     * contacts; see `AppInventory.alwaysReachablePackages`).
     *
     * Empty whenever no window is running, which is the only "lift" this feature has and the
     * reason it cannot get stuck on.
     */
    fun cutOff(
        windowOpen: Boolean,
        browsers: Set<String>,
        lingering: Set<String>,
        spared: Set<String>,
    ): Set<String> {
        if (!windowOpen) return emptySet()
        return (browsers + lingering) - spared
    }
}
