package es.makensi.android.walcott.sync

/**
 * The hosted relay's daily allowance, seen as what it is: one allowance for every phone behind a
 * home connection, not one per phone.
 *
 * ntfy.sh counts messages per address — 250 a day — and a family at home is one address. One
 * child's routine check-ins cost ~32 a day; four children with a phone and a tablet each, and two
 * parents, spent the whole allowance on routine traffic before the evening, after which nothing
 * reached anyone: not a rule, not a request, not a call for help. And only the phone that hit
 * the wall knew, because each phone counts only itself.
 */
object FamilyQuota {

    /** What the hosted relay allows each address per UTC day (read live, see `PublishLedger`). */
    const val HOSTED_DAILY_LIMIT = 250

    /** The share of [HOSTED_DAILY_LIMIT] the family's summed count is said out loud at. */
    const val WARN_PERCENT = 80

    /** How many phones one routine floor is sized for; a family past it slows down in step. */
    const val DEVICES_PER_FLOOR = 3

    /**
     * The longest a routine floor stretches. A parent's row calls a phone "resting" after two
     * hours of silence (see the app's `Staleness`), and routine check-ins ride a half-hourly
     * alarm, so the floor plus one alarm period has to stay clearly under two hours — at an hour
     * and a half it reached them, and every healthy phone of a big family looked asleep.
     */
    const val MAX_ROUTINE_FLOOR_MS = 75 * 60 * 1000L

    /**
     * Whether the family-size slowdown applies on [relay] at all: only on the hosted relay, whose
     * allowance is per address. A family's own server has whatever limit its owner set, and
     * slowing every phone there buys nothing.
     */
    fun sharesAllowance(relay: String): Boolean = RelayServer.keepsLargeMessages(relay)

    /**
     * The routine floor for a phone in a family of [familyDevices] phones: [baseMs] for up to
     * [DEVICES_PER_FLOOR], stretched in proportion beyond that, never past [MAX_ROUTINE_FLOOR_MS]
     * (nor below [baseMs]). 0 is a parent too old to say, which is the base.
     */
    fun routineFloorMs(baseMs: Long, familyDevices: Int): Long =
        (baseMs * maxOf(DEVICES_PER_FLOOR, familyDevices) / DEVICES_PER_FLOOR)
            .coerceAtMost(maxOf(baseMs, MAX_ROUTINE_FLOOR_MS))

    /**
     * Messages the family has sent today on the relay, as far as this parent can tell: its own,
     * plus each child's last report for the same UTC day [utcDay]. A report from another day
     * counts nothing — a phone that has not checked in since midnight has sent nothing we know of.
     * An upper bound when the phones are not all at home, which is the safe side for a warning.
     */
    fun familySentToday(ownSent: Int, children: List<ChildSnapshot>, utcDay: Long): Int =
        ownSent + children.filter { it.publishesUtcDay == utcDay }.sumOf { it.publishesToday }

    /** Whether [sent] has reached [WARN_PERCENT] of [HOSTED_DAILY_LIMIT]. */
    fun nearLimit(sent: Int): Boolean = sent * 100 >= HOSTED_DAILY_LIMIT * WARN_PERCENT

    /**
     * Until when the relay is refusing a phone of the family, from what the children reported:
     * the latest refusal still running at [nowMs], or 0 when none is.
     */
    fun refusedUntil(children: List<ChildSnapshot>, nowMs: Long): Long =
        children.maxOfOrNull { it.relayQuotaUntilMs }?.takeIf { it > nowMs } ?: 0L

    /** How recently a child device must have been heard to count as one of the family's phones. */
    const val DEVICE_COUNTED_MS = 7 * 24 * 60 * 60 * 1000L

    /**
     * The phones sharing the family's allowance, as the parent tells its children
     * ([ParentSnapshot.familyDevices]): every child device heard within [DEVICE_COUNTED_MS], and
     * this parent phone.
     */
    fun familyDevices(children: List<ChildSnapshot>, lastSeen: Map<String, Long>, nowMs: Long): Int =
        children.count { child -> lastSeen[child.deviceId]?.let { nowMs - it <= DEVICE_COUNTED_MS } == true } + 1
}
