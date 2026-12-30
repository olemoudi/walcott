package es.makensi.android.walcott.ui.format

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * The compact duration every screen prints, in whatever units the language uses (see
 * [DurationUnits]). The space before a unit does not break, so a figure never loses it to the
 * next line.
 */
class HumanizeTest {

    @AfterEach
    fun english() {
        DurationUnits.minute = "min"
        DurationUnits.days = "days"
    }

    private fun String.plainSpaces() = replace('\u00A0', ' ')

    @Test
    fun `hours, minutes and seconds in the default units`() {
        assertEquals("1\u00A0h 20\u00A0min", Duration.ofMinutes(80).humanize())
        assertEquals("2 h", Duration.ofHours(2).humanize().plainSpaces())
        assertEquals("20 min", Duration.ofMinutes(20).humanize().plainSpaces())
        assertEquals("45 s", Duration.ofSeconds(45).humanize().plainSpaces())
        assertEquals("0 s", Duration.ofSeconds(-5).humanize().plainSpaces())
    }

    @Test
    fun `the units follow the language`() {
        DurationUnits.minute = "minutos"
        assertEquals("1 h 20 minutos", Duration.ofMinutes(80).humanize().plainSpaces())
    }

    @Test
    fun `a silence is told in days once it is two of them, a total never is`() {
        DurationUnits.days = "días"
        assertEquals("47 h", Duration.ofHours(47).humanizeSilence().plainSpaces())
        assertEquals("2 días", Duration.ofHours(48).humanizeSilence().plainSpaces())
        assertEquals("4 días", Duration.ofMinutes(115 * 60 + 56).humanizeSilence().plainSpaces())
        assertEquals("115 h 56 min", Duration.ofMinutes(115 * 60 + 56).humanize().plainSpaces())
    }

    @Test
    fun `an age inside a sentence loses its capital`() {
        assertEquals("hace 5 días", "Hace 5 días".midSentence())
        assertEquals("5 days ago", "5 days ago".midSentence())
    }
}
