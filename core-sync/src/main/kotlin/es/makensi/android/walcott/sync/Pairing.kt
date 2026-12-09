package es.makensi.android.walcott.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Everything a device needs to join the family, encoded into the parent's pairing QR:
 * the ntfy topic, the shared family key, and the parent's public key (to verify parent
 * messages). The parent's private key never leaves the parent device.
 *
 * QRs are per-child: they also carry the registry childId, the assigned name and the
 * family name. All three default to "" so old QRs and old apps degrade to anonymous pairing.
 */
@Serializable
data class PairingPayload(
    val topic: String,
    val familyKeyB64: String,
    val parentPublicKeyB64: String,
    val ntfyServer: String = RelayServer.DEFAULT,
    val childId: String = "",
    val childName: String = "",
    val familyName: String = "",
    /**
     * The family's backup relays and credentials (see [RelayPlan]), so a phone paired while the
     * family has backups starts with them rather than waiting for the parent's next snapshot —
     * which would never come if the primary were the relay that had just died. Null when the
     * family has none, and from older parents.
     */
    val relayPlan: RelayPlan? = null,
) {
    fun encode(): String = PREFIX + FamilyCrypto.toB64(json.encodeToString(serializer(), this).toByteArray())

    companion object {
        private const val PREFIX = "walcott1:"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun decode(text: String): PairingPayload? {
            if (!text.startsWith(PREFIX)) return null
            return runCatching {
                val bytes = FamilyCrypto.fromB64(text.removePrefix(PREFIX))
                json.decodeFromString(serializer(), String(bytes))
            }.getOrNull()
        }
    }
}
