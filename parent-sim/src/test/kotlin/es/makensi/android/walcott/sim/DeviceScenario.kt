package es.makensi.android.walcott.sim

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag

/**
 * Base for the scenarios that need a real child.
 *
 * Each test gets a brand new family: fresh keys, fresh topic, fresh relay port. That costs a
 * pairing per test and buys the thing that matters — no state carried between scenarios, so a
 * failure is about the case it names and not about what ran before it.
 *
 * Prerequisites, checked rather than assumed: an emulator attached, the debug build installed,
 * and Device Owner provisioned (the half of the product that suspends packages and blocks
 * installs does not exist without it). Missing any of them SKIPS rather than fails — a red
 * suite should mean the product is wrong, not that nobody plugged a phone in.
 */
@Tag("e2e")
abstract class DeviceScenario {

    protected lateinit var relay: MockRelay
    protected lateinit var parent: ParentSim
    protected val device = ChildDevice()

    /** The child's own device id, learned from its first check-in. */
    protected lateinit var deviceId: String

    @BeforeEach
    fun pairFreshFamily() {
        // Said out loud as well as assumed: a skipped assumption carries no message through
        // Gradle's report, so a suite that quietly skipped 33 scenarios looks like a suite that
        // passed. If the device is not ready, the run should say so where someone will read it.
        precondition("a device is attached", device.isAvailable())
        precondition("es.makensi.android.walcott is installed", device.isWalcottInstalled())
        // Promised by the KDoc above for as long as this class has existed, and never actually
        // checked: a device that lost Device Owner (a destructive scenario that could not
        // re-provision) made every scenario FAIL with a message about the product — "never
        // checked in", "never suspended" — rather than skip with one about the device.
        precondition(
            "es.makensi.android.walcott is Device Owner (dpm set-device-owner — see parent-sim/README.md)",
            device.isDeviceOwner(),
        )
        // Before anything else, and every time: the enforcement loop parks while the screen is off,
        // so an emulator that dozed off half an hour into a run evaluates no rules at all and every
        // scenario about a schedule or a budget times out waiting for a suspension nothing was even
        // going to attempt. It reads as a product that stopped enforcing, and it cost an hour once.
        device.keepAwake()
        // And unlocked, which is a different thing and a worse failure. A locked phone has no
        // mounted app data, so the seed receiver never runs and every scenario dies identically
        // at the pairing below — reported as a product that stopped checking in. Nothing here can
        // type a PIN, so this says what is wrong and skips.
        device.dismissSwipeKeyguard()
        precondition("the device is unlocked (a PIN-locked phone has no app data to talk to)", device.userUnlocked())
        // And able to count screen time. Without it every budget fails closed, so a suite of
        // scenarios about limits would be measuring a device that cannot measure anything (see
        // ChildDevice.ensureUsageAccess). Granted rather than asserted: it is one adb call, and a
        // precondition that only ever skips leaves the same hole it names.
        device.ensureUsageAccess()
        precondition("usage access is granted", device.usageAccessGranted())
        relay = MockRelay().start()
        // The device reaches the relay over `adb reverse`, on its own loopback, so none of this
        // depends on the emulator's network stack — the part that vanishes under a long run.
        device.reversePort(relay.port)
        parent = ParentSim(relay.localUrl, advertisedRelay = relay.loopbackUrl).start()

        // Leave the device the way a scenario expects to find it: no family, no restrictions.
        // The policy goes first — a leftover install block would refuse the next `adb install`
        // and, worse, would make an unrelated scenario fail for a reason it never mentions.
        device.seedPolicy(PolicyJson.minimal())
        // And no extra time from anything that ran before: it lives in Room until midnight, so
        // an hour a schedule scenario granted the FIRST fixture left every later zero-minute
        // budget on that fixture an hour of allowance — which read as a phone that had stopped
        // enforcing, on the destructive suite first of all.
        device.clearExtra()
        // Nor any app another scenario approved: an approval lives a week and outlasts a re-pair,
        // and a fixture approved once would be "approved" in every scenario after it.
        device.clearApprovals()
        // Wait for it to be real before going on: a seed broadcast returns when the receiver was
        // dispatched, not when the OS has acted, and a scenario that starts while the previous
        // one's install block is still armed fails on its first `adb install` for no reason of
        // its own.
        val deadline = System.currentTimeMillis() + 20_000
        while (device.installBlocked() && System.currentTimeMillis() < deadline) Thread.sleep(250)
        // Wipe and pair in one broadcast: as two, the wipe can land after the pairing and
        // leave a device that believes it is paired and never speaks.
        device.pairFresh(parent.pairingFor(childId = CHILD_ID, childName = CHILD_NAME))
        deviceId = awaitFirstCheckIn()
    }

    /**
     * The first check-in, nudged rather than waited out.
     *
     * A pairing publish can be lost to a socket that has not finished coming up — after a
     * network repair, most reliably. The product heals exactly that with its periodic re-emit,
     * fifteen minutes later; a scenario asks for the same thing now. Nothing is being papered
     * over: the scenarios still assert on real behaviour, this only gets them to the starting
     * line the way the product itself would.
     */
    private fun awaitFirstCheckIn(): String {
        repeat(CHECK_IN_ATTEMPTS) {
            val found = runCatching {
                parent.awaitChild(timeoutMs = 15_000) { it.childId == CHILD_ID }
            }.getOrNull()
            if (found != null) return found.deviceId
            device.publish()
        }
        throw AssertionError("the device never checked in after pairing")
    }

    private fun precondition(what: String, holds: Boolean) {
        if (!holds) println("SKIPPING: $what — not true right now")
        assumeTrue(holds, what)
    }

    @AfterEach
    fun tearDownFamily() {
        // Restrictions are the one thing that outlives the app's own state and can break the
        // NEXT run before it starts, so they come off explicitly rather than by being forgotten.
        runCatching { device.seedPolicy(PolicyJson.minimal()) }
        runCatching { device.clearReverse(relay.port) }
        runCatching { parent.stop() }
        runCatching { relay.stop() }
    }

    /** Waits for the child to report something, forcing a publish rather than idling for one. */
    protected fun childReports(
        timeoutMs: Long = ParentSim.DEFAULT_TIMEOUT_MS,
        predicate: (es.makensi.android.walcott.sync.ChildSnapshot) -> Boolean,
    ): es.makensi.android.walcott.sync.ChildSnapshot {
        device.publish()
        return parent.awaitChild(timeoutMs, predicate)
    }

    /**
     * Keeps asking the child to say its current state until [predicate] holds.
     *
     * Not every change the child records reaches the parent promptly: a wall entry, for
     * instance, bumps the version but its publish is deliberately throttled, so a burst of them
     * costs one message rather than ten. Waiting passively for that means waiting out the
     * throttle — or, if nothing else changes, the next re-emit. Asking repeatedly is what a
     * scenario wants: it is the child's own state either way.
     */
    protected fun childEventuallyReports(
        timeoutMs: Long = 60_000,
        predicate: (es.makensi.android.walcott.sync.ChildSnapshot) -> Boolean,
    ): es.makensi.android.walcott.sync.ChildSnapshot {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            parent.children.values.firstOrNull(predicate)?.let { return it }
            // Awake before asking: what the child reports about the rules is decided by a loop
            // that does not run while the screen is off (see awaitDevice).
            device.nudgeAwake()
            device.publish()
            runCatching { parent.awaitChild(timeoutMs = 4_000, predicate = predicate) }
                .getOrNull()?.let { return it }
        }
        throw AssertionError("the child never reported the expected state within ${timeoutMs}ms")
    }

    /**
     * Waits for something to become true ON THE DEVICE — the OS's answer, not the app's claim
     * about it. Asserting through `dumpsys` is the difference between "we asked for a package to
     * be suspended" and "it is suspended", and the whole reason a scenario runs on a device.
     */
    protected fun awaitDevice(what: String, timeoutMs: Long = 30_000, probe: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (probe()) return
            // Keep the phone awake while waiting on it. The enforcement loop PARKS while the
            // screen is off, so a doze halfway through this wait means the device is not deciding
            // anything — and the timeout that follows reads as a product that stopped enforcing.
            device.nudgeAwake()
            Thread.sleep(1_000)
        }
        throw AssertionError("device never reached: $what (within ${timeoutMs}ms)")
    }

    /**
     * Puts a real third-party app on the device and answers its package name.
     *
     * A freshly wiped emulator has none — Walcott leaves itself off the list it offers up to be
     * blocked, and everything else is a system package. So any scenario about "the apps on this
     * phone" has to supply one rather than assume one, or it is testing an empty list.
     */
    protected fun installFixtureApp(which: Fixture = Fixture.FIRST): String {
        val url = requireNotNull(javaClass.classLoader.getResource(which.apk)) { "missing ${which.apk}" }
        val result = device.install(java.io.File(url.toURI()).absolutePath)
        check(result.contains("Success")) { "could not install ${which.apk}: $result" }
        return which.pkg
    }

    /**
     * The same fixture, but recorded into the install baseline before it is handed to a scenario
     * that will block installs.
     *
     * The fixture is an UNAPPROVED app (see [Fixture]); the install guard's whole job is to
     * quarantine one of those that appears while installs are blocked. So a scenario that both
     * blocks installs AND expects the fixture to sit there suspended by a rule is racing: if the
     * installs-block policy lands before a reconcile has taken the freshly-installed app into the
     * baseline, the guard suspends and UNINSTALLS it out from under the rule, and the wait for
     * "the app suspended by its rules" times out on an app that is no longer there. Reconciling
     * while installs are still open (they are, right after a fresh pair) makes the app part of
     * "what this phone always had", which the guard never touches.
     */
    protected fun installBaselineFixture(which: Fixture = Fixture.FIRST): String {
        val pkg = installFixtureApp(which)
        device.reconcileInstalls()
        return pkg
    }

    /** The throwaway apps in test resources (see their README). */
    protected enum class Fixture(val apk: String, val pkg: String, val label: String) {
        FIRST("unapproved-app.apk", "com.sneaky.notapproved", "Sneaky Game"),
        SECOND("second-unapproved-app.apk", "com.sneaky.second", "Second Sneak"),

        /**
         * The one that can actually be put on screen, for the rules that only mean anything
         * about the app a child is LOOKING at. The other two declare a launcher activity that
         * could never start, which is enough to be classified and blocked and no use at all to
         * a scenario about warnings.
         */
        STARTABLE("startable-app.apk", "com.sneaky.startable", "Startable Toy"),
    }

    /**
     * The state a released phone has to be in, asked of the OS rather than of the app: nothing
     * suspended or hidden by anyone, no always-on VPN and no tunnel, private DNS not pinned to a
     * resolver — and the app's own last word on the handback agreeing (see DeviceHandback, which
     * asks the system the same questions from the inside and names what it could not undo).
     * Callers clear logcat before starting the release, so that last word is this release's.
     */
    protected fun assertHandedBack() {
        org.junit.jupiter.api.Assertions.assertEquals(
            emptySet<String>(), device.suspendedPackages(), "packages still suspended after the release",
        )
        org.junit.jupiter.api.Assertions.assertEquals(
            emptySet<String>(), device.hiddenPackages(), "packages still hidden after the release",
        )
        org.junit.jupiter.api.Assertions.assertEquals("", device.alwaysOnVpnPackage(), "an always-on VPN is still pinned")
        org.junit.jupiter.api.Assertions.assertFalse(device.tunnelUp(), "the filter's tunnel is still up")
        org.junit.jupiter.api.Assertions.assertNotEquals(
            "hostname", device.privateDnsMode(), "private DNS is still pinned to a resolver",
        )
        org.junit.jupiter.api.Assertions.assertTrue(
            device.walcottLog().any { "handback: everything came off cleanly" in it },
            "the app did not report a clean handback (see its log for what it could not give back)",
        )
    }

    /** Asserts the device does NOT reach [what] while the window lasts. */
    protected fun assertDeviceNever(what: String, windowMs: Long = 8_000, probe: () -> Boolean) {
        val deadline = System.currentTimeMillis() + windowMs
        while (System.currentTimeMillis() < deadline) {
            if (probe()) throw AssertionError("device reached a state it must not: $what")
            // Awake for the same reason as awaitDevice, and here it matters more: a dozing phone
            // reaches no state at all, so this would pass without having tested anything.
            device.nudgeAwake()
            Thread.sleep(1_000)
        }
    }

    companion object {
        const val CHILD_ID = "sim-child"
        const val CHILD_NAME = "Sim Child"

        /** Nudges before giving up on a first check-in (see [awaitFirstCheckIn]). */
        const val CHECK_IN_ATTEMPTS = 3
    }
}
