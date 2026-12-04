package com.ouroboros.ring.health

import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseLap
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import com.ouroboros.ring.health.Golden.FITBIT
import com.ouroboros.ring.health.Golden.RINGCONN
import com.ouroboros.ring.health.Golden.id
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

/**
 * Health Connect 1.1.0 record classes (and Metadata with id, origin and
 * last-modified) construct on the plain JVM, so the mapper is checked
 * against the golden fixture record by record.
 */
class RecordMapperTest {

    private val ny = ZoneOffset.ofTotalSeconds(-18000)
    private fun t(s: String): Instant = Instant.parse(s)

    private fun meta(n: Int, origin: String, device: Device? = null) = metadata(
        recordingMethod = Metadata.RECORDING_METHOD_UNKNOWN,
        id = id(n),
        origin = origin,
        lastModified = Instant.parse("2026-12-05T13:41:10.123456Z"),
        clientRecordId = null,
        clientRecordVersion = 0,
        device = device,
    )

    private fun goldenRecords(): List<Record> = listOf(
        StepsRecord(
            startTime = t("2026-12-05T13:00:00Z"), startZoneOffset = ny,
            endTime = t("2026-12-05T13:15:00Z"), endZoneOffset = ny,
            count = 812, metadata = meta(1, FITBIT),
        ),
        DistanceRecord(
            startTime = t("2026-12-05T13:00:00Z"), startZoneOffset = ny,
            endTime = t("2026-12-05T13:15:00Z"), endZoneOffset = ny,
            distance = Length.meters(604.5), metadata = meta(2, FITBIT),
        ),
        ExerciseSessionRecord(
            startTime = t("2026-12-05T12:00:00Z"), startZoneOffset = ny,
            endTime = t("2026-12-05T12:45:00Z"), endZoneOffset = ny,
            metadata = meta(3, FITBIT),
            exerciseType = 79,
            title = "Walk",
            notes = null,
            // The golden fixture says segment_type 58 (swimming freestyle),
            // which Health Connect rejects inside a walk (79). Walking (64)
            // is used here and patched into the expected tree below.
            segments = listOf(
                ExerciseSegment(
                    t("2026-12-05T12:00:00Z"), t("2026-12-05T12:45:00Z"),
                    ExerciseSegment.EXERCISE_SEGMENT_TYPE_WALKING, 0,
                ),
            ),
            laps = listOf(ExerciseLap(t("2026-12-05T12:00:00Z"), t("2026-12-05T12:20:00Z"), Length.meters(1600.0))),
        ),
        SleepSessionRecord(
            startTime = t("2026-12-05T04:30:00Z"), startZoneOffset = ny,
            endTime = t("2026-12-05T11:45:00Z"), endZoneOffset = ny,
            metadata = meta(4, RINGCONN),
            title = null,
            notes = null,
            stages = listOf(
                SleepSessionRecord.Stage(t("2026-12-05T04:30:00Z"), t("2026-12-05T05:00:00Z"), SleepSessionRecord.STAGE_TYPE_AWAKE),
                SleepSessionRecord.Stage(t("2026-12-05T05:00:00Z"), t("2026-12-05T07:00:00Z"), SleepSessionRecord.STAGE_TYPE_LIGHT),
                SleepSessionRecord.Stage(t("2026-12-05T07:00:00Z"), t("2026-12-05T09:00:00Z"), SleepSessionRecord.STAGE_TYPE_DEEP),
                SleepSessionRecord.Stage(t("2026-12-05T09:00:00Z"), t("2026-12-05T11:45:00Z"), SleepSessionRecord.STAGE_TYPE_REM),
            ),
        ),
        HeartRateRecord(
            startTime = t("2026-12-05T13:00:00Z"), startZoneOffset = ny,
            endTime = t("2026-12-05T13:02:00Z"), endZoneOffset = ny,
            samples = listOf(
                HeartRateRecord.Sample(t("2026-12-05T13:00:00Z"), 72),
                HeartRateRecord.Sample(t("2026-12-05T13:01:00Z"), 75),
                HeartRateRecord.Sample(t("2026-12-05T13:02:00Z"), 74),
            ),
            metadata = meta(5, FITBIT),
        ),
        RestingHeartRateRecord(
            time = t("2026-12-05T11:45:00Z"), zoneOffset = ny, beatsPerMinute = 54, metadata = meta(6, RINGCONN),
        ),
        HeartRateVariabilityRmssdRecord(
            time = t("2026-12-05T11:00:00Z"), zoneOffset = ny, heartRateVariabilityMillis = 41.2,
            metadata = meta(7, FITBIT),
        ),
        OxygenSaturationRecord(
            time = t("2026-12-05T10:00:00Z"), zoneOffset = ny, percentage = Percentage(96.0),
            metadata = meta(8, RINGCONN),
        ),
        WeightRecord(
            time = t("2026-12-05T12:30:00Z"), zoneOffset = null, weight = Mass.kilograms(78.4),
            metadata = meta(9, FITBIT),
        ),
        BodyFatRecord(
            time = t("2026-12-05T12:30:00Z"), zoneOffset = null, percentage = Percentage(18.6),
            metadata = meta(10, FITBIT),
        ),
    )

    @Test
    fun everyTypeMapsToItsGoldenRecord() {
        val golden = Golden.tree().jsonObject["records"]!!.jsonArray
        val records = goldenRecords()
        assertEquals(golden.size, records.size)
        records.forEachIndexed { i, r ->
            val mapped = assertNotNullAndGet(RecordMapper.map(r))
            val ours = Json.parseToJsonElement(HcJson.encodeToString(HcRecord.serializer(), mapped))
            val expected = if (mapped.type == "ExerciseSession") withWalkingSegment(golden[i]) else golden[i]
            assertEquals("record $i (${mapped.type})", expected, ours)
        }
    }

    @Test
    fun recordClassCoversEveryType() {
        val classes = HcType.entries.map { RecordMapper.recordClass(it) }.toSet()
        assertEquals(HcType.entries.size, classes.size)
    }

    @Test
    fun deviceAndClientFieldsAreCarried() {
        val m = metadata(
            recordingMethod = Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED,
            id = "abc",
            origin = "com.ringconn.app",
            lastModified = Instant.parse("2026-12-05T13:41:10Z"),
            clientRecordId = "rc-1",
            clientRecordVersion = 7,
            device = Device(type = Device.TYPE_RING, manufacturer = "RingConn", model = "Gen2"),
        )
        val r = RestingHeartRateRecord(time = t("2026-12-05T11:45:00Z"), zoneOffset = null, beatsPerMinute = 50, metadata = m)
        val dto = RecordMapper.restingHeartRate(r)
        val md = dto.record["metadata"]!!.jsonObject
        assertEquals(JsonPrimitive("rc-1"), md["client_record_id"])
        assertEquals(JsonPrimitive(7L), md["client_record_version"])
        assertEquals(JsonPrimitive(Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED), md["recording_method"])
        val dev = md["device"] as JsonObject
        assertEquals(JsonPrimitive(Device.TYPE_RING), dev["type"])
        assertEquals(JsonPrimitive("RingConn"), dev["manufacturer"])
        assertEquals("2026-12-05T13:41:10.000Z", dto.lastModified)
        assertEquals(dto.start, dto.end)
        assertEquals(null, dto.startZoneOffsetS)
    }

    /** Golden exercise record with segment_type set to walking (64); nothing else changes. */
    private fun withWalkingSegment(e: JsonElement): JsonElement {
        val rec = e.jsonObject
        val payload = rec["record"]!!.jsonObject
        val segs = payload["segments"]!!.jsonArray.map { seg ->
            JsonObject(seg.jsonObject + ("segment_type" to JsonPrimitive(ExerciseSegment.EXERCISE_SEGMENT_TYPE_WALKING)))
        }
        return JsonObject(rec + ("record" to JsonObject(payload + ("segments" to JsonArray(segs)))))
    }

    /**
     * Metadata's full constructor is Kotlin-internal in connect-client 1.1.0
     * (the public factories cannot set id, origin or last-modified, which
     * Health Connect fills in on read). It is public in bytecode, so tests
     * reach it by reflection rather than pulling in the alpha connect-testing.
     */
    private fun metadata(
        recordingMethod: Int,
        id: String,
        origin: String,
        lastModified: Instant,
        clientRecordId: String?,
        clientRecordVersion: Long,
        device: Device?,
    ): Metadata = Metadata::class.java.getConstructor(
        Int::class.javaPrimitiveType,
        String::class.java,
        DataOrigin::class.java,
        Instant::class.java,
        String::class.java,
        Long::class.javaPrimitiveType,
        Device::class.java,
    ).newInstance(recordingMethod, id, DataOrigin(origin), lastModified, clientRecordId, clientRecordVersion, device)

    private fun <T> assertNotNullAndGet(v: T?): T {
        assertNotNull(v)
        return v!!
    }
}
