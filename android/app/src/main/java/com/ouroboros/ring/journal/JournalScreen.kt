package com.ouroboros.ring.journal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.db.BaselineProfileEntity
import com.ouroboros.ring.db.JournalEntryEntity
import com.ouroboros.ring.db.RingDatabase
import kotlinx.coroutines.launch

/**
 * Standalone voice-journal entry. Reuses [JournalCapture] for the
 * speech-to-text flow, then runs the regex extractor and writes:
 *   - the raw transcript to journal_entry (always),
 *   - food / lab / wellbeing rows to their typed tables (when found),
 *   - merged demographic deltas into baseline_profile (preserving
 *     anything the onboarding wizard already set).
 *
 * After save, shows a "what I caught" summary so the user can verify the
 * parser didn't misread their words. Re-record / cancel routes back to
 * the capture without persisting.
 */
@Composable
fun JournalScreen(onExit: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val db = remember { RingDatabase.get(context) }
    val scope = rememberCoroutineScope()
    var summary by remember { mutableStateOf<Extracted?>(null) }

    if (summary != null) {
        ResultSummary(summary!!, onDismiss = onExit)
        return
    }

    JournalCapture(
        title = "Voice journal",
        prompt = "Talk through whatever's on your mind -- how you feel, what you ate, recent labs you remember. Audio stays on this device.",
        onAccept = { transcript ->
            scope.launch {
                val now = System.currentTimeMillis()
                val ex = JournalParser.extract(transcript, now)

                db.journalEntryDao().upsert(
                    JournalEntryEntity(
                        created_at = now,
                        kind = "free_journal",
                        raw_transcript = transcript,
                        parsed = !ex.isEmpty,
                        parser_notes = ex.parserNotes,
                    ),
                )
                if (ex.foods.isNotEmpty()) db.foodLogDao().insertAll(ex.foods)
                if (ex.labs.isNotEmpty()) db.labResultDao().insertAll(ex.labs)
                ex.wellbeing?.let { db.wellbeingLogDao().upsert(it) }
                if (!ex.baseline.isEmpty) {
                    val existing = db.baselineProfileDao().get()
                    db.baselineProfileDao().upsert(
                        BaselineProfileEntity(
                            id = 1,
                            updated_at = now,
                            age = ex.baseline.age ?: existing?.age,
                            sex = ex.baseline.sex ?: existing?.sex,
                            height_cm = ex.baseline.heightCm ?: existing?.height_cm,
                            weight_kg = ex.baseline.weightKg ?: existing?.weight_kg,
                            conditions = existing?.conditions,
                            medications = existing?.medications,
                            sleep_schedule = existing?.sleep_schedule,
                            exercise_habits = existing?.exercise_habits,
                            alcohol_caffeine = existing?.alcohol_caffeine,
                            goals = existing?.goals,
                            known_labs = existing?.known_labs,
                        ),
                    )
                }
                summary = ex
            }
        },
        onCancel = onExit,
    )
}

@Composable
private fun ResultSummary(ex: Extracted, onDismiss: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Saved", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(ex.parserNotes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (ex.labs.isNotEmpty()) {
            SummaryCard(title = "Labs") {
                ex.labs.forEach {
                    Text("${it.test_name}: ${formatValue(it.value)} ${it.unit}", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        if (ex.foods.isNotEmpty()) {
            SummaryCard(title = "Food") {
                ex.foods.forEach {
                    Text("${it.meal_type ?: "ate"}: ${it.items}", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        ex.wellbeing?.let {
            SummaryCard(title = "Mood") {
                Text(it.mood ?: "(unspecified)", style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (!ex.baseline.isEmpty) {
            SummaryCard(title = "Baseline updated") {
                ex.baseline.age?.let { Text("age: $it", style = MaterialTheme.typography.bodyMedium) }
                ex.baseline.sex?.let { Text("sex: $it", style = MaterialTheme.typography.bodyMedium) }
                ex.baseline.heightCm?.let { Text("height: ${it} cm", style = MaterialTheme.typography.bodyMedium) }
                ex.baseline.weightKg?.let { Text("weight: ${"%.1f".format(it)} kg", style = MaterialTheme.typography.bodyMedium) }
            }
        }
        if (ex.isEmpty) {
            SummaryCard(title = "Saved as raw note") {
                Text(
                    "Nothing structured this time -- the transcript is in your journal for the agent to read later.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Done") }
    }
}

@Composable
private fun SummaryCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                title.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            content()
        }
    }
}

private fun formatValue(v: Float): String =
    if (v == v.toInt().toFloat()) v.toInt().toString() else "%.2f".format(v)
