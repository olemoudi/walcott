package es.makensi.android.walcott.ui.format

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalTime
import java.util.Locale

/**
 * Times of day follow the person's 12/24-hour setting, not the language's habit.
 *
 * Every time was printed "HH:mm", so a phone set to 12-hour time read "21:05" on the child's
 * home, in the permanent notification and in every rule editor.
 */
class ClockFormatTest {

    private val evening = LocalTime.of(21, 5)
    private val afterMidnight = LocalTime.of(0, 30)
    private val spanish = Locale.forLanguageTag("es-ES")

    @Test
    fun `a 24-hour phone reads 24-hour time in either language`() {
        assertEquals("21:05", evening.format(clockFormatter(is24Hour = true, Locale.US)))
        assertEquals("21:05", evening.format(clockFormatter(is24Hour = true, spanish)))
        assertEquals("00:30", afterMidnight.format(clockFormatter(is24Hour = true, Locale.US)))
    }

    @Test
    fun `a 12-hour phone reads 12-hour time even in a language that habitually uses 24`() {
        assertEquals("9:05 PM", evening.format(clockFormatter(is24Hour = false, Locale.US)))
        assertEquals("12:30 AM", afterMidnight.format(clockFormatter(is24Hour = false, Locale.US)))
        val inSpanish = evening.format(clockFormatter(is24Hour = false, spanish))
        assertTrue(inSpanish.startsWith("9:05 "), inSpanish)
        assertFalse(inSpanish.contains("21"), inSpanish)
    }

    @Test
    fun `without a context the clock is the 24-hour one it always was`() {
        assertEquals("21:05", evening.hhmm())
    }
}
