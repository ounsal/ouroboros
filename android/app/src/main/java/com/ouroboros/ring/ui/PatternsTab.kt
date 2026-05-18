package com.ouroboros.ring.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.db.ContextEntryEntity
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.db.SleepSummaryEntity
import com.ouroboros.ring.db.WellbeingSessionEntity
import com.ouroboros.ring.readout.SleepSnapshot
import com.ouroboros.ring.readout.sleepScore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Patterns tab is opt-in for users who want to look at history. Per
 * [[product-brief]] this is for the curious -- it shouldn't be shown by
 * default to a non-active user. Today it surfaces:
 *   - Sleep last 7 nights (total per night, simple bars)
 *   - Heart rate over the last 24 hours (sparkline)
 *   - Recent things you logged when something was off (context_journal)
 *   - Recent practice sessions (wellbeing_session pre/post snapshots)
 *
 * Deliberately no HRV chart, no SpO2 line, no temperature plot. Adding
 * those would push the audience toward the Whoop crowd. Keep restrained.
 */
@Composable
fun PatternsTab() {
    val context = LocalContext.current
    val db = remember { RingDatabase.get(context) }

    var sleepNights by remember { mutableStateOf<List<SleepSummaryEntity>>(emptyList()) }
    var hr24h by remember { mutableStateOf<List<Float>>(emptyList()) }
    var contextRows by remember { mutableStateOf<List<ContextEntryEntity>>(emptyList()) }
    var wellbeingRows by remember { mutableStateOf<List<WellbeingSessionEntity>>(emptyList()) }

    LaunchedEffect(Unit) {
        sleepNights = db.sleepSummaryDao().recent(limit = 7)
        val anchor = db.heartRateDao().maxTimestamp() ?: System.currentTimeMillis()
        hr24h = db.heartRateDao().since(anchor - 24L * 3600 * 1000)
            .map { it.heart_rate.toFloat() }
            .takeLast(120)
        contextRows = db.contextEntryDao().recent(limit = 8)
        wellbeingRows = db.wellbeingSessionDao().recent(limit = 8)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(16.dp))

        Text(
            "Patterns",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "A look at the last few days. Nothing here changes how the agent talks to you.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Sleep -- last 7 nights", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                if (sleepNights.isEmpty()) {
                    Text(
                        "No sleep tracked yet. Wear the ring through the night.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    sleepNights.forEach { n ->
                        SleepRow(n)
                    }
                }
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Heart rate -- last 24 hours", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                if (hr24h.size < 2) {
                    Text(
                        "Not enough samples yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Sparkline(
                        values = hr24h,
                        color = MaterialTheme.colorScheme.primary,
                        height = 56.dp,
                    )
                    Text(
                        "Range: ${hr24h.min().toInt()} - ${hr24h.max().toInt()} bpm",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Things you noted when something was off",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (contextRows.isEmpty()) {
                    Text(
                        "Nothing yet. When the ring spots something different, you'll get a chance to add context.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    contextRows.forEach { c ->
                        Text(
                            "${formatDate(c.anomaly_at)} - ${friendly(c.anomaly_key)} ${c.anomaly_direction} usual - tagged \"${c.context_tag}\"",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }

        if (wellbeingRows.isNotEmpty()) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Recent moments",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    wellbeingRows.forEach { w ->
                        val delta = if (w.pre_hr != null && w.post_hr != null)
                            "  HR ${w.pre_hr} -> ${w.post_hr}" else ""
                        Text(
                            "${formatDate(w.start_time)} - ${friendlyExercise(w.kind)} (${w.duration_sec / 60}m)$delta",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SleepRow(s: SleepSummaryEntity) {
    val total = s.deep_sleep_sec + s.light_sleep_sec + s.rem_sleep_sec
    val hours = total / 3600f
    val widthFraction = (hours / 9f).coerceIn(0.04f, 1f)
    val snap = SleepSnapshot(
        startEpochMs = s.start_time,
        endEpochMs = s.end_time,
        deepSec = s.deep_sleep_sec,
        lightSec = s.light_sleep_sec,
        remSec = s.rem_sleep_sec,
        wakeSec = s.wake_duration_sec,
        wakeCount = s.wake_count,
    )
    val score = sleepScore(snap)
    val barColor = when {
        score == null -> MaterialTheme.colorScheme.surfaceVariant
        score.total >= 85 -> MaterialTheme.colorScheme.primary
        score.total >= 70 -> MaterialTheme.colorScheme.tertiary
        score.total >= 50 -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.error
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            formatDate(s.start_time),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(96.dp),
        )
        // Soft bar against a flexible track, color tinted by score quality
        // so the eye picks out rough vs solid nights at a glance.
        Box(modifier = Modifier.weight(1f).height(10.dp).padding(end = 12.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(widthFraction)
                    .background(barColor, RoundedCornerShape(5.dp)),
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                score?.let { "${it.total}" } ?: "-",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = barColor,
            )
            Text(
                "${hours.toInt()}h ${(total % 3600) / 60}m",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatDate(ms: Long): String {
    val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
    val that = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(ms))
    return when (that) {
        today -> "Today"
        else -> SimpleDateFormat("EEE MMM d", Locale.getDefault()).format(Date(ms))
    }
}

private fun friendly(metric: String): String = when (metric) {
    "Resting HR" -> "resting heart rate"
    "HRV" -> "recovery"
    "SpO2" -> "blood oxygen"
    "Sleep duration" -> "sleep"
    else -> metric.lowercase()
}

private fun friendlyExercise(kind: String): String = when (kind) {
    "breathing" -> "Slow down"
    "squats" -> "Wake up"
    else -> kind
}
