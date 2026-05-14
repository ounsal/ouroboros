package com.ouroboros.ring.wellbeing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.audio.SpeechOut
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.db.WellbeingSessionEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Full-screen guided practice. Drives the [script] via a ~30Hz tick loop,
 * fires TTS cues at phase boundaries, and persists a
 * [WellbeingSessionEntity] when the session ends -- whether by completion
 * or by user-stop.
 *
 * Pre/post HR + HRV are snapshots from the latest combined_health row at
 * session start and end. If no fresh sync happened around the session
 * window, pre and post will be equal and that's honest -- it just means
 * the ring wasn't actively streaming.
 */
@Composable
fun ExerciseScreen(
    script: ExerciseScript,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val db = remember { RingDatabase.get(context) }

    var elapsedMs by remember { mutableLongStateOf(0L) }
    var startedAtWall by remember { mutableLongStateOf(0L) }
    var preHr by remember { mutableStateOf<Int?>(null) }
    var preHrv by remember { mutableStateOf<Int?>(null) }
    var ended by remember { mutableStateOf(false) }
    var endedCompleted by remember { mutableStateOf(false) }
    var persisted by remember { mutableStateOf(false) }

    val totalMs = script.totalDurationSec * 1000L
    val tick = tickAt(elapsedMs, script)

    // Pre snapshot + tick loop. Single LaunchedEffect so the loop's lifecycle
    // is bound to this screen being composed.
    LaunchedEffect(Unit) {
        startedAtWall = System.currentTimeMillis()
        val latestCh = db.combinedHealthDao().observeLatest().first()
        preHr = latestCh?.heart_rate ?: db.heartRateDao().observeLatest().first()?.heart_rate
        preHrv = latestCh?.hrv

        SpeechOut.speak(script.kind.openingCue)
        val start = System.currentTimeMillis()
        while (!ended && elapsedMs < totalMs) {
            delay(33L)
            elapsedMs = (System.currentTimeMillis() - start)
        }
        if (!ended) {
            endedCompleted = true
            ended = true
        }
    }

    // Phase-boundary cue. Re-launches when phaseIndex OR cycleIndex changes,
    // which is exactly when we want a fresh "Inhale" / "Up 5" announcement.
    LaunchedEffect(tick.phaseIndex, tick.cycleIndex) {
        val cue = script.phases[tick.phaseIndex].cue
        if (cue.isNotBlank()) {
            val say = if (script.kind == ExerciseKind.SQUATS && cue == "Up") {
                "Up ${tick.cycleIndex + 1}"
            } else cue
            SpeechOut.speak(say)
        }
    }

    // Persist on end (completed or stopped). Then exit.
    LaunchedEffect(ended) {
        if (!ended || persisted) return@LaunchedEffect
        persisted = true
        if (endedCompleted) SpeechOut.speak("Done. Nice work.") else SpeechOut.stop()
        val latestCh = db.combinedHealthDao().observeLatest().first()
        val postHr = latestCh?.heart_rate ?: db.heartRateDao().observeLatest().first()?.heart_rate
        val postHrv = latestCh?.hrv
        db.wellbeingSessionDao().upsert(
            WellbeingSessionEntity(
                start_time = startedAtWall,
                kind = script.kind.storageKey,
                duration_sec = (elapsedMs / 1000L).toInt(),
                pre_hr = preHr,
                post_hr = postHr,
                pre_hrv = preHrv,
                post_hrv = postHrv,
                completed = endedCompleted,
            ),
        )
        // Brief breath so the "Done" cue has time to start before nav unwinds.
        if (endedCompleted) delay(900)
        onExit()
    }

    Box(modifier = Modifier.fillMaxSize().padding(20.dp)) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    script.kind.displayName,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    if (script.kind == ExerciseKind.SQUATS)
                        "Rep ${tick.cycleIndex + 1}"
                    else
                        "Cycle ${tick.cycleIndex + 1}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Orb(scale = tick.orbScale, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(20.dp))
                Text(
                    tick.phaseLabel,
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Light,
                )
            }

            Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                LinearProgressIndicator(
                    progress = { (tick.elapsedMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                val remaining = ((totalMs - tick.elapsedMs) / 1000).coerceAtLeast(0)
                Text(
                    "${remaining / 60}:${"%02d".format(remaining % 60)} remaining",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
                if (!ended) {
                    Button(
                        onClick = { ended = true; endedCompleted = false },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Stop") }
                } else {
                    TextButton(onClick = onExit, modifier = Modifier.fillMaxWidth()) {
                        Text("Closing...")
                    }
                }
            }
        }
    }
}
