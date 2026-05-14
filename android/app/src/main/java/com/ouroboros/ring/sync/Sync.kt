package com.ouroboros.ring.sync

import android.content.Context
import com.ouroboros.ring.ble.BleSession
import com.ouroboros.ring.ble.HistoryType
import com.ouroboros.ring.ble.RealBleSource
import com.ouroboros.ring.ble.SensorRecord
import com.ouroboros.ring.db.BloodPressureEntity
import com.ouroboros.ring.db.CombinedHealthEntity
import com.ouroboros.ring.db.HeartRateEntity
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.db.SleepSegmentEntity
import com.ouroboros.ring.db.SleepSummaryEntity
import com.ouroboros.ring.db.SportEntity
import com.ouroboros.ring.db.TemperatureEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One sync cycle: connect to the paired ring, pull every history type,
 * insert into Room, return what was newly inserted.
 *
 * Shared by [SyncService] (continuous) and the legacy manual Sync button
 * in MainActivity (debug). The same robustness pattern -- per-step
 * runCatching, structured logging, hard outer timeout -- applies in both
 * paths so a stuck history pull can never hang the UI or the service.
 */
data class SyncCounts(
    val heartRate: Int = 0,
    val sleepSummary: Int = 0,
    val sleepSegment: Int = 0,
    val combined: Int = 0,
    val temperature: Int = 0,
    val sport: Int = 0,
    val bloodPressure: Int = 0,
) {
    val totalNew: Int
        get() = heartRate + sleepSummary + sleepSegment + combined + temperature + sport + bloodPressure

    fun summary(): String =
        "hr $heartRate  -  sleep $sleepSummary nights ($sleepSegment seg)  -  combined $combined  -  temp $temperature  -  sport $sport  -  bp $bloodPressure"
}

/**
 * High-level entry point. Connects, pulls, closes, returns Result so the
 * caller doesn't have to wrap it. Times out after 3 minutes total.
 */
suspend fun runSync(
    context: Context,
    mac: String,
    db: RingDatabase = RingDatabase.get(context),
): Result<SyncCounts> = coroutineScope {
    runCatching {
        val source = RealBleSource(context)
        val session = source.connect(mac)
        drainAll(this, db, session)
    }
}

/**
 * Pull every history type, drain the records flow, insert. Caller passes
 * a [scope] for the records collector; the scope is left alive (caller
 * decides lifetime). Hard 3-min cap prevents UI/service hangs.
 */
suspend fun drainAll(
    scope: CoroutineScope,
    db: RingDatabase,
    session: BleSession,
): SyncCounts = withTimeout(180_000) {
    val tag = "Ouroboros.sync"
    android.util.Log.i(tag, "drainAll start")
    val hr = mutableListOf<HeartRateEntity>()
    val ss = mutableListOf<SleepSummaryEntity>()
    val sg = mutableListOf<SleepSegmentEntity>()
    val ch = mutableListOf<CombinedHealthEntity>()
    val tp = mutableListOf<TemperatureEntity>()
    val sp = mutableListOf<SportEntity>()
    val bp = mutableListOf<BloodPressureEntity>()

    val job: Job = scope.launch {
        session.records().collect { rec ->
            when (rec) {
                is SensorRecord.HeartRate -> hr.add(HeartRateEntity(
                    mac_address = rec.macAddress, timestamp = rec.timestamp.toEpochMilliseconds(),
                    heart_rate = rec.heartRate, mode = rec.mode,
                ))
                is SensorRecord.SleepSummary -> ss.add(SleepSummaryEntity(
                    mac_address = rec.macAddress, start_time = rec.startTime.toEpochMilliseconds(),
                    end_time = rec.endTime.toEpochMilliseconds(),
                    deep_sleep_sec = rec.deepSleepSec, light_sleep_sec = rec.lightSleepSec,
                    rem_sleep_sec = rec.remSleepSec, wake_count = rec.wakeCount,
                    wake_duration_sec = rec.wakeDurationSec,
                ))
                is SensorRecord.SleepSegment -> sg.add(SleepSegmentEntity(
                    mac_address = rec.macAddress,
                    sleep_summary_start = rec.sleepSummaryStart.toEpochMilliseconds(),
                    segment_type = rec.segmentType,
                    start_time = rec.startTime.toEpochMilliseconds(),
                    duration_sec = rec.durationSec,
                ))
                is SensorRecord.CombinedHealth -> ch.add(CombinedHealthEntity(
                    mac_address = rec.macAddress, timestamp = rec.timestamp.toEpochMilliseconds(),
                    heart_rate = rec.heartRate, spo2 = rec.spo2,
                    respiratory_rate = rec.respiratoryRate, hrv = rec.hrv, cvrr = rec.cvrr,
                    temperature = rec.temperature, steps = rec.steps,
                ))
                is SensorRecord.Temperature -> tp.add(TemperatureEntity(
                    mac_address = rec.macAddress, timestamp = rec.timestamp.toEpochMilliseconds(),
                    temperature_c = rec.temperatureC, mode = rec.mode,
                ))
                is SensorRecord.Sport -> sp.add(SportEntity(
                    mac_address = rec.macAddress, start_time = rec.startTime.toEpochMilliseconds(),
                    end_time = rec.endTime.toEpochMilliseconds(),
                    steps = rec.steps, calories = rec.calories, distance = rec.distance,
                ))
                is SensorRecord.BloodPressure -> bp.add(BloodPressureEntity(
                    mac_address = rec.macAddress, timestamp = rec.timestamp.toEpochMilliseconds(),
                    mode = rec.mode, heart_rate = rec.heartRate,
                ))
            }
        }
    }

    for (t in HistoryType.values()) {
        val started = System.currentTimeMillis()
        runCatching { session.pullHistory(t) }
            .onFailure { android.util.Log.w(tag, "pullHistory($t) failed: ${it.message}") }
        android.util.Log.i(tag, "pullHistory($t) took ${System.currentTimeMillis() - started}ms")
    }
    android.util.Log.i(tag, "all pulls complete; closing session")
    runCatching { session.close() }
        .onFailure { android.util.Log.w(tag, "session.close() failed: ${it.message}") }
    val joined = withTimeoutOrNull(3_000) { job.join() }
    if (joined == null) {
        android.util.Log.w(tag, "job.join() timed out; forcing cancel")
        job.cancel()
    }
    android.util.Log.i(tag, "draining records: hr=${hr.size} sleep=${ss.size} combined=${ch.size} temp=${tp.size} sport=${sp.size} bp=${bp.size}")

    fun inserted(rs: List<Long>) = rs.count { it != -1L }
    SyncCounts(
        heartRate = inserted(db.heartRateDao().insertAll(hr)),
        sleepSummary = inserted(db.sleepSummaryDao().insertAll(ss)),
        sleepSegment = inserted(db.sleepSegmentDao().insertAll(sg)),
        combined = inserted(db.combinedHealthDao().insertAll(ch)),
        temperature = inserted(db.temperatureDao().insertAll(tp)),
        sport = inserted(db.sportDao().insertAll(sp)),
        bloodPressure = inserted(db.bloodPressureDao().insertAll(bp)),
    )
}
