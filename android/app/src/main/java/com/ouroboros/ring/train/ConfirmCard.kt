package com.ouroboros.ring.train

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * The card between a parse and the outbox. [attempts] are the voice parses
 * that read a set; the first one is the original (decision 6) and stays
 * the original after "Say again". [notes] are say-again attempts that read
 * no set; they are still stored as parse rows. [setId] and [localDate] are
 * fixed when a voice draft is first persisted (TrainDraft.kt), so a draft
 * restored after the card vanished logs the same set on the same day.
 */
data class ConfirmDraft(
    val values: SetValues,
    val attempts: List<ParseAttempt> = emptyList(),
    val notes: List<ParseAttempt> = emptyList(),
    val message: String? = null,
    val setId: String? = null,
    val localDate: String? = null,
    /** The utterance id of the routed set whose own card this is (round 3, finding 3); null for the tab's own draft. */
    val routeId: String? = null,
) {
    val original: SetValues? get() = (attempts.firstOrNull()?.result as? SetGrammar.Result.SetEntry)?.values
    val entry: String get() = if (attempts.isEmpty()) "tap" else "voice"
}

/** Load steps for the steppers: the exercise's ladder or fixed step, in the shown unit. */
object LoadSteps {
    fun step(ex: TrainExercise?, unit: String?): Double {
        val ls = ex?.loadStep
        if (unit == "lb") return 5.0
        return when (ls?.kind) {
            "fixed" -> ls.step ?: 2.5
            "none" -> 0.0
            else -> 2.5
        }
    }

    fun next(ex: TrainExercise?, unit: String?, value: Double?, up: Boolean): Double {
        val v = value ?: (ex?.target?.displayLoad ?: ex?.target?.loadKg ?: 0.0)
        val ls = ex?.loadStep
        if (ls?.kind == "ladder" && unit != "lb" && ls.values.isNotEmpty()) {
            val sorted = ls.values.sorted()
            return if (up) sorted.firstOrNull { it > v + 1e-9 } ?: sorted.last()
            else sorted.lastOrNull { it < v - 1e-9 } ?: sorted.first()
        }
        val s = step(ex, unit).takeIf { it > 0 } ?: 2.5
        return (if (up) v + s else v - s).coerceAtLeast(0.0)
    }

    fun show(v: Double?): String = when {
        v == null -> "-"
        v == Math.floor(v) -> v.toLong().toString()
        else -> v.toString()
    }
}

@Composable
fun ConfirmCard(
    draft: ConfirmDraft,
    exercises: List<TrainExercise>,
    listening: Boolean,
    onChange: (SetValues) -> Unit,
    onSayAgain: () -> Unit,
    onAccept: () -> Unit,
    onCancel: () -> Unit,
) {
    val v = draft.values
    val ex = exercises.firstOrNull { it.id == v.exerciseId }
    val isDistance = ex?.isDistance == true
    // The server's rules (SetRules mirrors records.py): Accept only for a set the server will store.
    val problems = if (ex == null) listOf("pick the exercise") else SetRules.problems(v, isDistance)
    val ready = problems.isEmpty()

    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Card(Modifier.fillMaxWidth().padding(16.dp)) {
            Column(
                Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Confirm set", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                draft.attempts.lastOrNull()?.let {
                    Text("\"${it.transcript}\"", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                draft.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }

                Label("Exercise")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    exercises.forEach { e ->
                        FilterChip(
                            selected = e.id == v.exerciseId,
                            onClick = {
                                if (e.id != v.exerciseId) onChange(v.copy(
                                    exerciseId = e.id,
                                    reps = if (e.isDistance) null else v.reps ?: v.distanceM?.toInt(),
                                    distanceM = if (e.isDistance) v.distanceM ?: v.reps?.toDouble() else null,
                                ))
                            },
                            label = { Text(e.name) },
                        )
                    }
                }

                Stepper("Set", v.setIndex?.takeIf { it >= 1 }?.toString() ?: "-",
                    onMinus = { onChange(v.copy(setIndex = ((v.setIndex ?: 1) - 1).coerceAtLeast(1))) },
                    onPlus = { onChange(v.copy(setIndex = (v.setIndex ?: 0) + 1)) })

                if (ex?.isBodyweight != true || (v.loadValue ?: 0.0) > 0.0 || v.unit !in SetRules.UNITS) {
                    Stepper(if (ex?.equipment == "dumbbell") "Load per hand" else "Load",
                        LoadSteps.show(v.loadValue) + " " + (v.unit ?: "kg"),
                        onMinus = { onChange(v.copy(loadValue = LoadSteps.next(ex, v.unit, v.loadValue, up = false))) },
                        onPlus = { onChange(v.copy(loadValue = LoadSteps.next(ex, v.unit, v.loadValue, up = true))) })
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("kg", "lb").forEach { u ->
                            FilterChip(selected = v.unit == u, onClick = { onChange(v.copy(unit = u)) },
                                label = { Text(u) })
                        }
                    }
                }

                if (isDistance) {
                    Stepper(if (ex?.perSide == true) "Meters per side" else "Meters", LoadSteps.show(v.distanceM),
                        onMinus = { onChange(v.copy(distanceM = ((v.distanceM ?: ex?.distanceM ?: 0.0) - 5).coerceAtLeast(0.0))) },
                        onPlus = { onChange(v.copy(distanceM = (v.distanceM ?: ex?.distanceM?.minus(5) ?: 0.0) + 5)) })
                } else {
                    Stepper(if (ex?.perSide == true) "Reps per side" else "Reps", v.reps?.toString() ?: "-",
                        onMinus = { onChange(v.copy(reps = ((v.reps ?: ex?.repMin ?: 1) - 1).coerceAtLeast(0))) },
                        onPlus = { onChange(v.copy(reps = (v.reps ?: ex?.repMin?.minus(1) ?: 0) + 1)) })
                }

                Label(if (v.rir == null) "Reps in reserve (needed)" else "Reps in reserve")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (0..5).forEach { r ->
                        FilterChip(selected = v.rir == r, onClick = { onChange(v.copy(rir = r)) },
                            label = { Text(if (r == 5) "5+" else r.toString()) })
                    }
                }

                if (!ready) {
                    Text("Needed before Accept: " + problems.joinToString("; "), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onSayAgain, enabled = !listening, modifier = Modifier.weight(1f)) {
                        Text(if (listening) "Listening..." else "Say again")
                    }
                    Button(onClick = onAccept, enabled = ready, modifier = Modifier.weight(1f)) { Text("Accept") }
                }
                TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Stepper(label: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        FilledTonalButton(onClick = onMinus) { Text("-") }
        Text(value, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
            modifier = Modifier.width(96.dp))
        FilledTonalButton(onClick = onPlus) { Text("+") }
    }
}
