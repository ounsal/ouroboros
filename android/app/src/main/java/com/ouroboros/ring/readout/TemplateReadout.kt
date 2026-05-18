package com.ouroboros.ring.readout

import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs

/**
 * Deterministic narration of [MorningStats]. Output style intentionally
 * matches what we want from the LLM: factual, warm, 4-6 sentences,
 * surfaces the most surprising number first. Used:
 *   - as a fallback when the .task model isn't on disk yet,
 *   - as a sanity check that the stats are well-formed.
 */
fun templateReadout(s: MorningStats): String {
    val sb = StringBuilder()

    s.sleepLastNight?.let { last ->
        val total = formatHm(last.totalSec)
        val cmp = s.sleep7d?.let { b ->
            val deltaMin = (last.totalSec - b.avgTotalSec) / 60
            when {
                abs(deltaMin) <= 15 -> "about the same as usual"
                deltaMin > 0 -> "around $deltaMin minutes more than usual"
                else -> "around ${-deltaMin} minutes less than usual"
            }
        } ?: "(not enough nights tracked to compare yet)"
        val score = sleepScore(last)
        if (score != null) {
            sb.append("Sleep last night: ${score.total}/100 -- ${score.label.lowercase()}. ")
            sb.append("You slept $total, $cmp. ")
        } else {
            sb.append("You slept $total last night -- $cmp. ")
        }
        if (last.wakeCount > 0) {
            sb.append("You woke ${last.wakeCount} time${if (last.wakeCount == 1) "" else "s"}. ")
        }
        sb.append("\n\n")
    } ?: sb.append("No sleep tracked last night -- the ring needs continuous wear through the night.\n\n")

    s.rhrLast?.let { last ->
        sb.append("Heart rate this morning: $last")
        s.rhr7dMedian?.let { base ->
            val d = last - base
            sb.append(
                when {
                    d in -2..2 -> ", about the same as usual"
                    d > 0 -> ", around $d higher than usual ($base)"
                    else -> ", around ${-d} lower than usual ($base)"
                }
            )
        }
        sb.append(". ")
    }
    sb.append("\n\n")

    s.stepsToday?.let { sb.append("Steps so far today: $it.\n\n") }

    val notable = s.anomalies.filter { it.severity != "mild" }
    if (notable.isNotEmpty()) {
        sb.append("Worth a glance: ")
        sb.append(notable.joinToString("; ") { a ->
            "${friendlyMetric(a.metric)} is ${a.direction} usual"
        })
        sb.append(".\n")
    } else if (s.sleep7d != null) {
        sb.append("Nothing looks off today.\n")
    }

    return sb.toString().trim()
}

private fun friendlyMetric(m: String): String = when (m) {
    "Resting HR" -> "your heart rate"
    "HRV" -> "your recovery"
    "SpO2" -> "your blood oxygen"
    "Sleep duration" -> "your sleep length"
    else -> m.lowercase()
}

private fun formatHm(sec: Int): String {
    val h = sec / 3600; val m = (sec % 3600) / 60
    return if (h > 0) "${h}h ${m}m" else "${m}m"
}

private fun pct(part: Int, total: Int): Int =
    if (total <= 0) 0 else ((part.toDouble() / total) * 100).toInt()

private fun formatMetric(metric: String, v: Double): String = when (metric) {
    "Sleep duration" -> formatHm(v.toInt())
    "HRV" -> "${v.toInt()}ms"
    "Resting HR" -> "${v.toInt()} bpm"
    "SpO2" -> "${v.toInt()}%"
    else -> v.toInt().toString()
}

/**
 * Build the prompt fed to the LLM.
 *
 * Per [[product-brief]] -- audience is non-active, awareness > metrics.
 * The instruction nudges the model into plain, warm language. Numbers
 * and direction words are pre-computed in the FACTS section because
 * small models flip directions ~30% of the time when asked to compute.
 */
fun buildPrompt(s: MorningStats): String {
    val sb = StringBuilder()
    sb.append("You're a warm, plain-spoken health companion talking to someone who isn't an athlete and doesn't know medical jargon. ")
    sb.append("You receive a FACTS section. ")
    sb.append("Your job: turn it into a short, friendly update -- 3 to 5 sentences. ")
    sb.append("Use everyday words: \"a bit higher than usual,\" \"about the same as your usual,\" \"you slept well.\" ")
    sb.append("NEVER use words like baseline, median, recovery score, HRV, RHR, percentile, deviation, elevated, suppressed, or session. ")
    sb.append("NEVER add medical claims, advice, or numbers not in the FACTS. ")
    sb.append("NEVER contradict a direction word (higher/lower/longer/shorter).\n\n")

    sb.append("--- EXAMPLE ---\n")
    sb.append("FACTS\n")
    sb.append("- Sleep score last night: 87 out of 100 (solid).\n")
    sb.append("- Last night: slept 6h 30m total (deep 90m, light 230m, REM 70m).\n")
    sb.append("- Sleep length: 6h 30m -- about 20 minutes longer than usual.\n")
    sb.append("- Deep sleep: 90m -- about 15 minutes more than usual.\n")
    sb.append("- Resting heart rate now: 54 bpm. About 4 LOWER than usual (58).\n")
    sb.append("- Blood oxygen: 97%. Normal.\n\n")
    sb.append("READOUT\n")
    sb.append("Solid night -- your sleep scored 87 out of 100. You slept around 6 and a half hours, about 20 minutes longer than usual, with a bit more deep sleep too. Your heart rate this morning is a touch lower than your usual, which often comes after a restful night. Blood oxygen looks normal. Nothing else looks off today.\n\n")
    sb.append("--- ACTUAL DATA ---\n")

    sb.append("FACTS\n")
    val dt = s.asOf.toLocalDateTime(TimeZone.currentSystemDefault())
    sb.append("- Today is ${dt.date}. Data is current through ${"%02d:%02d".format(dt.time.hour, dt.time.minute)}.\n")

    // Sleep
    val sleep = s.sleepLastNight
    val sleepBase = s.sleep7d
    if (sleep != null) {
        val total = sleep.totalSec
        val deep = sleep.deepSec; val light = sleep.lightSec; val rem = sleep.remSec
        sleepScore(sleep)?.let { sc ->
            sb.append("- Sleep score last night: ${sc.total} out of 100 (${sc.label.lowercase()}).\n")
        }
        sb.append("- Last night: slept ${formatHm(total)} total (deep ${deep/60}m, light ${light/60}m, REM ${rem/60}m).\n")
        if (sleepBase != null) {
            sb.append("- Sleep duration vs baseline: ${compare(total, sleepBase.avgTotalSec, "min", { it/60 }, " (${formatHm(sleepBase.avgTotalSec)} 7-night average)")}\n")
            sb.append("- Deep sleep vs baseline: ${compare(deep, sleepBase.avgDeepSec, "min", { it/60 }, " (${sleepBase.avgDeepSec/60}m 7-night average)")}\n")
            sb.append("- REM vs baseline: ${compare(rem, sleepBase.avgRemSec, "min", { it/60 }, " (${sleepBase.avgRemSec/60}m 7-night average)")}\n")
        } else {
            sb.append("- No 7-night baseline yet (only ${s.sleep7d?.nights ?: 0} prior nights).\n")
        }
        if (sleep.wakeCount > 0) sb.append("- Woke ${sleep.wakeCount} time(s) for ${sleep.wakeSec/60} min total.\n")
    } else {
        sb.append("- No sleep data for last night.\n")
    }

    // RHR
    if (s.rhrLast != null) {
        if (s.rhr7dMedian != null) {
            sb.append("- Resting heart rate now: ${s.rhrLast} bpm. ${compareBpm(s.rhrLast, s.rhr7dMedian)}\n")
        } else {
            sb.append("- Resting heart rate now: ${s.rhrLast} bpm. (Not enough days of data to compare yet.)\n")
        }
    }

    // HRV -- omitted from the LLM prompt entirely. The brief says HRV
    // belongs on the Patterns tab for the curious; the daily readout for
    // a non-active audience shouldn't introduce the term. The number
    // still flows into anomaly detection -- just not the narrative.

    // SpO2 -- only included if it's notably low. Normal range is silent
    // because narrating "blood oxygen 97%" every day is noise.
    if (s.spo2Last != null && s.spo2Last < 94) {
        sb.append("- Blood oxygen: ${s.spo2Last}%. Lower than typical -- worth keeping in mind.\n")
    }

    // Steps
    s.stepsToday?.let { sb.append("- Steps in the last 24h: $it.\n") }

    // Anomalies as explicit lines
    if (s.anomalies.isNotEmpty()) {
        sb.append("- Flagged deviations from baseline:\n")
        for (a in s.anomalies) {
            sb.append("    * ${a.metric} is ${a.direction} the 7-day baseline -- ${a.severity}.\n")
        }
    }

    // Recent context journal -- pattern hints for the model to cite.
    if (s.recentContext.isNotEmpty()) {
        sb.append("- Recent context the user has logged for past deviations:\n")
        val nowMs = s.asOf.toEpochMilliseconds()
        for (c in s.recentContext.take(5)) {
            val daysAgo = ((nowMs - c.anomalyAt) / (24L * 3600 * 1000)).coerceAtLeast(0).toInt()
            val ago = when (daysAgo) {
                0 -> "today"
                1 -> "1 day ago"
                else -> "$daysAgo days ago"
            }
            sb.append("    * $ago: ${c.anomalyKey} was ${c.anomalyDirection} baseline, user tagged \"${c.contextTag}\".\n")
        }
        sb.append("    (If today's flagged metric matches a past tag, mention the pattern.)\n")
    }

    sb.append("\nREADOUT:\n")
    return sb.toString()
}

/**
 * Render a metric as "(value)(unit) (N (unit) ABOVE|BELOW (baseline)(unit), short|long|normal)".
 * Tone words ("short", "elevated") are baked in so the model doesn't have to invent them.
 */
private fun compare(value: Int, baseline: Int, unit: String, transform: (Int) -> Int, suffix: String): String {
    val delta = transform(value) - transform(baseline)
    val absD = if (delta < 0) -delta else delta
    val tone = when {
        absD < 5 -> "about the same as usual"
        delta > 0 -> "about $absD $unit MORE than usual"
        else -> "about $absD $unit LESS than usual"
    }
    return "${transform(value)} $unit -- $tone$suffix."
}

private fun compareBpm(last: Int, base: Int): String {
    val d = last - base
    return when {
        d in -2..2 -> "About the same as usual (around $base)."
        d > 0 -> "About $d HIGHER than usual ($base)${if (d > 8) ", noticeably so" else ""}."
        else -> "About ${-d} LOWER than usual ($base)${if (-d > 8) ", noticeably so" else ""}."
    }
}

private fun compareHrv(last: Int, base: Int): String {
    // No longer used in the prompt (HRV omitted from the daily narrative
    // per [[product-brief]]). Kept for any future Patterns-tab usage.
    val d = last - base
    return when {
        d in -3..3 -> "About the same as usual."
        d > 0 -> "$d higher than usual."
        else -> "${-d} lower than usual."
    }
}
