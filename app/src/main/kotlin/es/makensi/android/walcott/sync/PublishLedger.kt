package es.makensi.android.walcott.sync

import android.content.Context
import es.makensi.android.walcott.debug.DebugLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * What this phone has published today, by the relay's day (UTC): how many messages went out, how
 * many were refused, and until when the relay has said "no more today".
 *
 * The public relay counts messages per address — 250 a day for everyone behind one home router —
 * and refuses the rest until midnight UTC with a 429 that says so (ntfy's 42908). Nothing here
 * counted them, so nobody could say how close a family was, and a refusal looked like any other
 * failed publish: retried, dropped, and noticed by the parent only after three in a row in a
 * process that lived long enough to see them.
 */
data class LedgerDay(
    val utcDay: Long,
    val sent: Int,
    val refused: Int,
    val quotaUntilMs: Long,
    /** When this phone last got a message onto the relay (any day): what "published lately" asks. */
    val lastSentAtMs: Long = 0,
) {

    /** Whether the relay has refused this phone for the rest of its day at [nowMs]. */
    fun quotaExhausted(nowMs: Long): Boolean = quotaUntilMs > nowMs

    /** This day, or a fresh one if [nowMs] is a later day than it. */
    fun on(nowMs: Long): LedgerDay {
        val day = utcDayOf(nowMs)
        return if (day == utcDay) this else LedgerDay(day, 0, 0, quotaUntilMs.takeIf { it > nowMs } ?: 0, lastSentAtMs)
    }

    /** One more sent — and a relay that took a message is, whatever it said before, taking them again. */
    fun plusSent(nowMs: Long): LedgerDay = on(nowMs).let { it.copy(sent = it.sent + 1, quotaUntilMs = 0, lastSentAtMs = nowMs) }

    fun plusRefused(nowMs: Long, quota: Boolean): LedgerDay = on(nowMs).let {
        it.copy(refused = it.refused + 1, quotaUntilMs = if (quota) nextUtcMidnight(nowMs) else it.quotaUntilMs)
    }

    companion object {
        val NONE = LedgerDay(0, 0, 0, 0)

        private const val DAY_MS = 24 * 60 * 60 * 1000L

        fun utcDayOf(nowMs: Long): Long = Math.floorDiv(nowMs, DAY_MS)

        /** When the relay's day ends: its quota is counted per UTC day. */
        fun nextUtcMidnight(nowMs: Long): Long = (utcDayOf(nowMs) + 1) * DAY_MS

        fun format(day: LedgerDay): String =
            "${day.utcDay} ${day.sent} ${day.refused} ${day.quotaUntilMs} ${day.lastSentAtMs}"

        /** Anything unreadable reads as [NONE]: a lost count costs a day's arithmetic, nothing more. */
        fun parse(text: String?): LedgerDay {
            val parts = text?.trim()?.split(' ') ?: return NONE
            if (parts.size != 5) return NONE
            val values = parts.map { it.toLongOrNull() ?: return NONE }
            if (values.any { it < 0 }) return NONE
            return LedgerDay(values[0], values[1].toInt(), values[2].toInt(), values[3], values[4])
        }

        /**
         * Whether a 429 is the relay's daily message quota rather than a burst limit. A burst is
         * worth retrying in a second; the quota is not worth retrying until tomorrow, and every
         * retry is one more request on an address that has already been told no.
         */
        fun isDailyQuota(code: Int, body: String): Boolean = code == PublishHealth.HTTP_TOO_MANY_REQUESTS &&
            QUOTA_CODE in body

        /** ntfy's error code for "limit reached: daily message quota reached" (server/errors.go). */
        private const val QUOTA_CODE = "42908"
    }
}

/**
 * The persisted [LedgerDay] for this phone, one per relay, across every family it holds: the
 * quota is counted per address by each relay, so a family publishing to a backup as well spends
 * two separate allowances, and a refusal from one says nothing about the other.
 */
object PublishLedger {

    private const val TAG = "WalcottSync"
    private const val FILE_NAME = "publish-ledger.txt"

    @Volatile private var file: File? = null
    private val mutable = MutableStateFlow<Map<String, LedgerDay>>(emptyMap())

    /** Each relay's day as it stands, by relay base URL. */
    val days: StateFlow<Map<String, LedgerDay>> = mutable.asStateFlow()

    /** [relay]'s numbers as they stand. */
    fun today(relay: String): LedgerDay = mutable.value[key(relay)] ?: LedgerDay.NONE

    /** Call once from [android.app.Application.onCreate]. */
    fun init(context: Context) {
        val f = File(context.filesDir, FILE_NAME)
        file = f
        val now = System.currentTimeMillis()
        mutable.value = runCatching { parseFile(f.takeIf { it.exists() }?.readText()) }
            .getOrDefault(emptyMap()).mapValues { it.value.on(now) }
    }

    /** Whether routine publishes to [relay] should hold off: it has refused this phone until its midnight. */
    fun quotaExhausted(relay: String, nowMs: Long = System.currentTimeMillis()): Boolean = today(relay).quotaExhausted(nowMs)

    private val lastProbeMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Whether a routine publish should go out anyway to find out if [relay] has started taking
     * them again — one every [PROBE_EVERY_MS]. The midnight worked out here is this phone's idea
     * of the relay's day; if the relay disagrees, or the refusal was something else wearing the
     * same code, a phone that trusted it blindly would sit silent for the rest of the day.
     */
    @Synchronized
    fun probeDue(relay: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (nowMs - (lastProbeMs[key(relay)] ?: 0L) < PROBE_EVERY_MS) return false
        lastProbeMs[key(relay)] = nowMs
        return true
    }

    private const val PROBE_EVERY_MS = 15 * 60 * 1000L

    fun recordSent(relay: String, nowMs: Long = System.currentTimeMillis()) {
        update(relay) { it.plusSent(nowMs) }
    }

    fun recordRefused(relay: String, quota: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val (before, after) = update(relay) { it.plusRefused(nowMs, quota) }
        if (quota && !before.quotaExhausted(nowMs)) {
            DebugLog.e(TAG, "the daily message quota of $relay is used up until ${after.quotaUntilMs}")
        }
    }

    private fun key(relay: String): String = relay.trimEnd('/')

    /** One read-modify-write at a time: publishes finish on OkHttp's threads, several at once. */
    @Synchronized
    private fun update(relay: String, transform: (LedgerDay) -> LedgerDay): Pair<LedgerDay, LedgerDay> {
        val before = mutable.value[key(relay)] ?: LedgerDay.NONE
        val after = transform(before)
        mutable.value = mutable.value + (key(relay) to after)
        runCatching { file?.writeText(formatFile(mutable.value)) }
        return before to after
    }

    private fun formatFile(days: Map<String, LedgerDay>): String =
        days.entries.joinToString("\n") { (relay, day) -> "$relay ${LedgerDay.format(day)}" }

    /**
     * The file, one relay per line. A file from before relays were counted apart is a single line
     * of numbers: it was the hosted relay's, which is where every family that had one was.
     */
    internal fun parseFile(text: String?): Map<String, LedgerDay> {
        val lines = text?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return emptyMap()
        if (lines.size == 1 && !lines[0].contains("://")) {
            return LedgerDay.parse(lines[0]).takeIf { it != LedgerDay.NONE }
                ?.let { mapOf(RelayServer.DEFAULT to it) } ?: emptyMap()
        }
        return lines.mapNotNull { line ->
            val relay = line.substringBefore(' ')
            val day = LedgerDay.parse(line.substringAfter(' ', ""))
            if (relay.contains("://") && day != LedgerDay.NONE) relay to day else null
        }.toMap()
    }
}
