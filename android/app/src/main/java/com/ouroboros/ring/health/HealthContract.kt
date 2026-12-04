package com.ouroboros.ring.health

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Wire contract `hc-intake/1` between the phone and the BIGBRAIN health
 * intake. The server validates the same shape (pydantic); the golden
 * fixture in src/test/resources/hc/golden_batch.json is shared by both
 * sides.
 */
object HcContract {
    const val NAME = "hc-intake/1"
    const val BATCH_PATH = "/v1/hc/batch"

    /** Phone-side batch targets (the server limits are 1000 and 4 MiB). */
    const val TARGET_RECORDS = 500
    const val TARGET_BYTES = 1024 * 1024
    const val MAX_BODY_BYTES = 4194304

    const val KIND_CHANGES = "changes"
    const val KIND_BACKFILL = "backfill"
    const val KIND_RECONCILE = "reconcile"
    const val KIND_HEARTBEAT = "heartbeat"

    const val SDK_AVAILABLE = "available"
    const val SDK_UNAVAILABLE = "unavailable"
    const val SDK_UPDATE_REQUIRED = "provider_update_required"

    const val PERMISSION_PREFIX = "android.permission.health."
    const val PERM_BACKGROUND = "READ_HEALTH_DATA_IN_BACKGROUND"
    const val PERM_HISTORY = "READ_HEALTH_DATA_HISTORY"

    /** The 12 permissions this app asks for, in short form (no prefix). */
    val ALL_PERMISSIONS: List<String> =
        HcType.entries.map { it.permission } + listOf(PERM_BACKGROUND, PERM_HISTORY)
}

/** The ten record types the reader posts, with their wire names. */
enum class HcType(val wire: String, val permission: String) {
    STEPS("Steps", "READ_STEPS"),
    DISTANCE("Distance", "READ_DISTANCE"),
    EXERCISE_SESSION("ExerciseSession", "READ_EXERCISE"),
    SLEEP_SESSION("SleepSession", "READ_SLEEP"),
    HEART_RATE("HeartRate", "READ_HEART_RATE"),
    RESTING_HEART_RATE("RestingHeartRate", "READ_RESTING_HEART_RATE"),
    HEART_RATE_VARIABILITY_RMSSD("HeartRateVariabilityRmssd", "READ_HEART_RATE_VARIABILITY"),
    OXYGEN_SATURATION("OxygenSaturation", "READ_OXYGEN_SATURATION"),
    WEIGHT("Weight", "READ_WEIGHT"),
    BODY_FAT("BodyFat", "READ_BODY_FAT"),
}

/** UTC millisecond timestamps, exactly yyyy-MM-ddTHH:mm:ss.SSSZ. */
object HcTime {
    private val FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    /** Truncates to milliseconds first so the idempotency key is stable. */
    fun format(instant: Instant): String = FORMAT.format(instant.truncatedTo(ChronoUnit.MILLIS))

    fun parse(text: String): Instant = Instant.parse(text)
}

/** encodeDefaults so null and empty fields are always present on the wire. */
val HcJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

@Serializable
data class HcBatch(
    val contract: String = HcContract.NAME,
    @SerialName("batch_id") val batchId: String,
    val kind: String,
    @SerialName("sent_at") val sentAt: String,
    val device: HcDevice,
    val status: HcStatus,
    val records: List<HcRecord> = emptyList(),
    val deletions: List<HcDeletion> = emptyList(),
)

@Serializable
data class HcDevice(
    @SerialName("install_id") val installId: String,
    val model: String,
    @SerialName("sdk_int") val sdkInt: Int,
    @SerialName("app_version_code") val appVersionCode: Int,
)

@Serializable
data class HcStatus(
    @SerialName("hc_sdk_status") val hcSdkStatus: String,
    @SerialName("permissions_granted") val permissionsGranted: List<String>,
    @SerialName("permissions_missing") val permissionsMissing: List<String>,
    @SerialName("background_read") val backgroundRead: Boolean,
    @SerialName("history_read") val historyRead: Boolean,
    @SerialName("backfill_done") val backfillDone: Map<String, Boolean>,
    @SerialName("last_error") val lastError: String? = null,
    /**
     * Not in the golden batch; the server keeps unknown status keys as sent.
     * Per type, "from/to" (UTC) of a changes-token expiry gap: records were
     * re-read for it, but deletions made inside it were never seen, so rows
     * the GPU holds from that span may be stale. Omitted when empty.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("deletions_unresolved") val deletionsUnresolved: Map<String, String> = emptyMap(),
    /**
     * Same per-type "from/to" shape and span as deletions_unresolved: the
     * expiry replay selects by occurrence time, so upserts written inside the
     * gap but dated before the replay start (gap from minus 7 days), such as
     * an old import or correction, may also be missing. Omitted when empty.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("upserts_unresolved") val upsertsUnresolved: Map<String, String> = emptyMap(),
)

@Serializable
data class HcRecord(
    @SerialName("record_id") val recordId: String,
    val type: String,
    val origin: String,
    @SerialName("last_modified") val lastModified: String,
    val start: String,
    val end: String,
    @SerialName("start_zone_offset_s") val startZoneOffsetS: Int?,
    @SerialName("end_zone_offset_s") val endZoneOffsetS: Int?,
    val record: JsonObject,
)

@Serializable
data class HcDeletion(
    @SerialName("record_id") val recordId: String,
    val type: String,
)

// ---- `record` payloads, one per type. Every payload carries metadata. ----

@Serializable
data class HcMetaDevice(
    val type: Int = 0,
    val manufacturer: String? = null,
    val model: String? = null,
)

@Serializable
data class HcMetadata(
    @SerialName("client_record_id") val clientRecordId: String? = null,
    @SerialName("client_record_version") val clientRecordVersion: Long = 0,
    @SerialName("recording_method") val recordingMethod: Int = 0,
    val device: HcMetaDevice = HcMetaDevice(),
)

@Serializable
data class StepsPayload(val count: Long, val metadata: HcMetadata)

@Serializable
data class DistancePayload(val meters: Double, val metadata: HcMetadata)

@Serializable
data class BpmPayload(val bpm: Long, val metadata: HcMetadata)

@Serializable
data class HrSample(val time: String, val bpm: Long)

@Serializable
data class HeartRatePayload(val samples: List<HrSample>, val metadata: HcMetadata)

@Serializable
data class HrvPayload(@SerialName("rmssd_ms") val rmssdMs: Double, val metadata: HcMetadata)

@Serializable
data class PercentPayload(val percent: Double, val metadata: HcMetadata)

@Serializable
data class WeightPayload(val kg: Double, val metadata: HcMetadata)

@Serializable
data class SleepStageDto(
    val start: String,
    val end: String,
    @SerialName("stage_code") val stageCode: Int,
    val stage: String,
)

@Serializable
data class SleepPayload(
    val title: String?,
    val notes: String?,
    val stages: List<SleepStageDto>,
    val metadata: HcMetadata,
)

@Serializable
data class ExerciseSegmentDto(
    val start: String,
    val end: String,
    @SerialName("segment_type") val segmentType: Int,
    val repetitions: Int,
)

@Serializable
data class ExerciseLapDto(
    val start: String,
    val end: String,
    @SerialName("length_m") val lengthM: Double?,
)

@Serializable
data class ExercisePayload(
    @SerialName("exercise_type") val exerciseType: Int,
    val title: String?,
    val notes: String?,
    val segments: List<ExerciseSegmentDto>,
    val laps: List<ExerciseLapDto>,
    val metadata: HcMetadata,
)

/** Encoders from typed payloads to the `record` JSON object. */
object HcPayload {
    fun steps(p: StepsPayload): JsonObject = HcJson.encodeToJsonElement(StepsPayload.serializer(), p).jsonObject
    fun distance(p: DistancePayload): JsonObject = HcJson.encodeToJsonElement(DistancePayload.serializer(), p).jsonObject
    fun bpm(p: BpmPayload): JsonObject = HcJson.encodeToJsonElement(BpmPayload.serializer(), p).jsonObject
    fun heartRate(p: HeartRatePayload): JsonObject = HcJson.encodeToJsonElement(HeartRatePayload.serializer(), p).jsonObject
    fun hrv(p: HrvPayload): JsonObject = HcJson.encodeToJsonElement(HrvPayload.serializer(), p).jsonObject
    fun percent(p: PercentPayload): JsonObject = HcJson.encodeToJsonElement(PercentPayload.serializer(), p).jsonObject
    fun weight(p: WeightPayload): JsonObject = HcJson.encodeToJsonElement(WeightPayload.serializer(), p).jsonObject
    fun sleep(p: SleepPayload): JsonObject = HcJson.encodeToJsonElement(SleepPayload.serializer(), p).jsonObject
    fun exercise(p: ExercisePayload): JsonObject = HcJson.encodeToJsonElement(ExercisePayload.serializer(), p).jsonObject
}

/** Sleep stage codes as Health Connect defines them, with contract names. */
object HcSleepStages {
    private val NAMES = mapOf(
        0 to "unknown",
        1 to "awake",
        2 to "sleeping",
        3 to "out_of_bed",
        4 to "light",
        5 to "deep",
        6 to "rem",
        7 to "awake_in_bed",
    )

    fun name(code: Int): String = NAMES[code] ?: "unknown"
}

fun HcBatch.encode(): ByteArray = HcJson.encodeToString(HcBatch.serializer(), this).toByteArray(Charsets.UTF_8)
