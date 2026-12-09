package es.makensi.android.walcott.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.PrivateKey
import java.security.PublicKey
import javax.crypto.SecretKey

/**
 * What a re-connection code tells a child that is already in the family: where the family is now.
 *
 * [primary] is the relay the parent listens on and [plan] every other one it knows about (see
 * [RelayPlan]). The family key is NOT in it — the child already has it, and the code is shown on
 * a screen anyone in the room can photograph.
 */
@Serializable
data class RepointBody(
    val topic: String,
    val primary: String,
    val plan: RelayPlan,
    val issuedAtMs: Long,
    /** Present after a parent restore: lets a child that has not heard the restored parent yet verify it. */
    val rotation: RotationCert? = null,
)

/**
 * The contingency for a family whose every relay has stopped working, or that never set up a
 * backup: a code the parent shows and a child scans from its home, that adds the relays the parent
 * can be heard on now.
 *
 * Sealed under the family key and signed by the parent (see [Sealed]), so it needs no PIN: a
 * relay cannot read it, a child cannot forge one, and the signature is the parent's authority.
 * What it cannot do matters as much: it does not carry the family key, it cannot pair a stranger's
 * phone, and it does not free the phone or touch its rules. Its [RelayPlan.version] has to be newer
 * than the plan the child holds, so a photograph of an old code cannot put an old list back.
 */
object RepointCode {

    const val PREFIX = "walcott-relay1:"

    private val CONTEXT = "walcott-repoint:".toByteArray()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(body: RepointBody, familyKey: SecretKey, signingKey: PrivateKey): String {
        val bytes = json.encodeToString(RepointBody.serializer(), body).toByteArray()
        return PREFIX + FamilyCrypto.toB64(Sealed.seal(familyKey, bytes, signingKey, CONTEXT))
    }

    /** Whether [text] looks like a re-connection code at all, before any key is at hand. */
    fun looksLike(text: String): Boolean = text.trim().startsWith(PREFIX)

    sealed interface Verdict {
        data class Accepted(val body: RepointBody) : Verdict

        /** Not sealed with this family's key, or not signed by its parent. */
        data object NotThisFamily : Verdict

        /** This family's, but no newer than what the phone already has. */
        data object Stale : Verdict
    }

    /**
     * What a child holding [familyKey], trusting [parentPublicKey] and listening on [topic] should
     * make of [text], given the plan version it holds.
     */
    fun check(
        text: String,
        familyKey: SecretKey,
        parentPublicKey: PublicKey,
        topic: String,
        storedPlanVersion: Long,
    ): Verdict {
        val trimmed = text.trim()
        if (!trimmed.startsWith(PREFIX)) return Verdict.NotThisFamily
        val blob = runCatching { FamilyCrypto.fromB64(trimmed.removePrefix(PREFIX)) }.getOrNull()
            ?: return Verdict.NotThisFamily
        val opened = Sealed.open(familyKey, blob) ?: return Verdict.NotThisFamily
        val body = runCatching { json.decodeFromString(RepointBody.serializer(), String(opened.body)) }.getOrNull()
            ?: return Verdict.NotThisFamily
        val signed = opened.verifiedBy(parentPublicKey, CONTEXT) ||
            body.rotation?.let { KeyRotation.verify(it, parentPublicKey) }?.let { opened.verifiedBy(it, CONTEXT) } == true
        if (!signed || body.topic != topic) return Verdict.NotThisFamily
        if (body.plan.version <= storedPlanVersion) return Verdict.Stale
        return Verdict.Accepted(body)
    }
}
