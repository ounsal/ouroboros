package com.ouroboros.ring.health

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ouroboros.ring.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant
import java.util.UUID

/**
 * Per-type sync checkpoint. Saved as one JSON value per type, so a
 * checkpoint moves atomically (token, cursor and watermark together).
 * Times are epoch milliseconds.
 */
@Serializable
data class TypeSync(
    /** Live changes token, advanced only after a 200. */
    @SerialName("changes_token") val changesToken: String? = null,
    /** Token taken before a replay (backfill or recovery); promoted when the replay ends. */
    @SerialName("pending_token") val pendingToken: String? = null,
    @SerialName("pending_token_at_ms") val pendingTokenAtMs: Long? = null,
    @SerialName("backfill_done") val backfillDone: Boolean = false,
    /** Start time of the last backfill record the server acknowledged. */
    @SerialName("backfill_cursor_ms") val backfillCursorMs: Long? = null,
    /**
     * Whether history read was granted for every run of the backfill and,
     * once it is done, of every changes or recovery run since; null while
     * none ran. False reopens the backfill when history read is granted.
     */
    @SerialName("backfill_history") val backfillHistory: Boolean? = null,
    /** Fixed start of an expired-token replay in progress; null when none is. */
    @SerialName("recovery_from_ms") val recoveryFromMs: Long? = null,
    /** Start time of the last recovery record the server acknowledged. */
    @SerialName("recovery_cursor_ms") val recoveryCursorMs: Long? = null,
    /** The server holds this type complete up to here (except deletions in an unresolved gap). */
    @SerialName("watermark_ms") val watermarkMs: Long? = null,
    /** "from/to" (UTC) of token-expiry gaps whose deletions were never seen; merged, never cleared. */
    @SerialName("deletions_unresolved") val deletionsUnresolved: String? = null,
    /** "from/to" of the same gaps: upserts written in them but dated before the replay may be missing. */
    @SerialName("upserts_unresolved") val upsertsUnresolved: String? = null,
)

/** A daily reconcile in progress: fixed window, finished types, resume cursor. Epoch ms. */
@Serializable
data class ReconcileRun(
    @SerialName("from_ms") val fromMs: Long,
    @SerialName("to_ms") val toMs: Long,
    @SerialName("done_types") val doneTypes: List<String> = emptyList(),
    @SerialName("cursor_type") val cursorType: String? = null,
    @SerialName("cursor_ms") val cursorMs: Long? = null,
)

/** Persistent sync state the engine reads and writes. Tests use an in-memory copy. */
interface HealthSyncState {
    suspend fun installId(): String
    suspend fun typeSync(type: HcType): TypeSync
    suspend fun setTypeSync(type: HcType, value: TypeSync)
    suspend fun lastSuccess(): Instant?
    suspend fun setLastSuccess(at: Instant)
    suspend fun lastReconcile(): Instant?
    suspend fun setLastReconcile(at: Instant)
    suspend fun reconcileRun(): ReconcileRun?
    suspend fun setReconcileRun(run: ReconcileRun?)
    suspend fun lastError(): String?
    suspend fun setLastError(error: String?)
    /** Records the server acknowledged in the latest pass (reset to 0 when a pass starts). */
    suspend fun lastPassPosted(): Int?
    suspend fun setLastPassPosted(count: Int)
}

// Its own DataStore file, kept out of cloud backup (see backup rules):
// it holds the token override and device-bound changes tokens.
private val Context.healthSyncStore: DataStore<Preferences> by preferencesDataStore(name = "health_sync")

class HealthSyncPrefs(private val context: Context) : HealthSyncState {

    private val store get() = context.healthSyncStore

    private val urlOverrideKey = stringPreferencesKey("url_override")
    private val tokenOverrideKey = stringPreferencesKey("token_override")
    private val installIdKey = stringPreferencesKey("install_id")
    private val lastSuccessKey = longPreferencesKey("last_success_ms")
    private val lastReconcileKey = longPreferencesKey("last_reconcile_ms")
    private val lastErrorKey = stringPreferencesKey("last_error")
    private val reconcileRunKey = stringPreferencesKey("reconcile_run")
    private val lastPassPostedKey = intPreferencesKey("last_pass_posted")

    private fun typeKey(t: HcType) = stringPreferencesKey("type_sync_${t.wire}")

    // ---- flows for the Settings screen ----
    val urlOverride: Flow<String> = store.data.map { it[urlOverrideKey] ?: "" }
    val tokenOverride: Flow<String> = store.data.map { it[tokenOverrideKey] ?: "" }
    val lastSuccessFlow: Flow<Instant?> = store.data.map { p -> p[lastSuccessKey]?.let { Instant.ofEpochMilli(it) } }
    val lastErrorFlow: Flow<String?> = store.data.map { it[lastErrorKey] }
    val lastPassPostedFlow: Flow<Int?> = store.data.map { it[lastPassPostedKey] }
    /** Every type's saved checkpoint, for the card's progress lines. */
    val typeSyncFlow: Flow<Map<HcType, TypeSync>> = store.data.map { p ->
        HcType.entries.associateWith { t ->
            p[typeKey(t)]?.let { raw ->
                runCatching { HcJson.decodeFromString(TypeSync.serializer(), raw) }.getOrNull()
            } ?: TypeSync()
        }
    }

    suspend fun setUrlOverride(url: String) = putOrRemove(urlOverrideKey, url.trim())
    suspend fun setTokenOverride(token: String) = putOrRemove(tokenOverrideKey, token.trim())

    /** Settings override wins; else the value baked in at build time. */
    suspend fun effectiveUrl(): String = urlOverride.first().ifBlank { BuildConfig.HC_INTAKE_URL }
    suspend fun effectiveToken(): String = tokenOverride.first().ifBlank { BuildConfig.HC_INTAKE_TOKEN }

    // ---- HealthSyncState ----
    override suspend fun installId(): String {
        store.data.first()[installIdKey]?.let { return it }
        var id = ""
        store.edit { p ->
            id = p[installIdKey] ?: UUID.randomUUID().toString().also { p[installIdKey] = it }
        }
        return id
    }

    override suspend fun typeSync(type: HcType): TypeSync =
        store.data.first()[typeKey(type)]?.let { raw ->
            runCatching { HcJson.decodeFromString(TypeSync.serializer(), raw) }.getOrNull()
        } ?: TypeSync()

    override suspend fun setTypeSync(type: HcType, value: TypeSync) {
        val raw = HcJson.encodeToString(TypeSync.serializer(), value)
        store.edit { it[typeKey(type)] = raw }
    }

    override suspend fun lastSuccess(): Instant? = lastSuccessFlow.first()
    override suspend fun setLastSuccess(at: Instant) {
        store.edit { it[lastSuccessKey] = at.toEpochMilli() }
    }

    override suspend fun lastReconcile(): Instant? =
        store.data.first()[lastReconcileKey]?.let { Instant.ofEpochMilli(it) }

    override suspend fun setLastReconcile(at: Instant) {
        store.edit { it[lastReconcileKey] = at.toEpochMilli() }
    }

    override suspend fun reconcileRun(): ReconcileRun? =
        store.data.first()[reconcileRunKey]?.let { raw ->
            runCatching { HcJson.decodeFromString(ReconcileRun.serializer(), raw) }.getOrNull()
        }

    override suspend fun setReconcileRun(run: ReconcileRun?) =
        putOrRemove(reconcileRunKey, run?.let { HcJson.encodeToString(ReconcileRun.serializer(), it) })

    override suspend fun lastError(): String? = store.data.first()[lastErrorKey]
    override suspend fun setLastError(error: String?) = putOrRemove(lastErrorKey, error)

    override suspend fun lastPassPosted(): Int? = lastPassPostedFlow.first()
    override suspend fun setLastPassPosted(count: Int) {
        store.edit { it[lastPassPostedKey] = count }
    }

    private suspend fun putOrRemove(key: Preferences.Key<String>, value: String?) {
        store.edit { if (value.isNullOrEmpty()) it.remove(key) else it[key] = value }
    }
}
