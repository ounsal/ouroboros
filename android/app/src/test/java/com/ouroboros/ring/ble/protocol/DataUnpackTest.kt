package com.ouroboros.ring.ble.protocol

import com.ouroboros.ring.ble.SensorRecord
import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Golden vectors generated from `ring_collector.py` parsers. If any of
 * these fail the Kotlin port has drifted from the Python pipeline and
 * row-for-row parity with Slice 1 Gate B will not hold.
 */
class DataUnpackTest {

    private val mac = "07:35:00:03:8C:FB"

    // ---------- HEART (case 6) ----------

    @Test fun heart_two_records() {
        val payload = hex("00000000004880510100" + "0158")
        val recs = DataUnpack.parseHeart(payload, mac)
        assertEquals(2, recs.size)
        assertEquals(72, recs[0].heartRate)
        assertEquals(0, recs[0].mode)
        assertEquals(Instant.parse("2000-01-01T00:00:00Z"), recs[0].timestamp)
        assertEquals(88, recs[1].heartRate)
        assertEquals(1, recs[1].mode)
        assertEquals(Instant.parse("2000-01-02T00:00:00Z"), recs[1].timestamp)
    }

    @Test fun heart_drops_zero_hr() {
        assertEquals(0, DataUnpack.parseHeart(hex("000000000000"), mac).size)
    }

    @Test fun heart_truncates_partial_record() {
        assertEquals(1, DataUnpack.parseHeart(hex("00000000004899"), mac).size)
    }

    // ---------- SPORT (case 2, 14 bytes/rec) ----------

    /** Two sessions, both kept. */
    @Test fun sport_two_records() {
        val payload = hex("00000000100e000078005000840380510100905f010088132c016810")
        val recs = DataUnpack.parseSport(payload, mac)
        assertEquals(2, recs.size)

        assertEquals(Instant.parse("2000-01-01T00:00:00Z"), recs[0].startTime)
        assertEquals(Instant.parse("2000-01-01T01:00:00Z"), recs[0].endTime)
        assertEquals(120, recs[0].steps)
        assertEquals(80, recs[0].calories)
        assertEquals(900, recs[0].distance)

        assertEquals(Instant.parse("2000-01-02T00:00:00Z"), recs[1].startTime)
        assertEquals(5000, recs[1].steps)
        assertEquals(300, recs[1].calories)
        assertEquals(4200, recs[1].distance)
    }

    // ---------- BLOOD (case 8, 8 bytes/rec) ----------

    /** First record kept (hr=72), second dropped (hr=0). */
    @Test fun blood_keeps_only_nonzero_hr() {
        val payload = hex("00000000007850485802000001000000")
        val recs = DataUnpack.parseBlood(payload, mac)
        assertEquals(1, recs.size)
        assertEquals(72, recs[0].heartRate)
        assertEquals(0, recs[0].mode)
        assertEquals(Instant.parse("2000-01-01T00:00:00Z"), recs[0].timestamp)
    }

    // ---------- COMBINED / ALL (case 9, 20 bytes/rec) ----------

    /** First record has real fields and is kept; second is all-zero and dropped. */
    @Test fun combined_drops_all_zero_record() {
        val payload = hex(
            "000000002c01480000620e2d0c240500000000002c01000000000000000000000000000000000000"
        )
        val recs = DataUnpack.parseCombined(payload, mac)
        assertEquals(1, recs.size)
        val r = recs[0]
        assertEquals(Instant.parse("2000-01-01T00:00:00Z"), r.timestamp)
        assertEquals(300, r.steps)
        assertEquals(72, r.heartRate)
        assertEquals(98, r.spo2)
        assertEquals(14, r.respiratoryRate)
        assertEquals(45, r.hrv)
        assertEquals(12, r.cvrr)
        assertEquals(36.5f, r.temperature!!, 0.001f)
    }

    // ---------- TEMPERATURE (case 30, 7 bytes/rec) ----------

    /** Three rows in, only the plausible one kept. */
    @Test fun temperature_only_plausible() {
        val payload = hex("0000000000240258020000016300b0040000000000")
        val recs = DataUnpack.parseTemperature(payload, mac)
        assertEquals(1, recs.size)
        assertEquals(36.2f, recs[0].temperatureC, 0.001f)
        assertEquals(0, recs[0].mode)
        assertEquals(Instant.parse("2000-01-01T00:00:00Z"), recs[0].timestamp)
    }

    // ---------- SLEEP (case 4, variable block) ----------

    /**
     * One block: 8h starting 2000-01-01T00:00:00Z, marker=0 mode, deep total
     * 100 min, light total 200 min, plus two segments (deep 30m, light 1h).
     * Segment totals win because both are present, so deep_sec=1800, light_sec=3600.
     */
    @Test fun sleep_one_block_two_segments() {
        val payload = hex(
            "000024000000000080700000000000006400c800f100000000080700f208070000100e00"
        )
        val recs = DataUnpack.parseSleep(payload, mac)
        // Expect: summary + 2 segments == 3 records, summary first.
        assertEquals(3, recs.size)

        val summary = recs[0] as SensorRecord.SleepSummary
        assertEquals(Instant.parse("2000-01-01T00:00:00Z"), summary.startTime)
        assertEquals(Instant.parse("2000-01-01T08:00:00Z"), summary.endTime)
        assertEquals(1800, summary.deepSleepSec)
        assertEquals(3600, summary.lightSleepSec)
        assertEquals(0, summary.remSleepSec)
        assertEquals(0, summary.wakeCount)
        assertEquals(0, summary.wakeDurationSec)

        val deep = recs[1] as SensorRecord.SleepSegment
        assertEquals("deep", deep.segmentType)
        assertEquals(1800, deep.durationSec)
        assertEquals(Instant.parse("2000-01-01T00:00:00Z"), deep.startTime)

        val light = recs[2] as SensorRecord.SleepSegment
        assertEquals("light", light.segmentType)
        assertEquals(3600, light.durationSec)
        assertEquals(Instant.parse("2000-01-01T00:30:00Z"), light.startTime)
    }

    @Test fun sleep_empty_payload_yields_nothing() {
        assertEquals(0, DataUnpack.parseSleep(ByteArray(0), mac).size)
    }

    // ---------- helpers ----------

    @Suppress("UNUSED")
    private fun assertNullTemperature(t: Float?) = assertNull(t)

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) {
            ((Character.digit(clean[it * 2], 16) shl 4) +
             Character.digit(clean[it * 2 + 1], 16)).toByte()
        }
    }
}
