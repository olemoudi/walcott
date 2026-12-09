package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** How a relay's silence is counted: over this phone's time online only. */
class RelayFailoverTest {

    private val hour = 60 * 60 * 1000L
    private val t0 = 1_800_000_000_000L

    @Test
    fun `a first tick, or a clock moved back, starts from nothing`() {
        assertEquals(RelayFailover.Quiet(0, t0), RelayFailover.tick(RelayFailover.Quiet(), 0, 0, t0))
        assertEquals(RelayFailover.Quiet(0, t0), RelayFailover.tick(RelayFailover.Quiet(3 * hour, t0 + 10 * hour), 0, 0, t0))
    }

    @Test
    fun `a sign of life resets the count to the time since it`() {
        val q = RelayFailover.tick(RelayFailover.Quiet(3 * hour, t0), aliveMs = t0 + hour, lastOfflineMs = 0, nowMs = t0 + 2 * hour)
        assertEquals(hour, q.ms)
    }

    @Test
    fun `time offline pauses the count instead of starting it again`() {
        var q = RelayFailover.tick(RelayFailover.Quiet(), 0, 0, t0)
        q = RelayFailover.tick(q, 0, 0, t0 + hour)
        // Offline at some moment in the next hour: that hour is not counted, the first one stays.
        q = RelayFailover.tick(q, 0, t0 + hour + 60_000, t0 + 2 * hour)
        assertEquals(hour, q.ms)
        q = RelayFailover.tick(q, 0, t0 + hour + 60_000, t0 + 5 * hour)
        assertEquals(4 * hour, q.ms)
        assertEquals(true, q.silent)
    }
}

class RelayHealthTest {

    private val t0 = 1_800_000_000_000L
    private val hour = 60 * 60 * 1000L

    @Test
    fun `answers are classified as a family can act on them`() {
        assertNull(RelayOutcome.ofHttp(200))
        assertEquals(RelayFailure.AUTH, RelayOutcome.ofHttp(401))
        assertEquals(RelayFailure.AUTH, RelayOutcome.ofHttp(403))
        assertEquals(RelayFailure.QUOTA, RelayOutcome.ofHttp(429, "{\"code\":42908,\"error\":\"limit reached\"}"))
        assertNull(RelayOutcome.ofHttp(429, "{\"code\":42901}"))
        assertEquals(RelayFailure.UNREACHABLE, RelayOutcome.ofHttp(502))
        assertEquals(RelayFailure.UNREACHABLE, RelayOutcome.ofException(networkValidated = true))
        assertEquals(RelayFailure.NO_NETWORK, RelayOutcome.ofException(networkValidated = false))
    }

    @Test
    fun `a relay that refuses the family is asked again in hours, not seconds`() {
        assertEquals(hour, RelayOutcome.authRetryMs(1))
        assertEquals(6 * hour, RelayOutcome.authRetryMs(2))
        assertEquals(6 * hour, RelayOutcome.authRetryMs(9))
    }

    @Test
    fun `refusals of the credentials are counted apart from everything else`() {
        var h = RelayHealth()
        repeat(40) { h = h.failed(RelayFailure.UNREACHABLE, t0 + it) }
        h = h.failed(RelayFailure.AUTH, t0 + 100)
        assertEquals(1, h.authRefusalsInRow)
        assertEquals(41, h.failuresInRow)
        assertEquals(0, h.proven(t0 + 200).authRefusalsInRow)
    }

    @Test
    fun `a phone without a network is never counted against the relay`() {
        val h = RelayHealth().proven(t0).failed(RelayFailure.NO_NETWORK, t0 + hour)
        assertEquals(RelayFailure.NONE, h.failure)
        assertEquals(0, h.failuresInRow)
    }

    @Test
    fun `a proof of life clears the failure but not a refusal of publishes`() {
        val h = RelayHealth().failed(RelayFailure.UNREACHABLE, t0).proven(t0 + 2)
        assertEquals(RelayFailure.NONE, h.failure)
        assertEquals(t0, h.firstSeenMs)
        assertNull(RelayOutage.reason(h, lastOfflineMs = 0))
        val quota = RelayHealth().published(t0).failed(RelayFailure.QUOTA, t0 + 1).proven(t0 + 2)
        assertEquals(true, quota.refusingPublishes)
        assertEquals(RelayOutage.Reason.REFUSED, RelayOutage.reason(quota, lastOfflineMs = 0))
        assertEquals(false, quota.published(t0 + 3).refusingPublishes)
    }

    @Test
    fun `the reason says refused, unreachable, or that this phone is the one offline`() {
        val refused = RelayHealth().proven(t0).failed(RelayFailure.AUTH, t0 + hour)
        assertEquals(RelayOutage.Reason.REFUSED, RelayOutage.reason(refused, lastOfflineMs = 0))
        val down = RelayHealth().proven(t0).failed(RelayFailure.UNREACHABLE, t0 + hour)
        assertEquals(RelayOutage.Reason.UNREACHABLE, RelayOutage.reason(down, lastOfflineMs = 0))
        assertEquals(RelayOutage.Reason.NO_NETWORK, RelayOutage.reason(down, lastOfflineMs = t0 + 2 * hour))
    }

    @Test
    fun `the parent hears of an outage only after four quiet hours, or at once when refused`() {
        val down = RelayHealth().proven(t0).failed(RelayFailure.UNREACHABLE, t0 + hour)
        assertNull(RelayOutage.parentVerdict(down, RelayFailover.Quiet(3 * hour, t0), lastOfflineMs = 0))
        assertEquals(RelayOutage.Reason.UNREACHABLE, RelayOutage.parentVerdict(down, RelayFailover.Quiet(4 * hour, t0), lastOfflineMs = 0))
        val refused = RelayHealth().published(t0).failed(RelayFailure.QUOTA, t0 + hour)
        assertEquals(RelayOutage.Reason.REFUSED, RelayOutage.parentVerdict(refused, RelayFailover.Quiet(), lastOfflineMs = 0))
        assertNull(RelayOutage.parentVerdict(RelayHealth(), RelayFailover.Quiet(), lastOfflineMs = 0))
    }
}

class RelayPlanTest {

    @Test
    fun `backups are the plan without the primary, in order`() {
        val plan = RelayPlan(
            version = 1,
            relays = listOf(RelaySpec("https://ntfy.sh", token = "tk_a"), RelaySpec("https://b.example"), RelaySpec("https://c.example")),
        )
        assertEquals(listOf("https://b.example", "https://c.example"), plan.backups("https://ntfy.sh").map { it.url })
        assertEquals("tk_a", plan.tokenFor("https://ntfy.sh"))
        assertEquals("", plan.tokenFor("https://b.example"))
    }

    @Test
    fun `every edit is a newer edition, even with a clock behind`() {
        val plan = RelayPlan(version = 5_000)
        val added = plan.with(RelaySpec("https://b.example"), nowMs = 10)
        assertEquals(5_001, added.version)
        val removed = added.without("https://b.example", nowMs = 1_000_000)
        assertEquals(1_000_000, removed.version)
        assertEquals(emptyList<RelaySpec>(), removed.relays)
    }

    @Test
    fun `only a strictly newer plan replaces the one a phone holds`() {
        val stored = RelayPlan(version = 10)
        assertEquals(false, RelayPlan.supersedes(null, stored))
        assertEquals(false, RelayPlan.supersedes(RelayPlan(version = 10), stored))
        assertEquals(true, RelayPlan.supersedes(RelayPlan(version = 11), stored))
    }

    @Test
    fun `entries a phone could not use are dropped`() {
        val plan = RelayPlan(
            version = 3,
            relays = listOf(
                RelaySpec("relay.example.org", token = " tk_ok "),
                RelaySpec("https://bad.example/path"),
                RelaySpec("https://header.example", token = "tk\r\nX-Evil: 1"),
                RelaySpec("https://relay.example.org"),
            ),
        ).sanitized(cleartextAllowed = false)
        assertEquals(listOf(RelaySpec("https://relay.example.org", "tk_ok")), plan.relays)
    }

    @Test
    fun `large messages follow the plan, else what is known of the relay`() {
        val plan = RelayPlan(relays = listOf(RelaySpec("https://own.example", largeMessages = true)))
        assertEquals(true, plan.largeMessages("https://own.example"))
        assertEquals(true, plan.largeMessages("https://ntfy.sh"))
        assertEquals(false, plan.largeMessages("https://other.example"))
        assertEquals(true, RelaySpec.of("https://ntfy.sh").largeMessages)
        assertEquals(false, RelaySpec.of("https://other.example").largeMessages)
    }

    @Test
    fun `each relay gets the ceiling of its own, the primary's untouched by a small backup`() {
        val children = listOf(ParentFit.ATTACHMENT_MIN_CHILD_VERSION)
        val plan = RelayPlan(relays = listOf(RelaySpec("https://small.example", largeMessages = false)))
        assertEquals(ParentFit.LARGE_MESSAGE_MAX_BYTES, ParentFit.messageCeiling(plan.largeMessages("https://ntfy.sh"), children))
        assertEquals(SnapshotFit.MAX_BYTES, ParentFit.messageCeiling(plan.largeMessages("https://small.example"), children))
    }

    @Test
    fun `only a child that reads the plan can follow the family to a relay that needs a token`() {
        val open = RelaySpec("https://relay.example.org")
        val withToken = RelaySpec("https://relay.example.org", token = "tk_1")
        assertEquals(true, RemoteAction.canFollowRelay(169, open))
        assertEquals(false, RemoteAction.canFollowRelay(169, withToken))
        assertEquals(true, RemoteAction.canFollowRelay(RemoteAction.PLAN_MIN_CHILD_VERSION, withToken))
        assertEquals(false, RemoteAction.canFollowRelay(RemoteAction.RELAY_MIN_CHILD_VERSION - 1, open))
    }

    @Test
    fun `a plan rides in the pairing code and the parent snapshot`() {
        val plan = RelayPlan(7, listOf(RelaySpec("https://b.example", "tk_x")))
        val payload = PairingPayload("topic", "key", "pub", relayPlan = plan)
        assertEquals(plan, PairingPayload.decode(payload.encode())!!.relayPlan)
        // An old code, with no plan in it, still reads.
        assertNull(PairingPayload.decode(PairingPayload("topic", "key", "pub").encode())!!.relayPlan)
    }
}

class RepointCodeTest {

    private val familyKey = FamilyCrypto.generateFamilyKey()
    private val parent = FamilyCrypto.generateSigningKeyPair()
    private val body = RepointBody(
        topic = "walcott-abc",
        primary = "https://relay.example.org",
        plan = RelayPlan(100, listOf(RelaySpec("https://relay.example.org", "tk_1"), RelaySpec("https://b.example"))),
        issuedAtMs = 1_800_000_000_000L,
    )

    private fun check(text: String, stored: Long = 50, key: java.security.PublicKey = parent.public, topic: String = "walcott-abc") =
        RepointCode.check(text, familyKey, key, topic, stored)

    @Test
    fun `the family's own code is accepted and read whole`() {
        val text = RepointCode.encode(body, familyKey, parent.private)
        assertEquals(RepointCode.Verdict.Accepted(body), check(text))
        assertEquals(true, CodeScan.classify(text) is ScannedCode.Repoint)
    }

    @Test
    fun `nothing in the code is readable without the family key`() {
        val text = RepointCode.encode(body, familyKey, parent.private)
        assertEquals(false, "relay.example.org" in text || "tk_1" in text || "walcott-abc" in text)
        assertEquals(RepointCode.Verdict.NotThisFamily, RepointCode.check(text, FamilyCrypto.generateFamilyKey(), parent.public, "walcott-abc", 0))
    }

    @Test
    fun `a code not signed by the parent is refused`() {
        // Anybody holding the family key — every child — could seal one; only the parent can sign it.
        val forged = RepointCode.encode(body, familyKey, FamilyCrypto.generateSigningKeyPair().private)
        assertEquals(RepointCode.Verdict.NotThisFamily, check(forged))
    }

    @Test
    fun `another topic's code is refused`() {
        val text = RepointCode.encode(body, familyKey, parent.private)
        assertEquals(RepointCode.Verdict.NotThisFamily, check(text, topic = "walcott-other"))
    }

    @Test
    fun `a code no newer than the plan held is stale`() {
        val text = RepointCode.encode(body, familyKey, parent.private)
        assertEquals(RepointCode.Verdict.Stale, check(text, stored = 100))
        assertEquals(RepointCode.Verdict.Stale, check(text, stored = 200))
    }

    @Test
    fun `a restored parent's code is accepted through its certificate`() {
        val restored = FamilyCrypto.generateSigningKeyPair()
        val withCert = body.copy(rotation = KeyRotation.create(restored.public, parent.private))
        val text = RepointCode.encode(withCert, familyKey, restored.private)
        assertEquals(RepointCode.Verdict.Accepted(withCert), check(text))
    }

    @Test
    fun `an envelope signature cannot pass for a code's`() {
        // Same key, same family: only the context in front of the signed bytes tells them apart.
        val wire = SyncProtocol.encodeParent(ParentSnapshot(1, "{}"), familyKey, parent.private, sealed = true)
        val box = wire.substringAfter("\"e\":\"").substringBefore('"')
        assertEquals(RepointCode.Verdict.NotThisFamily, check(RepointCode.PREFIX + box))
        assertEquals(RepointCode.Verdict.NotThisFamily, check(RepointCode.PREFIX + "garbage!!"))
        assertEquals(RepointCode.Verdict.NotThisFamily, check("walcott1:abc"))
    }
}
