package es.makensi.android.walcott.rules

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * One-off bedtime changes on the nights that are not like the others: a bedtime that starts
 * after midnight, and the nights where the day type changes under the child (a school Thursday
 * into a school Friday, a school Friday into a weekend Saturday, a weekend Sunday into a school
 * Monday), each with its own bedtime per day type.
 *
 * The question is always the same: is the phone shut at this minute? Asked through
 * [RuleEngine.deviceWideBlock], which is what the enforcement loop and the DNS curfew act on.
 */
class BedtimeNightsTest {

    // 2026-03-02 is a Monday.
    private val monday = LocalDate.of(2026, 3, 2)
    private val tuesday = monday.plusDays(1)
    private val thursday = LocalDate.of(2026, 3, 5)
    private val friday = thursday.plusDays(1)
    private val saturday = thursday.plusDays(2)
    private val sunday = thursday.plusDays(3)
    private val nextMonday = thursday.plusDays(4)

    private fun window(from: String, to: String) = TimeWindow(LocalTime.parse(from), LocalTime.parse(to))

    private fun config(
        school: TimeWindow,
        weekend: TimeWindow = school,
        exception: TodayException = TodayException(),
    ) = FamilyConfig(
        version = 1,
        bedtime = mapOf(DayType.SCHOOL to school, DayType.WEEKEND to weekend, DayType.HOLIDAY to weekend),
        todayException = exception,
    )

    private fun shut(cfg: FamilyConfig, date: LocalDate, time: String): Boolean =
        RuleEngine.deviceWideBlock(cfg, date.atTime(LocalTime.parse(time))) == BlockReason.BEDTIME

    private fun earlier(night: LocalDate, minutes: Int) =
        TodayException(bedtimeNight = night, bedtimeDelayMinutes = -minutes)

    private fun later(night: LocalDate, minutes: Int) =
        TodayException(bedtimeNight = night, bedtimeDelayMinutes = minutes)

    private fun lifted(night: LocalDate) = TodayException(bedtimeNight = night, bedtimeOff = true)

    // --- A bedtime that starts after midnight ---

    @Test
    fun `a bedtime after midnight belongs to the evening before`() {
        val w = window("00:30", "07:30")
        assertEquals(monday, w.nightOf(tuesday.atTime(0, 15)), "a quarter past midnight is still Monday night")
        assertEquals(monday, w.nightOf(tuesday.atTime(3, 0)))
        assertEquals(tuesday, w.nightOf(tuesday.atTime(8, 0)), "once the morning is over, tonight is Tuesday's")
        assertEquals(monday, w.nightOf(monday.atTime(20, 0)))
    }

    @Test
    fun `an evening window that ends before midnight is its own day`() {
        val w = window("20:00", "23:00")
        assertEquals(monday, w.nightOf(monday.atTime(21, 0)))
        assertEquals(monday, w.nightOf(monday.atTime(10, 0)))
    }

    @Test
    fun `an hour earlier tonight closes the phone from 23 30 without a gap at midnight`() {
        val cfg = config(window("00:30", "07:30"), exception = earlier(monday, 60))
        assertFalse(shut(cfg, monday, "23:15"))
        assertTrue(shut(cfg, monday, "23:45"), "the new start, the evening before the rule's own day")
        assertTrue(shut(cfg, tuesday, "00:00"))
        assertTrue(shut(cfg, tuesday, "00:15"), "the half hour that used to stay open")
        assertTrue(shut(cfg, tuesday, "07:00"))
        assertFalse(shut(cfg, tuesday, "07:30"), "and it still ends at the usual hour")
        // Tuesday night is untouched.
        assertFalse(shut(cfg, tuesday, "23:45"))
        assertFalse(shut(cfg, tuesday.plusDays(1), "00:15"))
        assertTrue(shut(cfg, tuesday.plusDays(1), "00:45"))
    }

    @Test
    fun `the same bedtime with nothing changed opens at midnight and shuts at half past`() {
        val cfg = config(window("00:30", "07:30"))
        assertFalse(shut(cfg, monday, "23:45"))
        assertFalse(shut(cfg, tuesday, "00:15"))
        assertTrue(shut(cfg, tuesday, "00:45"))
    }

    @Test
    fun `a later or lifted bedtime after midnight moves the night in progress`() {
        val later = config(window("00:30", "07:30"), exception = later(monday, 60))
        assertFalse(shut(later, tuesday, "01:00"))
        assertTrue(shut(later, tuesday, "01:45"))

        val lifted = config(window("00:30", "07:30"), exception = lifted(monday))
        assertFalse(shut(lifted, tuesday, "03:00"))
        assertTrue(shut(lifted, tuesday.plusDays(1), "03:00"), "the next night is not lifted")
    }

    // --- Thursday into Friday: both school ---

    @Test
    fun `thursday night delayed reaches its friday morning`() {
        val cfg = config(window("21:30", "07:30"), window("23:00", "09:00"), later(thursday, 60))
        assertFalse(shut(cfg, thursday, "22:00"))
        assertTrue(shut(cfg, thursday, "22:45"))
        assertTrue(shut(cfg, friday, "03:00"))
        assertFalse(shut(cfg, friday, "07:45"), "a school morning ends at the school hour")
    }

    @Test
    fun `thursday night earlier and lifted`() {
        val earlier = config(window("21:30", "07:30"), window("23:00", "09:00"), earlier(thursday, 60))
        assertFalse(shut(earlier, thursday, "20:15"))
        assertTrue(shut(earlier, thursday, "20:45"))
        assertTrue(shut(earlier, friday, "06:00"))

        val lifted = config(window("21:30", "07:30"), window("23:00", "09:00"), lifted(thursday))
        assertFalse(shut(lifted, thursday, "23:00"))
        assertFalse(shut(lifted, friday, "03:00"))
        assertTrue(shut(lifted, friday, "21:45"), "friday night keeps its own bedtime")
    }

    // --- Friday into Saturday: school evening, weekend morning ---

    @Test
    fun `friday night lifted stays lifted through the weekend morning`() {
        val cfg = config(window("21:30", "07:30"), window("23:00", "09:00"), lifted(friday))
        assertFalse(shut(cfg, friday, "22:00"))
        assertFalse(shut(cfg, saturday, "00:30"))
        assertFalse(shut(cfg, saturday, "08:00"))
        assertTrue(shut(cfg, saturday, "23:30"), "saturday night is untouched")
    }

    @Test
    fun `friday night delayed starts from friday's bedtime and ends at the weekend hour`() {
        val cfg = config(window("21:30", "07:30"), window("23:00", "09:00"), later(friday, 60))
        assertFalse(shut(cfg, friday, "22:15"))
        assertTrue(shut(cfg, friday, "22:45"))
        assertTrue(shut(cfg, saturday, "08:30"), "a weekend morning, as without the change")
        assertFalse(shut(cfg, saturday, "09:15"))
    }

    @Test
    fun `friday night earlier when the weekend bedtime starts after midnight`() {
        // Friday is a school day whose bedtime belongs to Thursday night; Friday night's is the
        // weekend one at 01:00, so an hour earlier is midnight.
        val cfg = config(window("00:30", "07:30"), window("01:00", "10:00"), earlier(friday, 60))
        assertTrue(shut(cfg, friday, "03:00"), "thursday night's tail is untouched")
        assertFalse(shut(cfg, friday, "23:45"), "friday's own window is not tonight's")
        assertTrue(shut(cfg, saturday, "00:15"))
        assertTrue(shut(cfg, saturday, "09:30"))
        assertFalse(shut(cfg, saturday, "10:15"))
    }

    // --- Sunday into Monday: weekend evening, school morning ---

    @Test
    fun `sunday night delayed starts from sunday's bedtime, not monday's`() {
        val cfg = config(window("21:30", "07:30"), window("23:00", "09:00"), later(sunday, 120))
        assertFalse(shut(cfg, sunday, "23:30"))
        assertFalse(shut(cfg, nextMonday, "00:30"), "two hours after sunday's 23:00 is 01:00")
        assertTrue(shut(cfg, nextMonday, "01:15"))
        assertTrue(shut(cfg, nextMonday, "07:00"))
        assertFalse(shut(cfg, nextMonday, "07:45"), "and the school morning ends at the school hour")
    }

    @Test
    fun `sunday night earlier and lifted`() {
        val earlier = config(window("21:30", "07:30"), window("23:00", "09:00"), earlier(sunday, 60))
        assertFalse(shut(earlier, sunday, "21:45"))
        assertTrue(shut(earlier, sunday, "22:15"))
        assertTrue(shut(earlier, nextMonday, "03:00"))
        assertFalse(shut(earlier, nextMonday, "07:45"))

        val lifted = config(window("21:30", "07:30"), window("23:00", "09:00"), lifted(sunday))
        assertFalse(shut(lifted, sunday, "23:30"))
        assertFalse(shut(lifted, nextMonday, "03:00"))
        assertTrue(shut(lifted, nextMonday, "21:45"), "monday night keeps its bedtime")
    }

    // --- With no one-off change, nothing moves: the regressions an earlier draft had ---

    @Test
    fun `a school friday morning is not shut by saturday's small-hours bedtime`() {
        // Example A: school 00:30-07:30, weekend 01:00-10:00. Friday is a school day; Saturday's
        // window is Saturday's, not Friday morning's.
        val cfg = config(window("00:30", "07:30"), window("01:00", "10:00"))
        assertTrue(shut(cfg, friday, "07:00"), "friday's own small hours are still shut")
        assertFalse(shut(cfg, friday, "08:00"))
        assertFalse(shut(cfg, friday, "09:30"))
        assertFalse(shut(cfg, friday, "23:45"))
        assertTrue(shut(cfg, saturday, "09:30"))
    }

    @Test
    fun `a day with no bedtime is not shut by tomorrow's`() {
        // Example B: a bedtime only on school nights (00:00-07:00), none at the weekend.
        val cfg = FamilyConfig(version = 1, bedtime = mapOf(DayType.SCHOOL to window("00:00", "07:00")))
        assertFalse(shut(cfg, sunday, "03:00"), "sunday has no bedtime of its own")
        assertTrue(shut(cfg, nextMonday, "03:00"))
    }

    @Test
    fun `with no change, tonight's bedtime is exactly what it always was`() {
        // The old implementation, copied, as the reference: with no exception the new one must
        // agree with it everywhere — every 15 minutes for two weeks around each summer-time change,
        // over every pairing of window shapes and every calendar edge.
        fun old(cfg: FamilyConfig, now: LocalDateTime): TimeWindow? = cfg.bedtime[cfg.calendar.dayTypeOf(now)]

        val shapes = listOf(
            null, window("21:30", "07:30"), window("00:30", "07:30"), window("00:00", "07:00"),
            window("01:00", "10:00"), window("20:00", "23:00"), window("23:00", "09:00"),
        )
        val calendars = listOf(
            SchoolCalendar(),
            SchoolCalendar(weekendStartsFriday = LocalTime.of(16, 0), weekendEndsSunday = LocalTime.of(18, 0)),
            SchoolCalendar(holidays = setOf(LocalDate.of(2026, 3, 31), LocalDate.of(2026, 10, 27))),
        )
        val starts = listOf(LocalDate.of(2026, 3, 22), LocalDate.of(2026, 10, 18))
        for (school in shapes) for (weekend in shapes) for (calendar in calendars) {
            val cfg = FamilyConfig(
                version = 1,
                bedtime = buildMap {
                    school?.let { put(DayType.SCHOOL, it) }
                    weekend?.let { put(DayType.WEEKEND, it); put(DayType.HOLIDAY, it) }
                },
                calendar = calendar,
            )
            for (start in starts) {
                var at = start.atStartOfDay()
                val end = start.plusDays(14).atStartOfDay()
                while (at.isBefore(end)) {
                    val was = old(cfg, at)
                    val now = cfg.bedtimeAt(at)
                    assertEquals(
                        was?.let { at.toLocalTime() in it } ?: false,
                        now?.let { at.toLocalTime() in it } ?: false,
                        "school=$school weekend=$weekend calendar=$calendar at $at",
                    )
                    assertEquals(was, now, "the window itself, at $at")
                    at = at.plusMinutes(15)
                }
            }
        }
    }

    @Test
    fun `with no change the day types decide as they always have`() {
        val cfg = config(window("21:30", "07:30"), window("23:00", "09:00"))
        assertTrue(shut(cfg, friday, "22:00"), "friday evening is a school evening")
        assertTrue(shut(cfg, saturday, "08:30"), "saturday morning is a weekend morning")
        assertFalse(shut(cfg, sunday, "22:00"), "sunday evening is a weekend evening")
        assertTrue(shut(cfg, nextMonday, "00:30"))
        assertFalse(shut(cfg, nextMonday, "07:45"))
    }
}
