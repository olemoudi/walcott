package es.makensi.android.walcott.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProtocolTest {

    private val familyKey = FamilyCrypto.generateFamilyKey()
    private val parent = FamilyCrypto.generateSigningKeyPair()

    @Test
    fun `parent snapshot round-trips through an envelope`() {
        val snapshot = ParentSnapshot(
            version = 4,
            policyJson = """{"version":4}""",
            resolutions = listOf(Resolution("r1", approved = true, grantedMinutes = 15, resolvedAtEpochMs = 1000)),
        )
        val wire = SyncProtocol.encodeParent(snapshot, familyKey, parent.private)
        val decoded = SyncProtocol.decode(wire, familyKey, parent.public)
        assertInstanceOf(IncomingMessage.FromParent::class.java, decoded)
        assertEquals(snapshot, (decoded as IncomingMessage.FromParent).snapshot)
    }

    @Test
    fun `child snapshot round-trips through an envelope`() {
        val snapshot = ChildSnapshot(
            deviceId = "dev-1",
            displayName = "Ana's phone",
            childId = "c1",
            version = 2,
            epochDay = 20_000,
            usage = listOf(UsageEntry("games", 600)),
            requests = listOf(ExtraTimeRequest("r7", "games", 15, "please", 123)),
        )
        val wire = SyncProtocol.encodeChild(snapshot, familyKey)
        val decoded = SyncProtocol.decode(wire, familyKey, parent.public)
        assertInstanceOf(IncomingMessage.FromChild::class.java, decoded)
        assertEquals(snapshot, (decoded as IncomingMessage.FromChild).snapshot)
    }

    @Test
    fun `a legacy child snapshot without childId decodes with a blank default`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString(
            ChildSnapshot.serializer(),
            """{"deviceId":"d","displayName":"phone","version":1,"epochDay":1}""",
        )
        assertEquals("", decoded.childId)
        assertEquals(emptyList<ChildRequest>(), decoded.asks)
    }

    @Test
    fun `child asks round-trip through an envelope`() {
        val snapshot = ChildSnapshot(
            deviceId = "dev-1",
            displayName = "Ana",
            version = 3,
            epochDay = 20_000,
            asks = listOf(ChildRequest("a1", ChildRequest.KIND_APP, "Brawl Stars", 1000)),
        )
        val wire = SyncProtocol.encodeChild(snapshot, familyKey)
        val decoded = SyncProtocol.decode(wire, familyKey, parent.public) as IncomingMessage.FromChild
        assertEquals(snapshot.asks, decoded.snapshot.asks)
    }

    @Test
    fun `quarantined apps round-trip through an envelope`() {
        // The one field a parent acts on destructively (remove it from their child's phone), so
        // the package must arrive exactly as it left — a mangled one would remove nothing, or
        // something else.
        val snapshot = ChildSnapshot(
            deviceId = "dev-1",
            displayName = "Ana",
            version = 5,
            epochDay = 20_000,
            unauthorized = listOf(
                UnauthorizedApp("com.sneaky.app", "Sneaky", atMs = 1_700_000_000_000, suspended = true),
            ),
        )
        val wire = SyncProtocol.encodeChild(snapshot, familyKey)
        val decoded = SyncProtocol.decode(wire, familyKey, parent.public) as IncomingMessage.FromChild
        assertEquals(snapshot.unauthorized, decoded.snapshot.unauthorized)
    }

    @Test
    fun `child locations round-trip through an envelope`() {
        val snapshot = ChildSnapshot(
            deviceId = "dev-1",
            displayName = "Ana",
            version = 4,
            epochDay = 20_000,
            locations = listOf(
                LocationPoint(lat = 40.4168, lng = -3.7038, epochMs = 1_700_000_000_000, accuracyM = 12.5f),
                LocationPoint(lat = 40.4170, lng = -3.7040, epochMs = 1_700_000_300_000),
            ),
        )
        val wire = SyncProtocol.encodeChild(snapshot, familyKey)
        val decoded = SyncProtocol.decode(wire, familyKey, parent.public) as IncomingMessage.FromChild
        assertEquals(snapshot.locations, decoded.snapshot.locations)
    }

    @Test
    fun `parent location requests round-trip through an envelope`() {
        val snapshot = ParentSnapshot(
            version = 5,
            policyJson = "{}",
            locationRequests = listOf(LocationRequest("dev-1", 1_700_000_000_000)),
        )
        val wire = SyncProtocol.encodeParent(snapshot, familyKey, parent.private)
        val decoded = SyncProtocol.decode(wire, familyKey, parent.public) as IncomingMessage.FromParent
        assertEquals(snapshot.locationRequests, decoded.snapshot.locationRequests)
    }

    @Test
    fun `enforcement status and mock flag round-trip`() {
        val snapshot = ChildSnapshot(
            deviceId = "d", displayName = "phone", version = 1, epochDay = 1,
            enforcement = EnforcementStatus.ACCESSIBILITY,
            locations = listOf(LocationPoint(lat = 1.0, lng = 2.0, epochMs = 100L, mock = true)),
            pinWrongTotal = 7, lastWrongPinMs = 1_700_000_000_000,
        )
        val decoded = SyncProtocol.decode(SyncProtocol.encodeChild(snapshot, familyKey), familyKey, parent.public)
            as IncomingMessage.FromChild
        assertEquals(EnforcementStatus.ACCESSIBILITY, decoded.snapshot.enforcement)
        assertTrue(decoded.snapshot.locations.single().mock)
        assertEquals(7, decoded.snapshot.pinWrongTotal)
        assertEquals(1_700_000_000_000, decoded.snapshot.lastWrongPinMs)
    }

    @Test
    fun `legacy snapshot defaults enforcement unknown and mock false`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString(
            ChildSnapshot.serializer(),
            """{"deviceId":"d","displayName":"p","version":1,"epochDay":1,"locations":[{"lat":1.0,"lng":2.0,"epochMs":1}]}""",
        )
        assertEquals(EnforcementStatus.UNKNOWN, decoded.enforcement)
        assertTrue(!decoded.locations.single().mock)
        assertEquals(0, decoded.pinWrongTotal)
    }

    @Test
    fun `legacy snapshots without location fields default to empty`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val child = json.decodeFromString(
            ChildSnapshot.serializer(),
            """{"deviceId":"d","displayName":"phone","version":1,"epochDay":1}""",
        )
        assertEquals(emptyList<LocationPoint>(), child.locations)
        val parentSnap = json.decodeFromString(ParentSnapshot.serializer(), """{"version":1,"policyJson":"{}"}""")
        assertEquals(emptyList<LocationRequest>(), parentSnap.locationRequests)
    }

    @Test
    fun `a parent message signed by an impostor is rejected`() {
        val impostor = FamilyCrypto.generateSigningKeyPair()
        val snapshot = ParentSnapshot(version = 1, policyJson = "{}")
        // Impostor has the family key but not the parent's private key.
        val wire = SyncProtocol.encodeParent(snapshot, familyKey, impostor.private)
        assertNull(SyncProtocol.decode(wire, familyKey, parent.public))
    }

    @Test
    fun `a message with the wrong family key can't be decrypted`() {
        val snapshot = ChildSnapshot("d", "phone", 1, 1)
        val wire = SyncProtocol.encodeChild(snapshot, familyKey)
        assertNull(SyncProtocol.decode(wire, FamilyCrypto.generateFamilyKey(), parent.public))
    }

    @Test
    fun `garbage input decodes to null`() {
        assertNull(SyncProtocol.decode("not-json", familyKey, parent.public))
        assertNull(SyncProtocol.decode("", familyKey, parent.public))
    }

    @Test
    fun `parent signature actually covers the ciphertext (integrity)`() {
        val snapshot = ParentSnapshot(version = 1, policyJson = """{"a":1}""")
        val wire = SyncProtocol.encodeParent(snapshot, familyKey, parent.private)
        // Flip a character in the ciphertext field -> signature no longer matches.
        val tampered = wire.replace("\"ciphertext\":\"", "\"ciphertext\":\"A")
        assertNull(SyncProtocol.decode(tampered, familyKey, parent.public))
    }

    @Test
    fun `device health fields round-trip and default legacy-safe`() {
        val snapshot = ChildSnapshot(
            deviceId = "d", displayName = "phone", version = 1, epochDay = 1,
            usageAccessOn = false, appVersionCode = 18, appVersionName = "0.2.15",
        )
        val decoded = SyncProtocol.decode(SyncProtocol.encodeChild(snapshot, familyKey), familyKey, parent.public)
            as IncomingMessage.FromChild
        assertEquals(false, decoded.snapshot.usageAccessOn)
        assertEquals(18, decoded.snapshot.appVersionCode)
        assertEquals("0.2.15", decoded.snapshot.appVersionName)

        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val legacy = json.decodeFromString(
            ChildSnapshot.serializer(),
            """{"deviceId":"d","displayName":"p","version":1,"epochDay":1}""",
        )
        assertTrue(legacy.usageAccessOn) // no false alarm from children that don't report it
        assertEquals(0, legacy.appVersionCode)
    }

    @Test
    fun `a legacy envelope with an uncompressed payload still decodes`() {
        // Old builds encrypted raw JSON (no gzip). Build such an envelope by hand.
        val snapshot = ChildSnapshot("d", "phone", 1, 1)
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        val rawPayload = json.encodeToString(ChildSnapshot.serializer(), snapshot).toByteArray()
        val ciphertext = FamilyCrypto.encrypt(familyKey, rawPayload)
        val wire = """{"kind":"child","senderId":"d","version":1,"ciphertext":"${FamilyCrypto.toB64(ciphertext)}","signature":null}"""
        val decoded = SyncProtocol.decode(wire, familyKey, parent.public)
        assertInstanceOf(IncomingMessage.FromChild::class.java, decoded)
        assertEquals(snapshot, (decoded as IncomingMessage.FromChild).snapshot)
    }

    @Test
    fun `a large child snapshot compresses under the ntfy message cap`() {
        // Regression for the silent HTTP 413: a realistic worst-case snapshot (many apps,
        // 12h of fixes, a week of history) must fit in ntfy's default 4096-byte body limit.
        val snapshot = ChildSnapshot(
            deviceId = "dev-1", displayName = "Ana's phone", childId = "c1", version = 9, epochDay = 20_000,
            usage = (1..6).map { UsageEntry("category-$it", it * 600L) },
            history = (1..7).map { day -> DayUsage(20_000L - day, (1..6).map { UsageEntry("category-$it", it * 500L) }) },
            apps = (1..60).map { InstalledAppInfo("com.example.app$it.some.long.package", "Application Number $it") },
            locations = (1..48).map {
                LocationPoint(lat = 40.0 + it * 0.001, lng = -3.7 - it * 0.001, epochMs = 1_700_000_000_000 + it * 900_000L, accuracyM = 15f)
            },
        )
        val wire = SyncProtocol.encodeChild(snapshot, familyKey)
        assertTrue(wire.toByteArray().size < 4096, "wire size ${wire.toByteArray().size} >= 4096")
        val decoded = SyncProtocol.decode(wire, familyKey, parent.public) as IncomingMessage.FromChild
        assertEquals(snapshot, decoded.snapshot)
    }

    @Test
    fun `decode tolerates unknown fields for forward compatibility`() {
        val snapshot = ChildSnapshot("d", "phone", 1, 1)
        val wire = SyncProtocol.encodeChild(snapshot, familyKey)
        val withExtra = wire.dropLast(1) + ""","futureField":true}"""
        assertTrue(SyncProtocol.decode(withExtra, familyKey, parent.public) is IncomingMessage.FromChild)
    }
}
