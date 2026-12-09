package es.makensi.android.walcott.rules

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Duration

/** Two apps on one screen spend their own time each, and the phone's day once. */
class ScreenTimeOverlapTest {

    private val minutes = { m: Long -> Duration.ofMinutes(m) }

    @Test
    fun `the shared seconds come off the day's total`() {
        val usage = mapOf("com.game" to minutes(30), "com.video" to minutes(30), ScreenTime.OVERLAP to minutes(30))
        assertEquals(minutes(30), ScreenTime.of(usage))
    }

    @Test
    fun `without sharing the total is the sum`() {
        assertEquals(minutes(50), ScreenTime.of(mapOf("com.game" to minutes(30), "com.video" to minutes(20))))
    }

    @Test
    fun `the correction is never a negative day`() {
        assertEquals(Duration.ZERO, ScreenTime.of(mapOf(ScreenTime.OVERLAP to minutes(5))))
    }

    @Test
    fun `the correction is not an app`() {
        val usage = mapOf("com.game" to minutes(30), ScreenTime.OVERLAP to minutes(10))
        assertEquals(mapOf("com.game" to minutes(30)), ScreenTime.apps(usage))
    }

    @Test
    fun `a total is spent at the real time, not the double-counted one`() {
        val cfg = FamilyConfig(version = 1, dailyScreenBudget = DayType.entries.associateWith { minutes(60) })
        val now = java.time.LocalDateTime.of(2026, 3, 2, 17, 0)
        val usage = mapOf("com.game" to minutes(40), "com.video" to minutes(40), ScreenTime.OVERLAP to minutes(30))
        // 50 minutes of phone, not 80.
        assertEquals(
            Verdict.AllowedWithBudget(minutes(10)),
            RuleEngine.evaluate(cfg, "com.game", now, usage),
        )
    }
}
