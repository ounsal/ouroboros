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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ouroboros.ring.audio.SpeechOut
import com.ouroboros.ring.capture.CaptureController
import com.ouroboros.ring.capture.CaptureEvent
import com.ouroboros.ring.capture.MicState
import com.ouroboros.ring.capture.ScreenVoices
import com.ouroboros.ring.capture.TrainScreenVoice
import com.ouroboros.ring.capture.TrainVoiceState
import com.ouroboros.ring.journal.SpeechEvent
import com.ouroboros.ring.journal.SpeechIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * The Train tab (plan T12): today's session or rest day, the caution line,
 * the warm-up, each exercise with its targets, steps, walks and the
 * stretch item, and one mic button. An exercise card opens inside the tab
 * with its own back handler, so AppRoot keeps no overlay state for it.
 *
 * BIG BRAIN app (plan bigbrain-app, D10): the mic button is the app's one
 * mic (CaptureController). While composed the tab registers its screen
 * handler (TrainScreenVoice: the one-word commands, then SetGrammar), so a
 * complete set files with the route card's 10-second undo through the same
 * TrainRepo write Accept makes, a day item closes, an incomplete set opens
 * the confirm card here, and anything else goes to the router, never to a
 * silent note. Say again on an open confirm card keeps its own recognizer.
 */
@Composable
fun TrainTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { TrainSyncWorker.repo(context) }
    val parser = remember { SetParser(GemmaSetLlm.orNull(context)) }
    val intake = remember { VoiceIntake(repo, parser) }
    val capture = remember { CaptureController.get(context) }
    val micState by capture.state.collectAsState()
    val intakeController = remember { IntakeController.get(context) }
    val sender = remember { RepeatSender.get(context) }
    val senderChanges by sender.changes.collectAsState()
    val activations by intakeController.activations.collectAsState()
    val intakeState by intakeController.state.collectAsState()

    var view by remember { mutableStateOf<TodayView?>(null) }
    var pending by remember { mutableStateOf<List<OutboxLine>>(emptyList()) }
    /** Sets this phone logged today: acknowledged (logged file) and still in the outbox. */
    var localSets by remember { mutableStateOf<List<TrainSetRow>>(emptyList()) }
    var refusedRows by remember { mutableIntStateOf(0) }
    var repeatConflicts by remember { mutableStateOf<List<PendingRepeatConflict>>(emptyList()) }
    var repeatLogs by remember { mutableStateOf<List<RepeatStatus>>(emptyList()) }
    var refusedRepeats by remember { mutableStateOf<List<RefusedRepeat>>(emptyList()) }
    var repeatDraft by remember { mutableStateOf<RepeatSheetDraft?>(null) }
    var reload by remember { mutableIntStateOf(0) }

    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf<ConfirmDraft?>(null) }
    var sayingAgain by remember { mutableStateOf(false) }
    val listening = sayingAgain || micState is MicState.Listening || micState is MicState.Dictating
    var listenJob by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var offerTap by remember { mutableStateOf(false) }
    var rest by remember { mutableStateOf<RestState?>(null) }
    var stretchEnded by remember { mutableStateOf(false) }
    var stretchFailed by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }

    LaunchedEffect(reload, senderChanges, activations) {
        withContext(Dispatchers.IO) {
            val v = repo.cachedView(LocalDate.now())
            val p = repo.pending()
            val l = repo.localSets(LocalDate.now().toString())
            val r = repo.refusedRowCount()
            val rc = repo.repeatConflicts()
            val logs = repo.repeatStatuses()
            val rr = repo.refusedRepeats()
            withContext(Dispatchers.Main) {
                view = v
                pending = p
                localSets = l
                refusedRows = r
                repeatConflicts = rc
                repeatLogs = logs
                refusedRepeats = rr
            }
        }
    }
    LaunchedEffect(Unit) {
        SpeechOut.init(context)
        TrainSyncWorker.enqueue(context)
    }
    LaunchedEffect(Unit) {
        TrainSyncWorker.state(context).collect {
            // A pass of the worker ended or began: the voice cards of whole-session logs follow what it did.
            capture.reconcile()
            reload++
        }
    }
    // Confirm cards and open sheets that vanished (rotation, tab switch, process death) come back as they were.
    LaunchedEffect(Unit) {
        val (saved, savedRepeat) = withContext(Dispatchers.IO) {
            repo.openDraft() to repo.repeatSheetDraft()
        }
        if (saved != null && saved.hasCard && draft == null) draft = saved.toDraft()
        if (savedRepeat != null && repeatDraft == null) repeatDraft = savedRepeat
        intakeController.load()
        if (intakeController.state.value.let { it.isOpen && it.profileView == null }) intakeController.act { refreshProfile() }
    }
    // What he typed is written shortly after he stops, and at once when the app or the tab goes away.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, intakeController) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) intakeController.flush() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            intakeController.flush()
        }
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

    /** Read a say-again held on the own card of the set [routeId] routed into that card only (round 3, finding 3). */
    fun processRouteHeld(routeId: String, h: HeldTranscript, ctxOpen: String?) {
        scope.launch {
            val o = intake.processOnRoute(routeId, h, grammarContext(ctxOpen)) ?: return@launch
            if (draft?.routeId == routeId) draft = o.record.toDraft(routeId).copy(message = o.message)
        }
    }

    /** The tab's own card (VoiceIntake), when one is open on disk: shown again after a routed set's card closes. */
    suspend fun ownDraft(): ConfirmDraft? =
        withContext(Dispatchers.IO) { repo.openDraft() }?.takeIf { it.hasCard }?.toDraft()

    /**
     * Show the own card of the set [uid] routed, rebuilt from its record when
     * it went missing; a say-again held on it but not read yet (the tab went
     * away mid-parse) is read now.
     */
    suspend fun openRouteCard(uid: String) {
        val saved = capture.setCardDraft(uid)
        if (saved == null) {
            capture.setCardClosed(uid)
            if (draft?.routeId == uid) draft = ownDraft()
            return
        }
        offerTap = false
        draft = saved.toDraft(uid)
        saved.held.forEach { processRouteHeld(uid, it, saved.values.exerciseId ?: openId) }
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
    fun listenOnce(
        onHeld: (HeldTranscript) -> Unit,
        onFail: (String) -> Unit,
        hold: suspend (String) -> HeldTranscript? = { intake.hold(it, LocalDate.now().toString()) },
    ) {
        if (!SpeechIn.isAvailable(context)) { onFail("No speech recognizer on this phone"); return }
        if (capture.listening) { onFail("The mic is busy"); return }
        listenJob?.cancel()
        listenJob = scope.launch {
            sayingAgain = true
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
            sayingAgain = false
            val t = text?.trim()
            if (!t.isNullOrEmpty()) {
                val held = withContext(NonCancellable) { hold(t) }
                if (held != null) onHeld(held) else onFail("the card is gone")
            } else onFail(err ?: "Nothing heard")
        }
    }

    fun sayAgain() = withMic {
        val d = draft ?: return@withMic
        val routeId = d.routeId
        if (routeId != null) {
            // A routed set's own card: held in that card's draft, read into that card only.
            listenOnce(
                hold = { intake.holdOnRoute(routeId, it) },
                onHeld = { processRouteHeld(routeId, it, d.values.exerciseId ?: openId) },
                onFail = { err -> draft = draft?.copy(message = "Did not hear that ($err).") },
            )
            return@withMic
        }
        listenOnce(
            onHeld = { processHeld(it, d.values.exerciseId ?: openId) },
            onFail = { err -> draft = draft?.copy(message = "Did not hear that ($err).") },
        )
    }

    /** The outbox lines of accepting [d] (the set row, then its parse rows) and its set id; null when it cannot be logged. */
    fun acceptLines(d: ConfirmDraft): Pair<List<OutboxLine>, String>? {
        val v = d.values
        val ex = exercises.firstOrNull { it.id == v.exerciseId } ?: return null
        // The server's rules (SetRules): never log a set the server would refuse.
        if (SetRules.problems(v, ex.isDistance).isNotEmpty()) return null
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
        return (listOf(OutboxLine.of(row)) + parses.map { OutboxLine.of(it) }) to setId
    }

    fun accept() {
        val d = draft ?: return
        val ex = exercises.firstOrNull { it.id == d.values.exerciseId } ?: return
        val routeId = d.routeId
        if (routeId != null) {
            // A routed set's own card: exactly this set is written and exactly its route record names it.
            scope.launch {
                val setId = capture.acceptSetCard(routeId, d.values)
                if (setId == null) {
                    if (draft?.routeId == routeId) draft = draft?.copy(message = "Not logged: check the values, or the set's route card was dropped.")
                    return@launch
                }
                if (draft?.routeId == routeId) draft = ownDraft()
                rest = RestCue.start(ex.restS, ex.name)
                TrainSyncWorker.enqueue(context)
                reload++
            }
            return
        }
        val (lines, setId) = acceptLines(d) ?: return
        resolve(lines)
        rest = RestCue.start(ex.restS, ex.name)
        // A card a route card opened: its record names the set now (the parse id is the utterance id).
        val ids = d.attempts.map { it.parseId }
        if (ids.isNotEmpty()) scope.launch { capture.trainCardAccepted(setId, ids) }
    }

    /**
     * Log the suggested next set as it stands: one tap on Done. Its index
     * comes from the same reservation the voice path uses (review round 2,
     * finding 4): a voice set still in its undo window holds its index, and
     * the row is written under that reservation's lock.
     */
    fun logSuggested(id: String): Boolean {
        val ex = exercises.firstOrNull { it.id == id } ?: return false
        val v = tapValues(id)
        if (SetRules.problems(v, ex.isDistance).isNotEmpty()) return false
        val wanted = v.setIndex ?: return false
        draft = null
        offerTap = false
        scope.launch {
            val logged = withContext(Dispatchers.IO) {
                capture.reserveTapSet(ex.id, localDate, wanted) { index ->
                    val values = v.copy(setIndex = index)
                    acceptLines(ConfirmDraft(values))?.let { (lines, _) -> repo.resolveDraft(lines); values }
                }
            } ?: return@launch
            TrainSyncWorker.enqueue(context)
            reload++
            rest = RestCue.start(ex.restS, ex.name)
            message = "Logged set ${logged.setIndex}: " + suggestionLine(logged, ex)
        }
        return true
    }

    /** The app's one mic: what he says is routed with this screen's handler first. */
    fun startVoice() = withMic {
        message = null
        capture.tap()
    }

    fun stopVoice() {
        if (sayingAgain) { listenJob?.cancel(); sayingAgain = false } else capture.stop()
    }

    // The screen handler reads the tab's current state each time he speaks.
    val voiceState by rememberUpdatedState(
        TrainVoiceState(
            today = view?.today,
            openExerciseId = openId,
            pendingEvents = pendingEvents,
            suggested = { id -> exercises.firstOrNull { it.id == id }?.let { tapValues(id) } },
            grammar = grammarContext(openId),
        ),
    )
    DisposableEffect(capture) {
        val handler = TrainScreenVoice { voiceState }
        capture.screens.register(ScreenVoices.TRAIN, handler)
        onDispose { capture.screens.unregister(ScreenVoices.TRAIN, handler) }
    }
    LaunchedEffect(capture) {
        capture.events.collect { e ->
            when (e) {
                // A routed set's own card (also when it is the one asked for already, which capture.setCard
                // below does not repeat): exactly that set's draft.
                is CaptureEvent.OpenSetCard -> openRouteCard(e.utteranceId)
                is CaptureEvent.SetRouted -> {
                    val ex = exercises.firstOrNull { it.id == e.exerciseId }
                    if (ex != null) rest = RestCue.start(ex.restS, ex.name)
                }
                // Drop, Undo or Re-route on the set's route card: its attempt left the draft; the card follows.
                is CaptureEvent.SetCardClosed -> {
                    val d = draft
                    if (d != null && (d.routeId in e.parseIds || d.attempts.any { it.parseId in e.parseIds })) {
                        draft = ownDraft()
                    }
                }
            }
        }
    }
    // The routed set whose own card is asked for ("Open set card", or a set that just went to its card):
    // exactly that set's draft, rebuilt from its record when it went missing (round 3, finding 3). The
    // request outlives this tab, so a card asked for from another tab opens once Train composes.
    LaunchedEffect(capture) {
        capture.setCard.collect { uid -> if (uid != null) openRouteCard(uid) }
    }

    fun cancel() {
        val d = draft ?: return
        val routeId = d.routeId
        if (routeId != null) {
            draft = null
            scope.launch {
                capture.cancelSetCard(routeId)
                if (draft == null) draft = ownDraft()
                TrainSyncWorker.enqueue(context)
                reload++
            }
            return
        }
        val rows = d.attempts.map { it.row("discarded") } + d.notes.map { it.row("note") }
        resolve(rows.map { OutboxLine.of(it) })
        val ids = d.attempts.map { it.parseId }
        if (ids.isNotEmpty()) scope.launch { capture.trainCardCancelled(ids) }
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
                        onMic = { if (listening) stopVoice() else startVoice() },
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
                        refusedRows = refusedRows,
                        pendingEvents = pendingEvents,
                        repeatConflicts = repeatConflicts,
                        repeatLogs = repeatLogs,
                        refusedRepeats = refusedRepeats,
                        starting = starting,
                        stretchEnded = stretchEnded,
                        stretchFailed = stretchFailed,
                        onStretchEnded = { stretchEnded = true },
                        onStretchFailed = { stretchFailed = true },
                        onOpen = { openId = it },
                        onOpenRepeatSheet = {
                            if (repeatDraft == null) {
                                val next = defaultRepeatDraft(view?.today, LocalDate.now())
                                repeatDraft = next
                                scope.launch(Dispatchers.IO) { repo.saveRepeatSheetDraft(next) }
                            }
                        },
                        onOpenAdjustSheet = {
                            val hint = if (view?.today == null) "setup" else "edit"
                            intakeController.act { open(hint) }
                        },
                        onReplaceConflict = { sender.replace(it) },
                        onDismissConflict = { sender.drop(it) },
                        onUndoRepeat = { sender.undo(it) },
                        onCloseRepeat = { sender.close(it) },
                        onRetryRepeats = { sender.retry() },
                        onSendRefusedAgain = { sender.sendAgain(it) },
                        onDropRefused = { sender.close(it) },
                        onStart = {
                            if (!starting) {
                                starting = true
                                scope.launch {
                                    val v = withContext(Dispatchers.IO) { repo.today(LocalDate.now(), start = true) }
                                    starting = false
                                    if (v.source == TodaySource.FRESH) view = v
                                    else message = "Starting a session today needs a connection to the server."
                                }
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
                        onClick = { if (listening) stopVoice() else startVoice() },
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
                    val routeId = d.routeId
                    if (routeId != null) {
                        // A routed set's own card: only its values change on disk.
                        scope.launch(Dispatchers.IO) { repo.updateRouteDraft(routeId) { it?.copy(values = v) } }
                    } else if (d.attempts.isNotEmpty() || d.notes.isNotEmpty()) {
                        // Only the values change on disk; a transcript held meanwhile stays (TrainRepo.updateDraft).
                        scope.launch(Dispatchers.IO) { repo.updateDraft { it?.takeIf { r -> r.hasCard }?.copy(values = v) ?: it } }
                    }
                },
                onSayAgain = { sayAgain() },
                onAccept = { accept() },
                onCancel = { cancel() },
            )
        }
        repeatDraft?.let { rd ->
            RepeatSessionSheet(
                draft = rd,
                today = LocalDate.now(),
                repo = repo,
                onDraftChange = { next ->
                    repeatDraft = next
                    scope.launch(Dispatchers.IO) { repo.saveRepeatSheetDraft(next) }
                },
                onSubmit = { req ->
                    sender.log(req)
                    repeatDraft = null
                },
                onClose = {
                    repeatDraft = null
                    scope.launch(Dispatchers.IO) { repo.saveRepeatSheetDraft(null) }
                },
            )
        }
        if (intakeState.isOpen) {
            AdjustProgramSheet(
                controller = intakeController,
                onClose = { intakeController.close() },
            )
        }
    }
}

@Composable
private fun TodayList(
    view: TodayView?,
    loggedCount: (String) -> Int,
    pendingCount: Int,
    refusedRows: Int,
    pendingEvents: List<TrainEventRow>,
    repeatConflicts: List<PendingRepeatConflict>,
    repeatLogs: List<RepeatStatus>,
    refusedRepeats: List<RefusedRepeat>,
    starting: Boolean,
    stretchEnded: Boolean,
    stretchFailed: Boolean,
    onStretchEnded: () -> Unit,
    onStretchFailed: () -> Unit,
    onOpen: (String) -> Unit,
    onOpenRepeatSheet: () -> Unit,
    onOpenAdjustSheet: () -> Unit,
    onReplaceConflict: (PendingRepeatConflict) -> Unit,
    onDismissConflict: (PendingRepeatConflict) -> Unit,
    onUndoRepeat: (RepeatStatus) -> Unit,
    onCloseRepeat: (RepeatStatus) -> Unit,
    onRetryRepeats: () -> Unit,
    onSendRefusedAgain: (RefusedRepeat) -> Unit,
    onDropRefused: (RefusedRepeat) -> Unit,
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
        if (refusedRows > 0) {
            Text("$refusedRows rows the server refused are kept on this phone",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = onOpenRepeatSheet, modifier = Modifier.weight(1f)) {
                Text("Log a whole session")
            }
            OutlinedButton(onClick = onOpenAdjustSheet, modifier = Modifier.weight(1f)) {
                Text("Adjust program")
            }
        }

        // Each button answers once: the card leaves with the next read of the files.
        val answered = remember(repeatConflicts, repeatLogs, refusedRepeats) { mutableStateListOf<String>() }
        repeatConflicts.forEach { c ->
            val open = c.request.repeatId !in answered
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Session ${c.request.sessionLetter} on ${c.request.localDate} needs your decision",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        c.plainMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { answered += c.request.repeatId; onReplaceConflict(c) },
                            enabled = open,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Replace with Session ${c.request.sessionLetter}")
                        }
                        OutlinedButton(
                            onClick = { answered += c.request.repeatId; onDismissConflict(c) },
                            enabled = open,
                        ) {
                            Text("Drop")
                        }
                    }
                }
            }
        }

        repeatLogs.forEach { log ->
            // An undone log says so for a few seconds, then its banner goes.
            if (log.state == RepeatStatus.State.UNDONE) key(log.repeatId) {
                LaunchedEffect(log.repeatId) { delay(UNDONE_SHOWN_MS); onCloseRepeat(log) }
            }
            val container = if (log.blocked) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
            val buttons: @Composable () -> Unit = {
                if (log.blocked) Button(onClick = onRetryRepeats) { Text("Try again") }
                if (log.state == RepeatStatus.State.WAITING || log.state == RepeatStatus.State.LOGGED) {
                    OutlinedButton(
                        onClick = { answered += log.repeatId; onUndoRepeat(log) },
                        enabled = log.repeatId !in answered,
                    ) { Text("Undo") }
                }
                if (log.state == RepeatStatus.State.LOGGED) TextButton(onClick = { onCloseRepeat(log) }) { Text("OK") }
            }
            Card(colors = CardDefaults.cardColors(containerColor = container)) {
                // The reason of one that is stuck needs the whole width; its buttons go below.
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(log.line, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        if (!log.blocked) buttons()
                    }
                    if (log.blocked) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
                }
            }
        }

        refusedRepeats.forEach { r ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                val open = r.repeatId !in answered
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(r.line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (r.canSend) {
                            Button(
                                onClick = { answered += r.repeatId; onSendRefusedAgain(r) },
                                enabled = open,
                                modifier = Modifier.weight(1f),
                            ) { Text("Send again") }
                        }
                        OutlinedButton(onClick = { answered += r.repeatId; onDropRefused(r) }, enabled = open) { Text("Drop") }
                    }
                }
            }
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

/** How long the banner of an undone session log stays. */
private const val UNDONE_SHOWN_MS = 6_000L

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
