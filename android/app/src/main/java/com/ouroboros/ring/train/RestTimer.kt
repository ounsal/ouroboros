package com.ouroboros.ring.train

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.audio.SpeechOut
import kotlinx.coroutines.delay

/** A running rest: a wall-clock end time, so leaving the tab or a slow frame never stretches it. */
data class RestState(val endAtMs: Long, val totalS: Int, val exerciseName: String)

object RestCue {
    /** "Logged. Rest ninety seconds." / "... two and a half minutes." */
    fun startPhrase(restS: Int): String = "Logged. Rest ${duration(restS)}."

    fun duration(s: Int): String = when {
        s <= 90 -> SetGrammar.spokenNumber(s) + " seconds"
        s % 60 == 0 -> SetGrammar.spokenNumber(s / 60) + if (s == 60) " minute" else " minutes"
        s % 60 == 30 -> SetGrammar.spokenNumber(s / 60) + " and a half minutes"
        else -> SetGrammar.spokenNumber(s) + " seconds"
    }

    const val GO = "Go."

    fun start(restS: Int, exerciseName: String, nowMs: Long = System.currentTimeMillis()): RestState {
        SpeechOut.speak(startPhrase(restS))
        return RestState(nowMs + restS * 1000L, restS, exerciseName)
    }
}

/**
 * The rest countdown, ticking like wellbeing/ExerciseScreen (a short delay
 * loop against the wall clock). Says "Go." at zero, then calls [onDone].
 */
@Composable
fun RestTimer(state: RestState, onDone: () -> Unit, onSkip: () -> Unit, modifier: Modifier = Modifier) {
    var remainingMs by remember(state) { mutableLongStateOf(state.endAtMs - System.currentTimeMillis()) }
    val done by rememberUpdatedState(onDone)
    LaunchedEffect(state) {
        while (true) {
            remainingMs = state.endAtMs - System.currentTimeMillis()
            if (remainingMs <= 0) {
                SpeechOut.speak(RestCue.GO)
                done()
                break
            }
            delay(200L)
        }
    }
    val secs = ((remainingMs.coerceAtLeast(0) + 999) / 1000).toInt()
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Rest", style = MaterialTheme.typography.labelMedium)
                    Text(
                        "%d:%02d".format(secs / 60, secs % 60),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(state.exerciseName, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = onSkip) { Text("Skip rest") }
            }
            LinearProgressIndicator(
                progress = { (remainingMs.coerceAtLeast(0).toFloat() / (state.totalS * 1000f)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
