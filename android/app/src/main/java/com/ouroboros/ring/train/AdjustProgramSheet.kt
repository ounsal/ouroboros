package com.ouroboros.ring.train

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.ouroboros.ring.journal.SpeechEvent
import com.ouroboros.ring.journal.SpeechIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun AdjustProgramSheet(
    controller: IntakeController,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by controller.state.collectAsState()

    var speaking by remember { mutableStateOf(false) }
    var speechJob by remember { mutableStateOf<Job?>(null) }
    var swapForBaseId by rememberSaveable { mutableStateOf<String?>(null) }
    var localVoiceNote by remember { mutableStateOf<String?>(null) }

    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micGranted = granted
        if (!granted) localVoiceNote = "Microphone permission is off. Type your change or use quick adjustments below."
    }

    fun speakTurn() {
        if (state.busy) return
        if (speaking) {
            speechJob?.cancel()
            speaking = false
            return
        }
        if (!micGranted) {
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!SpeechIn.isAvailable(context)) {
            localVoiceNote = "Speech recognition is not available on this phone. Type below instead."
            return
        }
        localVoiceNote = null
        speechJob?.cancel()
        speechJob = scope.launch {
            speaking = true
            var heard: String? = null
            var partial = ""
            var err: String? = null
            SpeechIn.listen(context, "en-US", shortUtterance = true).collect { ev ->
                when (ev) {
                    is SpeechEvent.Partial -> partial = ev.text
                    is SpeechEvent.Final -> heard = ev.text.ifBlank { partial }
                    is SpeechEvent.Error -> err = ev.message
                    else -> Unit
                }
            }
            speaking = false
            val text = heard?.trim()
            if (!text.isNullOrEmpty()) {
                controller.act { sendTurn(utterance = text, mode = "voice") }
            } else {
                localVoiceNote = err ?: "Nothing heard. Try again or type below."
            }
        }
    }

    Dialog(
        onDismissRequest = { if (!state.busy) onClose() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (state.intentHint == "setup") "Set up program" else "Adjust program",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.messages.isNotEmpty() && state.proposal == null) {
                        TextButton(onClick = { controller.clearMessages() }, enabled = !state.busy) {
                            Text("Start over")
                        }
                    }
                    TextButton(onClick = onClose, enabled = !state.busy) { Text("Close") }
                }

                Text(
                    "Describe changes in your own words (days, equipment, exercise swaps, injuries, or walks after meals), or tap quick adjustments.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                state.statusMessage?.let { msg ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Text(msg, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
                    }
                }

                state.errorMessage?.let { err ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Text(
                            err,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                state.profileError?.let { why ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Row(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "Your latest settings did not load. $why",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(onClick = { controller.act { refreshProfile() } }, enabled = state.inFlight == null) {
                                Text("Load again")
                            }
                        }
                    }
                }

                localVoiceNote?.let { note ->
                    Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                // Diff card (shown prominently at top whenever a preview is ready)
                state.proposal?.let { prop ->
                    DiffPreviewCard(
                        proposal = prop,
                        // Said once: not while it is being activated, nor under the error that says it already.
                        mayBeActive = state.mayBeActive && !state.busy &&
                            state.errorMessage?.contains(IntakeController.MAY_BE_ACTIVE) != true,
                        busy = state.busy,
                        activating = state.activating,
                        discarding = state.discarding,
                        onActivate = { controller.act { activateProposal() } },
                        onDiscard = { controller.act { discardProposal() } },
                    )
                }

                // Conversation history
                if (state.messages.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.messages.takeLast(8).forEach { msg ->
                            val isUser = msg.role == "user"
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isUser) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    msg.text,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }
                    }
                }

                // Clarifying question & chips
                if (state.suggestions.isNotEmpty()) {
                    state.question?.takeIf { it.isNotBlank() }?.let { q ->
                        Text(q, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.suggestions.forEach { s ->
                            AssistChip(
                                onClick = { controller.act { pickSuggestion(s) } },
                                enabled = !state.busy,
                                label = { Text(s.label) },
                            )
                        }
                    }
                }

                // Busy-model fallback notice, and Retry for any message that has no answer yet
                if (state.modelUnavailable || (state.retryUtterance != null && !state.busy)) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                        Row(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                if (state.modelUnavailable) "Assistant is busy right now. Use quick adjustments below, or try again."
                                else "Not answered yet: \"" + state.retryUtterance + "\"",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            if (state.retryUtterance != null) {
                                OutlinedButton(
                                    onClick = { controller.act { retryLastTurn() } },
                                    enabled = !state.busy,
                                ) {
                                    Text(if (state.sendingTurn) "Trying..." else "Try again")
                                }
                            }
                        }
                    }
                }

                // Conversational input field + Speak + Send. The field keeps its own text: the state flow
                // comes back a frame later, and a field bound to it drops letters on fast typing.
                var typed by remember(state.typedRev) { mutableStateOf(state.typedText) }
                OutlinedTextField(
                    value = typed,
                    onValueChange = {
                        typed = it
                        controller.setTypedText(it)
                    },
                    label = { Text("What would you like to change?") },
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { speakTurn() },
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (speaking) "Stop listening" else "Speak")
                    }
                    Button(
                        onClick = { controller.act { sendTurn() } },
                        enabled = !state.busy && typed.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (state.sendingTurn) "Working..." else "Send")
                    }
                }

                // Quick adjustments (no-model tap path)
                FilledTonalButton(
                    onClick = { controller.toggleQuickAdjustments() },
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.showQuickAdjustments) "Hide quick adjustments" else "Quick adjustments (no assistant needed)")
                }

                if (state.showQuickAdjustments) {
                    QuickAdjustmentsCard(
                        state = state,
                        swapForBaseId = swapForBaseId,
                        onPickSwapTarget = { swapForBaseId = it },
                        onUpdateEdits = { controller.updateTapEdits(it) },
                        onPreview = { controller.act { previewTapEdits() } },
                    )
                }
            }
        }
    }
}

@Composable
private fun DiffPreviewCard(
    proposal: IntakeProposal,
    mayBeActive: Boolean,
    busy: Boolean,
    activating: Boolean,
    discarding: Boolean,
    onActivate: () -> Unit,
    onDiscard: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Review changes", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (mayBeActive) {
                Text(IntakeController.MAY_BE_ACTIVE, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            Text(
                proposal.plainEffectiveLine(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            if (proposal.summary.isNotBlank()) {
                Text(proposal.summary, style = MaterialTheme.typography.bodyMedium)
            }
            proposal.diff.forEach { item ->
                Text(
                    "- " + IntakeController.plainDiffLine(item),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onDiscard,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (discarding) "Discarding..." else "Discard")
                }
                Button(
                    onClick = onActivate,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (activating) "Activating..." else "Activate")
                }
            }
        }
    }
}

@Composable
private fun QuickAdjustmentsCard(
    state: IntakeUiState,
    swapForBaseId: String?,
    onPickSwapTarget: (String?) -> Unit,
    onUpdateEdits: ((TapEditsState) -> TapEditsState) -> Unit,
    onPreview: () -> Unit,
) {
    val edits = state.tapEdits
    val profileView = state.profileView
    val busy = state.busy

    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Quick adjustments", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            // 1. Schedule
            Text("Training days", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = edits.scheduleMode == "weekdays",
                    onClick = { onUpdateEdits { it.copy(scheduleMode = "weekdays") } },
                    enabled = !busy,
                    label = { Text("Fixed weekdays") },
                )
                FilterChip(
                    selected = edits.scheduleMode == "every_n_days",
                    onClick = { onUpdateEdits { it.copy(scheduleMode = "every_n_days") } },
                    enabled = !busy,
                    label = { Text("Every N days") },
                )
            }
            if (edits.scheduleMode == "weekdays") {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    WEEKDAY_LABELS.forEach { (wire, shortLabel) ->
                        val selected = wire in edits.weekdays
                        FilterChip(
                            selected = selected,
                            onClick = {
                                onUpdateEdits { cur ->
                                    val next = if (selected) cur.weekdays - wire else cur.weekdays + wire
                                    if (next.isEmpty()) cur else cur.copy(weekdays = TapEditsState.ALL_WEEKDAYS.filter { it in next })
                                }
                            },
                            enabled = !busy,
                            label = { Text(shortLabel) },
                        )
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(2, 3, 4).forEach { n ->
                        FilterChip(
                            selected = edits.everyNDays == n,
                            onClick = { onUpdateEdits { it.copy(everyNDays = n) } },
                            enabled = !busy,
                            label = { Text("Every $n days") },
                        )
                    }
                }
            }

            // 2. Equipment
            val equipmentOptions = profileView?.equipmentOptions?.ifEmpty { DEFAULT_EQUIPMENT } ?: DEFAULT_EQUIPMENT
            Text("Available equipment", style = MaterialTheme.typography.labelLarge)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                equipmentOptions.forEach { eq ->
                    val selected = eq in edits.equipment
                    FilterChip(
                        selected = selected,
                        onClick = {
                            onUpdateEdits { cur ->
                                val next = if (selected) cur.equipment - eq else cur.equipment + eq
                                cur.copy(equipment = equipmentOptions.filter { it in next })
                            }
                        },
                        enabled = !busy,
                        label = { Text(eq.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }) },
                    )
                }
            }

            // 3. Walks after meals
            Text("Walks after meals", style = MaterialTheme.typography.labelLarge)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = edits.walksEnabled,
                    onClick = { onUpdateEdits { it.copy(walksEnabled = true) } },
                    enabled = !busy,
                    label = { Text("On") },
                )
                FilterChip(
                    selected = !edits.walksEnabled,
                    onClick = { onUpdateEdits { it.copy(walksEnabled = false) } },
                    enabled = !busy,
                    label = { Text("Off") },
                )
                if (edits.walksEnabled) {
                    FilledTonalButton(
                        onClick = { onUpdateEdits { it.copy(walksTarget = (it.walksTarget - 1).coerceAtLeast(1)) } },
                        enabled = !busy,
                    ) { Text("-") }
                    Text("${edits.walksTarget} x ${edits.walkMinMinutes} min", style = MaterialTheme.typography.bodyMedium)
                    FilledTonalButton(
                        onClick = { onUpdateEdits { it.copy(walksTarget = (it.walksTarget + 1).coerceAtMost(6)) } },
                        enabled = !busy,
                    ) { Text("+") }
                }
            }

            // 4. Physical therapy warm-up
            Text("Physical therapy warm-up", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = edits.ptWarmupEnabled,
                    onClick = { onUpdateEdits { it.copy(ptWarmupEnabled = true) } },
                    enabled = !busy,
                    label = { Text("On") },
                )
                FilterChip(
                    selected = !edits.ptWarmupEnabled,
                    onClick = { onUpdateEdits { it.copy(ptWarmupEnabled = false) } },
                    enabled = !busy,
                    label = { Text("Off") },
                )
            }

            // 5. Exercise swaps and skips
            val activeByLetter = profileView?.activeExercises.orEmpty()
            val catalog = profileView?.catalog.orEmpty()
            if (activeByLetter.isNotEmpty() && catalog.isNotEmpty()) {
                Text("Exercises (swap or skip)", style = MaterialTheme.typography.labelLarge)
                activeByLetter.entries.sortedBy { it.key }.forEach { (letter, list) ->
                    Text("Session $letter", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    list.forEach { ex ->
                        val currentSub = edits.substitutions.firstOrNull { it.fromId == ex.baseId }
                        val shownId = currentSub?.toId ?: ex.id
                        val shownName = catalog.firstOrNull { it.id == shownId }?.name ?: ex.name
                        val dropped = ex.baseId in edits.dropExercises || shownId in edits.dropExercises
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    shownName + (if (dropped) " (skipped)" else ""),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = { onPickSwapTarget(if (swapForBaseId == ex.baseId) null else ex.baseId) },
                                    enabled = !busy,
                                ) { Text("Swap") }
                                TextButton(
                                    onClick = {
                                        onUpdateEdits { cur ->
                                            val nextDrops = if (dropped) {
                                                cur.dropExercises - ex.baseId - shownId
                                            } else {
                                                (cur.dropExercises + ex.baseId).distinct()
                                            }
                                            cur.copy(dropExercises = nextDrops)
                                        }
                                    },
                                    enabled = !busy,
                                ) { Text(if (dropped) "Keep" else "Skip") }
                            }
                            if (swapForBaseId == ex.baseId) {
                                val baseTags = catalog.firstOrNull { it.id == ex.baseId }?.slotTags
                                    ?: catalog.firstOrNull { it.id == ex.id }?.slotTags.orEmpty()
                                val choices = catalog.filter { c ->
                                    baseTags.isEmpty() || c.slotTags.any { it in baseTags }
                                }.ifEmpty { catalog }
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    choices.forEach { choice ->
                                        FilterChip(
                                            selected = shownId == choice.id,
                                            onClick = {
                                                onUpdateEdits { cur ->
                                                    val without = cur.substitutions.filterNot { it.fromId == ex.baseId }
                                                    val nextSubs = if (choice.id == ex.baseId) {
                                                        without
                                                    } else {
                                                        without + ProfileSubstitution(
                                                            fromId = ex.baseId,
                                                            toId = choice.id,
                                                            reason = "app adjustment",
                                                        )
                                                    }
                                                    cur.copy(substitutions = nextSubs)
                                                }
                                                onPickSwapTarget(null)
                                            },
                                            enabled = !busy,
                                            label = { Text(choice.name) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Button(
                onClick = onPreview,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (state.previewingTap) "Building preview..." else "Preview changes")
            }
        }
    }
}

private val WEEKDAY_LABELS = listOf(
    "monday" to "Mon",
    "tuesday" to "Tue",
    "wednesday" to "Wed",
    "thursday" to "Thu",
    "friday" to "Fri",
    "saturday" to "Sat",
    "sunday" to "Sun",
)

private val DEFAULT_EQUIPMENT = listOf(
    "barbell", "trap_bar", "dumbbell", "kettlebell", "machine", "cable", "bodyweight",
)
