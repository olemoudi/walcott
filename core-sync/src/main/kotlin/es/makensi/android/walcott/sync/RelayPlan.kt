package es.makensi.android.walcott.sync

import kotlinx.serialization.Serializable

/**
 * One relay a family may talk through, with what a phone needs to use it.
 *
 * [token] is an ntfy access token, sent as `Authorization: Bearer <token>` on every request to
 * [url]; empty for a relay anyone may use. [largeMessages] says whether that server keeps a
 * message longer than one ntfy message as a file (see [RelayServer.keepsLargeMessages]), which
 * nothing on a phone can find out for itself.
 */
@Serializable
data class RelaySpec(
    val url: String,
    val token: String = "",
    val largeMessages: Boolean = false,
) {
    /**
     * This spec when it is fit to put on the wire or in a header, or null.
     *
     * A token goes into an HTTP header, and OkHttp throws on a header value with a control
     * character in it — on whatever thread is publishing. A signed plan is trusted, so this is a
     * guard against a typo or a paste with a line break in it, not against an attacker.
     */
    fun sanitized(cleartextAllowed: Boolean): RelaySpec? {
        val normalized = RelayServer.normalize(url, cleartextAllowed) ?: return null
        val cleanToken = token.trim()
        if (cleanToken.length > MAX_TOKEN_CHARS || cleanToken.any { it.code !in 0x21..0x7e }) return null
        return RelaySpec(normalized, cleanToken, largeMessages)
    }

    companion object {
        /** Far above an ntfy token (`tk_` and 29 characters), far below anything that hurts. */
        const val MAX_TOKEN_CHARS = 256

        /** A relay as a family first names it: large messages only where they are known to work. */
        fun of(url: String, token: String = ""): RelaySpec =
            RelaySpec(url, token, RelayServer.keepsLargeMessages(url))
    }
}

/**
 * The relays a family knows about, in order of preference, and which edition of that list this is.
 *
 * The family's primary relay stays where it always was ([FamilyIdentity.ntfyServer] on the phone,
 * moved by a migration); this is everything else a phone needs when that one stops answering —
 * the backups, in the order they should be tried, and the credentials for any of them, the
 * primary included. A relay's entry is looked up by URL, so the primary needs one only when it
 * has a token or a size limit of its own to say.
 *
 * It travels inside the parent's signed, encrypted snapshot and pairing code — a relay never sees
 * the list or the tokens — and a child takes a plan only when its [version] is newer than the one
 * it holds, so a replayed snapshot cannot put an old list back.
 */
@Serializable
data class RelayPlan(
    val version: Long = 0,
    val relays: List<RelaySpec> = emptyList(),
    /**
     * The relay the parent publishes on, as of this edition; empty from editions that did not say.
     * A plan naming a primary other than the one a child is on is the parent's switch order —
     * what a child whose relay has died goes looking for (see [RelayHunt]).
     */
    val primary: String = "",
) {
    fun specFor(url: String): RelaySpec? = relays.firstOrNull { it.url == url }

    fun tokenFor(url: String): String = specFor(url)?.token.orEmpty()

    /** Whether [url] keeps large messages: as the plan says, else as [RelayServer] knows. */
    fun largeMessages(url: String): Boolean = specFor(url)?.largeMessages ?: RelayServer.keepsLargeMessages(url)

    /** The relays to fall back on when [primary] is silent, in the order they are tried. */
    fun backups(primary: String): List<RelaySpec> = relays.filter { it.url != primary }

    /** [spec] added, or replacing the entry for its URL, as a new edition. */
    fun with(spec: RelaySpec, nowMs: Long): RelayPlan {
        val index = relays.indexOfFirst { it.url == spec.url }
        val next = if (index >= 0) relays.toMutableList().also { it[index] = spec } else relays + spec
        return RelayPlan(nextVersion(nowMs), next.take(MAX_RELAYS), primary)
    }

    /** The entry for [url] removed, as a new edition. */
    fun without(url: String, nowMs: Long): RelayPlan =
        RelayPlan(nextVersion(nowMs), relays.filterNot { it.url == url }, primary)

    /**
     * The version of the next edition: the wall clock, or one past this one if the clock is behind.
     * A clock rather than a counter because a parent restored from an old backup, or a second
     * parent phone, must still issue an edition every child takes as newer.
     */
    fun nextVersion(nowMs: Long): Long = maxOf(version + 1, nowMs)

    /** This plan with every entry a phone can use, and nothing else (see [RelaySpec.sanitized]). */
    fun sanitized(cleartextAllowed: Boolean): RelayPlan =
        copy(
            relays = relays.mapNotNull { it.sanitized(cleartextAllowed) }.distinctBy { it.url }.take(MAX_RELAYS),
            primary = primary.takeIf { it.isNotBlank() }?.let { RelayServer.normalize(it, cleartextAllowed) }.orEmpty(),
        )

    companion object {
        /**
         * How many relays a plan may name. A family needs one or two backups; every one the parent
         * publishes to is one more message per publish against that relay's own daily limit.
         */
        const val MAX_RELAYS = 5

        /** Whether a phone holding [stored] should take [incoming]: strictly newer only. */
        fun supersedes(incoming: RelayPlan?, stored: RelayPlan): Boolean =
            incoming != null && incoming.version > stored.version
    }
}
