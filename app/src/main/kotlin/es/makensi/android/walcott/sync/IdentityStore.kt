package es.makensi.android.walcott.sync

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import es.makensi.android.walcott.data.FamilyIds
import es.makensi.android.walcott.data.WalcottDataStores
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

/**
 * Persists this device's [FamilyIdentity] within one family, as JSON in DataStore. A parent
 * holding several families has one of these per family (its own topic, keys and device id);
 * a child device only ever has the default one.
 */
class IdentityStore(context: Context, familyId: String = FamilyIds.DEFAULT) {

    private val dataStore = WalcottDataStores.get(context, WalcottDataStores.fileName(FILE, familyId))
    private val key = stringPreferencesKey("identity_json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = FamilyIdentity.serializer()

    private fun decode(raw: String?): FamilyIdentity =
        raw?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() } ?: FamilyIdentity()

    val identity: Flow<FamilyIdentity> = with(es.makensi.android.walcott.data.WalcottDataStores) { dataStore.data.map { decode(it[key]) }.retryingReads() }

    suspend fun current(): FamilyIdentity = dataStore.data.map { decode(it[key]) }.first()

    suspend fun save(identity: FamilyIdentity) {
        dataStore.edit { it[key] = json.encodeToString(serializer, identity) }
    }

    /**
     * Reads, transforms and writes in one DataStore edit, and answers what was written: for a
     * change computed from what is stored, which a save of an earlier read would race.
     */
    suspend fun update(transform: (FamilyIdentity) -> FamilyIdentity): FamilyIdentity {
        var written = FamilyIdentity()
        dataStore.edit { prefs ->
            val raw = prefs[key]
            // Never over a blob this build cannot read: decoded, it is a blank identity, and
            // written back it turns a paired phone into an unpaired one for good.
            val current = if (raw == null) FamilyIdentity() else runCatching { json.decodeFromString(serializer, raw) }.getOrNull()
                ?: throw IdentityUnreadableException()
            written = transform(current)
            prefs[key] = json.encodeToString(serializer, written)
        }
        return written
    }

    private companion object {
        const val FILE = "walcott_identity"
    }
}

/** The stored identity could not be read, so an edit of it was refused (see [IdentityStore.update]). */
class IdentityUnreadableException : IllegalStateException("the stored identity is unreadable; not editing it")
