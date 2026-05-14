package com.ouroboros.ring.ble.protocol

import com.ouroboros.ring.ble.SensorRecord
import kotlinx.datetime.Instant

/**
 * History-payload parsers. Each function takes the concatenated bytes from
 * the multi-chunk response (continuation key = requestKey + 15) and yields
 * decoded records.
 *
 * Authoritative spec: `decompiled/com/yucheng/ycbtsdk/core/DataUnpack.java`.
 * Reference impl: `ring_collector.py`. Golden vectors in DataUnpackTest.
 *
 * **Firmware-fiction fields are not decoded** -- SBP/DBP, body fat, blood
 * sugar, uric acid, blood lipids bytes are present in the wire format but
 * have no hardware basis (PPG + accel + thermistor cannot measure them).
 * The Python pipeline dropped them on 2026-05-05; this port matches.
 */
object DataUnpack {

    private fun u8(b: ByteArray, off: Int): Int = b[off].toInt() and 0xFF

    private fun u16le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u24le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
        ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16)

    private fun u32le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
        ((b[off + 1].toLong() and 0xFF) shl 8) or
        ((b[off + 2].toLong() and 0xFF) shl 16) or
        ((b[off + 3].toLong() and 0xFF) shl 24)

    /** Decode a YuCheng timestamp at [off]: seconds since 2000-01-01 UTC. */
    private fun ycTs(b: ByteArray, off: Int): Instant {
        val sec = u32le(b, off)
        return Instant.fromEpochSeconds(sec + Cmd.YC_EPOCH_SECONDS)
    }

    /**
     * HEALTH_HISTORY_HEART (key=6): 6 bytes/record.
     *   [0..3] ts (uint32-LE, YC epoch)
     *   [4]    mode (uint8) -- typically 0 for passive
     *   [5]    hr (uint8 bpm)
     * HR == 0 is dropped (firmware "no reading" sentinel).
     */
    fun parseHeart(payload: ByteArray, mac: String): List<SensorRecord.HeartRate> {
        val out = ArrayList<SensorRecord.HeartRate>(payload.size / 6)
        var i = 0
        while (i + 6 <= payload.size) {
            val ts = ycTs(payload, i)
            val mode = u8(payload, i + 4)
            val hr = u8(payload, i + 5)
            if (hr > 0) {
                out.add(SensorRecord.HeartRate(mac, ts, hr, mode))
            }
            i += 6
        }
        return out
    }

    /**
     * HEALTH_HISTORY_SPORT (key=2): 14 bytes/record.
     *   [0..3]   start_time (uint32-LE)
     *   [4..7]   end_time   (uint32-LE)
     *   [8..9]   steps      (uint16-LE)
     *   [10..11] calories   (uint16-LE)
     *   [12..13] distance   (uint16-LE)
     */
    fun parseSport(payload: ByteArray, mac: String): List<SensorRecord.Sport> {
        val out = ArrayList<SensorRecord.Sport>(payload.size / 14)
        var i = 0
        while (i + 14 <= payload.size) {
            val start = ycTs(payload, i)
            val end = ycTs(payload, i + 4)
            val steps = u16le(payload, i + 8)
            val cal = u16le(payload, i + 10)
            val dist = u16le(payload, i + 12)
            out.add(SensorRecord.Sport(
                macAddress = mac, timestamp = start,
                startTime = start, endTime = end,
                steps = steps, calories = cal, distance = dist,
            ))
            i += 14
        }
        return out
    }

    /**
     * HEALTH_HISTORY_BLOOD (key=8): 8 bytes/record.
     *   [0..3] ts (uint32-LE)
     *   [4]    is_inflated / mode (uint8)
     *   [5..6] SBP, DBP -- FIRMWARE FICTION, not decoded
     *   [7]    hr (uint8)
     * HR == 0 dropped (sentinel).
     */
    fun parseBlood(payload: ByteArray, mac: String): List<SensorRecord.BloodPressure> {
        val out = ArrayList<SensorRecord.BloodPressure>(payload.size / 8)
        var i = 0
        while (i + 8 <= payload.size) {
            val ts = ycTs(payload, i)
            val mode = u8(payload, i + 4)
            val hr = u8(payload, i + 7)
            if (hr > 0) {
                out.add(SensorRecord.BloodPressure(
                    macAddress = mac, timestamp = ts, mode = mode, heartRate = hr,
                ))
            }
            i += 8
        }
        return out
    }

    /**
     * HEALTH_HISTORY_ALL (key=9): 20 bytes/record.
     *   [0..3]   ts (uint32-LE)
     *   [4..5]   steps (uint16-LE)
     *   [6]      hr (uint8)
     *   [7..8]   FIRMWARE FICTION (SBP/DBP)
     *   [9]      spo2 (uint8)
     *   [10]     respiratory_rate (uint8)
     *   [11]     hrv (uint8)
     *   [12]     cvrr (uint8)
     *   [13]     temp_int (uint8)
     *   [14]     temp_frac (uint8)  -- temp = int + frac/10
     *   [15..19] FIRMWARE FICTION (body fat / blood sugar / etc.)
     *
     * A record with no real fields (e.g. only fictional values present) is
     * dropped, matching the Python `if len(rec) > 1` guard.
     * Temperature in this stream is typically zero on R99; real thermistor
     * data lives in the dedicated key=30 stream.
     */
    fun parseCombined(payload: ByteArray, mac: String): List<SensorRecord.CombinedHealth> {
        val out = ArrayList<SensorRecord.CombinedHealth>(payload.size / 20)
        var i = 0
        while (i + 20 <= payload.size) {
            val ts = ycTs(payload, i)
            val steps = u16le(payload, i + 4)
            val hr = u8(payload, i + 6)
            val spo2 = u8(payload, i + 9)
            val resp = u8(payload, i + 10)
            val hrv = u8(payload, i + 11)
            val cvrr = u8(payload, i + 12)
            val tempInt = u8(payload, i + 13)
            val tempFrac = u8(payload, i + 14)
            val temperature: Float? = if (tempInt > 0) {
                val t = tempInt + tempFrac / 10f
                if (t > 25f) t else null
            } else null

            val anyReal = (steps > 0) || (hr > 0) || (spo2 > 0) ||
                          (resp > 0) || (hrv > 0) || (cvrr > 0) || (temperature != null)
            if (anyReal) {
                out.add(SensorRecord.CombinedHealth(
                    macAddress = mac, timestamp = ts,
                    heartRate = if (hr > 0) hr else null,
                    spo2 = if (spo2 > 0) spo2 else null,
                    respiratoryRate = if (resp > 0) resp else null,
                    hrv = if (hrv > 0) hrv else null,
                    cvrr = if (cvrr > 0) cvrr else null,
                    temperature = temperature,
                    steps = if (steps > 0) steps else null,
                ))
            }
            i += 20
        }
        return out
    }

    /**
     * HEALTH_HISTORY_TEMP (key=30): 7 bytes/record.
     *   [0..3] ts (uint32-LE)
     *   [4]    mode (uint8)
     *   [5]    temp_int (uint8 degrees C)
     *   [6]    temp_frac (uint8 deci-degrees)
     * Plausible skin-temp window 25..45 deg C; outside the window is
     * treated as a transient bad reading and dropped.
     */
    fun parseTemperature(payload: ByteArray, mac: String): List<SensorRecord.Temperature> {
        val out = ArrayList<SensorRecord.Temperature>(payload.size / 7)
        var i = 0
        while (i + 7 <= payload.size) {
            val ts = ycTs(payload, i)
            val mode = u8(payload, i + 4)
            val tempInt = u8(payload, i + 5)
            val tempFrac = u8(payload, i + 6)
            if (tempInt > 0) {
                val t = tempInt + tempFrac / 10f
                if (t in 25.0f..45.0f) {
                    out.add(SensorRecord.Temperature(
                        macAddress = mac, timestamp = ts,
                        temperatureC = t, mode = mode,
                    ))
                }
            }
            i += 7
        }
        return out
    }

    /**
     * HEALTH_HISTORY_SLEEP (key=4): variable-length blocks.
     *
     * Block layout (matches DataUnpack.java case 4 / `ring_collector.parse_sleep`):
     *   [0..1]   ignored
     *   [2..3]   blockLen (uint16-LE) -- total bytes incl. header
     *   [4..7]   startTime (uint32-LE)
     *   [8..11]  endTime   (uint32-LE)
     *   [12..13] deepCount or lightCount (depends on marker)
     *   [14..15] 0xFFFF -> rem-total mode; else lightCount
     *   [16..17] v1 (rem total in seconds, or deep total in minutes)
     *   [18..19] v2 (wake minutes, or light total in minutes)
     *   [20..]   8-byte segments: [type][ts_4][duration_3 LE]
     *
     * Segment types: 0xF1 deep, 0xF2 light, 0xF3 rem, 0xF4 awake, 0xF5 nap.
     *
     * Emits a SleepSummary per block followed by its SleepSegments. Segment
     * totals win over header totals when present (firmware reports them
     * inconsistently across variants).
     */
    fun parseSleep(payload: ByteArray, mac: String): List<SensorRecord> {
        val out = ArrayList<SensorRecord>()
        var pos = 0
        val n = payload.size
        while (pos + 20 <= n) {
            val blockLen = u16le(payload, pos + 2)
            if (blockLen < 20 || pos + blockLen > n) break
            val start = ycTs(payload, pos + 4)
            val end = ycTs(payload, pos + 8)

            val marker = u16le(payload, pos + 14)
            val v1 = u16le(payload, pos + 16)
            val v2 = u16le(payload, pos + 18)

            val deepTotalMin: Int
            val lightTotalMin: Int
            val remTotalSec: Int
            val wakeMinutes: Int
            if (marker == 0xFFFF) {
                deepTotalMin = 0
                lightTotalMin = 0
                remTotalSec = v1
                wakeMinutes = v2
            } else {
                deepTotalMin = v1
                lightTotalMin = v2
                remTotalSec = 0
                wakeMinutes = 0
            }

            val segments = ArrayList<SensorRecord.SleepSegment>()
            val seen = HashSet<Pair<Long, String>>()
            var segDeep = 0; var segLight = 0; var segRem = 0; var segAwake = 0
            var wakeCount = 0

            var i = pos + 20
            val blockEnd = pos + blockLen
            while (i + 8 <= blockEnd) {
                val sType = u8(payload, i)
                val segStart = ycTs(payload, i + 1)
                val segLen = u24le(payload, i + 5)
                val typeName = when (sType) {
                    0xF1 -> "deep"
                    0xF2 -> "light"
                    0xF3 -> "rem"
                    0xF4 -> "awake"
                    0xF5 -> "nap"
                    else -> "unknown_%02x".format(sType)
                }
                val key = segStart.epochSeconds to typeName
                if (seen.add(key)) {
                    segments.add(SensorRecord.SleepSegment(
                        macAddress = mac, timestamp = segStart,
                        sleepSummaryStart = start, segmentType = typeName,
                        startTime = segStart, durationSec = segLen,
                    ))
                    when (sType) {
                        0xF1 -> segDeep += segLen
                        0xF2 -> segLight += segLen
                        0xF3 -> segRem += segLen
                        0xF4 -> { segAwake += segLen; wakeCount += 1 }
                    }
                }
                i += 8
            }

            out.add(SensorRecord.SleepSummary(
                macAddress = mac, timestamp = start,
                startTime = start, endTime = end,
                deepSleepSec = if (segDeep > 0) segDeep else deepTotalMin * 60,
                lightSleepSec = if (segLight > 0) segLight else lightTotalMin * 60,
                remSleepSec = if (segRem > 0) segRem else remTotalSec,
                wakeCount = wakeCount,
                wakeDurationSec = if (segAwake > 0) segAwake else wakeMinutes * 60,
            ))
            out.addAll(segments)
            pos += blockLen
        }
        return out
    }
}
