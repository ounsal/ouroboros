package com.ouroboros.ring.readout

import com.ouroboros.ring.db.RingDatabase
import kotlinx.datetime.Instant
import kotlin.math.absoluteValue

private const val DAY_MS: Long = 24L * 3600 * 1000
private const val WINDOW_DAYS = 7

/**
 * Pull recent data from Room and reduce it to a [MorningStats].
 *
 * Strategy:
 *   - "Latest" timestamps come from MAX(timestamp/start_time) per table.
 *     For a recorded trace from real history, that's the last row in the
 *     trace; for a live BLE sync, that's roughly "now."
 *   - 7-day baselines window backwards from that latest. Using "now" would
 *     return an empty window for replayed historical traces.
 *   - Sleep "last night" = the most-recent sleep_summary row.
 *   - RHR = median of HR rows in the last 24h.
 *   - HRV / SpO2 = latest non-null from combined_health, plus a 7d median.
 *
 * Anomalies flag the latest value when it falls outside the p10..p90
 * envelope of the 7d sample.
 */
suspend fun buildMorningStats(db: RingDatabase): MorningStats {
    val hrMax = db.heartRateDao().maxTimestamp()
    val chMax = db.combinedHealthDao().maxTimestamp()
    val ssMax = db.sleepSummaryDao().maxStartTime()
    val anchorMs = listOfNotNull(hrMax, chMax, ssMax).maxOrNull() ?: 0L
    val windowStart = anchorMs - WINDOW_DAYS * DAY_MS

    val sleeps = db.sleepSummaryDao().recent(limit = 30)
        .filter { it.start_time >= windowStart }
    val sleepLast = sleeps.maxByOrNull { it.start_time }?.let {
        SleepSnapshot(
            startEpochMs = it.start_time,
            endEpochMs = it.end_time,
            deepSec = it.deep_sleep_sec,
            lightSec = it.light_sleep_sec,
            remSec = it.rem_sleep_sec,
            wakeSec = it.wake_duration_sec,
            wakeCount = it.wake_count,
        )
    }
    val sleepBaseline = if (sleeps.size >= 3) {
        SleepBaseline(
            avgTotalSec = sleeps.map { it.deep_sleep_sec + it.light_sleep_sec + it.rem_sleep_sec }.average().toInt(),
            avgDeepSec = sleeps.map { it.deep_sleep_sec }.average().toInt(),
            avgLightSec = sleeps.map { it.light_sleep_sec }.average().toInt(),
            avgRemSec = sleeps.map { it.rem_sleep_sec }.average().toInt(),
            nights = sleeps.size,
        )
    } else null

    val hr24h = db.heartRateDao().since(anchorMs - DAY_MS).map { it.heart_rate }
    val hr7d = db.heartRateDao().since(windowStart).map { it.heart_rate }
    val rhrLast = hr24h.takeIf { it.isNotEmpty() }?.let { median(it.map { v -> v.toDouble() }).toInt() }
    val rhr7dMedian = hr7d.takeIf { it.size >= 20 }?.let { median(it.map { v -> v.toDouble() }).toInt() }

    val combined7d = db.combinedHealthDao().since(windowStart)
    val hrvs = combined7d.mapNotNull { it.hrv }.map { it.toDouble() }
    val spo2s = combined7d.mapNotNull { it.spo2 }.map { it.toDouble() }

    val hrvLast = combined7d.lastOrNull { it.hrv != null }?.hrv
    val spo2Last = combined7d.lastOrNull { it.spo2 != null }?.spo2
    val hrv7dMedian = if (hrvs.size >= 5) median(hrvs).toInt() else null
    val spo27dMedian = if (spo2s.size >= 5) median(spo2s).toInt() else null

    val sportToday = db.sportDao().since(anchorMs - DAY_MS)
    val stepsToday = sportToday.sumOf { it.steps }.takeIf { it > 0 }

    val anomalies = buildList {
        rhrLast?.let { last ->
            if (hr7d.size >= 20) flag("Resting HR", last.toDouble(), hr7d.map { it.toDouble() })?.let { add(it) }
        }
        hrvLast?.let { last ->
            if (hrvs.size >= 5) flag("HRV", last.toDouble(), hrvs)?.let { add(it) }
        }
        spo2Last?.let { last ->
            if (spo2s.size >= 5) flag("SpO2", last.toDouble(), spo2s)?.let { add(it) }
        }
        sleepLast?.let { last ->
            if (sleepBaseline != null) {
                val totals = sleeps.map { (it.deep_sleep_sec + it.light_sleep_sec + it.rem_sleep_sec).toDouble() }
                flag("Sleep duration", last.totalSec.toDouble(), totals)?.let { add(it) }
            }
        }
    }

    val ctx = db.contextEntryDao().recent(limit = 8).map {
        ContextRef(
            anomalyAt = it.anomaly_at,
            anomalyKey = it.anomaly_key,
            anomalyDirection = it.anomaly_direction,
            contextTag = it.context_tag,
        )
    }

    return MorningStats(
        asOf = Instant.fromEpochMilliseconds(if (anchorMs > 0) anchorMs else System.currentTimeMillis()),
        sleepLastNight = sleepLast,
        sleep7d = sleepBaseline,
        rhrLast = rhrLast,
        rhr7dMedian = rhr7dMedian,
        hrvLast = hrvLast,
        hrv7dMedian = hrv7dMedian,
        spo2Last = spo2Last,
        spo27dMedian = spo27dMedian,
        stepsToday = stepsToday,
        anomalies = anomalies,
        recentContext = ctx,
    )
}

private fun percentile(sorted: List<Double>, p: Double): Double {
    if (sorted.isEmpty()) return Double.NaN
    val idx = ((sorted.size - 1) * p).coerceIn(0.0, (sorted.size - 1).toDouble())
    val lo = idx.toInt(); val hi = (lo + 1).coerceAtMost(sorted.size - 1)
    val frac = idx - lo
    return sorted[lo] * (1 - frac) + sorted[hi] * frac
}

private fun median(xs: List<Double>): Double = percentile(xs.sorted(), 0.5)

/**
 * Flag [latest] if it sits outside the p10..p90 envelope of [sample].
 * Severity: distance past the envelope edge as a multiple of (p90 - p10).
 */
private fun flag(metric: String, latest: Double, sample: List<Double>): Anomaly? {
    val sorted = sample.sorted()
    val p10 = percentile(sorted, 0.1)
    val p50 = percentile(sorted, 0.5)
    val p90 = percentile(sorted, 0.9)
    val spread = (p90 - p10).coerceAtLeast(1.0)
    val direction: String
    val excess: Double
    when {
        latest > p90 -> { direction = "above"; excess = (latest - p90) / spread }
        latest < p10 -> { direction = "below"; excess = (p10 - latest) / spread }
        else -> return null
    }
    val severity = when {
        excess.absoluteValue > 1.5 -> "extreme"
        excess.absoluteValue > 0.5 -> "notable"
        else -> "mild"
    }
    return Anomaly(metric, latest, p50, direction, severity)
}
