package com.ouroboros.ring.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "ouroboros_prefs")

class RingPreferences(private val context: Context) {

    private val pairedMacKey = stringPreferencesKey("paired_mac")
    private val pairedNameKey = stringPreferencesKey("paired_name")
    private val speakWarningsKey = booleanPreferencesKey("speak_warnings")
    private val onboardedKey = booleanPreferencesKey("onboarded")
    private val withoutRingKey = booleanPreferencesKey("without_ring")

    val pairedMac: Flow<String?> = context.dataStore.data.map { it[pairedMacKey] }
    val pairedName: Flow<String?> = context.dataStore.data.map { it[pairedNameKey] }
    val speakWarnings: Flow<Boolean> = context.dataStore.data.map { it[speakWarningsKey] ?: false }
    val onboarded: Flow<Boolean> = context.dataStore.data.map { it[onboardedKey] ?: false }
    /** He chose "Continue without a ring": open the app unpaired (no fake pairing, no seeded data). */
    val withoutRing: Flow<Boolean> = context.dataStore.data.map { it[withoutRingKey] ?: false }

    suspend fun setPaired(mac: String, name: String?) {
        context.dataStore.edit {
            it[pairedMacKey] = mac
            if (name != null) it[pairedNameKey] = name else it.remove(pairedNameKey)
        }
    }

    suspend fun clearPaired() {
        context.dataStore.edit {
            it.remove(pairedMacKey)
            it.remove(pairedNameKey)
        }
    }

    suspend fun setSpeakWarnings(enabled: Boolean) {
        context.dataStore.edit { it[speakWarningsKey] = enabled }
    }

    suspend fun setOnboarded(done: Boolean) {
        context.dataStore.edit { it[onboardedKey] = done }
    }

    /** Wipes every key in the DataStore. Used by Diagnostics -> Start over. */
    suspend fun setWithoutRing(on: Boolean) {
        context.dataStore.edit { it[withoutRingKey] = on }
    }

    suspend fun clearAll() {
        context.dataStore.edit { it.clear() }
    }
}
