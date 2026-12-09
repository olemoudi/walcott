package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** When a child goes looking for the parent's switch order, where, how often, and what it takes as one. */
class RelayHuntTest {

    private val minute = 60_000L
    private val hour = 60 * minute
    private val t0 = 1_800_000_000_000L
    private val primary = "https://ntfy.sh"

    /** Checks every [every] from [from] to [to], the way the child's alarm runs them. */
    private fun run(
        state: RelayHunt.Hunt,
        from: Long,
        to: Long,
        every: Long = 15 * minute,
        proof: (Long) -> Long = { 0 },
        parent: (Long) -> Long = { 0 },
        offline: (Long) -> Long = { 0 },
    ): RelayHunt.Hunt {
        var s = state
        var t = from
        while (t <= to) {
            s = RelayHunt.next(s, primary, proof(t), parent(t), offline(t), t)
            t += every
        }
        return s
    }

    @Test
    fun `a primary that carries the parent is never hunted away from`() {
        // The parent re-emits on the hour; the socket answers all along.
        val s = run(RelayHunt.Hunt(), t0, t0 + 24 * hour, proof = { it }, parent = { t0 + Math.floorDiv(it - t0, hour) * hour })
        assertFalse(s.hunting)
    }

    @Test
    fun `an hour online without any answer starts the hunt`() {
        val s = run(RelayHunt.Hunt(), t0, t0 + 45 * minute)
        assertFalse(s.hunting)
        val started = run(s, t0 + hour, t0 + hour)
        assertTrue(started.hunting)
        assertEquals(t0 + hour, started.sinceMs)
    }

    @Test
    fun `a primary that answers but never carries the parent is hunted after three hours`() {
        val s = run(RelayHunt.Hunt(), t0, t0 + 2 * hour + 45 * minute, proof = { it })
        assertFalse(s.hunting)
        assertTrue(run(s, t0 + 3 * hour, t0 + 3 * hour, proof = { it }).hunting)
    }

    @Test
    fun `time offline does not count`() {
        val s = run(RelayHunt.Hunt(), t0, t0 + 5 * hour, offline = { it })
        assertFalse(s.hunting)
    }

    @Test
    fun `the hunt stops when the primary carries the parent again`() {
        val hunting = run(RelayHunt.Hunt(), t0, t0 + hour)
        assertTrue(hunting.hunting)
        val back = run(hunting, t0 + 2 * hour, t0 + 2 * hour, proof = { it }, parent = { it })
        assertFalse(back.hunting)
    }

    @Test
    fun `answers alone do not end a hunt`() {
        val hunting = run(RelayHunt.Hunt(), t0, t0 + hour)
        assertTrue(run(hunting, t0 + 2 * hour, t0 + 5 * hour, proof = { it }).hunting)
    }

    @Test
    fun `rounds go out every quarter of an hour while hunting, and never otherwise`() {
        assertFalse(RelayHunt.roundDue(RelayHunt.Hunt(), t0))
        val hunting = RelayHunt.Hunt(primary = primary, sinceMs = t0)
        assertTrue(RelayHunt.roundDue(hunting, t0))
        val polled = hunting.copy(lastRoundMs = t0)
        assertFalse(RelayHunt.roundDue(polled, t0 + 14 * minute))
        assertTrue(RelayHunt.roundDue(polled, t0 + 15 * minute))
        // A clock moved back does not stall it.
        assertTrue(RelayHunt.roundDue(polled, t0 - hour))
    }

    @Test
    fun `polls read from the start of the outage, never more than twelve hours back`() {
        val recent = RelayHunt.Hunt(sinceMs = t0, outageFromMs = t0 - 2 * hour)
        assertEquals((t0 - 2 * hour) / 1000, RelayHunt.sinceSec(recent, t0))
        val old = RelayHunt.Hunt(sinceMs = t0, outageFromMs = t0 - 30 * hour)
        assertEquals((t0 - 12 * hour) / 1000, RelayHunt.sinceSec(old, t0))
    }

    @Test
    fun `candidates are the family's backups first, then the mirrors, each once, never the primary`() {
        val plan = RelayPlan(
            version = 1,
            relays = listOf(RelaySpec("https://own.example", "tk"), RelaySpec("https://ntfy.envs.net"), RelaySpec(primary)),
        )
        val urls = RelayHunt.candidates(plan, primary).map { it.url }
        assertEquals("https://own.example", urls[0])
        assertEquals("https://ntfy.envs.net", urls[1])
        assertEquals(urls.distinct(), urls)
        assertFalse(primary in urls)
        assertTrue(RelayServer.PUBLIC_MIRRORS.all { it.url in urls })
        // The family's own entry keeps its token, not the mirror's blank one.
        assertEquals("tk", RelayHunt.candidates(plan, primary).first().token)
    }

    private fun snap(v: Long, newPrimary: String?, planVersion: Long = t0) =
        ParentSnapshot(v, "{}", relayPlan = newPrimary?.let { RelayPlan(version = planVersion, primary = it) })

    private fun pick(found: List<RelayHunt.Found>, held: Long = 0, now: Long = t0, live: (ParentSnapshot) -> Boolean = { true }) =
        RelayHunt.pickOrder(found, primary, held, now, live)

    @Test
    fun `the order is what the newest live snapshot says`() {
        val found = listOf(
            RelayHunt.Found("https://a.example", snap(5, "https://a.example")),
            RelayHunt.Found("https://b.example", snap(9, "https://a.example")),
        )
        assertEquals(9L, pick(found)!!.snapshot.version)
        // The replay gate decides which snapshots count at all.
        assertEquals(5L, pick(found) { it.version < 9 }!!.snapshot.version)
        assertNull(pick(found) { false })
        assertNull(pick(emptyList()))
    }

    @Test
    fun `a move the parent has since undone is not followed`() {
        // To M at v100, back to this relay at v110: M's backlog still holds the first order.
        val found = listOf(
            RelayHunt.Found("https://m.example", snap(100, "https://m.example")),
            RelayHunt.Found("https://b.example", snap(110, primary)),
        )
        assertNull(pick(found))
    }

    @Test
    fun `an order older than the plan held, or than the move window, is not followed`() {
        val found = listOf(RelayHunt.Found("https://a.example", snap(9, "https://a.example", planVersion = t0 - minute)))
        assertNull(pick(found, held = t0))
        assertEquals(9L, pick(found, held = t0 - minute)!!.snapshot.version)
        val window = RelayHunt.ORDER_MAX_AGE_MS
        assertNull(pick(found, now = t0 - minute + window + 1))
    }

    @Test
    fun `rounds slow down the longer the hunt goes on`() {
        val hunting = RelayHunt.Hunt(primary = primary, sinceMs = t0)
        assertEquals(15 * minute, RelayHunt.roundEveryMs(hunting, t0 + 11 * hour))
        assertEquals(hour, RelayHunt.roundEveryMs(hunting, t0 + 13 * hour))
        assertEquals(4 * hour, RelayHunt.roundEveryMs(hunting, t0 + 49 * hour))
        val polled = hunting.copy(lastRoundMs = t0 + 13 * hour)
        assertFalse(RelayHunt.roundDue(polled, t0 + 13 * hour + 30 * minute))
        assertTrue(RelayHunt.roundDue(polled, t0 + 14 * hour))
    }

    @Test
    fun `after the first round a candidate is read from where the last one stopped`() {
        val hunt = RelayHunt.Hunt(sinceMs = t0, outageFromMs = t0 - 2 * hour, cursors = mapOf("https://a.example" to t0 / 1000 + 60))
        assertEquals(t0 / 1000 + 60, RelayHunt.sinceSec(hunt, "https://a.example", t0 + hour))
        assertEquals((t0 - 2 * hour) / 1000, RelayHunt.sinceSec(hunt, "https://b.example", t0 + hour))
    }
}

class RelaySwitchPromptTest {

    private val minute = 60_000L
    private val t0 = 1_800_000_000_000L

    @Test
    fun `a primary failing for half an hour asks the parent to choose`() {
        val health = RelayHealth().proven(t0)
        assertEquals(RelaySwitchPrompt.Level.NONE, RelaySwitchPrompt.level(health, RelayFailover.Quiet(29 * minute, t0), emptyList(), t0))
        assertEquals(RelaySwitchPrompt.Level.URGENT, RelaySwitchPrompt.level(health, RelayFailover.Quiet(30 * minute, t0), emptyList(), t0))
    }

    @Test
    fun `publishes refused for half an hour ask too, whatever the keepalives say`() {
        val refused = RelayHealth().published(t0).failed(RelayFailure.QUOTA, t0 + minute)
            .failed(RelayFailure.QUOTA, t0 + 2 * minute).proven(t0 + 3 * minute)
        assertEquals(RelaySwitchPrompt.Level.NONE, RelaySwitchPrompt.level(refused, RelayFailover.Quiet(), emptyList(), t0 + 20 * minute))
        assertEquals(RelaySwitchPrompt.Level.URGENT, RelaySwitchPrompt.level(refused, RelayFailover.Quiet(), emptyList(), t0 + 31 * minute))
    }

    @Test
    fun `one refusal after a quiet hour, or right after an update, is not half an hour of refusals`() {
        val once = RelayHealth().published(t0).failed(RelayFailure.QUOTA, t0 + 60 * minute)
        assertEquals(RelaySwitchPrompt.Level.NONE, RelaySwitchPrompt.level(once, RelayFailover.Quiet(), emptyList(), t0 + 60 * minute))
        val fresh = RelayHealth().failed(RelayFailure.AUTH, t0)
        assertEquals(RelaySwitchPrompt.Level.NONE, RelaySwitchPrompt.level(fresh, RelayFailover.Quiet(), emptyList(), t0))
        // Twice, but only a minute apart: counted from the first.
        val twice = fresh.failed(RelayFailure.AUTH, t0 + minute)
        assertEquals(RelaySwitchPrompt.Level.NONE, RelaySwitchPrompt.level(twice, RelayFailover.Quiet(), emptyList(), t0 + minute))
        assertEquals(RelaySwitchPrompt.Level.URGENT, RelaySwitchPrompt.level(twice, RelayFailover.Quiet(), emptyList(), t0 + 30 * minute))
    }

    @Test
    fun `every child silent with the primary fine is only said on the card`() {
        val health = RelayHealth().proven(t0)
        val silent = listOf(t0 - 3 * 60 * minute, t0 - 2 * 60 * minute)
        assertEquals(RelaySwitchPrompt.Level.CHILDREN_SILENT, RelaySwitchPrompt.level(health, RelayFailover.Quiet(), silent, t0))
        val oneHeard = listOf(t0 - 3 * 60 * minute, t0 - 10 * minute)
        assertEquals(RelaySwitchPrompt.Level.NONE, RelaySwitchPrompt.level(health, RelayFailover.Quiet(), oneHeard, t0))
    }
}
