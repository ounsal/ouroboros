package com.ouroboros.ring.health

import android.annotation.SuppressLint
import android.content.Context
import android.health.connect.HealthConnectException
import android.os.RemoteException
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.time.Instant

/** One page of the changes feed for one record type. */
data class ChangesPage(
    val upserts: List<HcRecord>,
    val deletions: List<HcDeletion>,
    val nextToken: String,
    val hasMore: Boolean,
    val tokenExpired: Boolean,
)

/** One page of a time-range read, ascending by start time. */
data class RecordsPage(
    val records: List<HcRecord>,
    val nextPageToken: String?,
)

/** Rate limit, binder or IO trouble: the caller should retry later. */
class HealthSourceTransientException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The small slice of Health Connect the sync engine needs. The engine
 * depends on this interface only, so unit tests run it against a fake.
 * Permissions are in short form ("READ_STEPS"), without the prefix.
 */
interface HealthSource {
    /** One of HcContract.SDK_AVAILABLE, SDK_UNAVAILABLE, SDK_UPDATE_REQUIRED. */
    fun sdkStatus(): String
    suspend fun grantedPermissions(): Set<String>
    fun backgroundReadAvailable(): Boolean
    fun historyReadAvailable(): Boolean
    suspend fun getChangesToken(type: HcType): String
    suspend fun getChanges(type: HcType, token: String): ChangesPage
    suspend fun readRecords(type: HcType, start: Instant, end: Instant, pageToken: String?, pageSize: Int): RecordsPage
}

/** The real implementation over the Jetpack Health Connect client. */
class HealthConnectSource(private val context: Context) : HealthSource {

    private val client: HealthConnectClient by lazy { HealthConnectClient.getOrCreate(context) }

    override fun sdkStatus(): String = sdkStatus(context)

    override suspend fun grantedPermissions(): Set<String> = guard {
        client.permissionController.getGrantedPermissions()
            .filter { it.startsWith(HcContract.PERMISSION_PREFIX) }
            .map { it.removePrefix(HcContract.PERMISSION_PREFIX) }
            .toSet()
    }

    override fun backgroundReadAvailable(): Boolean =
        featureAvailable(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)

    override fun historyReadAvailable(): Boolean =
        featureAvailable(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY)

    override suspend fun getChangesToken(type: HcType): String = guard {
        client.getChangesToken(ChangesTokenRequest(recordTypes = setOf(RecordMapper.recordClass(type))))
    }

    override suspend fun getChanges(type: HcType, token: String): ChangesPage = guard {
        val resp = client.getChanges(token)
        val upserts = ArrayList<HcRecord>()
        val deletions = ArrayList<HcDeletion>()
        for (change in resp.changes) {
            when (change) {
                is UpsertionChange -> RecordMapper.map(change.record)?.let { upserts += it }
                is DeletionChange -> deletions += HcDeletion(recordId = change.recordId, type = type.wire)
            }
        }
        ChangesPage(
            upserts = upserts,
            deletions = deletions,
            nextToken = resp.nextChangesToken,
            hasMore = resp.hasMore,
            tokenExpired = resp.changesTokenExpired,
        )
    }

    override suspend fun readRecords(
        type: HcType,
        start: Instant,
        end: Instant,
        pageToken: String?,
        pageSize: Int,
    ): RecordsPage = guard {
        val resp = client.readRecords(
            ReadRecordsRequest(
                recordType = RecordMapper.recordClass(type),
                timeRangeFilter = TimeRangeFilter.between(start, end),
                ascendingOrder = true,
                pageSize = pageSize,
                pageToken = pageToken,
            ),
        )
        RecordsPage(records = resp.records.mapNotNull { RecordMapper.map(it) }, nextPageToken = resp.pageToken)
    }

    private fun featureAvailable(feature: Int): Boolean = runCatching {
        sdkStatus() == HcContract.SDK_AVAILABLE &&
            client.features.getFeatureStatus(feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
    }.getOrDefault(false)

    private suspend fun <T> guard(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: RemoteException) {
        throw HealthSourceTransientException("Health Connect binder error: ${e.message}", e)
    } catch (e: IOException) {
        throw HealthSourceTransientException("Health Connect IO error: ${e.message}", e)
    } catch (e: Exception) {
        // Quota hit during a large read: back off and resume from the checkpoint.
        if (isRateLimit(e)) throw HealthSourceTransientException("Health Connect rate limit: ${e.message}", e)
        throw e
    }

    companion object {
        const val PROVIDER_PACKAGE = "com.google.android.apps.healthdata"

        /** android.health.connect.HealthConnectException.ERROR_RATE_LIMIT_EXCEEDED. */
        private const val PLATFORM_RATE_LIMIT = 7

        /**
         * Health Connect's rate-limit or quota failure. On Android 14+ the
         * Jetpack client rethrows the platform HealthConnectException
         * (ERROR_RATE_LIMIT_EXCEEDED) as an IllegalStateException with it as
         * the cause; older providers carry only a message.
         */
        @SuppressLint("NewApi") // the cast runs only when the platform class is the one thrown
        fun isRateLimit(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(8).any { c ->
            (c.javaClass.name == "android.health.connect.HealthConnectException" &&
                (c as HealthConnectException).errorCode == PLATFORM_RATE_LIMIT) ||
                c.message?.lowercase()?.let { "rate limit" in it || "quota" in it } == true
        }

        fun sdkStatus(context: Context): String = when (HealthConnectClient.getSdkStatus(context)) {
            HealthConnectClient.SDK_AVAILABLE -> HcContract.SDK_AVAILABLE
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HcContract.SDK_UPDATE_REQUIRED
            else -> HcContract.SDK_UNAVAILABLE
        }

        /** Full permission strings to request: ten reads, plus the two extras when the device supports them. */
        fun permissionsToRequest(backgroundAvailable: Boolean, historyAvailable: Boolean): Set<String> {
            val out = HcType.entries.map { HealthPermission.getReadPermission(RecordMapper.recordClass(it)) }.toMutableSet()
            if (backgroundAvailable) out += HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
            if (historyAvailable) out += HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY
            return out
        }
    }
}
