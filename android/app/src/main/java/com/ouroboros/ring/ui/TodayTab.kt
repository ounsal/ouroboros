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
import com.ouroboros.ring.readout.StatsCache
import com.ouroboros.ring.readout.buildPrompt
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
    val latestSleep by db.sleepSummaryDao().observeLatest().collectAsState(initial = null)
    val syncSnapshot by SyncStatus.state.collectAsState()
    val ttsState by SpeechOut.state.collectAsState()
    val isSpeaking by SpeechOut.speaking.collectAsState()

    var readout by remember { mutableStateOf("") }
    var generating by remember { mutableStateOf(false) }
    var modelPresent by remember { mutableStateOf(GemmaInference.isAnyAvailable(context)) }
    var modelLoaded by remember { mutableStateOf(GemmaInference.isLoaded()) }
    var stepsToday by remember { mutableStateOf(0) }

    // Eager-load the model in the background so first tap is instant.
    LaunchedEffect(modelPresent) {
        if (modelPresent && !modelLoaded) {
            runCatching { GemmaInference.get(context); modelLoaded = true }
        }
    }

    // Today's steps: sum sport rows whose start_time falls in the local day.
    LaunchedEffect(latestHr) {
        val midnight = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        stepsToday = db.sportDao().since(midnight).sumOf { it.steps }
    }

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

                // Sleep last night
                Column {
                    Text("Sleep last night", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(sleepLine(latestSleep), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                }

                // Heart rate now
                Column {
                    Text("Heart rate", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        latestHr?.let { "${it.heart_rate} bpm" } ?: "Waiting on the ring",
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

private fun sleepLine(s: com.ouroboros.ring.db.SleepSummaryEntity?): String {
    if (s == null) return "Not tracked yet"
    val total = s.deep_sleep_sec + s.light_sleep_sec + s.rem_sleep_sec
    if (total < 60 * 60) return "Not enough wear time to track sleep"
    val h = total / 3600
    val m = (total % 3600) / 60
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
        is com.ouroboros.ring.sync.Phase.Failed -> "Couldn't reach the ring -- I'll keep trying"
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
