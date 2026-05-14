package com.ouroboros.ring.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.db.BaselineProfileEntity
import com.ouroboros.ring.db.JournalEntryEntity
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.journal.JournalCapture
import com.ouroboros.ring.journal.JournalParser
import com.ouroboros.ring.readout.GemmaInference
import kotlinx.coroutines.launch

/**
 * Drill-down for the Settings "About you" card. Shows the full
 * baseline_profile with each field editable. Two ways to update:
 *   1. Talk: opens [JournalCapture]; the transcript runs through the
 *      regex parser and (if Gemma 4 E4B is on disk) the LLM extractor.
 *   2. Type: tap any field, edit, save.
 *
 * Plus a "Try harder with the model" button that runs Gemma over the
 * user's previously-recorded onboarding transcripts to backfill fields
 * the regex missed (e.g. age/height/weight when spoken without units).
 */
@Composable
fun ProfileScreen(onExit: () -> Unit) {
    val context = LocalContext.current
    val db = remember { RingDatabase.get(context) }
    val scope = rememberCoroutineScope()

    var loading by remember { mutableStateOf(true) }
    var existing by remember { mutableStateOf<BaselineProfileEntity?>(null) }
    var voiceMode by remember { mutableStateOf(false) }
    var llmStatus by remember { mutableStateOf<String?>(null) }
    var llmRunning by remember { mutableStateOf(false) }

    var age by remember { mutableStateOf("") }
    var sex by remember { mutableStateOf("") }
    var heightCm by remember { mutableStateOf("") }
    var weightKg by remember { mutableStateOf("") }
    var conditions by remember { mutableStateOf("") }
    var lifestyle by remember { mutableStateOf("") }
    var goals by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        val p = db.baselineProfileDao().get()
        existing = p
        if (p != null) {
            age = p.age?.toString().orEmpty()
            sex = p.sex.orEmpty()
            heightCm = p.height_cm?.toString().orEmpty()
            weightKg = p.weight_kg?.let { "%.1f".format(it) }.orEmpty()
            conditions = p.conditions.orEmpty()
            lifestyle = p.sleep_schedule.orEmpty()
            goals = p.goals.orEmpty()
        }
        loading = false
    }

    if (loading) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    if (voiceMode) {
        JournalCapture(
            title = "Update via voice",
            prompt = "Tell me about yourself -- age, height, weight, anything important like a condition or a medication. Whatever you say will overwrite or fill in the fields below.",
            onAccept = { transcript ->
                scope.launch {
                    val now = System.currentTimeMillis()
                    val ex = if (GemmaInference.isExtractionCapable(context))
                        JournalParser.extractWithLlm(transcript, context, now)
                    else
                        JournalParser.extract(transcript, now)
                    ex.baseline.age?.let { age = it.toString() }
                    ex.baseline.sex?.let { sex = it }
                    ex.baseline.heightCm?.let { heightCm = it.toString() }
                    ex.baseline.weightKg?.let { weightKg = "%.1f".format(it) }
                    if (conditions.isBlank()) conditions = transcript
                    db.journalEntryDao().upsert(
                        JournalEntryEntity(
                            created_at = now,
                            kind = "profile_update",
                            raw_transcript = transcript,
                            parsed = !ex.isEmpty,
                            parser_notes = ex.parserNotes,
                        ),
                    )
                    voiceMode = false
                }
            },
            onCancel = { voiceMode = false },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(16.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "About you",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onExit) { Text("Done") }
        }
        Text(
            "Anything here is for the agent's eyes only -- it stays on this device.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Voice update -- the primary action for non-typers.
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { voiceMode = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Update via voice")
                }
                Text(
                    "Speak naturally -- the agent fills in what it hears. Numbers without units (e.g. \"54 male 6 200\") work too.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("The basics", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = age,
                        onValueChange = { age = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Age") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = sex,
                        onValueChange = { sex = it.lowercase() },
                        label = { Text("Sex") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = heightCm,
                        onValueChange = { heightCm = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Height (cm)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = weightKg,
                        onValueChange = { weightKg = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("Weight (kg)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("In your own words", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                OutlinedTextField(
                    value = conditions,
                    onValueChange = { conditions = it },
                    label = { Text("Conditions, medications, anything important") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
                OutlinedTextField(
                    value = lifestyle,
                    onValueChange = { lifestyle = it },
                    label = { Text("Lifestyle notes (sleep, exercise, drinks)") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
                OutlinedTextField(
                    value = goals,
                    onValueChange = { goals = it },
                    label = { Text("Why you're wearing this ring") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
            }
        }

        // Try harder with the LLM on past recordings.
        if (GemmaInference.isExtractionCapable(context)) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Re-read old recordings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                    Text(
                        "If your earlier recording said \"54 male 6 200\" without units, the simple parser misses age, height, and weight. The on-device model can fill them in -- it'll only update fields you've left blank.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                llmRunning = true
                                llmStatus = "Re-reading..."
                                runCatching {
                                    val recent = db.journalEntryDao().recent(limit = 10)
                                        .filter { it.kind == "onboarding" || it.kind == "free_journal" || it.kind == "profile_update" }
                                    var filled = 0
                                    for (entry in recent) {
                                        val ex = JournalParser.extractWithLlm(entry.raw_transcript, context)
                                        if (age.isBlank()) ex.baseline.age?.let { age = it.toString(); filled++ }
                                        if (sex.isBlank()) ex.baseline.sex?.let { sex = it; filled++ }
                                        if (heightCm.isBlank()) ex.baseline.heightCm?.let { heightCm = it.toString(); filled++ }
                                        if (weightKg.isBlank()) ex.baseline.weightKg?.let { weightKg = "%.1f".format(it); filled++ }
                                    }
                                    llmStatus = if (filled > 0)
                                        "Filled in $filled field${if (filled == 1) "" else "s"}. Review and Save."
                                    else
                                        "Couldn't extract anything new from old recordings."
                                }.onFailure {
                                    llmStatus = "Model failed: ${it.message?.take(80)}"
                                }
                                llmRunning = false
                            }
                        },
                        enabled = !llmRunning,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (llmRunning) "Reading..." else "Try harder with the model") }
                    llmStatus?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        Button(
            onClick = {
                scope.launch {
                    val now = System.currentTimeMillis()
                    db.baselineProfileDao().upsert(
                        BaselineProfileEntity(
                            id = 1,
                            updated_at = now,
                            age = age.toIntOrNull(),
                            sex = sex.ifBlank { null },
                            height_cm = heightCm.toIntOrNull(),
                            weight_kg = weightKg.toFloatOrNull(),
                            conditions = conditions.ifBlank { null },
                            medications = existing?.medications,
                            sleep_schedule = lifestyle.ifBlank { null },
                            exercise_habits = existing?.exercise_habits,
                            alcohol_caffeine = existing?.alcohol_caffeine,
                            goals = goals.ifBlank { null },
                            known_labs = existing?.known_labs,
                        ),
                    )
                    onExit()
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Save") }

        Spacer(Modifier.height(16.dp))
    }
}
