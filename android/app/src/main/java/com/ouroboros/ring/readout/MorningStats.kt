package com.ouroboros.ring.readout

import kotlinx.datetime.Instant

/**
 * Structured summary of the user's most recent night + the surrounding
 * week's baseline. The agent (template OR LLM) narrates from this --
 * everything below the prompt boundary is *data only*, never raw rows.
 *
 * "Today" means "the most recent timestamp we have in Room," not wall
 * clock. The recorded-trace path runs on April/May data; the readout
 * still makes sense because all baselines are relative to the latest.
 */
data class MorningStats(
    val asOf: Instant,
    val sleepLastNight: SleepSnapshot?,
    val sleep7d: SleepBaseline?,
    val rhrLast: Int?,
    val rhr7dMedian: Int?,
    val hrvLast: Int?,
    val hrv7dMedian: Int?,
    val spo2Last: Int?,
    val spo27dMedian: Int?,
    val stepsToday: Int?,
    val anomalies: List<Anomaly>,
    val recentContext: List<ContextRef> = emptyList(),
)

/**
 * Lightweight projection of a row from `context_journal`. The morning
 * readout cites these to ground its narrative ("two days ago you tagged
 * a similar HRV dip as alcohol -- here it is again").
 */
data class ContextRef(
    val anomalyAt: Long,         // epoch ms
    val anomalyKey: String,
    val anomalyDirection: String,
    val contextTag: String,
)

data class SleepSnapshot(
    val startEpochMs: Long,
    val endEpochMs: Long,
    val deepSec: Int,
    val lightSec: Int,
    val remSec: Int,
    val wakeSec: Int,
    val wakeCount: Int,
) {
    val totalSec: Int get() = deepSec + lightSec + remSec
}

data class SleepBaseline(
    val avgTotalSec: Int,
    val avgDeepSec: Int,
    val avgLightSec: Int,
    val avgRemSec: Int,
    val nights: Int,
)

/**
 * A flagged deviation from a 7-day baseline. [direction] is "above"/"below";
 * [severity] is "mild"/"notable"/"extreme" depending on how far outside the
 * p10..p90 envelope the latest value sits.
 */
data class Anomaly(
    val metric: String,
    val value: Double,
    val baselineMedian: Double,
    val direction: String,
    val severity: String,
)
