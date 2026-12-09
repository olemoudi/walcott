package es.makensi.android.walcott.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

/**
 * Persists one family's [PolicySettings] as a single JSON blob in Preferences DataStore.
 * [familyId] picks the file; the first family keeps the original name (see [FamilyIds.DEFAULT]).
 */
class SettingsStore internal constructor(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context, familyId: String = FamilyIds.DEFAULT) :
        this(WalcottDataStores.get(context, WalcottDataStores.fileName(FILE, familyId)))

    private val key = stringPreferencesKey("policy_json")

    /** Where a blob this build could not read is set aside, once, before anything is written over it. */
    private val unreadableKey = stringPreferencesKey("policy_json_unreadable")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = PolicySettings.serializer()

    /**
     * Set when a stored blob was present but wouldn't decode. That case is quietly disastrous
     * on a child, in the direction one would not guess: limits are per app, so an EMPTY policy
     * blocks nothing at all, and an empty restriction set is an instruction to clear every
     * device restriction — a child with a broken file would come out with no rules and no
     * protection. So the last policy this process decoded is kept and handed out instead (see
     * [decode]); when there is none, the empty fallback says so ([PolicySettings.fallback]) and
     * the restriction appliers stand still. Either way the parent's periodic re-emit can't
     * repair it — re-emits reuse the same version, which the replay gate rejects — so
     * [es.makensi.android.walcott.sync.SyncManager] consumes this to force the next parent snapshot to be
     * adopted. Re-set on every read while it lasts, so losing the flag can't strand the device.
     */
    @Volatile
    var corruptionSeen: Boolean = false
        private set

    /** Reads and clears the flag (see [corruptionSeen]). */
    fun consumeCorruption(): Boolean {
        val seen = corruptionSeen
        corruptionSeen = false
        return seen
    }

    /**
     * The last blob decoded and what it decoded to, so the same JSON is never parsed twice.
     *
     * This is not a micro-optimisation. [settings] is a cold flow: every collector re-runs
     * [decode] on every emission, and [current] is `settings.first()`, so each call parses the
     * whole policy afresh. The enforcement loop asks for the config AND the idle-earn config on
     * every tick — two full parses of a large object graph every two seconds while a child is
     * using a limited app, plus one per emission in the VPN service, the accessibility blocker
     * and each screen collecting it.
     *
     * The policy only changes when someone edits it or a parent snapshot arrives, which is
     * roughly never in these terms. Comparing the raw string first costs a memory scan against a
     * full parse, and the common case is DataStore handing back the identical instance, which
     * `===` settles immediately. [PolicySettings] is an immutable data class, so handing the same
     * instance to every caller is safe.
     */
    // ONE volatile holding both halves, not two: written separately, a reader racing an update
    // could see the new raw string beside the previously decoded object and hand out the wrong
    // policy — on a child device, the wrong set of blocked apps.
    private class Decoded(val raw: String, val settings: PolicySettings)

    @Volatile private var cache: Decoded? = null

    private fun decode(prefs: Preferences): PolicySettings {
        val raw = prefs[key]
        if (raw == null) {
            // Nothing stored is normally a fresh install. It is something else entirely when the
            // FILE itself was unreadable and had to be started over (see WalcottDataStores): this
            // device just lost the rules it was enforcing, and the parent's re-emits reuse a
            // version the replay gate would reject — so it would sit on an empty policy until
            // somebody happened to edit a rule. Raising the same flag a bad blob raises is what
            // makes the next parent snapshot adopted whatever its version.
            if (prefs[WalcottDataStores.REPLACED] == true) {
                corruptionSeen = true
                return lastGood() ?: PolicySettings(fallback = true)
            }
            return PolicySettings()
        }
        cache?.let { hit -> if (raw === hit.raw || raw == hit.raw) return hit.settings }
        val decoded = runCatching { json.decodeFromString(serializer, raw) }
            // Anything written when limits were per category arrives in the shape the rest of
            // the app no longer speaks. Converting on READ rather than in a one-shot migration
            // means it also covers a policy that arrives over the wire from a parent who hasn't
            // updated yet, and it is idempotent (see [PolicySettings.migratedFromCategories]).
            .map { it.migratedFromCategories() }
            .getOrElse {
                corruptionSeen = true
                es.makensi.android.walcott.debug.DebugLog.e(TAG, "stored policy is unreadable; keeping the last good one", it)
                // Deliberately NOT cached under this raw. The flag has to be re-raised on every
                // read while the corruption lasts (see [corruptionSeen]) — caching the fallback
                // would raise it exactly once, and a consumer that had already taken it would
                // never see it again, stranding the device.
                return lastGood() ?: PolicySettings(fallback = true)
            }
        cache = Decoded(raw, decoded)
        return decoded
    }

    /**
     * The last policy that decoded in this process, if any — what a child keeps enforcing while
     * the stored one cannot be read. It is only ever a policy the parent actually sent.
     */
    private fun lastGood(): PolicySettings? = cache?.settings

    val settings: Flow<PolicySettings> = with(WalcottDataStores) { dataStore.data.map { prefs -> decode(prefs) }.retryingReads() }

    suspend fun current(): PolicySettings = dataStore.data.map { prefs -> decode(prefs) }.first()

    /**
     * Saves `transform` of the stored policy.
     *
     * Refused with [PolicyUnreadableException] while there is no real policy to start from — the
     * stored one does not decode and none decoded earlier in this process — unless the caller
     * says the result does not depend on it ([overUnreadable]). An edit applied to the stand-in
     * is an edit applied to an EMPTY policy, and saving it saved the emptiness: on a parent the
     * first such write was the start-up seeding itself, the version went up, and every child
     * adopted a family with no rules at all. The writers that replace the policy wholesale (a
     * reset, a restore, a child adopting its parent's rules) pass [overUnreadable]: they are
     * exactly how it gets better.
     *
     * A blob that will not decode is set aside before anything is written over it, so what was
     * lost is still on the phone for whoever comes to look.
     */
    suspend fun update(overUnreadable: Boolean = false, transform: (PolicySettings) -> PolicySettings) {
        dataStore.edit { prefs ->
            val current = decode(prefs)
            if (current.fallback && !overUnreadable) throw PolicyUnreadableException()
            val raw = prefs[key]
            if (raw != null && prefs[unreadableKey] == null &&
                runCatching { json.decodeFromString(serializer, raw) }.isFailure
            ) {
                prefs[unreadableKey] = raw
            }
            prefs[key] = json.encodeToString(serializer, transform(current))
            prefs.remove(WalcottDataStores.REPLACED)
        }
    }

    private companion object {
        const val TAG = "WalcottPolicy"
        const val FILE = "walcott_policy"
    }
}

/** See [SettingsStore.update]: the stored policy cannot be read, so an edit to it would save an empty one. */
class PolicyUnreadableException : IllegalStateException("the stored policy cannot be read; refusing to save an edit of an empty stand-in")
