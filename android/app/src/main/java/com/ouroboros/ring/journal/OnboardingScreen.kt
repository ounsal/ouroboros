package com.ouroboros.ring.journal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ouroboros.ring.db.BaselineProfileEntity
import com.ouroboros.ring.db.JournalEntryEntity
import com.ouroboros.ring.db.RingDatabase

/**
 * Four-step voice-driven baseline intake. Each step is a standalone
 * [JournalCapture]; the transcript is stashed verbatim (always) and
 * the regex parser pulls structured fields where it can.
 *
 * Every step is skippable -- the user can fill in or correct anything
 * later via the standalone voice journal. We only keep the user from
 * landing on Home until they've at least seen the wizard, not until
 * they've answered every prompt.
 */
@Composable
fun OnboardingScreen(onComplete: () -> Unit) {
    val context = LocalContext.current
    val db = remember { RingDatabase.get(context) }

    // Per [[product-brief]] -- short and conversational. The conditions /
    // labs / lifestyle deep dive moves to opt-in conversations the agent
    // invites later, once a baseline pattern shows up.
    val steps = remember {
        listOf(
            OnboardingStep(
                key = "about_you",
                title = "About you",
                prompt = "Tell me a little about yourself -- your age, height, weight, anything important like a condition or a medication you take. Whatever you share stays on this device.",
            ),
            OnboardingStep(
                key = "why",
                title = "Why this ring",
                prompt = "Why did you start wearing this ring? Anything in particular you'd like me to keep an eye on?",
            ),
        )
    }

    var stepIdx by remember { mutableIntStateOf(0) }
    val transcripts = remember { mutableStateListOf<Pair<String, String>>() }  // (key, raw)
    var saving by remember { mutableStateOf(false) }

    if (saving) {
        // Final write happens in this LaunchedEffect, then we exit.
        LaunchedEffect(Unit) {
            val now = System.currentTimeMillis()
            val byKey = transcripts.toMap()

            // Two-step format: extract structured fields (age/sex/height/weight)
            // from the about_you transcript; free-form text is preserved in
            // baseline_profile.conditions for the agent to read. The agent will
            // invite deeper conversations (meds, lifestyle, labs) later.
            val about = byKey["about_you"]?.let { JournalParser.extract(it, now).baseline }
                ?: BaselineUpdates()

            db.baselineProfileDao().upsert(
                BaselineProfileEntity(
                    id = 1,
                    updated_at = now,
                    age = about.age,
                    sex = about.sex,
                    height_cm = about.heightCm,
                    weight_kg = about.weightKg,
                    conditions = byKey["about_you"],
                    medications = null,
                    sleep_schedule = null,
                    exercise_habits = null,
                    alcohol_caffeine = null,
                    goals = byKey["why"],
                    known_labs = null,
                ),
            )

            // Persist each step's raw transcript + extract any incidental labs
            // (most likely from the goals step where the user mentions bloodwork).
            transcripts.forEachIndexed { i, (key, raw) ->
                val ex = JournalParser.extract(raw, now + i)
                db.journalEntryDao().upsert(
                    JournalEntryEntity(
                        created_at = now + i,
                        kind = "onboarding",
                        raw_transcript = raw,
                        parsed = !ex.isEmpty,
                        parser_notes = "step=$key, ${ex.parserNotes}",
                    ),
                )
                if (ex.labs.isNotEmpty()) db.labResultDao().insertAll(ex.labs)
            }

            onComplete()
        }
        Box(modifier = Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator()
                Text("Saving baseline...", style = MaterialTheme.typography.bodyLarge)
            }
        }
        return
    }

    if (stepIdx >= steps.size) {
        // Trigger the save block.
        LaunchedEffect(Unit) { saving = true }
        return
    }

    val step = steps[stepIdx]
    val handleNext: (String?) -> Unit = { transcript ->
        if (!transcript.isNullOrBlank()) transcripts += step.key to transcript
        stepIdx += 1
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.padding(start = 20.dp, top = 16.dp)) {
            Text(
                "Welcome to Ouroboros",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        JournalCapture(
            title = step.title,
            prompt = step.prompt,
            stepLabel = "Step ${stepIdx + 1} of ${steps.size}",
            onAccept = { handleNext(it) },
            onSkip = { handleNext(null) },
            onCancel = null,
        )
    }
}

private data class OnboardingStep(
    val key: String,
    val title: String,
    val prompt: String,
)
