package dev.walcott.rules

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * When a phone whose screen is off has to wake up and close something: music started before
 * bedtime must stop at bedtime, not when the next heartbeat happens to come round.
 */
class NextClosingTest {

    // A Wednesday (a school day), seconds in on purpose.
    private val wednesday: LocalDateTime = LocalDateTime.of(2026, 3, 4, 19, 0, 37)
    private val music = "com.music"
    private val game = "com.game"

    private fun config(
        perApp: Map<String, AppPolicy> = emptyMap(),
        bedtime: TimeWindow? = null,
        windows: List<TimeWindow> = emptyList(),
        weekendBudget: Duration? = null,
        calendar: SchoolCalendar = SchoolCalendar(),
    ) = FamilyConfig(
        version = 1,
        perAppPolicies = perApp,
        bedtime = bedtime?.let { w -> DayType.entries.associateWith { w } }.orEmpty(),
        blockedWindows = if (windows.isEmpty()) emptyMap() else DayType.entries.associateWith { windows },
        defaultAppBudget = weekendBudget?.let { mapOf(DayType.WEEKEND to it) }.orEmpty(),
        calendar = calendar,
    )

    @Test
    fun `nothing open means nothing to close`() {
        assertNull(CloseWatch.nextClosing(config(), emptySet(), wednesday))
    }

    @Test
    fun `bedtime is the minute the music stops`() {
        val cfg = config(bedtime = TimeWindow(LocalTime.of(21, 0), LocalTime.of(7, 0)))
        assertEquals(wednesday.toLocalDate().atTime(21, 0), CloseWatch.nextClosing(cfg, setOf(music), wednesday))
    }

    @Test
    fun `an app's own window closes it, and only it is asked about`() {
        val cfg = config(
            perApp = mapOf(game to AppPolicy(blockedWindows = DayType.entries.associateWith { listOf(TimeWindow(LocalTime.of(20, 0), LocalTime.of(22, 0))) })),
        )
        assertEquals(wednesday.toLocalDate().atTime(20, 0), CloseWatch.nextClosing(cfg, setOf(music, game), wednesday))
    }

    @Test
    fun `a family screen-free window closes everything`() {
        val cfg = config(windows = listOf(TimeWindow(LocalTime.of(19, 30), LocalTime.of(20, 0))))
        assertEquals(wednesday.toLocalDate().atTime(19, 30), CloseWatch.nextClosing(cfg, setOf(music), wednesday))
    }

    @Test
    fun `an app the window leaves open is not a reason to wake`() {
        val cfg = config(
            windows = listOf(TimeWindow(LocalTime.of(19, 30), LocalTime.of(20, 0), allowedPackages = setOf(music))),
        )
        assertEquals(
            wednesday.toLocalDate().plusDays(1).atStartOfDay(),
            CloseWatch.nextClosing(cfg, setOf(music), wednesday),
            "nothing closes today, so the loop asks again at midnight",
        )
    }

    @Test
    fun `a budget spent by a change of day type closes at the change`() {
        // From Friday 16:00 the weekend rules apply, and the weekend budget is already spent.
        val friday = LocalDateTime.of(2026, 3, 6, 15, 0)
        val cfg = config(
            weekendBudget = Duration.ofMinutes(30),
            calendar = SchoolCalendar(weekendStartsFriday = LocalTime.of(16, 0)),
        )
        val usage = mapOf(game to Duration.ofHours(1))
        assertEquals(friday.withHour(16), CloseWatch.nextClosing(cfg, setOf(game), friday, usage))
    }
}
