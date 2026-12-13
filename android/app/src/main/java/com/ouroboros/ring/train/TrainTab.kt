package com.ouroboros.ring.train

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.core.content.ContextCompat
import com.ouroboros.ring.audio.SpeechOut
import com.ouroboros.ring.journal.SpeechEvent
import com.ouroboros.ring.journal.SpeechIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * The Train tab (plan T12): today's session or rest day, the caution line,
 * the warm-up, each exercise with its targets, steps, walks and the
 * stretch item, and one mic button. An exercise card opens inside the tab
 * with its own back handler, so AppRoot keeps no overlay state for it.
 */
@Composable
fun TrainTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { TrainSyncWorker.repo(context) }
    val parser = remember { SetParser(GemmaSetLlm.orNull(context)) }
    val intake = remember { VoiceIntake(repo, parser) }

    var view by remember { mutableStateOf<TodayView?>(null) }
    var pending by remember { mutableStateOf<List<OutboxLine>>(emptyList()) }
    /** Sets this phone logged today: acknowledged (logged file) and still in the outbox. */
    var localSets by remember { mutableStateOf<List<TrainSetRow>>(emptyList()) }
    var rejectedCount by remember { mutableIntStateOf(0) }
    var reload by remember { mutableIntStateOf(0) }

    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf<ConfirmDraft?>(null) }
    var listening by remember { mutableStateOf(false) }
    var listenJob by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var offerTap by remember { mutableStateOf(false) }
    var rest by remember { mutableStateOf<RestState?>(null) }
    var stretchEnded by remember { mutableStateOf(false) }
    var stretchFailed by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        withContext(Dispatchers.IO) {
            val v = repo.cachedView(LocalDate.now())
            val p = repo.pending()
            val l = repo.localSets(LocalDate.now().toString())
            val r = repo.rejectedCount()
            withContext(Dispatchers.Main) { view = v; pending = p; localSets = l; rejectedCount = r }
        }
    }
    LaunchedEffect(Unit) {
        SpeechOut.init(context)
        TrainSyncWorker.enqueue(context)
    }
    LaunchedEffect(Unit) {
        TrainSyncWorker.state(context).collect { reload++ }
    }
    // A confirm card that vanished (rotation, tab switch, process death) comes back as it was.
    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { repo.openDraft() }
        if (saved != null && saved.hasCard && draft == null) draft = saved.toDraft()
    }

    var micGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    var afterGrant by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micGranted = granted
        if (granted) afterGrant?.invoke() else message = "The microphone is off for this app. Log by tap, or allow it in system settings."
        afterGrant = null
    }
    fun withMic(action: () -> Unit) {
        if (micGranted) action() else { afterGrant = action; permLauncher.launch(Manifest.permission.RECORD_AUDIO) }
    }

    val today = view?.today
    val exercises = today?.exercises.orEmpty()
    val localDate = LocalDate.now().toString()
    val pendingEvents = pending.mapNotNull { it.event }.filter { it.localDate == localDate }
    val rejectedVideos = pending.mapNotNull { it.event }.filter { it.kind == "video_rejected" }.mapNotNull { it.exerciseId }.toSet()

    fun loggedFor(id: String): List<LoggedSet> {
        val server = exercises.firstOrNull { it.id == id }?.logged.orEmpty()
        return TrainRepo.mergeLogged(server, localSets.filter { it.localDate == localDate && it.exerciseId == id })
    }

    fun grammarContext(open: String?) = SetParser.context(exercises, open) { id ->
        loggedFor(id).map { SetValues(id, it.setIndex, it.loadValue, it.unit, it.reps, it.distanceM, it.rir) }
    }

    fun event(kind: String, item: String?, source: String, text: String? = null, exerciseId: String? = null) =
        TrainEventRow(eventId = TrainRepo.newId(), localDate = LocalDate.now().toString(), kind = kind, item = item,
            exerciseId = exerciseId, text = text, source = source, at = repo.now())

    fun store(lines: List<OutboxLine>) {
        scope.launch {
            withContext(Dispatchers.IO) { repo.append(lines) }
            TrainSyncWorker.enqueue(context)
            reload++
        }
    }

    /**
     * The suggested next set, prefilled everywhere (Done, tap entry, voice "done"): today's last set
     * when one is logged (he already chose the load), else the program's target (load from the
     * progression rule, top of the rep range, the week's lowest RIR), else last time's set.
     */
    fun tapValues(open: String?): SetValues = suggestedSet(exercises.firstOrNull { it.id == open },
        open?.let { loggedFor(it) }.orEmpty())

    /** Show what a held transcript became (VoiceIntake). */
    fun show(o: VoiceIntake.Outcome) {
        when (o) {
            is VoiceIntake.Outcome.Card -> {
                offerTap = false
                draft = o.record.toDraft().copy(message = o.message)
            }
            is VoiceIntake.Outcome.Logged -> {
                message = "Logged: " + o.item.item + " " + o.item.kind + (o.item.text?.let { " ($it)" } ?: "")
                offerTap = false
                TrainSyncWorker.enqueue(context)
                reload++
            }
            is VoiceIntake.Outcome.Note -> {
                message = "Kept as a note: \"${o.text}\""
                offerTap = true
                TrainSyncWorker.enqueue(context)
                reload++
            }
        }
    }

    /** Parse a held transcript; [ctxOpen] is the exercise the grammar defaults to. */
    fun processHeld(h: HeldTranscript, ctxOpen: String?) {
        scope.launch { intake.process(h, grammarContext(ctxOpen), openId)?.let { show(it) } }
    }

    // Transcripts held on disk but not parsed (the tab went away mid-parse) are parsed once the plan is loaded.
    LaunchedEffect(view != null) {
        if (view == null || resumed) return@LaunchedEffect
        resumed = true
        intake.resume(grammarContext(openId), openId).forEach { show(it) }
    }

    /** Accept or Cancel: the rows go to the outbox and the persisted draft is removed, in one step. */
    fun resolve(lines: List<OutboxLine>) {
        draft = null
        scope.launch {
            withContext(Dispatchers.IO) { if (lines.isEmpty()) repo.clearDraft() else repo.resolveDraft(lines) }
            if (lines.isNotEmpty()) TrainSyncWorker.enqueue(context)
            reload++
        }
    }

    fun openTapEntry(note: String? = null) {
        offerTap = false
        draft = ConfirmDraft(tapValues(openId), message = note)
    }

    /**
     * One recognition. A transcript is written to the draft file the moment
     * recognition returns, before any parsing and even if the tab is leaving
     * (NonCancellable); [onHeld] then parses it.
     */
    fun listenOnce(onHeld: (HeldTranscript) -> Unit, onFail: (String) -> Unit, onCommand: ((String) -> String?)? = null) {
        if (!SpeechIn.isAvailable(context)) { onFail("No speech recognizer on this phone"); return }
        listenJob?.cancel()
        listenJob = scope.launch {
            listening = true
            var text: String? = null
            var partial = ""
            var err: String? = null
            SpeechIn.listen(context, "en-US", shortUtterance = true).collect { ev ->
                when (ev) {
                    is SpeechEvent.Partial -> partial = ev.text
                    is SpeechEvent.Final -> text = ev.text.ifBlank { partial }
                    is SpeechEvent.Error -> err = ev.message
                    else -> Unit
                }
            }
            listening = false
            val t = text?.trim()
            val said = if (t.isNullOrEmpty()) null else onCommand?.invoke(t)
            if (said != null) {
                message = said
            } else if (!t.isNullOrEmpty()) {
                val held = withContext(NonCancellable) { intake.hold(t, LocalDate.now().toString()) }
                onHeld(held)
            } else onFail(err ?: "Nothing heard")
        }
    }

    fun sayAgain() = withMic {
        val d = draft ?: return@withMic
        listenOnce(
            onHeld = { processHeld(it, d.values.exerciseId ?: openId) },
            onFail = { err -> draft = draft?.copy(message = "Did not hear that ($err).") },
        )
    }

    fun accept() {
        val d = draft ?: return
        val v = d.values
        val ex = exercises.firstOrNull { it.id == v.exerciseId } ?: return
        // The server's rules (SetRules): never log a set the server would refuse.
        if (SetRules.problems(v, ex.isDistance).isNotEmpty()) return
        val setId = d.setId ?: TrainRepo.newId()
        val row = TrainSetRow(
            setId = setId,
            localDate = d.localDate ?: LocalDate.now().toString(),
            sessionLetter = today?.kind?.takeIf { it == "A" || it == "B" },
            programVersion = today?.programVersion,
            exerciseId = ex.id,
            setIndex = v.setIndex!!,
            loadValue = v.loadValue,
            unit = v.unit!!,
            reps = if (ex.isDistance) null else v.reps,
            distanceM = if (ex.isDistance) v.distanceM else null,
            rir = v.rir,
            entry = d.entry,
            loggedAt = repo.now(),
            original = d.original,
            parseId = d.attempts.firstOrNull()?.parseId,
        )
        val final = SetValues(row.exerciseId, row.setIndex, row.loadValue, row.unit, row.reps, row.distanceM, row.rir)
        val parses = d.attempts.map { a ->
            val out = (a.result as? SetGrammar.Result.SetEntry)?.values
            a.row(confirmOutcome(out, final) ?: "accepted", setId)
        } + d.notes.map { it.row("note", setId) }
        resolve(listOf(OutboxLine.of(row)) + parses.map { OutboxLine.of(it) })
        rest = RestCue.start(ex.restS, ex.name)
    }

    /** Log the suggested next set as it stands: one tap on Done, or "done" / "record" by voice. */
    fun logSuggested(id: String): Boolean {
        val ex = exercises.firstOrNull { it.id == id } ?: return false
        val v = tapValues(id)
        if (SetRules.problems(v, ex.isDistance).isNotEmpty()) return false
        draft = ConfirmDraft(v)
        accept()
        message = "Logged set ${v.setIndex}: " + suggestionLine(v, ex)
        offerTap = false
        return true
    }

    /**
     * A short command said into the mic, handled before the set parser: "done" or "record" logs the
     * open exercise's suggested set; on the list it closes the first open item (warm-up on a session
     * day, then the stretch). Returns the message to show, or null when it is not a command.
     */
    fun command(transcript: String): String? {
        val kind = VoiceCommand.of(transcript) ?: return null
        val open = openId
        if (open != null && exercises.any { it.id == open }) {
            if (kind != VoiceCommand.DONE) return null
            return if (logSuggested(open)) message else "Heard \"$transcript\". The suggested set is incomplete; use Edit."
        }
        val list = view?.today ?: return null
        fun closed(item: String) = pendingEvents.any { it.kind == "done" && it.item == item } ||
            list.daily.firstOrNull { it.item == item }?.status == "done"
        val item = when (kind) {
            VoiceCommand.STRETCH -> "stretch"
            VoiceCommand.WARMUP -> "warmup"
            VoiceCommand.DONE -> when {
                list.isSession && list.warmup.isNotEmpty() && !closed("warmup") -> "warmup"
                list.daily.any { it.item == "stretch" } && !closed("stretch") -> "stretch"
                else -> null
            }
        } ?: return "Heard \"$transcript\". Nothing open to close; open an exercise to log its set."
        store(listOf(OutboxLine.of(event("done", item, "voice", text = transcript))))
        return "Heard \"$transcript\": " + (if (item == "warmup") "warm-up" else item) + " done."
    }

    fun startVoice() = withMic {
        message = null
        listenOnce(onHeld = { processHeld(it, openId) },
            onFail = { openTapEntry("Did not hear a set ($it). Enter it by tap.") },
            onCommand = { command(it) })
    }

    fun cancel() {
        val d = draft ?: return
        val rows = d.attempts.map { it.row("discarded") } + d.notes.map { it.row("note") }
        resolve(rows.map { OutboxLine.of(it) })
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f)) {
                val openEx = openId?.let { id -> exercises.firstOrNull { it.id == id } ?: today?.warmup?.firstOrNull { it.id == id } }
                if (openEx != null) {
                    ExerciseCard(
                        ex = openEx,
                        loggedToday = loggedFor(openEx.id),
                        canLog = exercises.any { it.id == openEx.id },
                        videoRejected = openEx.id in rejectedVideos,
                        onBack = { openId = null },
                        suggestion = if (exercises.any { it.id == openEx.id }) tapValues(openEx.id) else null,
                        listening = listening,
                        onDone = { if (!logSuggested(openEx.id)) openTapEntry("The suggested set is incomplete. Fill it in.") },
                        onMic = { if (listening) { listenJob?.cancel(); listening = false } else startVoice() },
                        onTap = { openTapEntry() },
                        onRejectVideo = {
                            store(listOf(OutboxLine.of(event("video_rejected", null, "tap", exerciseId = openEx.id))))
                        },
                    )
                } else {
                    TodayList(
                        view = view,
                        loggedCount = { loggedFor(it).size },
                        pendingCount = pending.size,
                        rejectedCount = rejectedCount,
                        pendingEvents = pendingEvents,
                        starting = starting,
                        stretchEnded = stretchEnded,
                        stretchFailed = stretchFailed,
                        onStretchEnded = { stretchEnded = true },
                        onStretchFailed = { stretchFailed = true },
                        onOpen = { openId = it },
                        onStart = {
                            starting = true
                            scope.launch {
                                val v = repo.today(LocalDate.now(), start = true)
                                starting = false
                                if (v.source == TodaySource.FRESH) view = v
                                else message = "Starting a session today needs a connection to the server."
                            }
                        },
                        onDone = { item -> store(listOf(OutboxLine.of(event("done", item, "tap")))) },
                    )
                }
            }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                message?.let { m ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(m, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            if (offerTap) TextButton(onClick = { message = null; openTapEntry() }) { Text("Log by tap") }
                            TextButton(onClick = { message = null; offerTap = false }) { Text("OK") }
                        }
                    }
                }
                rest?.let { r -> RestTimer(r, onDone = { rest = null }, onSkip = { SpeechOut.stop(); rest = null }) }
                if (openId == null) {
                    Button(
                        onClick = { if (listening) { listenJob?.cancel(); listening = false } else startVoice() },
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                    ) { Text(if (listening) "Listening... tap to stop" else "Log by voice") }
                }
            }
        }
        draft?.let { d ->
            ConfirmCard(
                draft = d,
                exercises = exercises,
                listening = listening,
                onChange = { v ->
                    draft = d.copy(values = v)
                    // Only the values change on disk; a transcript held meanwhile stays (TrainRepo.updateDraft).
                    if (d.attempts.isNotEmpty() || d.notes.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) { repo.updateDraft { it?.takeIf { r -> r.hasCard }?.copy(values = v) ?: it } }
                    }
                },
                onSayAgain = { sayAgain() },
                onAccept = { accept() },
                onCancel = { cancel() },
            )
        }
    }
}

@Composable
private fun TodayList(
    view: TodayView?,
    loggedCount: (String) -> Int,
    pendingCount: Int,
    rejectedCount: Int,
    pendingEvents: List<TrainEventRow>,
    starting: Boolean,
    stretchEnded: Boolean,
    stretchFailed: Boolean,
    onStretchEnded: () -> Unit,
    onStretchFailed: () -> Unit,
    onOpen: (String) -> Unit,
    onStart: () -> Unit,
    onDone: (String) -> Unit,
) {
    val context = LocalContext.current
    val today = view?.today
    fun doneLocally(item: String) = pendingEvents.any { it.kind == "done" && it.item == item }
    fun status(item: String): String? =
        if (doneLocally(item)) "done" else today?.daily?.firstOrNull { it.item == item }?.status

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(16.dp))
        val title = when {
            today == null -> "Train"
            today.isSession -> "Session " + today.kind
            else -> "Rest day"
        }
        Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        val sub = listOfNotNull(
            today?.date,
            today?.weekIndex?.let { "week $it" },
            if (today?.deload == true) "lighter week" else null,
            view?.label,
        ).joinToString(" - ")
        if (sub.isNotEmpty()) {
            Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (pendingCount > 0) {
            Text("$pendingCount waiting to sync", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (rejectedCount > 0) {
            Text("$rejectedCount rows the server refused are kept on this phone",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        if (today == null) {
            Text("No plan on this phone yet. It arrives with the first sync.", style = MaterialTheme.typography.bodyLarge)
            return@Column
        }
        if (!today.isSession) {
            FilledTonalButton(onClick = onStart, enabled = !starting, modifier = Modifier.fillMaxWidth()) {
                Text(if (starting) "Starting..." else "Start session today")
            }
        }
        today.caution?.let {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
            }
        }

        if (today.isSession && today.warmup.isNotEmpty()) {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Warm-up", style = MaterialTheme.typography.titleMedium)
                    today.warmup.forEach { w ->
                        Text(
                            w.name + ": " + targetLine(w),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.fillMaxWidth().clickable { onOpen(w.id) },
                        )
                    }
                    if (status("warmup") == "done") Text("Done", color = MaterialTheme.colorScheme.primary)
                    else OutlinedButton(onClick = { onDone("warmup") }) { Text("Warm-up done") }
                }
            }
        }

        today.exercises.forEach { ex ->
            ElevatedCard(Modifier.fillMaxWidth().clickable { onOpen(ex.id) }) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(ex.name, style = MaterialTheme.typography.titleMedium)
                    Text(targetLine(ex), style = MaterialTheme.typography.bodyMedium)
                    val n = loggedCount(ex.id)
                    val of = ex.targetSets
                    Text(
                        if (of > 0) "$n of $of sets logged" else "$n sets logged",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (of in 1..n) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        today.daily.firstOrNull { it.item == "steps" }?.let { d ->
            DailyRow("Steps", num(d.valueNumber) + " of " + num(d.targetNumber), d.status)
        }
        today.daily.firstOrNull { it.item == "walk" }?.let { d ->
            val taps = pendingEvents.count { it.kind == "done" && it.item == "walk" }
            // Capped at the target for display only; the server decides whether a tap near a bout counts.
            val value = walksShown(d.valueNumber, taps, d.targetNumber)
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Walks after meals", style = MaterialTheme.typography.titleMedium)
                        Text(num(value) + " of " + num(d.targetNumber), style = MaterialTheme.typography.bodyMedium)
                    }
                    OutlinedButton(onClick = { onDone("walk") }) { Text("Walked") }
                }
            }
        }
        today.daily.firstOrNull { it.item == "stretch" }?.let { d ->
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(today.stretchName(), style = MaterialTheme.typography.titleMedium)
                    val vid = today.stretchVideo()?.youtubeId
                    val online = remember { isOnline(context) }
                    if (vid != null && online && !stretchFailed && status("stretch") != "done") {
                        YouTubeDemo(vid, onError = onStretchFailed, onEnded = onStretchEnded)
                    }
                    // Done any time, not only after the video ends (his feedback 2026-12-13).
                    if (status("stretch") == "done") Text("Done", color = MaterialTheme.colorScheme.primary)
                    else Button(onClick = { onDone("stretch") }) { Text("Done") }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

private fun num(v: Double?): String = if (v == null) "-" else LoadSteps.show(v)

@Composable
private fun DailyRow(title: String, value: String, status: String) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(value, style = MaterialTheme.typography.bodyMedium)
            }
            Text(status, style = MaterialTheme.typography.labelLarge,
                color = if (status == "done") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
