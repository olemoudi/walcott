package es.makensi.android.walcott.rules

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * A spent day's total shuts what the phone cannot suspend, exactly as bedtime does: the browsers
 * lose their DNS at once and anything else that keeps going is caught lingering. The parent's
 * screen promises that every app spends the same clock, and the apps a total was failing on were
 * the preinstalled ones the phone does not manage.
 */
class ScreenBudgetCurfewTest {

    private val browsers = setOf("com.android.chrome")
    private val dialer = "com.android.dialer"
    private val messages = "com.google.android.apps.messaging"
    private val bus = "com.bus.timetable"

    /** A Monday afternoon: no bedtime, no window. */
    private val afternoon = LocalDateTime.of(2026, 3, 2, 17, 0)

    private fun config(
        total: Duration? = Duration.ofHours(2),
        bedtime: TimeWindow? = null,
    ) = FamilyConfig(
        version = 1,
        dailyScreenBudget = total?.let { t -> DayType.entries.associateWith { t } }.orEmpty(),
        bedtime = bedtime?.let { w -> DayType.entries.associateWith { w } }.orEmpty(),
        essentialPackages = setOf(dialer),
        reachOutPackages = setOf(messages),
        perAppPolicies = mapOf(bus to AppPolicy(unlimited = true)),
    )

    private fun used(hours: Long) = mapOf("com.google.android.youtube" to Duration.ofHours(hours))

    @Test
    fun `a spent total shuts the unmanaged apps like bedtime`() {
        val cfg = config()
        assertEquals(BlockReason.SCREEN_BUDGET, RuleEngine.shutForUnmanaged(cfg, afternoon, used(2)))
        val standing = Curfew.standing(cfg, browsers, afternoon, usageToday = used(2))
        assertTrue(standing.windowOpen)
        assertEquals(browsers, standing.packages, "the browser loses its DNS the moment the day is spent")
    }

    @Test
    fun `time left on the total shuts nothing`() {
        val cfg = config()
        assertNull(RuleEngine.shutForUnmanaged(cfg, afternoon, used(1)))
        assertFalse(Curfew.standing(cfg, browsers, afternoon, usageToday = used(1)).windowOpen)
    }

    @Test
    fun `extra time widens the day for the unmanaged apps too`() {
        val cfg = config()
        val extra = mapOf(ExtraTime.ALL_APPS to Duration.ofMinutes(30))
        assertNull(RuleEngine.shutForUnmanaged(cfg, afternoon, used(2), extra))
    }

    @Test
    fun `no total, no closing however much was used`() {
        assertNull(RuleEngine.shutForUnmanaged(config(total = null), afternoon, used(10)))
    }

    @Test
    fun `what the total never reaches is spared, as are the phone and the messaging app`() {
        val cfg = config()
        val exempt = RuleEngine.unmanagedExemptions(cfg, afternoon, used(2))
        assertEquals(setOf(bus), exempt, "an app marked never-limit is outside the total")
        val cut = Curfew.standing(cfg, browsers + dialer + messages + bus, afternoon, usageToday = used(2))
        assertEquals(browsers, cut.packages)
        // The observed half arrives already spared by the loop (see Curfew.spared); what the
        // standing half adds is the total's own exemption.
        assertEquals(browsers + "com.oem.video", cut.with(setOf("com.oem.video", bus)))
    }

    @Test
    fun `at bedtime the bedtime decides what stays open, not the total`() {
        val cfg = config(bedtime = TimeWindow(LocalTime.of(16, 0), LocalTime.of(7, 0)))
        assertEquals(BlockReason.BEDTIME, RuleEngine.shutForUnmanaged(cfg, afternoon, used(2)))
        assertEquals(emptySet<String>(), RuleEngine.unmanagedExemptions(cfg, afternoon, used(2)))
    }

    @Test
    fun `the clock alone still answers without counters`() {
        // The standing half asked with no counters (a caller that has none) is the old question.
        val cfg = config()
        assertFalse(Curfew.standing(cfg, browsers, afternoon).windowOpen)
    }

    @Test
    fun `a rescue opens a spent day too`() {
        val standing = Curfew.standing(config(), browsers, afternoon, rescued = true, usageToday = used(3))
        assertFalse(standing.windowOpen)
        assertEquals(emptySet<String>(), standing.with(setOf("com.oem.video")))
    }

    @Test
    fun `maps keep working when only the total is spent, not at bedtime`() {
        val maps = "com.google.android.apps.maps"
        val total = config()
        assertTrue(maps in RuleEngine.unmanagedExemptions(total, afternoon, used(2), navigation = setOf(maps)))
        val standing = Curfew.standing(total, browsers + maps, afternoon, usageToday = used(2), navigation = setOf(maps))
        assertEquals(browsers, standing.packages, "the browser goes, the maps stay")
        assertEquals(browsers, standing.with(setOf(maps)), "and lingering on the way home does not cut them either")

        val night = config(bedtime = TimeWindow(LocalTime.of(16, 0), LocalTime.of(7, 0)))
        assertFalse(maps in RuleEngine.unmanagedExemptions(night, afternoon, used(2), navigation = setOf(maps)))
    }
}
