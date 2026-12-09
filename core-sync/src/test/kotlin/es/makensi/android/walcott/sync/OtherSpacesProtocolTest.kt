package es.makensi.android.walcott.sync

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A second user or a cloned-apps profile travels to the parent, and only new phones are asked to remove one. */
class OtherSpacesProtocolTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `a phone's other spaces reach the parent whole`() {
        val snapshot = ChildSnapshot(
            deviceId = "dev-1", displayName = "Ana", version = 1, epochDay = 20_000,
            otherSpaces = listOf(OtherSpace(serial = 11, kind = OtherSpace.KIND_PROFILE, apps = listOf("WhatsApp", "TikTok"))),
        )
        val back = json.decodeFromString(ChildSnapshot.serializer(), json.encodeToString(ChildSnapshot.serializer(), snapshot))
        assertEquals(snapshot.otherSpaces, back.otherSpaces)
    }

    @Test
    fun `an older phone that never says reads as having none`() {
        val old = """{"deviceId":"dev-1","displayName":"Ana","version":1,"epochDay":20000}"""
        assertEquals(emptyList<OtherSpace>(), json.decodeFromString(ChildSnapshot.serializer(), old).otherSpaces)
    }

    @Test
    fun `a space with fields a newer build added still decodes`() {
        val newer = """{"serial":4,"kind":"user","apps":[],"owner":"someone"}"""
        assertEquals(OtherSpace(4, OtherSpace.KIND_USER), json.decodeFromString(OtherSpace.serializer(), newer))
    }

    @Test
    fun `removal is offered only to a phone that understands it`() {
        assertFalse(RemoteAction.canRemoveSpaces(RemoteAction.SPACES_MIN_CHILD_VERSION - 1))
        assertTrue(RemoteAction.canRemoveSpaces(RemoteAction.SPACES_MIN_CHILD_VERSION))
        assertEquals(170, RemoteAction.SPACES_MIN_CHILD_VERSION)
    }

    @Test
    fun `a removal lives as long as any command`() {
        val day = 24 * 60 * 60 * 1000L
        assertFalse(RemoteAction.expired(RemoteAction.REMOVE_SPACE, 0, 6 * day))
        assertTrue(RemoteAction.expired(RemoteAction.REMOVE_SPACE, 0, SyncEngine.COMMAND_TTL_MS + 1))
    }
}
