package com.ouroboros.ring.train

import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ouroboros.ring.capture.CaptureController
import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Default session letter and past date when "Log a whole session" opens:
 *  - On a session day (A or B): today and today's letter.
 *  - On a rest day: the most recent past scheduled training day and the next
 *    due session letter (which was left unlogged when a gym day was missed).
 * The repeat_id is fixed when the sheet opens so a double tap or retry never
 * commits twice.
 */
fun defaultRepeatDraft(
    plan: TrainToday?,
    today: LocalDate,
    newId: () -> String = { TrainRepo.newId() },
): RepeatSheetDraft {
    if (plan != null && plan.isSession) {
        val d = runCatching { LocalDate.parse(plan.date) }.getOrElse { today }.let { if (it.isAfter(today)) today else it }
        return RepeatSheetDraft(repeatId = newId(), localDate = d.toString(), sessionLetter = plan.kind)
    }
    val letter = plan?.nextSession?.kind?.takeIf { it == "A" || it == "B" } ?: "A"
    val weekdays = plan?.weekdays.orEmpty()
        .mapNotNull { w -> runCatching { DayOfWeek.valueOf(w.trim().uppercase()) }.getOrNull() }
        .toSet()
    val date = if (weekdays.isNotEmpty() && weekdays.size < 7) {
        (1L..7L).map { today.minusDays(it) }.firstOrNull { it.dayOfWeek in weekdays } ?: today.minusDays(1)
    } else if (plan != null) {
        today.minusDays(1)
    } else {
        today
    }
    return RepeatSheetDraft(repeatId = newId(), localDate = date.toString(), sessionLetter = letter)
}

/** Past-only date chips (today and the last [daysBack] days; never future). */
fun pastDateChoices(today: LocalDate, daysBack: Int = 6): List<Pair<String, String>> {
    val fmt = DateTimeFormatter.ofPattern("EEE MMM d", Locale.US)
    return (0..daysBack).map { offset ->
        val d = today.minusDays(offset.toLong())
        val label = when (offset) {
            0 -> "Today"
            1 -> "Yesterday"
            else -> d.format(fmt)
        }
        d.toString() to label
    }
}

/**
 * Plain-words line for one exercise block in a whole-session repeat preview:
 * equal sets as one value ("2 sets, 30 kg x 8 reps"), sets that differ one by
 * one ("12 x 20 kg, 10 x 22.5 kg"), because each is copied as it was.
 */
fun formatPreviewExerciseLine(ex: RepeatPreviewExercise): String {
    val count = ex.sets.size
    val first = ex.sets.firstOrNull()
    val setWord = if (count == 1) "1 set" else "$count sets"
    if (first == null) return "${ex.exerciseName}: $setWord"
    if (ex.sets.any { !sameValues(it, first) }) {
        val each = ex.sets.joinToString(", ") { s ->
            val work = if (ex.measure == "distance_m") "${LoadSteps.show(s.distanceM)} m" else "${s.reps ?: "-"}"
            if (s.loadValue != null) "$work x ${LoadSteps.show(s.loadValue)} ${s.unit}"
            else if (ex.measure == "distance_m") work else "$work reps"
        }
        return "${ex.exerciseName}: $each" + if (ex.perSide) " per side" else ""
    }
    val loadPart = if (first.loadValue == null) "no weight set yet" else "${LoadSteps.show(first.loadValue)} ${first.unit}"
    val workPart = if (ex.measure == "distance_m") {
        "${LoadSteps.show(first.distanceM)} m"
    } else {
        "${first.reps ?: "-"} reps"
    }
    val side = if (ex.perSide) " per side" else ""
    return "${ex.exerciseName}: $setWord, $loadPart x $workPart$side"
}

/** The same load and the same work: what the preview line shows of a set. */
private fun sameValues(a: RepeatPreviewSet, b: RepeatPreviewSet): Boolean =
    a.loadValue == b.loadValue && (a.loadValue == null || a.unit == b.unit) && a.reps == b.reps && a.distanceM == b.distanceM

/** The exercises of the older session that are not in the program any more, by the names the phone knows ([names]). */
fun skippedExercisesLine(skipped: List<String>, names: Map<String, String>): String? {
    if (skipped.isEmpty()) return null
    val shown = skipped.map { id -> names[id] ?: id.replace('_', ' ').replaceFirstChar { it.uppercaseChar() } }
    return "Skipped from older plan: ${shown.joinToString(", ")}."
}

/** Why there is no preview, and whether the session may still be saved on the phone and sent later. */
data class RepeatPreviewProblem(val text: String, val canQueue: Boolean)

/**
 * What the sheet says when the preview did not come. A session the server
 * cannot answer about now is never lost: it can be saved on the phone, also
 * when only the server's date is behind the phone's [today].
 */
fun repeatPreviewProblem(res: PostResult, sessionLetter: String, localDate: String, today: LocalDate): RepeatPreviewProblem {
    val session = "Session $sessionLetter for $localDate"
    val ahead = runCatching { LocalDate.parse(localDate) }.getOrNull()?.isAfter(today) ?: true
    return when {
        res is PostResult.NetworkError -> RepeatPreviewProblem(
            "Offline right now. Save $session on this phone; it will sync when connected, and show a card if that day already has sets.", true)
        ServerAnswer.refusal(res)?.code == ServerAnswer.FUTURE_DATE && !ahead -> RepeatPreviewProblem(
            "${TrainRepo.CLOCK_BEHIND} Save $session on this phone; it is sent again later.", true)
        ServerAnswer.refusedForGood(res) -> RepeatPreviewProblem("${ServerAnswer.why(res)} Pick another day or session.", false)
        else -> RepeatPreviewProblem(
            "${ServerAnswer.why(res)} You can save $session on this phone; it goes out once the server takes it.", true)
    }
}

/**
 * The Train tab's whole-session actions, run in an app-level scope. Each one
 * is on disk before anything is sent: [TrainRepo.sync] sends it here and now,
 * and the sync worker ([onQueued]) sends it when this process is gone or the
 * phone is offline. Plain Kotlin apart from [get].
 */
class RepeatSender(
    private val repo: TrainRepo,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onQueued: () -> Unit = {},
    /** The voice card of a conflict he answered here: (utterance id, replaced, repeat id). */
    private val onConflictAnswered: suspend (String?, Boolean, String) -> Unit = { _, _, _ -> },
    /** After each send: the voice cards read what became of their logs. */
    private val onSent: suspend () -> Unit = {},
    /** A refused voice log he sent again: (utterance id, the id it was refused under, the id it is queued under). */
    private val onSentAgain: suspend (String?, String, String) -> Unit = { _, _, _ -> },
) {
    private val _changes = MutableStateFlow(0)
    /** Grows whenever the files changed, so the tab reads them again. */
    val changes: StateFlow<Int> = _changes

    /** "Log Session": the commit is queued, then sent. */
    fun log(req: RepeatRequest): Job = scope.launch {
        withContext(io) { repo.queueRepeat(req) }
        send()
    }

    /**
     * Undo of a whole-session log in any state (TrainRepo.requestRepeatUndo).
     * The log's own banner says how it ended, also when the server confirms it
     * only later (RepeatStatus.State.UNDONE).
     */
    fun undo(log: RepeatStatus): Job = scope.launch {
        val how = withContext(io) { repo.requestRepeatUndo(log.repeatId, "train tab undo") }
        if (how == RepeatUndo.UNDOING) send() else { onSent(); _changes.value += 1 }
    }

    /** Try what is queued again now (a log that was not going through). */
    fun retry(): Job = scope.launch { send() }

    /** "Send again" on a log or an undo the server refused: queued, then sent. */
    fun sendAgain(refused: RefusedRepeat): Job = scope.launch {
        val id = withContext(io) { repo.sendRefusedAgain(refused) }
        if (id == null) { _changes.value += 1; return@launch }
        if (refused.lineType == OutboxLine.REPEAT) onSentAgain(refused.utteranceId, refused.repeatId, id)
        send()
    }

    /** The line of a logged session, or of an undone one once it was read, goes. */
    fun close(log: RepeatStatus): Job = tidy {
        if (log.state == RepeatStatus.State.UNDONE) repo.undoneShown(log.repeatId) else repo.dismissCommittedRepeat(log.repeatId)
    }

    /** "Drop" on one the server refused. */
    fun close(refused: RefusedRepeat): Job = tidy { repo.closeRefusedRepeat(refused) }

    private fun tidy(block: () -> Unit): Job = scope.launch {
        withContext(io) { block() }
        _changes.value += 1
    }

    /** The button labelled Replace on a conflict card. */
    fun replace(conflict: PendingRepeatConflict): Job = scope.launch {
        val id = conflict.request.repeatId
        if (!withContext(io) { repo.overwriteRepeatConflict(id) }) { _changes.value += 1; return@launch }
        onConflictAnswered(conflict.request.utteranceId, true, id)
        send()
    }

    /** He keeps the session that day holds: the conflict card goes. */
    fun drop(conflict: PendingRepeatConflict): Job = scope.launch {
        val id = conflict.request.repeatId
        withContext(io) { repo.removeRepeatConflict(id) }
        onConflictAnswered(conflict.request.utteranceId, false, id)
        _changes.value += 1
    }

    private suspend fun send() {
        _changes.value += 1
        onQueued()
        withContext(io) { repo.sync() }
        onSent()
        _changes.value += 1
    }

    companion object {
        @Volatile private var instance: RepeatSender? = null

        fun get(context: Context): RepeatSender = instance ?: synchronized(this) {
            instance ?: run {
                val app = context.applicationContext
                val capture = CaptureController.get(app)
                RepeatSender(
                    repo = TrainSyncWorker.repo(app),
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                    onQueued = { TrainSyncWorker.enqueue(app) },
                    onConflictAnswered = { uid, replaced, id -> capture.onRepeatConflictResolved(uid, replaced, id) },
                    onSent = { capture.reconcile() },
                    onSentAgain = { uid, was, id -> capture.onRepeatSentAgain(uid, was, id) },
                )
            }.also { instance = it }
        }
    }
}

@Composable
fun RepeatSessionSheet(
    draft: RepeatSheetDraft,
    today: LocalDate,
    repo: TrainRepo,
    onDraftChange: (RepeatSheetDraft) -> Unit,
    onSubmit: (RepeatRequest) -> Unit,
    onClose: () -> Unit,
) {
    var preview by remember { mutableStateOf<RepeatPreview?>(null) }
    var loading by remember { mutableStateOf(true) }
    var problem by remember { mutableStateOf<RepeatPreviewProblem?>(null) }
    var names by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var submitted by remember { mutableStateOf(false) }

    LaunchedEffect(draft.localDate, draft.sessionLetter) {
        loading = true
        problem = null
        preview = null
        if (names.isEmpty()) names = withContext(Dispatchers.IO) { repo.exerciseNames() }
        val (p, res) = withContext(Dispatchers.IO) {
            repo.previewRepeat(draft.localDate, draft.sessionLetter)
        }
        loading = false
        if (p != null) preview = p
        else problem = repeatPreviewProblem(res, draft.sessionLetter, draft.localDate, today)
    }

    val activeConflict = preview?.conflict
    val alreadyDone = preview?.alreadyComplete == true && activeConflict == null
    val canQueue = problem?.canQueue == true
    val canSubmit = !submitted && !loading && !alreadyDone && (preview != null || canQueue)

    /**
     * His tap on the button as it reads now. The sheet sends nothing itself:
     * the request goes to the outbox first and leaves from the app's scope, so
     * closing the sheet or the app never loses it (review round 1, finding 5).
     * It replaces another session only when the button said so.
     */
    fun submit() {
        if (submitted) return
        submitted = true
        onSubmit(
            RepeatRequest(
                repeatId = draft.repeatId,
                localDate = draft.localDate,
                sessionLetter = draft.sessionLetter,
                entry = "tap",
                confirmOverwrite = activeConflict != null,
                utteranceId = null,
            ),
        )
    }

    fun selectSession(letter: String) {
        if (submitted || letter == draft.sessionLetter) return
        onDraftChange(draft.copy(sessionLetter = letter))
    }

    fun selectDate(dateStr: String) {
        if (submitted || dateStr == draft.localDate) return
        onDraftChange(draft.copy(localDate = dateStr))
    }

    Dialog(onDismissRequest = { if (!submitted) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Card(Modifier.fillMaxWidth().padding(16.dp)) {
            Column(
                Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Log a whole session",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onClose, enabled = !submitted) { Text("Close") }
                }
                Text(
                    "Same weights and reps as last time for the day you pick.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text("Session", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("A", "B").forEach { letter ->
                        FilterChip(
                            selected = draft.sessionLetter == letter,
                            onClick = { selectSession(letter) },
                            enabled = !submitted,
                            label = { Text("Session $letter") },
                        )
                    }
                }

                Text("Day", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val choices = remember(today) { pastDateChoices(today) }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    choices.forEach { (dateStr, label) ->
                        FilterChip(
                            selected = draft.localDate == dateStr,
                            onClick = { selectDate(dateStr) },
                            enabled = !submitted,
                            label = { Text(label) },
                        )
                    }
                }

                when {
                    loading -> Text("Checking past sets...", style = MaterialTheme.typography.bodyMedium)
                    preview != null -> {
                        val p = preview!!
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(p.plainSummaryLine(), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                p.setsToLog.forEach { ex ->
                                    Text(formatPreviewExerciseLine(ex), style = MaterialTheme.typography.bodySmall)
                                }
                                skippedExercisesLine(p.skippedExercises, names)?.let { line ->
                                    Text(
                                        line,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                p.nextSessionAfter?.let { next ->
                                    Text(
                                        "Next up after this: Session ${next.kind} on ${next.date}.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                        p.plainNeedsLoadLine()?.let { loadNotice ->
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                                Text(
                                    loadNotice,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }
                    }
                    canQueue -> {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Text(
                                problem?.text.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }

                activeConflict?.let { c ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                c.message,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Text(
                                "Replacing it will overwrite Session ${c.letter} on ${draft.localDate} with Session ${draft.sessionLetter}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }

                problem?.takeIf { !it.canQueue }?.let { p ->
                    Text(p.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }

                val buttonLabel = when {
                    submitted -> "Saving..."
                    alreadyDone -> "Already logged"
                    activeConflict != null -> "Replace with Session ${draft.sessionLetter}"
                    canQueue -> "Queue Session ${draft.sessionLetter}"
                    else -> "Log Session ${draft.sessionLetter}"
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onClose, enabled = !submitted, modifier = Modifier.weight(1f)) {
                        Text("Cancel")
                    }
                    Button(onClick = { submit() }, enabled = canSubmit, modifier = Modifier.weight(1f)) {
                        Text(buttonLabel)
                    }
                }
            }
        }
    }
}
