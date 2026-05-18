package com.ouroboros.ring.readout

import kotlin.math.max

/**
 * Composite sleep quality score 0..100 over four weighted pieces:
 *
 *   Duration     (0..40) -- tent peaked at 7.5h. Hits 40 in [6.75h, 8.25h];
 *                           drops to 0 below 4h and above 11h.
 *   Deep ratio   (0..25) -- peaks at 25 when deep/total in [0.15, 0.23];
 *                           linear falloff to 0 at 0.05 and 0.35.
 *   REM ratio    (0..20) -- peaks at 20 when rem/total in [0.18, 0.25];
 *                           linear falloff to 0 at 0.08 and 0.40.
 *   Continuity   (0..15) -- starts at 15; -2 per wake past the first; -1
 *                           per minute of wake_duration past 15min.
 *
 * Numbers are chosen so a textbook-good night (~7.5h, deep 20%, REM 22%,
 * 1 wake under 15min) reads 95+, an obviously bad night (5h, deep 8%,
 * REM 10%, 4 wakes, 30min awake) reads in the high 20s/low 30s. We
 * deliberately keep continuity weighted least -- everyone wakes briefly,
 * and over-penalizing makes the score feel punitive.
 *
 * The score is a SCREEN-FACING summary. It does not feed anomaly
 * detection (that still runs on total-sleep p10..p90 via `flag(...)`).
 */
data class SleepScore(
    val total: Int,            // 0..100
    val duration: Int,         // 0..40
    val deep: Int,             // 0..25
    val rem: Int,              // 0..20
    val continuity: Int,       // 0..15
    val label: String,         // "Solid" | "Decent" | "Restless" | "Rough" | "Too short to score"
)

/**
 * Compute a [SleepScore] for one night. Returns null when total sleep is
 * under an hour -- not enough wear for a meaningful score.
 */
fun sleepScore(s: SleepSnapshot): SleepScore? {
    val totalSec = s.totalSec
    if (totalSec < 3600) return null

    val totalH = totalSec / 3600.0
    val dur = durationPiece(totalH)
    val deepRatio = s.deepSec.toDouble() / totalSec
    val remRatio = s.remSec.toDouble() / totalSec
    val deep = ratioPiece(deepRatio, peakLo = 0.15, peakHi = 0.23, floorLo = 0.05, floorHi = 0.35, maxScore = 25.0)
    val rem = ratioPiece(remRatio, peakLo = 0.18, peakHi = 0.25, floorLo = 0.08, floorHi = 0.40, maxScore = 20.0)
    val cont = continuityPiece(s.wakeCount, s.wakeSec)

    val sum = (dur + deep + rem + cont).coerceIn(0.0, 100.0)
    val total = sum.toInt()
    return SleepScore(
        total = total,
        duration = dur.toInt(),
        deep = deep.toInt(),
        rem = rem.toInt(),
        continuity = cont.toInt(),
        label = label(total),
    )
}

/** Trapezoid tent: flat at maxScore between [peakLo,peakHi], linear ramps to 0 at floor edges. */
private fun ratioPiece(
    ratio: Double,
    peakLo: Double,
    peakHi: Double,
    floorLo: Double,
    floorHi: Double,
    maxScore: Double,
): Double = when {
    ratio.isNaN() -> 0.0
    ratio in peakLo..peakHi -> maxScore
    ratio < peakLo -> maxScore * ((ratio - floorLo) / (peakLo - floorLo)).coerceAtLeast(0.0)
    else -> maxScore * ((floorHi - ratio) / (floorHi - peakHi)).coerceAtLeast(0.0)
}

private fun durationPiece(hours: Double): Double {
    // Plateau 6.75..8.25 = full 40. Linear down to 0 at 4h and 11h.
    return when {
        hours in 6.75..8.25 -> 40.0
        hours < 6.75 -> 40.0 * ((hours - 4.0) / (6.75 - 4.0)).coerceAtLeast(0.0)
        else -> 40.0 * ((11.0 - hours) / (11.0 - 8.25)).coerceAtLeast(0.0)
    }
}

private fun continuityPiece(wakeCount: Int, wakeSec: Int): Double {
    val wakePenalty = max(0, wakeCount - 1) * 2.0
    val wakeMin = wakeSec / 60.0
    val wakeDurPenalty = max(0.0, wakeMin - 15.0)
    return (15.0 - wakePenalty - wakeDurPenalty).coerceAtLeast(0.0)
}

private fun label(score: Int): String = when {
    score >= 85 -> "Solid"
    score >= 70 -> "Decent"
    score >= 50 -> "Restless"
    else -> "Rough"
}
