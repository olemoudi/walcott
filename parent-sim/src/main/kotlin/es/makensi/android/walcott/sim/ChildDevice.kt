package es.makensi.android.walcott.sim

import java.util.concurrent.TimeUnit

/**
 * The child, as this harness can reach it: one Android device, driven over adb.
 *
 * Everything here goes through interfaces the product already has — the debug seed receiver,
 * the package manager, the device policy dumps. Nothing pokes at the app's internals, because a
 * scenario that reached inside would stop proving that the real paths work, which is the only
 * reason to involve a device at all.
 */
class ChildDevice(
    private val serial: String? = null,
    private val adb: String = System.getenv("ADB") ?: defaultAdb(),
) {

    /** Whether a device is attached at all — scenarios skip themselves rather than fail. */
    fun isAvailable(): Boolean = runCatching {
        run("shell", "getprop", "sys.boot_completed").trim() == "1"
    }.getOrDefault(false)

    fun isWalcottInstalled(): Boolean =
        runCatching { run("shell", "pm", "list", "packages", PACKAGE).contains(PACKAGE) }.getOrDefault(false)

    fun isDeviceOwner(): Boolean = runCatching {
        // The block under "Device Owner:" names the admin. A device owned by some OTHER package
        // (a stale record, another admin) is not one these scenarios can run against, and used
        // to pass this check.
        run("shell", "dumpsys", "device_policy")
            .substringAfter("Device Owner:", "")
            .lineSequence()
            .take(8)
            .any { PACKAGE in it }
    }.getOrDefault(false)

    /**
     * Puts Device Owner back after a scenario that gave it up (see the `destructive` tag).
     *
     * `dpm set-device-owner` only works on a device with no accounts and no other admin, which is
     * exactly what a freed emulator is — but the first attempt can still fail on a transient
     * account check (docs/fase0-resultados.md), so it is tried more than once. Loud when it cannot
     * be done, because a device that is no longer managed makes every later scenario skip, and a
     * suite that skips everything goes green having tested nothing.
     */
    fun reprovisionDeviceOwner() {
        if (!isAvailable()) return
        // The identity FIRST, and always. A released phone remembers that it is released, and
        // the app finishes an interrupted release on every start-up: a device made Device Owner
        // again while its identity still says "released" lets go of it the next time its
        // process starts — the admin callback of `set-device-owner` itself, or the next
        // scenario's first broadcast — and every scenario after that skips. Today that only
        // showed up when the process happened to be dead between two scenarios, which is what
        // made it look like an emulator that "loses its admin record".
        reset()
        if (isDeviceOwner()) return
        var last = ""
        repeat(REPROVISION_ATTEMPTS) {
            last = runCatching {
                run("shell", "dpm", "set-device-owner", "$PACKAGE/.WalcottAdminReceiver")
            }.getOrElse { it.message.orEmpty() }
            if (isDeviceOwner()) return
            Thread.sleep(2_000)
        }
        error(
            "the device could not be made Device Owner again ($last). Re-provision it before " +
                "running the rest of the suite, or every scenario will skip and pass.",
        )
    }

    /**
     * Whether the device has an IP at all.
     *
     * An emulator can lose its virtual network interface and keep answering adb perfectly, at
     * which point every scenario fails on a timeout and reads like a broken channel in the
     * product. Checked up front so that failure names itself.
     */
    fun hasNetwork(): Boolean = runCatching {
        run("shell", "ip", "-4", "addr").lineSequence().any { line ->
            val trimmed = line.trim()
            trimmed.startsWith("inet ") && !trimmed.startsWith("inet 127.")
        }
    }.getOrDefault(false)

    /**
     * Brings the emulator's network back, and answers whether it worked.
     *
     * Under a long run the emulated Wi-Fi interface disappears from the kernel entirely — adb
     * keeps working, so the device looks perfectly healthy while every socket fails with
     * ENETUNREACH. Toggling Wi-Fi recreates it. Repairing beats skipping: a suite that quietly
     * skipped itself is the worst outcome available, because it reports success.
     */
    fun repairNetwork(timeoutMs: Long = 30_000): Boolean {
        if (hasNetwork()) return true
        runCatching { run("shell", "svc", "wifi", "disable") }
        Thread.sleep(2_000)
        runCatching { run("shell", "svc", "wifi", "enable") }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (hasNetwork()) return true
            Thread.sleep(1_000)
        }
        return false
    }

    // --- Driving the app ---

    /**
     * Pairs this device into [pairingText]'s family through the real pairing path — the same
     * `pairAsChild` a scanned QR calls, relay address and all.
     */
    fun pair(pairingText: String) {
        seed("--es", "mode", "pair", "--es", "pair_with", pairingText)
    }

    /**
     * Wipes and pairs in ONE broadcast, so the wipe cannot land after the pairing.
     *
     * Two broadcasts would be two independent `goAsync` coroutines on the device, and losing
     * that race leaves a device that reports itself paired and never publishes — a silence that
     * looks exactly like a broken channel.
     */
    fun pairFresh(pairingText: String) {
        seed("--es", "mode", "pair", "--es", "pair_with", pairingText, "--ez", "fresh", "true")
    }

    /** Forgets the family, as a fresh install would start. */
    /**
     * Forgets the identity and the sync state, and does not return until the app says it has.
     *
     * A seed broadcast returns when the receiver was dispatched, not when the write landed —
     * and the one thing that must not run against a stale identity is `dpm set-device-owner`
     * (see [reprovisionDeviceOwner]). Best effort on the wait: the broadcast went out either way.
     */
    fun reset() {
        val before = walcottLog().count { RESET_MARKER in it }
        seed("--es", "mode", "reset")
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (walcottLog().count { RESET_MARKER in it } > before) return
            Thread.sleep(250)
        }
    }

    /**
     * "Change device mode" from the child's settings, through the real path: gives the phone
     * back, unlinks, forgets the rules. Waits for the app to say it has finished, for the same
     * reason [reset] does — a broadcast returns when it was dispatched, not when the work landed.
     */
    fun changeMode() {
        val before = walcottLog().count { CHANGE_MODE_MARKER in it }
        seed("--es", "mode", "change_mode")
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            if (walcottLog().count { CHANGE_MODE_MARKER in it } > before) return
            Thread.sleep(250)
        }
        error("the device never finished changing mode")
    }

    // --- The release, the way a person would start it on this phone (see PolicySeedReceiver) ---

    /** Sets the family PIN through the real path, so the phone carries a genuine hash. */
    fun setPin(pin: String) = seed("--es", "pin", pin)

    /**
     * Forgets every minute of extra time granted on this device, and waits for the app to say
     * so. Extra time lives in Room until midnight and outlives a re-pairing, so without this an
     * hour one scenario granted a fixture keeps a later scenario's zero-minute budget from ever
     * biting (see DeviceScenario.pairFreshFamily).
     */
    fun clearExtra() {
        val before = walcottLog().count { EXTRA_CLEARED_MARKER in it }
        seed("--es", "mode", "clear_extra")
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (walcottLog().count { EXTRA_CLEARED_MARKER in it } > before) return
            Thread.sleep(250)
        }
    }

    /** What the settings screen does when the parent PIN is typed here: verify, then release. */
    fun releaseWithPin(pin: String) = seed("--es", "release_with_pin", pin)

    /** The next release dies right before giving up Device Owner (see PanicRelease). */
    fun dieBeforeClearingDeviceOwner() = seed("--ez", "release_die_before_clear", "true")

    /** Starts the app's own activity, the way a person tapping its icon would. */
    fun startWalcott() {
        run("shell", "am", "start", "-n", "$PACKAGE/.MainActivity")
    }

    /** The app's process id, or "" when it is not running. */
    fun walcottPid(): String = runCatching { run("shell", "pidof", PACKAGE).trim() }.getOrDefault("")

    /** Replaces the stored policy locally, without going through the parent. */
    fun seedPolicy(policyJson: String) {
        seed("--es", "policy_b64", base64(policyJson))
    }

    /** Opens the single-app install window a parent-pushed install would open. */
    fun openInstallWindow(pkg: String) = seed("--es", "open_install_window", pkg)

    /**
     * Makes the OS refuse to uninstall [pkg], reproducing the stuck removal the quarantine
     * ledger exists for. Without it the emulator removes an app within a second and the retry,
     * the reporting and the parent's "let it stay" are unreachable.
     */
    fun blockUninstall(pkg: String) = seed("--es", "block_uninstall", pkg)

    fun unblockUninstall(pkg: String) = seed("--es", "unblock_uninstall", pkg)

    /**
     * Opens the BLANKET window a parent opens at the phone with their PIN — the one in which
     * everything installed is theirs — for [ms]. 0 ends whatever window is open.
     */
    fun allowInstallsFor(ms: Long) = seed("--es", "allow_installs_ms", ms.toString())

    /** What tapping an approved app's card does: reopens that app's install window. */
    fun reopenInstall(pkg: String) = seed("--es", "reopen_install", pkg)

    /** Forgets every pushed-install approval (they outlast a re-pair; see the app's PendingPush). */
    fun clearApprovals() = seed("--es", "clear_approvals", "now")

    /**
     * Asks the DNS filter what it would refuse right now, and answers the packages it names.
     *
     * The filter's own live answer, by the same call the packet loop makes — not a re-derivation
     * in the test. A real lookup would be better still and is not available: the emulator has no
     * external network and its browser sits on a first-run screen, so no app on it ever issues
     * the query that would prove it.
     */
    fun curfewNow(): Set<String> = askCurfew("curfew now: ")

    /**
     * The STANDING half alone: who the filter cuts off from the rules and the clock, with nobody
     * having told it anything.
     *
     * Its own probe because the sum cannot answer it. A package in [curfewNow] may have been put
     * there by the enforcement loop, and the property worth asserting is the other one — that the
     * filter works the window out for itself, which is what stops a reboot being a way out.
     */
    fun curfewWindowNow(): Set<String> = askCurfew("curfew window now: ")

    private fun askCurfew(marker: String): Set<String> {
        // Counted before asking, and waited on afterwards. Logcat still holds every answer this
        // device has given since the last clear, so taking "the last matching line" reads a
        // PREVIOUS scenario's answer whenever this one is slow — which is a probe that passes
        // while proving nothing, and is exactly how this assertion came to be flaky in a long
        // run and solid on its own.
        val before = walcottLog().count { marker in it }
        seed("--es", "curfew", "now")
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val lines = walcottLog().filter { marker in it }
            if (lines.size > before) {
                return lines.last().substringAfter(marker).trim()
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() && it != "-" }.toSet()
            }
            Thread.sleep(250)
        }
        return emptySet()
    }

    /** Runs the install guard's reconciliation now. */
    fun reconcileInstalls() = seed("--es", "reconcile_installs", "now")

    /** The child asks its parents for something, through the path its home screen uses. */
    fun ask(kind: String, text: String) = seed("--es", "ask", "$kind:$text")

    /** The child asks for more time on [target] ("__all_apps__" or a package). */
    fun requestExtraTime(target: String, minutes: Int, reason: String = "please") =
        seed("--es", "request_time", "$target:$minutes:$reason")

    /** Seconds onto this device's own screen-time counters, as the usage sampler would. */
    fun addUsage(vararg entries: Pair<String, Long>) =
        seed("--es", "add_usage", entries.joinToString(",") { "${it.first}=${it.second}" })

    /** Satisfies the emergency release's start gates without waiting a day of real time. */
    fun panicReady() = seed("--ez", "panic_ready", "true")

    /** The child requests the twelve-hour emergency release, through its own gated call. */
    fun startPanic() = seed("--ez", "start_panic", "true")

    /**
     * Makes one "hour" of an emergency release last [seconds] real seconds on the device.
     *
     * The twelve-hour window is the one rule in this product whose end-to-end test would
     * otherwise take twelve hours, so nobody would ever run it — and it is also the rule with the
     * most consequential ending. Ten seconds an hour puts the whole countdown, the final pause
     * and the release inside a couple of minutes, on the real alarms, the real retry ladder and
     * the real receipts. Debug builds only; nothing in a release APK can write that field.
     */
    fun panicHourSeconds(seconds: Long) = seed("--el", "panic_hour_sec", seconds.toString())

    /** The child withdraws its own request. */
    fun cancelPanic() = seed("--ez", "cancel_panic", "true")

    /** Clears a seeded request and any standing refusal. */
    fun clearPanic() = seed("--ez", "panic_clear", "true")

    /** Runs the ~30-minute check-in now, so a scenario needn't wait half an hour for one. */
    fun heartbeat() = seed("--es", "heartbeat", "now")

    /** Rebuilds the relay connection now — catch-up, then socket — as coverage coming back would. */
    fun reconnect() = seed("--es", "reconnect", "now")

    /** Makes the child look for the parent's switch order now (see `SyncManager.huntNow`). */
    fun huntNow() = seed("--es", "hunt", "now")

    /** Feeds [code] to the child as if scanned from its home (see `SyncManager.acceptRepointCode`). */
    fun scanRepoint(code: String) = seed("--es", "repoint", code)

    /**
     * Writes down [earlyCrashes] start-ups in a row that died before enforcing and kills the app,
     * so its next start decides whether to open the phone (see the app's CrashBreaker). 0 forgets.
     */
    fun safeModeDrill(earlyCrashes: Int) = seed("--ei", "safe_mode_drill", earlyCrashes.toString())

    /**
     * The next [starts] starts of the app die at start-up for real (see CrashBreaker.crashDrill),
     * beginning now. Written with `run-as` when asked to stop, because a process that is crashing
     * at every start never gets as far as reading a broadcast.
     */
    fun crashDrill(starts: Int) {
        if (starts > 0) {
            seed("--ei", "crash_drill", starts.toString())
        } else {
            // One string, quoted for the device: adb joins its arguments, and an unquoted redirect
            // is taken by the device's own shell, in its working directory rather than the app's.
            runCatching { run("shell", "run-as $PACKAGE sh -c 'echo 0 > /data/user/0/$PACKAGE/files/crash-drill.txt'") }
        }
    }

    /**
     * Wakes the screen and keeps it awake.
     *
     * Not cosmetic, and not optional: the enforcement loop deliberately PARKS while the screen is
     * off (it suspends nothing new and burns no wakeups — see EnforcementService), so an emulator
     * that has dozed off during a long run evaluates no rules at all. Every scenario about a
     * schedule or a budget then waits out its timeout for a suspension that was never going to be
     * attempted, and reads exactly like a product that stopped enforcing.
     */
    fun keepAwake(timeoutMs: Long = 15_000) {
        // A long screen timeout AND `stay on while plugged in`, neither of which is enough on its
        // own: `svc power stayon` reports `mStayOn=false` on an emulator (nothing is plugged into a
        // virtual phone), and even a 24-hour timeout does not stop this AVD dozing off within a
        // minute. Hence [nudgeAwake], called from inside every wait rather than once at the start.
        run("shell", "settings", "put", "system", "screen_off_timeout", "86400000")
        run("shell", "svc", "power", "stayon", "true")
        // And no heads-up snooze, which is not a convenience: SystemUI keeps a PER-PACKAGE
        // snooze after a heads-up goes away (`HeadsUpManagerPhone state: mSnoozeLengthMs=60000`
        // in its dump), and while it is running the next notification from that package lands in
        // the shade without ever peeking. On a phone that is what it is for — one warning
        // dismissed should not be followed by another a second later — but the rungs a child
        // actually meets are 30, 5 and 1 minutes apart, so it never bites in a house. It bites
        // here, where a scenario walks a countdown down in seconds, and what it produces is a
        // product that posted the right warning with the right text and a platform that quietly
        // declined to show it. That failure looks exactly like a broken feature and is not one.
        run("shell", "settings", "put", "global", "heads_up_snooze_length_ms", "0")
        nudgeAwake()
        // Waking is asynchronous, so a probe on the next line can still read Asleep.
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !screenAwake()) {
            Thread.sleep(500)
            nudgeAwake()
        }
    }

    /**
     * One wake keypress: cheap, idempotent, and safe to repeat (unlike POWER, which toggles).
     *
     * Called from the scenario wait loops. The enforcement loop parks while the screen is off, so a
     * scenario that waits a minute on a dozing emulator is waiting on a phone that is not deciding
     * anything — and every assertion about a suspension then fails for a reason that has nothing to
     * do with the product.
     */
    fun nudgeAwake() {
        run("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    }

    fun screenAwake(): Boolean = run("shell", "dumpsys", "power").contains("mWakefulness=Awake")

    /** Turns the screen off and waits until it is, for a scenario about a phone nobody is looking at. */
    fun sleepScreen(timeoutMs: Long = 10_000) {
        run("shell", "input", "keyevent", "KEYCODE_SLEEP")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && screenAwake()) Thread.sleep(250)
    }

    /**
     * Whether this user's credential-encrypted storage is mounted — "is the phone unlocked", as
     * everything else here experiences it.
     *
     * A locked device is not a slow device, it is a device where the app does not exist: its data
     * directory is not mounted, so the process cannot start, the seed receiver never runs and
     * `am start` answers that the activity does not exist. Every scenario then fails identically,
     * at the pairing, with "the device never checked in" — which reads as a product that has
     * stopped talking to its family, and is worth a couple of full suite runs to work out. It
     * happened here.
     *
     * Asked of the ACTIVITY MANAGER rather than of the keyguard: a swipe-only lock screen shows
     * while the user is perfectly unlocked, so `mDreamingLockscreen` would skip suites that would
     * have run. This is the state that actually decides whether there is an app to talk to.
     */
    fun userUnlocked(): Boolean = runCatching {
        run("shell", "dumpsys", "activity").lineSequence()
            .dropWhile { !it.contains("mStartedUsers") }
            .take(4)
            .any { it.contains("RUNNING_UNLOCKED") }
    }.getOrDefault(false)

    /** Pushes a swipe-only keyguard out of the way. A secure lock needs a person and their PIN. */
    fun dismissSwipeKeyguard() {
        run("shell", "wm", "dismiss-keyguard")
    }

    /** One notification Walcott currently has posted, as the OS reports it. */
    data class Posted(
        val id: String,
        val key: String,
        val channel: String,
        val title: String,
        val interruptive: Boolean,
        /** The device's own clock when it was posted (the notification's `when`). */
        val postedAtMs: Long,
        /**
         * The group the platform filed it under. Worth reading because of one specific value:
         * AndroidX's `setSilent(true)` files a notification under the group "silent" with
         * GROUP_ALERT_SUMMARY, and with no summary in that group to alert for it, it is never
         * allowed to surface — it goes straight to the shade, unseen, while still being recorded
         * as interruptive. `groupKey=silent` is the fingerprint of a warning nobody will see.
         */
        val groupKey: String,
    )

    /**
     * What Walcott has on this phone's shade right now.
     *
     * Read from the notification manager rather than from the app, because the question a warning
     * has to answer is whether ANDROID showed it — a notification the app is sure it posted and
     * the platform dropped (no permission, a silenced channel, a heads-up that never peeked) is
     * exactly the failure that cannot be seen from inside.
     *
     * [Posted.interruptive] is the platform's own verdict on whether it surfaced over what was on
     * screen, which is the difference between a warning and a line in a list nobody opens.
     */
    fun walcottNotifications(): List<Posted> {
        val dump = runCatching { run("shell", "dumpsys", "notification", "--noredact") }.getOrDefault("")
        return dump.split("NotificationRecord(")
            .filter { it.contains("pkg=$PACKAGE ") }
            .mapNotNull { block ->
                val id = Regex("\\bid=(-?\\d+)").find(block)?.groupValues?.get(1) ?: return@mapNotNull null
                Posted(
                    id = id,
                    key = Regex("key=(\\S+)").find(block)?.groupValues?.get(1).orEmpty(),
                    channel = Regex("channel=(\\S+)").find(block)?.groupValues?.get(1).orEmpty(),
                    // Only the record's OWN title: the next record starts at the next split.
                    title = Regex("android\\.title=String \\((.*?)\\)").find(block)?.groupValues?.get(1).orEmpty(),
                    interruptive = block.contains("mIsInterruptive=true"),
                    postedAtMs = Regex("when=(\\d+)").find(block)?.groupValues?.get(1)?.toLongOrNull() ?: 0L,
                    groupKey = Regex("groupKey=(\\S*)").find(block)?.groupValues?.get(1).orEmpty(),
                )
            }
    }

    /** Just the "this is about to close" warnings (see TimeWarningNotifications). */
    fun timeWarnings(): List<Posted> = walcottNotifications().filter { it.channel == TIME_WARNING_CHANNEL }

    /**
     * The child device's own wall clock, for marking "from here on" when reading its shade.
     *
     * Notifications are stamped by the phone, so a scenario filtering them against THIS machine's
     * clock would be trusting two clocks to agree. Second granularity, rounded down, which is the
     * safe direction: a marker slightly in the past can only include a warning, and every
     * assertion built on it is about one that must appear.
     *
     * A marker rather than a cleared shade, ON PURPOSE. Snoozing the old ones away is the obvious
     * alternative and is a trap: there is no shell verb that cancels another app's notification,
     * and Android goes on suppressing later posts of a SNOOZED key — so clearing the shade that
     * way silences the very warning the next scenario is waiting for, and it reads exactly like a
     * product that stopped warning. It cost a run and a wrong diagnosis here.
     */
    fun deviceNowMs(): Long =
        run("shell", "date", "+%s").trim().toLongOrNull()?.times(1000) ?: System.currentTimeMillis()

    /**
     * Brings [pkg] to the foreground and answers what the OS says is on screen afterwards.
     *
     * Waits rather than asking once: `monkey` returns when the intent was sent, not when the
     * activity is resumed, and the answer a scenario needs is the one the enforcement loop will
     * read. A package that is suspended answers with the system's "blocked by admin" dialog
     * instead, which is exactly the difference worth reporting rather than hiding behind false.
     */
    fun launchApp(pkg: String, timeoutMs: Long = 10_000): String {
        // Awake and past the keyguard first. A long scenario can leave the emulator asleep, and
        // an activity launched behind a lock screen never becomes the resumed one — the dump then
        // names nothing at all, which reads as "the app would not start".
        nudgeAwake()
        dismissSwipeKeyguard()
        run("shell", "monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1")
        val deadline = System.currentTimeMillis() + timeoutMs
        var seen = ""
        while (System.currentTimeMillis() < deadline) {
            seen = foregroundPackage()
            if (seen == pkg) return seen
            Thread.sleep(500)
        }
        return seen
    }

    /**
     * The package the OS says is on screen — not the one we asked for.
     *
     * Falls back to the focused window when there is no resumed activity to name: a phone showing
     * a lock screen, or mid-transition, has one and not the other, and answering "" for both is
     * how a scenario ends up reporting that an app would not start when the phone was merely
     * asleep.
     */
    fun foregroundPackage(): String {
        val activities = run("shell", "dumpsys", "activity", "activities")
        Regex("topResumedActivity=ActivityRecord\\{\\S+ \\S+ (\\S+)/").find(activities)
            ?.let { return it.groupValues[1] }
        return Regex("mFocusedApp=ActivityRecord\\{\\S+ \\S+ (\\S+)/").find(activities)
            ?.groupValues?.get(1)
            .orEmpty()
    }

    /** Leaves the ringer where a pocket would (see AudioGuard). */
    fun lowerRinger() = seed("--es", "lower_ringer", "now")

    /** The watchdog's ringer pass on demand — the one that catches a phone silenced offline. */
    fun assertRinger() = seed("--es", "assert_ringer", "now")

    /**
     * Publishes this device's snapshot now. The heartbeat publish is throttled by design, so
     * after changing something on the device this is the only way to make it say so without
     * waiting the throttle out.
     */
    fun publish() = seed("--es", "publish", "now")

    fun launch() {
        run("shell", "am", "start", "-n", "$PACKAGE/.MainActivity")
    }

    fun home() {
        run("shell", "input", "keyevent", "KEYCODE_HOME")
    }

    /**
     * One raw seed broadcast; every helper above is a shape of this.
     *
     * Arguments are quoted for the DEVICE's shell, not just this one. `adb shell` joins whatever
     * it is given into a single command string and the phone re-parses it, so an unquoted value
     * with a space in it silently arrives cut at the space — "homework is done" becomes
     * "homework", and the test that notices reads like a product bug about lost text.
     */
    fun seed(vararg args: String) {
        run("shell", "am", "broadcast", "-n", "$PACKAGE/.debug.PolicySeedReceiver", *args.map(::shellQuote).toTypedArray())
    }

    /** Single-quoted for the device shell, with embedded quotes closed and re-opened. */
    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    // --- Observing it ---

    fun installedPackages(): Set<String> =
        run("shell", "pm", "list", "packages")
            .lineSequence()
            .mapNotNull { it.trim().removePrefix("package:").takeIf(String::isNotBlank) }
            .toSet()

    fun isInstalled(pkg: String): Boolean = pkg in installedPackages()

    /**
     * Whether the OS reports [pkg] suspended — the claim the parent's UI makes on its behalf.
     * Read from the package dump rather than from the app, so it is the system's answer and not
     * the app's opinion of what it asked for.
     */
    fun isSuspended(pkg: String): Boolean =
        run("shell", "dumpsys", "package", pkg).contains("suspended=true")

    fun userRestrictions(): String = run("shell", "dumpsys", "user")

    /** Whether the OS has this user restriction in force right now (see DeviceRestrictions). */
    fun hasRestriction(key: String): Boolean =
        userRestrictions().substringAfter("Device policy restrictions:", "")
            .substringBefore("Effective restrictions:")
            .contains(key)

    // --- The notification log (see NotificationLog) ---

    /**
     * Grants usage access from the shell, the way a person grants it in Settings.
     *
     * Not a convenience: without it the child fails CLOSED on any family that has a budget (see
     * `RuleEngine.requiresUsageCounting`), so budgets and the rule events that come with them stop
     * being observable at all — and the suite reads as a product that no longer reports what its
     * rules did. It is an AppOp, so no Device Owner can grant it and nothing in the app can
     * either; a fresh or re-imaged AVD simply does not have it, and it cost an hour on 2026-08-18.
     */
    fun ensureUsageAccess() {
        run("shell", "appops", "set", PACKAGE, "GET_USAGE_STATS", "allow")
    }

    /** Whether this device can count screen time at all (see [ensureUsageAccess]). */
    fun usageAccessGranted(): Boolean =
        run("shell", "appops", "get", PACKAGE, "GET_USAGE_STATS").contains("allow")

    /**
     * Grants notification access from the shell, the way a person grants it in Settings.
     *
     * There is no Device Owner path to this — a notification listener is enabled by a human, full
     * stop — so a scenario that could not do this from adb could only ever test the refusal.
     */
    fun allowNotificationListener() {
        run("shell", "cmd", "notification", "allow_listener", NOTIFICATION_LISTENER)
    }

    fun disallowNotificationListener() {
        run("shell", "cmd", "notification", "disallow_listener", NOTIFICATION_LISTENER)
    }

    /**
     * The OS's own answer to whether the listener is enabled.
     *
     * Needed because `allow_listener`/`disallow_listener` return as soon as the command is
     * dispatched, not when the setting has been written — so a scenario that acts on the next line
     * can read the state it was trying to change, and then reports the product as wrong.
     */
    fun notificationListenerAllowed(): Boolean =
        run("shell", "settings", "get", "secure", "enabled_notification_listeners")
            .contains(NOTIFICATION_LISTENER)

    /**
     * Posts a notification from the shell package, so the listener has something real to record.
     *
     * It arrives attributed to `com.android.shell` rather than to a messaging app, which is
     * exactly right for what is under test: the log stores whatever posted it, and the scenario
     * asserts on the round trip, not on who sent it.
     */
    fun postNotification(tag: String, title: String, text: String) {
        run("shell", "cmd", "notification", "post", "-t", shellQuote(title), shellQuote(tag), shellQuote(text))
    }

    /**
     * Whether the DNS tunnel is really up, asked of the kernel rather than of the app.
     *
     * The app publishes its own opinion (`webFilterOn`), and the whole reason a scenario runs on
     * a device is that the two can differ: `establish()` can be refused, another VPN can take
     * the slot, and a filter that is not filtering looks identical from the inside.
     */
    fun tunnelUp(): Boolean = run("shell", "ip", "addr", "show", "tun0").contains(TUN_ADDRESS)

    /**
     * Every package the OS reports suspended for the main user, from ONE package dump. The
     * question a release has to answer is not "is the fixture free" but "is anything still held"
     * — a package nobody named is exactly the one nothing would ever unsuspend again.
     */
    fun suspendedPackages(): Set<String> = packagesWhere("suspended=true")

    /** Same, for packages hidden from the user (a different knob with the same effect). */
    fun hiddenPackages(): Set<String> = packagesWhere("hidden=true")

    private fun packagesWhere(userStateFlag: String): Set<String> {
        val header = Regex("^\\s*Package \\[([^\\]]+)\\]")
        var current = ""
        val found = mutableSetOf<String>()
        for (line in run("shell", "dumpsys", "package", "packages").lineSequence()) {
            val match = header.find(line)
            if (match != null) {
                current = match.groupValues[1]
                continue
            }
            if (current.isNotEmpty() && line.trimStart().startsWith("User 0:") && userStateFlag in line) {
                found += current
            }
        }
        return found
    }

    /** The global private-DNS mode ("off", "opportunistic", "hostname"), or "" when unset. */
    fun privateDnsMode(): String =
        run("shell", "settings", "get", "global", "private_dns_mode").trim().takeIf { it != "null" }.orEmpty()

    /** The package the OS has pinned as the always-on VPN, or "" for none. */
    fun alwaysOnVpnPackage(): String =
        run("shell", "dumpsys", "device_policy")
            .lineSequence()
            .firstOrNull { "mAlwaysOnVpnPackage=" in it }
            ?.substringAfter("mAlwaysOnVpnPackage=")
            ?.trim()
            ?.takeIf { it != "null" }
            .orEmpty()

    /**
     * This phone's default browser, as the platform itself resolves one: a `http:` URI with no
     * host at all, so the answer is a browser and not every app that happens to claim a link.
     * "" when the device has none, which is a reason to skip a scenario rather than fail it.
     */
    fun defaultBrowser(): String =
        run(
            "shell", "cmd", "package", "resolve-activity", "--brief",
            "-a", "android.intent.action.VIEW", "-c", "android.intent.category.BROWSABLE", "-d", "http:",
        )
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { "/" in it && !it.startsWith("priority=") }
            ?.substringBefore('/')
            .orEmpty()

    /**
     * This phone's messaging app, as the platform resolves one — the same call the product makes
     * (see `AppInventory.reachOutPackages`). "" when there is none.
     */
    fun messagingApp(): String =
        run("shell", "cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.SENDTO", "-d", "sms:")
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { "/" in it && !it.startsWith("priority=") }
            ?.substringBefore('/')
            .orEmpty()

    fun installBlocked(): Boolean =
        userRestrictions().substringAfter("Device policy restrictions:", "")
            .substringBefore("Effective restrictions:")
            .contains("no_install_apps")

    fun install(apkPath: String): String = run("install", "-r", apkPath)

    /** Installs as if from Play, which is what Android 15's archiving needs of an app's installer. */
    fun installAsPlay(apkPath: String): String = run("install", "-r", "-i", "com.android.vending", apkPath)

    /** Archives [pkg] the way Play does on a full phone: the app goes, its data and icon stay (Android 15). */
    fun archive(pkg: String): String = run("shell", "pm", "archive", pkg)

    /** The device's API level. */
    fun sdk(): Int = run("shell", "getprop", "ro.build.version.sdk").trim().toIntOrNull() ?: 0

    fun uninstall(pkg: String): String = run("uninstall", pkg)

    /**
     * Gets [pkg] off the device and does not return until it is gone.
     *
     * Every seed broadcast is asynchronous — `am broadcast` returns when the receiver was
     * *dispatched*, not when it finished — so lifting an uninstall block and immediately
     * uninstalling races, and losing that race leaves the next scenario starting on a device
     * with a package it was promised would not be there. Retrying until the state is real is
     * the only honest way to clean up over adb.
     */
    fun ensureRemoved(pkg: String, timeoutMs: Long = 20_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isInstalled(pkg)) return
            unblockUninstall(pkg)
            uninstall(pkg)
            Thread.sleep(500)
        }
        check(!isInstalled(pkg)) { "could not remove $pkg from the device" }
    }

    /**
     * Makes the host's [port] answer on the device's own loopback, over the adb transport.
     *
     * The device then reaches the relay without involving its network stack at all — which is
     * the difference between a suite that survives the emulator losing its Wi-Fi interface and
     * one that spends its time diagnosing that.
     */
    fun reversePort(port: Int) {
        reversePort(devicePort = port, hostPort = port)
    }

    /**
     * The asymmetric form: the device keeps knocking on [devicePort] while the host answers on
     * [hostPort].
     *
     * What it buys is a relay that can be taken away and brought back WITHOUT the child being told
     * anything — the address it holds never changes, only what is behind it. Re-binding the same
     * host port instead does not work: a listener whose connections have just been cut cannot be
     * re-created for as long as those linger, which is exactly the moment a scenario about an
     * outage needs it (see OutageScenarioTest).
     */
    fun reversePort(devicePort: Int, hostPort: Int) {
        run("reverse", "tcp:$devicePort", "tcp:$hostPort")
    }

    fun clearReverse(port: Int) {
        runCatching { run("reverse", "--remove", "tcp:$port") }
    }

    /** Puts a fix under the device, so "locate now" has something to find. */
    fun setLocation(latitude: Double, longitude: Double) {
        // The console takes longitude first, which is the opposite of how everyone says it.
        run("emu", "geo", "fix", longitude.toString(), latitude.toString())
    }

    fun clearLogcat() {
        run("logcat", "-c")
    }

    fun logcat(): String = run("logcat", "-d")

    /** Lines the app itself wrote, which is where its own reasoning is visible. */
    fun walcottLog(): List<String> =
        logcat().lineSequence().filter { "Walcott" in it }.toList()

    // --- Plumbing ---

    /** The tun's own address (see WalcottVpnService.TUN_ADDR): what proves it is OUR tunnel. */
    private val TUN_ADDRESS = "10.111.222.1"

    private fun base64(text: String): String =
        java.util.Base64.getEncoder().encodeToString(text.toByteArray())

    fun run(vararg args: String): String {
        val command = buildList {
            add(adb)
            if (serial != null) { add("-s"); add(serial) }
            addAll(args)
        }
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(ADB_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IllegalStateException("adb timed out: ${command.joinToString(" ")}")
        }
        return output
    }

    companion object {
        const val PACKAGE = "es.makensi.android.walcott"

        /** The channel the closing warnings and the opening banner are posted on. */
        const val TIME_WARNING_CHANNEL = "walcott_time_warning"

        /** The un-dismissable "Walcott is protecting this device" one. */
        const val ONGOING_CHANNEL = "walcott_enforcement_quiet"
        private const val ADB_TIMEOUT_SEC = 120L

        /** How many times `dpm set-device-owner` is tried before the suite gives up. */
        private const val REPROVISION_ATTEMPTS = 3

        /** What the seed receiver logs once a `mode reset` has actually been written. */
        private const val RESET_MARKER = "WalcottSeed: identity reset"
        private const val CHANGE_MODE_MARKER = "WalcottSeed: device mode changed"
        private const val EXTRA_CLEARED_MARKER = "WalcottSeed: extra time cleared"

        /** Flattened component of the notification listener declared in the app's manifest. */
        private const val NOTIFICATION_LISTENER =
            "$PACKAGE/$PACKAGE.notifications.WalcottNotificationListener"

        /** The SDK's adb if it isn't on PATH, which it usually isn't on a dev box. */
        private fun defaultAdb(): String {
            val home = System.getProperty("user.home")
            val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT") ?: "$home/Android/Sdk"
            val candidate = java.io.File("$sdk/platform-tools/adb")
            return if (candidate.canExecute()) candidate.absolutePath else "adb"
        }
    }
}
