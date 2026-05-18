package com.ouroboros.ring.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.R
import com.ouroboros.ring.audio.SpeechOut
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.readout.GemmaInference
import com.ouroboros.ring.readout.SleepSnapshot
import com.ouroboros.ring.readout.StatsCache
import com.ouroboros.ring.readout.buildPrompt
import com.ouroboros.ring.readout.sleepScore
import com.ouroboros.ring.readout.templateReadout
import com.ouroboros.ring.sync.SyncStatus
import com.ouroboros.ring.wellbeing.ExerciseScript
import com.ouroboros.ring.wellbeing.ExerciseScripts
import kotlinx.coroutines.launch

/**
 * The Today tab is the front door. Per [[product-brief]] we cap it at the
 * three things the user actually needs to start their day:
 *   1. Today's narrative -- the LLM's plain-language summary
 *   2. Right now -- sleep last night + current heart rate + steps today
 *   3. Talk to your ring -- single voice-journal entry point
 *
 * Plus an optional "Take a moment" card for a quick reset (breathing or
 * a body wakeup). Anything diagnostic (model status, sync details, raw
 * counts, HRV/SpO2) lives on the Settings or Patterns tab, not here.
 */
@Composable
fun TodayTab(
    onStartJournal: () -> Unit,
    onStartExercise: (ExerciseScript) -> Unit,
) {
    val context = LocalContext.current
    val db = remember { RingDatabase.get(context) }
    val scope = rememberCoroutineScope()

    val latestHr by db.heartRateDao().observeLatest().collectAsState(initial = null)
    val latestCombined by db.combinedHealthDao().observeLatest().collectAsState(initial = null)
    val latestSleep by db.sleepSummaryDao().observeLatest().collectAsState(initial = null)
    // R11 lands HR via combined_health (key=9), not the dedicated key=6
    // heart-rate stream that's still empty on the current build. Coalesce
    // so the live HR card shows the freshest of either source.
    val liveHrBpm: Int? = when {
        latestHr != null && latestCombined?.heart_rate != null ->
            if ((latestHr?.timestamp ?: 0L) >= (latestCombined?.timestamp ?: 0L))
                latestHr?.heart_rate else latestCombined?.heart_rate
        latestHr != null -> latestHr?.heart_rate
        else -> latestCombined?.heart_rate
    }
    val syncSnapshot by SyncStatus.state.collectAsState()
    val ttsState by SpeechOut.state.collectAsState()
    val isSpeaking by SpeechOut.speaking.collectAsState()

    var readout by remember { mutableStateOf("") }
    var generating by remember { mutableStateOf(false) }
    var modelPresent by remember { mutableStateOf(GemmaInference.isAnyAvailable(context)) }
    var modelLoaded by remember { mutableStateOf(GemmaInference.isLoaded()) }

    // Eager-load the model in the background so first tap is instant.
    LaunchedEffect(modelPresent) {
        if (modelPresent && !modelLoaded) {
            runCatching { GemmaInference.get(context); modelLoaded = true }
        }
    }

    // Today's steps -- observed sum. Midnight is re-derived on every sync so
    // crossing the local day boundary while the app is open updates the
    // window. Keying off SyncStatus rather than a heart_rate Flow (which is
    // empty by design now -- HR comes via combined_health).
    var midnightMs by remember { mutableStateOf(localMidnight()) }
    LaunchedEffect(syncSnapshot.lastAttemptMs) {
        midnightMs = localMidnight()
    }
    val stepsToday by db.sportDao().observeStepsSince(midnightMs).collectAsState(initial = 0)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(12.dp))

        // Header: brand mark + a soft sync line so the user knows the
        // ring is being watched. No raw timestamps or row counts.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(R.drawable.ic_ouroboros),
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primary),
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Ouroboros", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    softSyncLine(syncSnapshot),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Card 1 -- Today's narrative
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
            ),
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Today's update",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    if (generating) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                }
                // Two ways to update: silently (read it on screen) or speak it
                // (the "tell me" affordance the user asked for). Same generation
                // path; tellMe flips the auto-speak flag at the end.
                val runUpdate: (Boolean) -> Unit = { tellMe ->
                    scope.launch {
                        readout = ""
                        generating = true
                        runCatching {
                            val stats = StatsCache.get(db)
                            modelPresent = GemmaInference.isAnyAvailable(context)
                            if (modelPresent) {
                                val llm = GemmaInference.get(context)
                                modelLoaded = true
                                llm.generateStream(buildPrompt(stats)).collect { partial ->
                                    readout = partial
                                }
                            } else {
                                readout = templateReadout(stats)
                            }
                        }.onFailure {
                            runCatching { readout = templateReadout(StatsCache.get(db)) }
                        }
                        generating = false
                        if (tellMe && readout.isNotBlank()) SpeechOut.speak(readout)
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(
                        enabled = !generating,
                        onClick = { runUpdate(true) },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text(
                            when {
                                generating -> "Thinking..."
                                !modelLoaded && modelPresent -> "Setting up..."
                                else -> "Tell me"
                            },
                        )
                    }
                    FilledTonalButton(
                        enabled = !generating,
                        onClick = { runUpdate(false) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (readout.isNotEmpty()) "Update again" else "Show me")
                    }
                }
            }
        }

        AnimatedVisibility(visible = readout.isNotEmpty(), enter = fadeIn(), exit = fadeOut()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(readout, style = MaterialTheme.typography.bodyLarge)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val ttsReady = ttsState is SpeechOut.State.Ready
                        FilledTonalButton(
                            enabled = ttsReady && !generating,
                            onClick = { SpeechOut.speak(readout) },
                        ) { Text(if (isSpeaking) "Speaking..." else "Read aloud") }
                        if (isSpeaking) {
                            Spacer(Modifier.width(8.dp))
                            TextButton(onClick = { SpeechOut.stop() }) { Text("Stop") }
                        }
                    }
                }
            }
        }

        // Card 2 -- Right now: sleep last night, heart rate, steps. Plain words.
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                SoftHeader("Right now")

                // Sleep last night -- score + total + breakdown.
                SleepBlock(latestSleep)

                // Heart rate now
                Column {
                    Text("Heart rate", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        liveHrBpm?.let { "$it bpm" } ?: "Waiting on the ring",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                // Steps today
                Column {
                    Text("Steps today", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        if (stepsToday > 0) "$stepsToday" else "Just getting started",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // Card 3 -- Talk to your ring
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SoftHeader("Talk to your ring")
                Text(
                    "Tell me how you feel, what you ate, anything that might explain what your body is doing.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FilledTonalButton(onClick = onStartJournal, modifier = Modifier.fillMaxWidth()) {
                    Text("Start talking")
                }
            }
        }

        // Card 4 -- Take a moment (low-key, lives below the fold)
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SoftHeader("Take a moment")
                Text(
                    "A short reset. The ring will note your heart rate before and after.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(
                        modifier = Modifier.weight(1f),
                        onClick = { onStartExercise(ExerciseScripts.BREATHING_3MIN) },
                    ) { Text("Slow down") }
                    FilledTonalButton(
                        modifier = Modifier.weight(1f),
                        onClick = { onStartExercise(ExerciseScripts.SQUATS_2MIN) },
                    ) { Text("Wake up") }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SoftHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun SleepBlock(s: com.ouroboros.ring.db.SleepSummaryEntity?) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            "Sleep last night",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (s == null) {
            Text("Not tracked yet", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            return@Column
        }
        val totalSec = s.deep_sleep_sec + s.light_sleep_sec + s.rem_sleep_sec
        if (totalSec < 60 * 60) {
            Text(
                "Not enough wear time to track sleep",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            return@Column
        }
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
        val total = formatHm(totalSec)
        if (score == null) {
            Text(total, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            return@Column
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                "${score.total}",
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.SemiBold,
                color = scoreColor(score.total),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                "${score.label.lowercase()} - $total",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val deepM = s.deep_sleep_sec / 60
        val remM = s.rem_sleep_sec / 60
        val wakeNote = if (s.wake_count > 0) " - woke ${s.wake_count}x" else ""
        Text(
            "Deep ${deepM}m - REM ${remM}m$wakeNote",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun scoreColor(score: Int) = when {
    score >= 85 -> MaterialTheme.colorScheme.primary
    score >= 70 -> MaterialTheme.colorScheme.tertiary
    score >= 50 -> MaterialTheme.colorScheme.secondary
    else -> MaterialTheme.colorScheme.error
}

private fun localMidnight(): Long = java.util.Calendar.getInstance().apply {
    set(java.util.Calendar.HOUR_OF_DAY, 0)
    set(java.util.Calendar.MINUTE, 0)
    set(java.util.Calendar.SECOND, 0)
    set(java.util.Calendar.MILLISECOND, 0)
}.timeInMillis

private fun formatHm(sec: Int): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    return when {
        m == 0 -> "${h}h"
        h == 0 -> "${m}m"
        else -> "${h}h ${m}m"
    }
}

private fun softSyncLine(s: com.ouroboros.ring.sync.SyncSnapshot): String {
    val ago = s.lastSuccessMs?.let { agoString(System.currentTimeMillis() - it) }
    return when (s.phase) {
        com.ouroboros.ring.sync.Phase.Idle -> if (ago != null) "Last check $ago" else "Watching your ring quietly"
        com.ouroboros.ring.sync.Phase.Syncing -> "Catching up..."
        is com.ouroboros.ring.sync.Phase.Ok -> ago?.let { "Last check $it" } ?: "Just synced"
        // Persistent failure stays visible. Brief flickers read gentle;
        // a long unreachable stretch surfaces clearly so the user can act.
        is com.ouroboros.ring.sync.Phase.Failed -> when {
            s.consecutiveFailures <= 2 -> "Couldn't reach the ring -- I'll keep trying"
            ago != null -> "Ring unreachable -- last check $ago"
            else -> "Ring unreachable -- check Bluetooth and that it's worn"
        }
    }
}

private fun agoString(millis: Long): String {
    val s = millis / 1000
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60}m ago"
        s < 86400 -> "${s / 3600}h ago"
        else -> "${s / 86400}d ago"
    }
}
