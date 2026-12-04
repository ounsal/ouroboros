package com.ouroboros.ring.health

import com.ouroboros.ring.health.Golden.FITBIT
import com.ouroboros.ring.health.Golden.LAST_MODIFIED
import com.ouroboros.ring.health.Golden.META
import com.ouroboros.ring.health.Golden.NY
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class HealthContractTest {

    private fun rec(
        n: Int,
        type: String,
        origin: String,
        start: String,
        end: String,
        offset: Int?,
        payload: JsonObject,
    ) = HcRecord(
        recordId = id(n),
        type = type,
        origin = origin,
        lastModified = LAST_MODIFIED,
        start = start,
        end = end,
        startZoneOffsetS = offset,
        endZoneOffsetS = offset,
        record = payload,
    )

    /** The golden batch, built from the DTOs. */
    private fun goldenBatch(): HcBatch = HcBatch(
        batchId = "0b9f6c1e-6d1c-4c58-9a0e-3a1f0c2d4e5f",
        kind = HcContract.KIND_CHANGES,
        sentAt = HcTime.format(Instant.parse("2026-12-05T14:00:03Z")),
        device = HcDevice(
            installId = "6f1d2c3b-4a5e-4f60-8a7b-9c0d1e2f3a4b",
            model = "SM-S928U1",
            sdkInt = 36,
            appVersionCode = 2,
        ),
        status = HcStatus(
            hcSdkStatus = HcContract.SDK_AVAILABLE,
            permissionsGranted = HcContract.ALL_PERMISSIONS,
            permissionsMissing = emptyList(),
            backgroundRead = true,
            historyRead = true,
            backfillDone = HcType.entries.associate { it.wire to true },
            lastError = null,
        ),
        records = listOf(
            rec(1, "Steps", FITBIT, "2026-12-05T13:00:00.000Z", "2026-12-05T13:15:00.000Z", NY,
                HcPayload.steps(StepsPayload(812, META))),
            rec(2, "Distance", FITBIT, "2026-12-05T13:00:00.000Z", "2026-12-05T13:15:00.000Z", NY,
                HcPayload.distance(DistancePayload(604.5, META))),
            rec(3, "ExerciseSession", FITBIT, "2026-12-05T12:00:00.000Z", "2026-12-05T12:45:00.000Z", NY,
                HcPayload.exercise(
                    ExercisePayload(
                        exerciseType = 79,
                        title = "Walk",
                        notes = null,
                        segments = listOf(
                            ExerciseSegmentDto("2026-12-05T12:00:00.000Z", "2026-12-05T12:45:00.000Z", 64, 0),
                        ),
                        laps = listOf(
                            ExerciseLapDto("2026-12-05T12:00:00.000Z", "2026-12-05T12:20:00.000Z", 1600.0),
                        ),
                        metadata = META,
                    ),
                )),
            rec(4, "SleepSession", RINGCONN, "2026-12-05T04:30:00.000Z", "2026-12-05T11:45:00.000Z", NY,
                HcPayload.sleep(
                    SleepPayload(
                        title = null,
                        notes = null,
                        stages = listOf(
                            stage("2026-12-05T04:30:00.000Z", "2026-12-05T05:00:00.000Z", 1),
                            stage("2026-12-05T05:00:00.000Z", "2026-12-05T07:00:00.000Z", 4),
                            stage("2026-12-05T07:00:00.000Z", "2026-12-05T09:00:00.000Z", 5),
                            stage("2026-12-05T09:00:00.000Z", "2026-12-05T11:45:00.000Z", 6),
                        ),
                        metadata = META,
                    ),
                )),
            rec(5, "HeartRate", FITBIT, "2026-12-05T13:00:00.000Z", "2026-12-05T13:02:00.000Z", NY,
                HcPayload.heartRate(
                    HeartRatePayload(
                        samples = listOf(
                            HrSample("2026-12-05T13:00:00.000Z", 72),
                            HrSample("2026-12-05T13:01:00.000Z", 75),
                            HrSample("2026-12-05T13:02:00.000Z", 74),
                        ),
                        metadata = META,
                    ),
                )),
            rec(6, "RestingHeartRate", RINGCONN, "2026-12-05T11:45:00.000Z", "2026-12-05T11:45:00.000Z", NY,
                HcPayload.bpm(BpmPayload(54, META))),
            rec(7, "HeartRateVariabilityRmssd", FITBIT, "2026-12-05T11:00:00.000Z", "2026-12-05T11:00:00.000Z", NY,
                HcPayload.hrv(HrvPayload(41.2, META))),
            rec(8, "OxygenSaturation", RINGCONN, "2026-12-05T10:00:00.000Z", "2026-12-05T10:00:00.000Z", NY,
                HcPayload.percent(PercentPayload(96.0, META))),
            rec(9, "Weight", FITBIT, "2026-12-05T12:30:00.000Z", "2026-12-05T12:30:00.000Z", null,
                HcPayload.weight(WeightPayload(78.4, META))),
            rec(10, "BodyFat", FITBIT, "2026-12-05T12:30:00.000Z", "2026-12-05T12:30:00.000Z", null,
                HcPayload.percent(PercentPayload(18.6, META))),
        ),
        deletions = listOf(HcDeletion(recordId = "00000000-0000-4000-8000-0000000000ff", type = "Steps")),
    )

    private fun stage(start: String, end: String, code: Int) =
        SleepStageDto(start = start, end = end, stageCode = code, stage = HcSleepStages.name(code))

    @Test
    fun dtosSerializeToTheGoldenJsonTree() {
        val encoded = goldenBatch().encode().decodeToString()
        val ours = Json.parseToJsonElement(encoded)
        val golden = Golden.tree()
        if (ours != golden) {
            // Pinpoint the first differing path for a readable failure.
            assertEquals(firstDiff(golden, ours, "$"), null)
        }
        assertEquals(golden, ours)
    }

    @Test
    fun goldenParsesIntoTheDtos() {
        val parsed = HcJson.decodeFromString(HcBatch.serializer(), Golden.text())
        assertEquals(goldenBatch(), parsed)
    }

    @Test
    fun goldenTypeNamesAreOurs() {
        val types = Golden.tree().jsonObject["records"]!!.jsonArray
            .map { (it.jsonObject["type"] as JsonPrimitive).content }
        assertEquals(HcType.entries.map { it.wire }, types)
    }

    @Test
    fun timestampsAreUtcMillisExactly() {
        assertEquals("2026-12-05T13:41:10.123Z", HcTime.format(Instant.parse("2026-12-05T13:41:10.123987654Z")))
        assertEquals("2026-12-05T13:41:10.000Z", HcTime.format(Instant.parse("2026-12-05T13:41:10Z")))
        assertEquals("1970-01-01T00:00:00.000Z", HcTime.format(Instant.EPOCH))
        val pattern = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$""")
        val stamps = mutableListOf<String>()
        collectStamps(Golden.tree(), stamps)
        assertTrue(stamps.size > 20)
        for (s in stamps) {
            assertTrue("bad stamp $s", pattern.matches(s))
            assertEquals(s, HcTime.format(HcTime.parse(s)))
        }
    }

    @Test
    fun sleepStageNamesMatchTheContract() {
        val names = (0..7).map { HcSleepStages.name(it) }
        assertEquals(listOf("unknown", "awake", "sleeping", "out_of_bed", "light", "deep", "rem", "awake_in_bed"), names)
    }

    @Test
    fun heartbeatHasEmptyRecordsAndDeletionsOnTheWire() {
        val hb = goldenBatch().copy(kind = HcContract.KIND_HEARTBEAT, records = emptyList(), deletions = emptyList())
        val tree = Json.parseToJsonElement(hb.encode().decodeToString()).jsonObject
        assertEquals(JsonArray(emptyList()), tree["records"])
        assertEquals(JsonArray(emptyList()), tree["deletions"])
        assertEquals(JsonPrimitive("hc-intake/1"), tree["contract"])
    }

    private fun collectStamps(e: JsonElement, out: MutableList<String>) {
        when (e) {
            is JsonObject -> e.forEach { (k, v) ->
                if (k in STAMP_KEYS && v is JsonPrimitive && v.isString) out += v.content else collectStamps(v, out)
            }
            is JsonArray -> e.forEach { collectStamps(it, out) }
            else -> {}
        }
    }

    private fun firstDiff(a: JsonElement, b: JsonElement, path: String): String? {
        if (a == b) return null
        if (a is JsonObject && b is JsonObject) {
            for (k in a.keys + b.keys) {
                val x = a[k] ?: return "$path.$k missing in ours"
                val y = b[k] ?: return "$path.$k extra in ours"
                firstDiff(x, y, "$path.$k")?.let { return it }
            }
        }
        if (a is JsonArray && b is JsonArray && a.size == b.size) {
            for (i in a.indices) firstDiff(a[i], b[i], "$path[$i]")?.let { return it }
        }
        return "$path: golden=$a ours=$b"
    }

    private companion object {
        val STAMP_KEYS = setOf("sent_at", "last_modified", "start", "end", "time")
    }
}
