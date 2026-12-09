package es.makensi.android.walcott.data

import es.makensi.android.walcott.rules.ExtraTime
import es.makensi.android.walcott.rules.ScreenTime
import es.makensi.android.walcott.sync.UsageEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset

/** The parent reads the phone's own count of the day, not the sum of its apps. */
class ScreenTotalReportTest {

    private val minutes = { m: Long -> Duration.ofMinutes(m) }

    @Test
    fun `a video over a game is one day's use, not two`() {
        val apps = mapOf("com.game" to minutes(40), "com.video" to minutes(40))
        val forRules = ChildStats.usageForRules(apps, screenTotalSeconds = 50 * 60L)
        assertEquals(minutes(50), ScreenTime.of(forRules))
        assertEquals(minutes(40), forRules["com.game"], "each app keeps its own time")
    }

    @Test
    fun `a capped list still adds up to the phone's count`() {
        val apps = mapOf("com.game" to minutes(40))
        assertEquals(minutes(70), ScreenTime.of(ChildStats.usageForRules(apps, screenTotalSeconds = 70 * 60L)))
    }

    @Test
    fun `an older phone that does not say is summed as before`() {
        val apps = mapOf("com.game" to minutes(40), "com.video" to minutes(40))
        assertSame(apps, ChildStats.usageForRules(apps, screenTotalSeconds = -1))
    }

    @Test
    fun `the phone limit line reads the phone's count`() {
        val now = LocalDateTime.of(2026, 3, 2, 17, 0)
        val nowMs = now.toInstant(ZoneOffset.UTC).toEpochMilli()
        val usage = listOf(UsageEntry("com.game", 2400), UsageEntry("com.video", 2400))
        val day = now.toLocalDate().toEpochDay()
        assertEquals(
            minutes(50),
            ChildStats.usedTodayOn(ExtraTime.ALL_APPS, usage, day, 0, nowMs, now, screenTotalSeconds = 3000),
        )
        assertEquals(minutes(80), ChildStats.usedTodayOn(ExtraTime.ALL_APPS, usage, day, 0, nowMs, now))
        assertEquals(minutes(40), ChildStats.usedTodayOn("com.game", usage, day, 0, nowMs, now, screenTotalSeconds = 3000))
    }
}
