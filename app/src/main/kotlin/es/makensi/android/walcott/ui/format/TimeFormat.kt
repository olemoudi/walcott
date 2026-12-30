package es.makensi.android.walcott.ui.format

import java.time.Duration
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The unit abbreviations every duration on every screen is printed with, read from the string
 * resources once per process and again when the locale changes (see `WalcottApplication`).
 *
 * Held here rather than passed in because [humanize] has no context to ask and sixty-odd call
 * sites — the permanent notification, every countdown, every budget row — none of which should
 * grow a parameter for what is one fact about the phone. It was the single most shown string in
 * the app and the only one not translated: "5m" is five metres to a Spanish reader.
 */
object DurationUnits {
    @Volatile var hour: String = "h"
    @Volatile var minute: String = "min"
    @Volatile var second: String = "s"
    @Volatile var days: String = "days"

    fun load(context: android.content.Context) {
        hour = context.getString(es.makensi.android.walcott.R.string.duration_unit_hour)
        minute = context.getString(es.makensi.android.walcott.R.string.duration_unit_minute)
        second = context.getString(es.makensi.android.walcott.R.string.duration_unit_second)
        days = context.getString(es.makensi.android.walcott.R.string.duration_unit_days)
    }
}

/**
 * A number and its unit, held together by a no-break space: "20 min", the way the minute chips
 * and the language itself write it.
 */
private fun amount(value: Long, unit: String) = "$value\u00A0$unit"

/** "1 h 20 min", "20 min", "45 s" — in the device's language (see [DurationUnits]). Compact form for counters. */
fun Duration.humanize(): String {
    val totalSeconds = seconds.coerceAtLeast(0)
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return when {
        h > 0 && m > 0 -> "${amount(h, DurationUnits.hour)} ${amount(m, DurationUnits.minute)}"
        h > 0 -> amount(h, DurationUnits.hour)
        m > 0 -> amount(m, DurationUnits.minute)
        else -> amount(s, DurationUnits.second)
    }
}

/**
 * How long a phone has been quiet. In days from the second one: "115 h 56 min" is a sum the reader
 * has to do. Not for limits or totals, where 26 hours of a week are 26 hours.
 */
fun Duration.humanizeSilence(): String =
    if (toHours() >= 48) amount(toDays(), DurationUnits.days) else humanize()

/** A relative age placed inside a sentence: Android writes "Hace 5 días" with its capital. */
fun String.midSentence(): String = replaceFirstChar { it.lowercase(ClockFormat.locale()) }

/**
 * The phone's clock, for the times of day every screen and the permanent notification print.
 *
 * Read at the moment of formatting rather than loaded once: whether the person reads 24-hour or
 * 12-hour time is a system setting that changes without any configuration change reaching the
 * app, and `DateFormat.is24HourFormat` is a cached settings read. Held here for the same reason
 * as [DurationUnits]: [hhmm] has no context and dozens of call sites.
 */
object ClockFormat {
    @Volatile private var appContext: android.content.Context? = null
    @Volatile private var cached: Pair<Pair<Boolean, Locale>, DateTimeFormatter>? = null

    fun init(context: android.content.Context) {
        appContext = context.applicationContext
    }

    /** Whether the phone shows 24-hour time; true until [init] (and so in JVM tests). */
    fun is24Hour(): Boolean = appContext?.let { android.text.format.DateFormat.is24HourFormat(it) } ?: true

    /** The app's language, which may be its own rather than the phone's (per-app language). */
    fun locale(): Locale = appContext?.resources?.configuration?.locales?.get(0) ?: Locale.getDefault()

    internal fun formatter(): DateTimeFormatter {
        val key = is24Hour() to locale()
        cached?.let { (cachedKey, formatter) -> if (cachedKey == key) return formatter }
        return clockFormatter(key.first, key.second).also { cached = key to it }
    }
}

/**
 * The pattern for a time of day: "21:30" on a 24-hour phone, "9:30 PM" on a 12-hour one.
 *
 * Two fixed patterns rather than the locale's SHORT style, because the locale's style has its own
 * idea of 12 or 24 hours (US English 12, Spanish 24) and the person's setting must win over it.
 */
fun clockPattern(is24Hour: Boolean): String = if (is24Hour) "HH:mm" else "h:mm a"

fun clockFormatter(is24Hour: Boolean, locale: Locale): DateTimeFormatter =
    DateTimeFormatter.ofPattern(clockPattern(is24Hour), locale)

/** Hour and minute as the phone shows them (see [ClockFormat]). */
fun LocalTime.hhmm(): String = format(ClockFormat.formatter())

/**
 * The reference instant to age [atMs] against, given a [nowMs] that may be a tick behind.
 *
 * The screens that print relative ages tick once a minute rather than continuously, so their
 * clock is up to a minute old — and anything that has just happened is therefore in its FUTURE.
 * `DateUtils.getRelativeTimeSpanString` says so out loud: an approval the parent had that second
 * tapped came back on the wall reading "In 0 minutes", and stayed in the future until the next
 * tick. Aging against this instead, the worst case is a fresh line reading "0 minutes ago",
 * which is both true and what the parent expects to see.
 */
fun ageReference(atMs: Long, nowMs: Long): Long = maxOf(atMs, nowMs)

/** "3 days ago" in the device's language, aged against [ageReference] — for ages that run to days. */
fun relativeAge(atMs: Long, nowMs: Long): String = android.text.format.DateUtils.getRelativeTimeSpanString(
    atMs,
    ageReference(atMs, nowMs),
    android.text.format.DateUtils.MINUTE_IN_MILLIS,
).toString()
