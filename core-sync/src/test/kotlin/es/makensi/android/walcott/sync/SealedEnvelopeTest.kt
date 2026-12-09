package es.makensi.android.walcott.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The envelope that keeps its metadata from the relay, and the rollout in which both envelopes
 * are on the wire at once.
 */
class SealedEnvelopeTest {

    private val familyKey = FamilyCrypto.generateFamilyKey()
    private val parentPair = FamilyCrypto.generateSigningKeyPair()
    private val parentSnapshot = ParentSnapshot(version = 42, policyJson = "{\"x\":1}", parentInstanceId = "phone-a")
    private val childSnapshot = ChildSnapshot(deviceId = "kid-phone-1", displayName = "Ana", version = 9, epochDay = 20_000)
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `a sealed envelope shows the relay nothing but the box`() {
        val parentWire = SyncProtocol.encodeParent(parentSnapshot, familyKey, parentPair.private, sealed = true)
        val childWire = SyncProtocol.encodeChild(childSnapshot, familyKey, sealed = true)
        for (wire in listOf(parentWire, childWire)) {
            assertEquals(setOf("e"), json.parseToJsonElement(wire).jsonObject.keys)
            assertFalse("parent" in wire || "child" in wire || "kid-phone-1" in wire, wire)
        }
    }

    @Test
    fun `both envelopes decode on a new receiver`() {
        for (sealed in listOf(false, true)) {
            val parent = SyncProtocol.decode(
                SyncProtocol.encodeParent(parentSnapshot, familyKey, parentPair.private, sealed = sealed),
                familyKey, parentPair.public,
            )
            assertEquals(parentSnapshot, (parent as IncomingMessage.FromParent).snapshot)
            val child = SyncProtocol.decode(SyncProtocol.encodeChild(childSnapshot, familyKey, sealed), familyKey, parentPair.public)
            assertEquals(childSnapshot, (child as IncomingMessage.FromChild).snapshot)
            val diag = DiagPayload(deviceId = "kid-phone-1", atMs = 1_000, logLines = listOf("a", "b"))
            val decodedDiag = SyncProtocol.decode(SyncProtocol.encodeChildDiag(diag, familyKey, sealed), familyKey, parentPair.public)
            assertEquals(diag, (decodedDiag as IncomingMessage.FromChildDiag).payload)
        }
    }

    @Test
    fun `a sealed parent envelope signed by anyone else is refused`() {
        val stranger = FamilyCrypto.generateSigningKeyPair()
        val wire = SyncProtocol.encodeParent(parentSnapshot, familyKey, stranger.private, sealed = true)
        assertNull(SyncProtocol.decode(wire, familyKey, parentPair.public))
    }

    @Test
    fun `a child holding the family key cannot pass a sealed message off as the parent's`() {
        // Seal a parent snapshot the way a child could — with the family key and no parent signature.
        val forged = SyncProtocol.encodeParent(parentSnapshot, familyKey, FamilyCrypto.generateSigningKeyPair().private, sealed = true)
        assertNull(SyncProtocol.decode(forged, familyKey, parentPair.public))
    }

    @Test
    fun `a sealed envelope under another family's key is refused`() {
        val wire = SyncProtocol.encodeParent(parentSnapshot, FamilyCrypto.generateFamilyKey(), parentPair.private, sealed = true)
        assertNull(SyncProtocol.decode(wire, familyKey, parentPair.public))
    }

    @Test
    fun `a flipped byte in a sealed envelope is refused, not crashed on`() {
        val wire = SyncProtocol.encodeParent(parentSnapshot, familyKey, parentPair.private, sealed = true)
        val box = FamilyCrypto.fromB64(json.parseToJsonElement(wire).jsonObject["e"]!!.toString().trim('"'))
        box[box.size / 2] = (box[box.size / 2].toInt() xor 1).toByte()
        assertNull(SyncProtocol.decode("{\"e\":\"${FamilyCrypto.toB64(box)}\"}", familyKey, parentPair.public))
        assertNull(SyncProtocol.decode("{\"e\":\"not base64 !!\"}", familyKey, parentPair.public))
        assertNull(SyncProtocol.decode("{\"e\":42}", familyKey, parentPair.public))
    }

    @Test
    fun `a sealed signature cannot be lifted onto other contents`() {
        // The signature covers what is inside, kind and sender included: a signed parent box
        // re-sealed with different contents keeps no signature that verifies.
        val wire = SyncProtocol.encodeParent(parentSnapshot, familyKey, parentPair.private, sealed = true)
        val tampered = SyncProtocol.encodeParent(parentSnapshot.copy(version = 43), familyKey, parentPair.private, sealed = true)
        val box1 = Sealed.open(familyKey, FamilyCrypto.fromB64(wire.substringAfter("\"e\":\"").substringBefore('"')))!!
        val box2 = Sealed.open(familyKey, FamilyCrypto.fromB64(tampered.substringAfter("\"e\":\"").substringBefore('"')))!!
        val spliced = byteArrayOf(1, box1.signature.size.toByte()) + box1.signature + box2.body
        val resealed = "{\"e\":\"${FamilyCrypto.toB64(FamilyCrypto.encrypt(familyKey, spliced))}\"}"
        assertNull(SyncProtocol.decode(resealed, familyKey, parentPair.public))
    }

    @Test
    fun `a restored parent's sealed envelope is accepted through its rotation certificate`() {
        val restored = FamilyCrypto.generateSigningKeyPair()
        val cert = KeyRotation.create(restored.public, parentPair.private)
        val wire = SyncProtocol.encodeParent(parentSnapshot, familyKey, restored.private, rotation = cert, sealed = true)
        val decoded = SyncProtocol.decodeVerbose(wire, familyKey, parentPair.public)
        assertNotNull(decoded)
        assertEquals(FamilyCrypto.toB64(restored.public.encoded), decoded!!.rotatedParentPublicKeyB64)
        // And a certificate from anybody else does not bless it.
        val impostorCert = KeyRotation.create(restored.public, FamilyCrypto.generateSigningKeyPair().private)
        val forged = SyncProtocol.encodeParent(parentSnapshot, familyKey, restored.private, rotation = impostorCert, sealed = true)
        assertNull(SyncProtocol.decodeVerbose(forged, familyKey, parentPair.public))
    }

    /** The envelope as builds before [RemoteAction.SEALED_MIN_VERSION] declare it: every field required. */
    @Serializable
    private data class OldEnvelope(
        val kind: String,
        val senderId: String,
        val version: Long,
        val ciphertext: String,
        val signature: String? = null,
    )

    @Test
    fun `an old build's decoding path refuses a sealed envelope cleanly`() {
        val wire = SyncProtocol.encodeParent(parentSnapshot, familyKey, parentPair.private, sealed = true)
        // What 0.120 does first with any message: parse the envelope, inside runCatching. It fails,
        // which makes the message one more unreadable thing on the topic, dropped like any other.
        assertTrue(runCatching { json.decodeFromString(OldEnvelope.serializer(), wire) }.isFailure)
    }

    @Test
    fun `an old build's envelope still reads the same way it always did`() {
        val wire = SyncProtocol.encodeParent(parentSnapshot, familyKey, parentPair.private)
        val old = json.decodeFromString(OldEnvelope.serializer(), wire)
        assertEquals("parent", old.kind)
        assertEquals(42L, old.version)
    }

    @Test
    fun `senders seal only once every reader can open it`() {
        assertFalse(RemoteAction.parentSeals(emptyList()))
        assertFalse(RemoteAction.parentSeals(listOf(170, 169)))
        assertTrue(RemoteAction.parentSeals(listOf(170, 171)))
        // A second parent phone still on 169 has to read this one's snapshots too.
        assertFalse(RemoteAction.parentSeals(listOf(170, 171), otherParentVersionCodes = listOf(169)))
        assertTrue(RemoteAction.parentSeals(listOf(170), otherParentVersionCodes = listOf(170)))
        val now = 100L * RemoteAction.PARENT_PHONE_LIVE_MS
        assertFalse(RemoteAction.childSeals(emptyMap(), now))
        assertFalse(RemoteAction.childSeals(mapOf("a" to ParentPhone(169, now)), now))
        assertTrue(RemoteAction.childSeals(mapOf("a" to ParentPhone(RemoteAction.SEALED_MIN_VERSION, now)), now))
    }

    @Test
    fun `a child seals only when every parent phone heard this week can open it`() {
        val now = 100L * RemoteAction.PARENT_PHONE_LIVE_MS
        val day = RemoteAction.PARENT_PHONE_LIVE_MS / 7
        // The second parent phone has not updated yet: the newest build is not the question.
        val both = mapOf("mum" to ParentPhone(170, now), "dad" to ParentPhone(169, now - day))
        assertFalse(RemoteAction.childSeals(both, now))
        // Dad's phone was wiped a fortnight ago and never came back: it no longer holds the family.
        val gone = both + ("dad" to ParentPhone(169, now - 14 * day))
        assertTrue(RemoteAction.childSeals(gone, now))
        // Nobody heard this week: every phone on file still counts.
        val quiet = mapOf("mum" to ParentPhone(170, now - 9 * day), "dad" to ParentPhone(169, now - 14 * day))
        assertFalse(RemoteAction.childSeals(quiet, now))
    }

    @Test
    fun `an old build behind the rules the child runs does not hold sealing off`() {
        val now = 100L * RemoteAction.PARENT_PHONE_LIVE_MS
        // Mum's phone on 170 publishes the rules the child runs, at 500.
        val mum = ParentPhone(170, now, version = 500)
        // A 169 snapshot at 40 — a handed-over phone, or one the relay replayed under a key the
        // child had forgotten — is not the phone managing the family.
        val stale = mapOf("mum" to mum, "" to ParentPhone(169, now, version = 40))
        assertTrue(RemoteAction.childSeals(stale, now, appliedVersion = 500))
        // A 169 phone that IS publishing the rules the child runs still holds it off.
        val managing = mapOf("mum" to mum, "dad" to ParentPhone(169, now, version = 500))
        assertFalse(RemoteAction.childSeals(managing, now, appliedVersion = 500))
    }

    @Test
    fun `a child updated from a build without per-phone records keeps sealing`() {
        val now = 100L * RemoteAction.PARENT_PHONE_LIVE_MS
        val seeded = RemoteAction.parentPhonesOrSeed(emptyMap(), highestBuild = 170, lastHeardMs = now, appliedVersion = 9)
        assertTrue(RemoteAction.childSeals(seeded, now, appliedVersion = 9))
        // Never heard a parent at all: nothing to seed.
        assertTrue(RemoteAction.parentPhonesOrSeed(emptyMap(), 0, now, 0).isEmpty())
        // Once a phone is on file, the seed is gone.
        val heard = mapOf("mum" to ParentPhone(169, now, version = 9))
        assertEquals(heard, RemoteAction.parentPhonesOrSeed(heard, 170, now, 9))
    }

    @Test
    fun `hearing a parent phone keeps its newest snapshot version`() {
        var phones = RemoteAction.heardParentPhone(emptyMap(), "mum", 170, 1_000, snapshotVersion = 50)
        phones = RemoteAction.heardParentPhone(phones, "mum", 170, 2_000, snapshotVersion = 30)
        assertEquals(50L, phones.getValue("mum").version)
    }

    @Test
    fun `hearing a parent phone keeps its highest build and forgets the longest silent`() {
        var phones = RemoteAction.heardParentPhone(emptyMap(), "mum", 170, 1_000)
        // A replayed older snapshot cannot take the build back down, nor the time.
        phones = RemoteAction.heardParentPhone(phones, "mum", 169, 500)
        assertEquals(ParentPhone(170, 1_000), phones["mum"])
        phones = RemoteAction.heardParentPhone(phones, "a", 170, 10)
        phones = RemoteAction.heardParentPhone(phones, "b", 170, 20)
        phones = RemoteAction.heardParentPhone(phones, "c", 170, 30)
        phones = RemoteAction.heardParentPhone(phones, "d", 170, 5)
        assertEquals(SyncEngine.MAX_SEEN_PARENTS, phones.size)
        assertTrue("d" in phones)
        assertFalse("a" in phones)
    }

    @Test
    fun `a family mid-rollout reads both envelopes from the same topic`() {
        // The parent still writes the old envelope for a child on 169, while an updated child
        // already seals its own; the parent reads both, in either order.
        val messages = listOf(
            SyncProtocol.encodeChild(childSnapshot, familyKey, sealed = true),
            SyncProtocol.encodeChild(childSnapshot.copy(deviceId = "kid-phone-2", version = 3), familyKey, sealed = false),
            SyncProtocol.encodeParent(parentSnapshot, familyKey, parentPair.private, sealed = false),
        )
        val decoded = messages.map { SyncProtocol.decode(it, familyKey, parentPair.public) }
        assertEquals(listOf("kid-phone-1", "kid-phone-2"), decoded.take(2).map { (it as IncomingMessage.FromChild).snapshot.deviceId })
        assertTrue(decoded[2] is IncomingMessage.FromParent)
    }

    @Test
    fun `a parent snapshot fits the same ceiling sealed as it did in the clear`() {
        // Moving the metadata in must not cost a family the room its rules need.
        val big = parentSnapshot.copy(policyJson = "{\"rules\":\"" + "abcdefgh".repeat(300) + "\"}")
        val clear = SyncProtocol.encodeParent(big, familyKey, parentPair.private).length
        val sealed = SyncProtocol.encodeParent(big, familyKey, parentPair.private, sealed = true).length
        assertTrue(sealed <= clear + 64, "sealed $sealed vs clear $clear")
    }
}
