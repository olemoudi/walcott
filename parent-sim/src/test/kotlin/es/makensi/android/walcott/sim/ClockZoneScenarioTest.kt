package es.makensi.android.walcott.sim

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A time zone picked by hand moves the clock the rules are read on — thirteen hours forward is a
 * morning with no bedtime in it — and the wall clock not at all, so nothing that watched the wall
 * clock saw it. The phone now fails closed on it like on a moved clock, and opens again when the
 * zone is put back.
 *
 * Zone and automatic-zone setting are put back afterwards whatever happens: a suite that leaves an
 * emulator in Kiritimati is a suite whose every later schedule scenario is about the wrong hour.
 */
class ClockZoneScenarioTest : DeviceScenario() {

    private lateinit var app: String
    private var originalZone = ""
    private var originalAutoZone = ""

    @AfterEach
    fun restore() {
        if (originalZone.isNotBlank()) runCatching { device.run("shell", "cmd", "alarm", "set-timezone", originalZone) }
        if (originalAutoZone.isNotBlank() && originalAutoZone != "null") {
            runCatching { device.run("shell", "settings", "put", "global", "auto_time_zone", originalAutoZone) }
        }
        if (::app.isInitialized) runCatching { device.ensureRemoved(app) }
    }

    @Test
    fun `a time zone picked by hand closes the phone, and putting it back opens it`() {
        app = installFixtureApp(Fixture.STARTABLE)
        // Any rule about WHEN makes the phone depend on its clock; a generous budget is one that
        // closes nothing by itself.
        parent.pushPolicy(PolicyJson.build(version = 2, dailyMinutes = mapOf(app to 600)))
        childEventuallyReports { it.appliedPolicyVersion >= parent.currentVersion() }
        awaitDevice("the app open on a clock nobody touched") { !device.isSuspended(app) }

        originalZone = device.run("shell", "getprop", "persist.sys.timezone").trim()
        originalAutoZone = device.run("shell", "settings", "get", "global", "auto_time_zone").trim()
        // The zone the phone takes as right is the one it last saw while the zone came from the
        // network; a few awake seconds with automatic zone on make that the zone in hand now,
        // whatever an earlier scenario left it believing.
        device.run("shell", "settings", "put", "global", "auto_time_zone", "1")
        device.keepAwake()
        Thread.sleep(ANCHOR_SETTLE_MS)
        val home = device.run("shell", "getprop", "persist.sys.timezone").trim().ifBlank { "Etc/UTC" }
        val far = if (home == "Pacific/Kiritimati") "Pacific/Pago_Pago" else "Pacific/Kiritimati"

        device.run("shell", "settings", "put", "global", "auto_time_zone", "0")
        device.keepAwake()
        device.run("shell", "cmd", "alarm", "set-timezone", far)
        awaitDevice("the phone shut once its zone was moved by hand", timeoutMs = APPLY_TIMEOUT_MS) {
            device.nudgeAwake()
            device.isSuspended(app)
        }
        val reported = childEventuallyReports { kotlin.math.abs(it.clockSkewMs) >= FIFTEEN_MINUTES_MS }
        assertTrue(kotlin.math.abs(reported.clockSkewMs) >= FIFTEEN_MINUTES_MS, "the parent was not told the clock moved")

        device.run("shell", "cmd", "alarm", "set-timezone", home)
        awaitDevice("the phone open again once the zone was put back", timeoutMs = APPLY_TIMEOUT_MS) {
            device.nudgeAwake()
            !device.isSuspended(app)
        }
    }

    @Test
    fun `a zone set by the network is travel, not tampering`() {
        app = installFixtureApp(Fixture.STARTABLE)
        parent.pushPolicy(PolicyJson.build(version = 2, dailyMinutes = mapOf(app to 600)))
        childEventuallyReports { it.appliedPolicyVersion >= parent.currentVersion() }
        originalZone = device.run("shell", "getprop", "persist.sys.timezone").trim()
        originalAutoZone = device.run("shell", "settings", "get", "global", "auto_time_zone").trim()
        val far = if (originalZone == "Pacific/Kiritimati") "Pacific/Pago_Pago" else "Pacific/Kiritimati"

        // Automatic time zone on: whatever moved the zone, the phone takes it as where it is.
        device.run("shell", "settings", "put", "global", "auto_time_zone", "1")
        device.keepAwake()
        device.run("shell", "cmd", "alarm", "set-timezone", far)
        assertDeviceNever("a phone with automatic time zone was shut for changing zone", windowMs = 20_000) {
            device.nudgeAwake()
            device.isSuspended(app)
        }
    }

    private companion object {
        const val APPLY_TIMEOUT_MS = 60_000L
        const val FIFTEEN_MINUTES_MS = 15 * 60 * 1000L

        /** Longer than one slow enforcement tick (15 s), which is when the zone is looked at. */
        const val ANCHOR_SETTLE_MS = 20_000L
    }
}
