package com.ouroboros.ring.capture

import android.content.Context
import com.ouroboros.ring.BuildConfig
import com.ouroboros.ring.bigbrain.AppInfo
import com.ouroboros.ring.bigbrain.AudioBody
import com.ouroboros.ring.bigbrain.AudioReason
import com.ouroboros.ring.bigbrain.AudioRef
import com.ouroboros.ring.bigbrain.CaptureStore
import com.ouroboros.ring.bigbrain.CaptureSyncWorker
import com.ouroboros.ring.bigbrain.Correction
import com.ouroboros.ring.bigbrain.CorrectionKind
import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.Filed
import com.ouroboros.ring.bigbrain.FiledState
import com.ouroboros.ring.bigbrain.FiledVia
import com.ouroboros.ring.bigbrain.OpKind
import com.ouroboros.ring.bigbrain.OpState
import com.ouroboros.ring.bigbrain.RecordingEntry
import com.ouroboros.ring.bigbrain.RouteInfo
import com.ouroboros.ring.bigbrain.RouteMode
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.bigbrain.Screen
import com.ouroboros.ring.bigbrain.ScreenTab
import com.ouroboros.ring.bigbrain.Transcript
import com.ouroboros.ring.bigbrain.TranscriptSource
import com.ouroboros.ring.bigbrain.Utterance
import com.ouroboros.ring.bigbrain.UtteranceKind
import com.ouroboros.ring.route.CardState
import com.ouroboros.ring.route.CardView
import com.ouroboros.ring.route.FileOutcome
import com.ouroboros.ring.route.Filer
import com.ouroboros.ring.route.FloorResolution
import com.ouroboros.ring.route.GemmaRouteLlm
import com.ouroboros.ring.route.GemmaRouter
import com.ouroboros.ring.route.RouteCard
import com.ouroboros.ring.route.Routed
import com.ouroboros.ring.route.RouteInput
import com.ouroboros.ring.route.Router
import com.ouroboros.ring.route.RulesRouter
import com.ouroboros.ring.route.SetRoute
import com.ouroboros.ring.health.PostResult
import com.ouroboros.ring.train.PendingRepeatConflict
import com.ouroboros.ring.train.RepeatConflict
import com.ouroboros.ring.train.RepeatUndo
import com.ouroboros.ring.train.ServerAnswer
import com.ouroboros.ring.train.SessionRepeatGrammar
import com.ouroboros.ring.train.SetGrammar
import com.ouroboros.ring.train.SetParser
import com.ouroboros.ring.train.SetValues
import com.ouroboros.ring.train.TrainRepo
import com.ouroboros.ring.train.TrainSyncWorker
import com.ouroboros.ring.train.TrainingErrorResponse
import com.ouroboros.ring.train.decodeTrainingContract
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

// ---------------------------------------------------------------- the mic, as the controller sees it

/** A finished WAV under the capture audio folder. */
data class CapturedAudio(
    val audioId: String,
    /** File name under CaptureStore.audioDir (`<audio_id>.wav`). */
    val fileName: String,
    val sha256: String,
    val bytes: Long,
    val durationMs: Long,
)

/** What one mic press gave: the device transcript and the audio, or why there is none. */
data class MicResult(
    val transcript: String,
    val language: String?,
    val audio: CapturedAudio?,
    /** recognizer_only, permission or error when [audio] is null. */
    val audioReason: String?,
)

/** Callbacks of one mic session, on one thread (the main thread on the phone). */
interface MicListener {
    fun onPartial(text: String)
    /** The recognizer's final result; a short session ends after it unless it became a dictation. */
    fun onFinal(text: String)
    fun onEnded(result: MicResult)
    /** The WAV [fileName] (under the capture audio folder) started recording: the controller journals it. */
    fun onRecording(audioId: String, fileName: String) {}
}

interface MicSession {
    /** End the session: [MicListener.onEnded] follows. */
    fun stop()
    /** Keep recording past the recognizer's end; only [stop] ends it now. */
    fun toDictation()
}

/** The microphone owner (Recorder on the phone, a fake in tests). */
fun interface Mic {
    fun start(dictation: Boolean, listener: MicListener): MicSession
}

/** The foreground service that holds a dictation across screen lock. */
interface DictationHooks {
    fun started(at: Instant)
    fun ended()
}

sealed class MicState {
    data object Idle : MicState()
    data class Listening(val heard: String) : MicState()
    data class Dictating(val since: Instant, val heard: String) : MicState()
    data object Routing : MicState()
    /** A one-line outcome with no card (nothing heard, no microphone). */
    data class Line(val text: String) : MicState()
}

sealed class CaptureEvent {
    /** The set [utteranceId] routed waits on its own Train confirm card: show Health > Train with that card. */
    data class OpenSetCard(val utteranceId: String) : CaptureEvent()
    /** A complete set was routed to file with undo (the Train tab starts its rest timer). */
    data class SetRouted(val exerciseId: String?) : CaptureEvent()
    /** Drop, Undo or Re-route on a set's route card closed what it held on the Train confirm card. */
    data class SetCardClosed(val parseIds: List<String>) : CaptureEvent()
}

/** One mic press, ready to store and route. */
data class Captured(
    val utteranceId: String = CaptureStore.newId(),
    val startedAt: Instant,
    val screen: Screen,
    val kind: String,
    val transcript: String,
    val language: String? = LANGUAGE,
    val audio: CapturedAudio? = null,
    val audioReason: String? = null,
)

const val LANGUAGE = "en-US"
const val RECOGNIZER = "android-on-device"

/**
 * The one mic of the app (plan bigbrain-app, D10), its router and its route
 * cards. One per process ([get]); the floating mic on every tab and the
 * Train tab's mic both call it.
 *
 *  - A tap starts a short utterance that ends on the recognizer's final
 *    result. It becomes a dictation when its opening words, from whichever
 *    recognizer heard them (the default one on the fallback path too), are
 *    `dictation for <project>` (a partial or the final), or it passes
 *    dictation_min_s with no final yet (he is still speaking); then only
 *    Stop ends it. A long press starts a dictation directly. The Recorder
 *    writes the WAV from the press either way, so the opening is in the
 *    file, and the switch keeps the same file and utterance.
 *  - A recording is journaled (CaptureStore.recordings) the moment its file
 *    starts; the journal entry goes in the write that stores its record, and
 *    RecordingRecovery files any entry a killed process left (restore and
 *    each sync pass), so a dictation is never lost to a kill.
 *  - The transcript and the audio reference are stored (rev 1, with the
 *    audio op) before any routing: the VoiceIntake hold rule. A short clip
 *    with sound but no words is kept as a "Could not make out words" card
 *    whose upload waits for his Send to GPU (or Drop deletes it); only a
 *    silent or very short clip is deleted unasked.
 *  - The router's answer is rev 2. Nothing files before the card composed:
 *    the UI calls [markShown], and only then does an auto route's 10-second
 *    window start (D6). Door and dictation ops are queued at that moment
 *    with not_before at the window's end; a health item is filed through
 *    TrainRepo by a timer at the window's end. Undo or Re-route inside the
 *    window cancels before anything leaves the phone.
 *
 * Every change is a new record rev through CaptureStore. Plain Kotlin apart
 * from [get]; tests drive [onUtterance] and a fake [Mic] with a test clock.
 */
class CaptureController(
    val store: CaptureStore,
    val router: Router,
    val filer: Filer,
    val screens: ScreenVoices,
    private val rules: RulesRouter,
    private val grammarContext: () -> SetGrammar.Context,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Instant = { Instant.now() },
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val versionCode: Int = 0,
    private val mic: Mic? = null,
    private val hooks: DictationHooks? = null,
) {
    /** The screen in view; MainActivity keeps it current. */
    @Volatile var screen: Screen = Screen(ScreenTab.CAPTURE, null)

    /** The Floor card he has selected, as item words (its title, for the card and the model prompt). */
    @Volatile var selectedFloorItem: String? = null

    /** The key (item id) of the Floor card he has selected: a voice press acts on this card only. */
    @Volatile var selectedFloorKey: String? = null

    private val _state = MutableStateFlow<MicState>(MicState.Idle)
    val state: StateFlow<MicState> = _state

    /** Bumped on every record change, so the cards recompose. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    private val _events = MutableSharedFlow<CaptureEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<CaptureEvent> = _events

    /**
     * The routed set whose own card the Train tab shows now (its utterance
     * id): set by "Open set card" and by a set that just went to its card,
     * so the tab opens that set's draft even when it composes later.
     */
    private val _setCard = MutableStateFlow<String?>(null)
    val setCard: StateFlow<String?> = _setCard

    private val deadlines = ConcurrentHashMap<String, Instant>()
    private val timers = ConcurrentHashMap<String, Job>()
    private val asks = ConcurrentHashMap<String, String>()
    private val late = ConcurrentHashMap.newKeySet<String>()
    private val repeatNotes = ConcurrentHashMap<String, String>()

    // ------------------------------------------------------------ mic

    private var session: MicSession? = null
    private var sUid: String = CaptureStore.newId()
    private var sKind = UtteranceKind.SHORT
    private var sStart: Instant = Instant.EPOCH
    private var sScreen: Screen = screen
    private var heard = ""
    private var finalSeen = false
    private var minJob: Job? = null

    val listening: Boolean get() = session != null

    /** The floating mic's tap: start a short utterance, or stop the one running. */
    fun tap() {
        if (session != null) stop() else start(dictation = false)
    }

    /** The floating mic's long press: a dictation (or turn the running utterance into one). */
    fun longPress() {
        when {
            session == null -> start(dictation = true)
            sKind == UtteranceKind.SHORT -> becomeDictation()
        }
    }

    fun stop() {
        session?.stop()
    }

    fun clearLine() {
        if (_state.value is MicState.Line) _state.value = MicState.Idle
    }

    private fun start(dictation: Boolean) {
        val m = mic ?: run { _state.value = MicState.Line("No microphone on this phone"); return }
        sStart = clock(); sScreen = screen; heard = ""; finalSeen = false
        sUid = CaptureStore.newId()
        sKind = if (dictation) UtteranceKind.DICTATION else UtteranceKind.SHORT
        val s = runCatching { m.start(dictation, listener) }.getOrElse {
            _state.value = MicState.Line("The microphone did not start"); return
        }
        session = s
        if (dictation) {
            _state.value = MicState.Dictating(sStart, "")
            hooks?.started(sStart)
        } else {
            _state.value = MicState.Listening("")
            val minS = store.config().dictationMinS.coerceAtLeast(1)
            minJob = scope.launch {
                delay(minS * 1000L)
                if (session === s && sKind == UtteranceKind.SHORT && !finalSeen) becomeDictation()
            }
        }
    }

    private fun becomeDictation() {
        if (sKind == UtteranceKind.DICTATION) return
        sKind = UtteranceKind.DICTATION
        minJob?.cancel()
        session?.toDictation()
        hooks?.started(sStart)
        _state.value = MicState.Dictating(sStart, heard)
        // The journal says dictation too, so a recovered file is filed as one.
        runCatching { store.recording(sUid)?.let { store.putRecording(it.copy(kind = UtteranceKind.DICTATION)) } }
    }

    private val listener = object : MicListener {
        override fun onRecording(audioId: String, fileName: String) {
            // Written the moment the file exists: a kill from here on leaves an entry recovery files (blocker 1).
            val uid = sUid
            LiveRecordings.add(uid)
            runCatching {
                store.putRecording(RecordingEntry(uid, audioId, fileName, sStart.toString(), sScreen, sKind))
            }
        }

        override fun onPartial(text: String) {
            heard = text
            if (sKind == UtteranceKind.SHORT && RulesRouter.isDictationOpening(text)) becomeDictation()
            showHeard()
        }

        override fun onFinal(text: String) {
            finalSeen = true
            if (text.isNotBlank()) heard = text
            // On every recognizer path, the default one included (round 3, finding 4): the opening phrase
            // keeps the capture going as a dictation of the same file, before the short session can end.
            if (sKind == UtteranceKind.SHORT && RulesRouter.isDictationOpening(heard)) becomeDictation()
            showHeard()
        }

        override fun onEnded(result: MicResult) {
            val kind = sKind
            val uid = sUid
            session = null
            minJob?.cancel()
            if (kind == UtteranceKind.DICTATION) hooks?.ended()
            val text = result.transcript.ifBlank { heard }.trim()
            val c = Captured(
                utteranceId = uid, startedAt = sStart, screen = sScreen, kind = kind, transcript = text,
                language = result.language ?: LANGUAGE, audio = result.audio, audioReason = result.audioReason,
            )
            _state.value = MicState.Routing
            scope.launch {
                try {
                    if (kind == UtteranceKind.SHORT && text.isEmpty() && !withContext(io) { keepSilentClip(c) }) {
                        _state.value = MicState.Line("Nothing heard")
                        return@launch
                    }
                    onUtterance(c)
                } finally {
                    LiveRecordings.remove(uid)
                    if (_state.value == MicState.Routing) _state.value = MicState.Idle
                }
            }
        }
    }

    /**
     * A short clip with no words: kept (and carded "Could not make out
     * words") when it may hold speech, else deleted with its journal entry.
     * Only a truly silent or very short clip is deleted unasked (finding 5).
     */
    private fun keepSilentClip(c: Captured): Boolean {
        val a = c.audio
        val file = a?.let { File(store.audioDir, it.fileName) }
        if (a != null && file != null && WavWriter.hasSpeechLevel(file, a.durationMs)) return true
        file?.delete()
        store.removeRecording(c.utteranceId)
        return false
    }

    private fun showHeard() {
        _state.value = when (val s = _state.value) {
            is MicState.Dictating -> s.copy(heard = heard)
            else -> if (session != null) MicState.Listening(heard) else s
        }
    }

    // ------------------------------------------------------------ one utterance

    /**
     * Store, route and show one utterance. Rev 1 (the transcript and the
     * audio op) is on disk before the router runs; rev 2 holds the route.
     * Returns the routed record.
     */
    suspend fun onUtterance(c: Captured): Utterance? {
        val uid = c.utteranceId
        // A short clip with no words holds its upload until he taps Send to GPU (finding 5).
        val noWords = c.kind == UtteranceKind.SHORT && c.transcript.isBlank()
        routing += uid
        try {
            withContext(io) {
                store.transaction {
                    // One commit: the record, its audio op and the journal entry's removal (review round 2, finding 3).
                    store.save(heardRecord(c, zone(), versionCode), if (noWords) emptyList() else audioOps(c))
                    store.removeRecording(uid)
                }
            }
            LiveRecordings.remove(uid)
            bump()
            return routeStored(uid)
        } finally {
            routing -= uid
        }
    }

    /** Utterances this process is storing or routing now: restore leaves them alone. */
    private val routing = ConcurrentHashMap.newKeySet<String>()

    /**
     * Route a stored record that has no route yet (rev 2). When the router
     * fails, the card asks with Re-route and Drop instead of staying at
     * "Working out where this goes" (review round 2, finding 3).
     */
    private suspend fun routeStored(uid: String): Utterance? {
        val heardRec = withContext(io) { store.record(uid) } ?: return null
        val config = withContext(io) { store.config() }
        val day = runCatching { LocalDate.parse(heardRec.localDate) }.getOrElse { clock().atZone(zone()).toLocalDate() }
        val input = RouteInput(heardRec.transcript.text, heardRec.screen, heardRec.kind, config, day, selectedFloorItem, selectedFloorKey)
        val routed = try {
            withContext(io) { router.route(input) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return unrouted(uid)
        }
        var mode = routed.mode
        var target: String? = null
        var plan: RepeatPlan? = null
        if (routed.decision.destination == Destination.FLOOR_ACTION && mode != RouteMode.ASK) {
            when (val r = filer.resolveFloor(routed.decision.output.payload)) {
                // The resolver's one line (which card, the note, nothing offered) is the card's ask line.
                is FloorResolution.Ask -> { mode = RouteMode.ASK; asks[uid] = r.line }
                is FloorResolution.Press -> target = r.target
            }
        }
        if (routed.decision.destination == Destination.HEALTH_SESSION_REPEAT && mode != RouteMode.ASK) {
            // It files by itself only when the deterministic grammar matched the words completely; a repeat
            // the model proposed always waits for his tap (review round 1, finding 2).
            val byGrammar = routed.decision.complete &&
                (routed.decision.router == RouterName.GRAMMAR || routed.decision.router == RouterName.SCREEN)
            val p = withContext(io) { planRepeat(heardRec.transcript.text, day, routed.decision.output.payload) }
            plan = p
            mode = if (p.ask != null) RouteMode.ASK else if (p.mustTap || !byGrammar) RouteMode.TAP else mode
            p.ask?.let { asks[uid] = it }
            p.note?.let { repeatNotes[uid] = it }
        }
        val rec = withContext(io) {
            // Under the store's lock: the set index is reserved against every set routed and not yet filed (finding 8).
            store.update(uid) { cur ->
                val next = RouteCard.routed(cur, routed, mode)
                val fin = next.final
                val extra = buildMap {
                    if (target != null) put("target", JsonPrimitive(target))
                    putAll(plan?.payload.orEmpty())
                }
                reserveSetIndex(
                    if (extra.isEmpty() || fin == null) next
                    else next.copy(final = fin.copy(payload = JsonObject(fin.payload + extra))),
                )
            }
        } ?: return null
        plan?.conflict?.let { c -> withContext(io) { filer.holdConflict(rec, c) } }
        bump()
        if (rec.final?.destination == Destination.HEALTH_SET && mode != RouteMode.ASK) {
            // A set that waits for his tap (incomplete, or a complete one served as tap) waits on the
            // Train confirm card, so "Open set card" always has a draft to open (finding 9).
            if (mode != RouteMode.AUTO || !routed.decision.complete) openSetCard(rec)
            else _events.tryEmit(CaptureEvent.SetRouted((rec.final?.payload?.get("exercise_id") as? JsonPrimitive)?.content))
        }
        return rec
    }

    /** What a whole-session route came to before it is saved or shown. */
    private class RepeatPlan(
        /** One line asking: the day or the letter is missing, ahead of him, or refused by the server. */
        val ask: String? = null,
        /** The day and letter to file. */
        val payload: Map<String, JsonPrimitive> = emptyMap(),
        /** Something he has to see first: the due letter, a conflict, an already complete day, no usable preview. */
        val mustTap: Boolean = false,
        val note: String? = null,
        val conflict: RepeatConflict? = null,
    )

    /**
     * Complete and preview the repeat in [payload] (the router's, or the one a
     * chip built from [words]). A day he did not say is asked for, never today;
     * a letter he did not say is the one due that day and waits for his tap.
     */
    private suspend fun planRepeat(words: String, day: LocalDate, payload: JsonObject): RepeatPlan {
        val date = payload.str("local_date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            ?: return RepeatPlan(ask = SessionRepeatGrammar.spoken(words, day).ask ?: SessionRepeatGrammar.ASK_WHICH_DAY)
        if (date.isAfter(day)) return RepeatPlan(ask = SessionRepeatGrammar.ASK_FUTURE_DATE)
        val named = payload.str("session_letter")?.uppercase()?.takeIf { it == "A" || it == "B" }
        val letter = named ?: filer.resolveDueLetter(date) ?: return RepeatPlan(ask = SessionRepeatGrammar.ASK_WHICH_SESSION)
        val filled = mapOf("session_letter" to JsonPrimitive(letter), "local_date" to JsonPrimitive(date.toString()))
        val due = if (named == null) "Due on $date: Session $letter." else null
        val (preview, res) = filer.previewRepeat(date.toString(), letter)
        if (preview != null) {
            val plain = listOfNotNull(due, preview.plainSummaryLine(), preview.plainNeedsLoadLine()).joinToString(" ")
            return RepeatPlan(
                payload = filled,
                mustTap = named == null || preview.conflict != null || preview.alreadyComplete,
                note = plain.ifBlank { null },
                conflict = preview.conflict,
            )
        }
        // The server's date is behind the phone's: his day is not in the future, so this is no refusal.
        if (res is PostResult.Invalid && ServerAnswer.refusal(res)?.code != ServerAnswer.FUTURE_DATE) {
            val said = TrainingErrorResponse.serializer().decodeTrainingContract(res.detail)?.detail
            // Any other 4xx is no answer about this session (a server without the route yet): he decides.
            return if (said != null) RepeatPlan(ask = said.take(RulesRouter.ASK_MAX))
            else RepeatPlan(payload = filled, mustTap = true, note = due)
        }
        return RepeatPlan(payload = filled, mustTap = named == null, note = due)
    }

    /** The router failed: an ask card with Re-route (the chips) and Drop, never the placeholder. */
    private suspend fun unrouted(uid: String): Utterance? {
        val rec = withContext(io) {
            store.update(uid) { cur ->
                if (RouteCard.state(cur, clock(), null) != CardState.Heard) null
                else RouteCard.routed(cur, Routed(RulesRouter.ask(RouterName.RULES, RouteCard.ASK_UNROUTED, 0.0), RouteMode.ASK, 0))
            }
        }
        bump()
        return rec
    }

    /**
     * Move a set's index past the indexes of every other set of that
     * exercise and day that is routed but not filed yet (they are not in
     * TrainRepo, so the grammar's next index cannot see them), and past the
     * sets TrainRepo holds already (a Done tapped while this one routed).
     * Runs inside the store's lock, so two quick sets never share an index.
     */
    private fun reserveSetIndex(rec: Utterance): Utterance {
        val f = rec.final ?: return rec
        if (f.destination != Destination.HEALTH_SET) return rec
        val ex = f.payload.str("exercise_id") ?: return rec
        val first = f.payload.int("set_index") ?: return rec
        val count = (f.payload.int("sets") ?: 1).coerceIn(1, SetRoute.MAX_SETS)
        val start = freeIndex(ex, rec.localDate, first, count, rec.utteranceId)
        if (start == first) return rec
        return rec.copy(final = f.copy(payload = JsonObject(f.payload + ("set_index" to JsonPrimitive(start)))))
    }

    /**
     * The first index from [wanted] whose [count] indexes no other set of
     * [exerciseId] on [localDate] holds: routed and not filed (other than
     * [except]), or already in TrainRepo. Call inside the store's lock.
     */
    private fun freeIndex(exerciseId: String, localDate: String, wanted: Int, count: Int, except: String?): Int {
        val taken = HashSet<Int>(filer.loggedIndexes(exerciseId, localDate))
        for (o in store.records()) {
            if (o.utteranceId == except || o.localDate != localDate) continue
            val of = o.final ?: continue
            if (of.destination != Destination.HEALTH_SET || of.payload.str("exercise_id") != exerciseId) continue
            if (o.filed.state != FiledState.PENDING || o.filed.via != FiledVia.NONE) continue
            val oi = of.payload.int("set_index") ?: continue
            for (i in oi until oi + (of.payload.int("sets") ?: 1).coerceIn(1, SetRoute.MAX_SETS)) taken += i
        }
        var start = wanted
        while ((start until start + count).any { it in taken }) start++
        return start
    }

    /**
     * The Train tab's Done (review round 2, finding 4): its set index comes
     * from the same reservation as a voice set. Under the store's lock it
     * takes [wanted] or the first index past every set of that exercise and
     * day routed but not filed (a voice set inside its undo window) or
     * already in TrainRepo, and [write] files the row inside that lock, so a
     * voice set routed meanwhile skips it too. Returns what [write] returns.
     */
    fun <T> reserveTapSet(exerciseId: String, localDate: String, wanted: Int, write: (Int) -> T): T =
        store.transaction { write(freeIndex(exerciseId, localDate, wanted, 1, null)) }

    /** Every clip uploads after its record op (short ones are kept as training audio, not transcribed). */
    private fun audioOps(c: Captured) = listOfNotNull(c.audio?.let { audioOpFor(store, c.utteranceId, it) })

    // ------------------------------------------------------------ card actions

    /**
     * The card composed on screen with its final route: shown turns true,
     * and an auto route's undo window starts now. Nothing was filed before
     * this. The placeholder ("Working out where this goes", state Heard) is
     * not the card he decides on: it marks nothing (finding 7).
     */
    suspend fun markShown(utteranceId: String) {
        val rec = withContext(io) {
            store.transaction {
                store.record(utteranceId)?.let { adoptRepeat(it) }
                store.update(utteranceId) { cur ->
                    if (RouteCard.state(cur, clock(), null) == CardState.Heard) null else RouteCard.shown(cur)
                }
            }
        } ?: return
        bump()
        if (windowCanStart(rec)) startWindow(rec)
    }

    private fun windowCanStart(rec: Utterance) =
        RouteCard.isAutoRoute(rec) && rec.shown && rec.filed.state == FiledState.PENDING &&
            rec.filed.via == FiledVia.NONE && !deadlines.containsKey(rec.utteranceId)

    private suspend fun startWindow(rec: Utterance) {
        val uid = rec.utteranceId
        val windowS = withContext(io) { store.config().undoWindowS }.coerceAtLeast(0)
        val deadline = clock().plusSeconds(windowS.toLong())
        deadlines[uid] = deadline
        val health = isHealth(rec.final?.destination)
        if (!health) fileNow(uid, notBefore = deadline)
        timers[uid] = scope.launch {
            delay(windowS * 1000L)
            timers.remove(uid)
            if (health) fileNow(uid, notBefore = null) else bump()
        }
    }

    /**
     * Undo on an Auto, NeedsTap or Ask card: nothing leaves the phone. False
     * when it already left. On an Unconfirmed card the lost call leaves the
     * outbox (it can no longer block anything) and the record and card say
     * the first filing may have landed (finding 11). A set it held on the
     * Train confirm card leaves that card (finding 9). A whole-session log
     * past its window is undone on the phone or on the server ([undoSession]).
     */
    suspend fun undo(utteranceId: String): Boolean {
        val how = withContext(io) { store.transaction { undoSession(utteranceId) } }
        if (how != null) {
            timers.remove(utteranceId)?.cancel()
            deadlines.remove(utteranceId)
            bump()
            if (how == RepeatUndo.UNDOING) scope.launch {
                // Now when there is a network; the sync worker (enqueued by the filer) does the same otherwise.
                withContext(io) { filer.syncTraining() }
                reconcile()
            }
            return true
        }
        var closed = false
        val ok = withContext(io) {
            store.transaction {
                val rec = store.record(utteranceId) ?: return@transaction false
                val st = RouteCard.state(rec, clock(), deadlines[utteranceId])
                if (st == CardState.Unconfirmed) {
                    store.dropUnconfirmed(utteranceId)
                    filer.cancel(utteranceId)
                    store.putCardNote(utteranceId, MAY_HAVE_LANDED)
                    store.update(utteranceId) { cur ->
                        RouteCard.undo(cur, store.nowText()).let { it.copy(filed = it.filed.copy(error = MAY_HAVE_LANDED)) }
                    }
                    return@transaction true
                }
                if (st != CardState.Auto && st != CardState.NeedsTap && st != CardState.Ask) return@transaction false
                if (!filer.cancel(utteranceId)) return@transaction false
                // A held conflict may be the server's answer to a log that was sent: it stored nothing.
                val refused = utteranceId in filer.heldConflicts()
                filer.clearRepeatConflictsForUtterance(utteranceId)
                closed = filer.closeSetCard(utteranceId)
                store.update(utteranceId) { RouteCard.undo(it, store.nowText(), if (refused) RouteCard.NOT_LOGGED else null) }
                true
            }
        }
        if (ok) {
            timers.remove(utteranceId)?.cancel()
            deadlines.remove(utteranceId)
            asks.remove(utteranceId)
        }
        if (closed) { setCardClosed(utteranceId); _events.tryEmit(CaptureEvent.SetCardClosed(listOf(utteranceId))) }
        bump()
        return ok
    }

    /**
     * The undo of a whole-session log that left its window (review round 1,
     * finding 1). Not sent yet: its outbox line is gone and the record is
     * undone. Maybe sent: the server undo is queued, and the record stays as
     * it is until the server answers ([view] says Undoing from the outbox, so
     * a restart says the same). Null when [utteranceId] is no such log. Call
     * inside the store's lock.
     */
    private fun undoSession(utteranceId: String): RepeatUndo? {
        val rec = adoptRepeat(store.record(utteranceId) ?: return null)
        if (rec.final?.destination != Destination.HEALTH_SESSION_REPEAT || rec.filed.via != FiledVia.TRAINING) return null
        if (rec.filed.state != FiledState.PENDING && rec.filed.state != FiledState.LANDED) return null
        val how = filer.undoRepeat(rec.filed.ref ?: return null)
        if (how != RepeatUndo.UNDOING) store.update(utteranceId) { RouteCard.undo(it, store.nowText(), undoWords(how)) }
        return how
    }

    /** Name the queued repeat on a record that lost it (killed between the outbox write and the record of it). */
    private fun adoptRepeat(rec: Utterance): Utterance {
        val f = filer.queuedRepeat(rec) ?: return rec
        return store.update(rec.utteranceId) { it.copy(filed = f) } ?: rec
    }

    /** Keep the voice card in step when he answers its conflict on the Train tab. */
    suspend fun onRepeatConflictResolved(utteranceId: String?, replaced: Boolean, repeatId: String? = null) {
        val uid = utteranceId ?: return
        withContext(io) {
            store.update(uid) { cur ->
                val waits = cur.filed.state == FiledState.PENDING && (cur.filed.via == FiledVia.NONE || cur.filed.ref == repeatId)
                if (cur.final?.destination != Destination.HEALTH_SESSION_REPEAT || !waits) null
                else if (replaced && repeatId != null) {
                    cur.copy(filed = Filed(FiledState.PENDING, FiledVia.TRAINING, repeatId, null, null, store.nowText()))
                } else {
                    RouteCard.undo(cur, store.nowText(), RouteCard.NOT_LOGGED)
                }
            }
        }
        bump()
    }

    /** Keep the voice card in step when he sends its refused log again on the Train tab: queued under [repeatId] now. */
    suspend fun onRepeatSentAgain(utteranceId: String?, refusedId: String, repeatId: String) {
        val uid = utteranceId ?: return
        withContext(io) {
            store.update(uid) { cur ->
                if (cur.final?.destination != Destination.HEALTH_SESSION_REPEAT || cur.filed.ref != refusedId) null
                else cur.copy(filed = Filed(FiledState.PENDING, FiledVia.TRAINING, repeatId, null, null, store.nowText()))
            }
        }
        bump()
    }

    /**
     * Send to GPU on a "Could not make out words" card: the clip uploads (its
     * op was held) and files as a dictation for [projectId], the project he
     * picked when the card asked.
     */
    suspend fun sendToGpu(utteranceId: String, projectId: String): Boolean {
        withContext(io) {
            store.transaction {
                val rec = store.record(utteranceId) ?: return@transaction
                val a = rec.audio ?: return@transaction
                val file = store.audioFile(a.audioId)
                val queued = store.ops().any { it.utteranceId == utteranceId && it.kind == OpKind.AUDIO }
                if (!queued && file.exists()) {
                    store.enqueue(audioOpFor(store, utteranceId, CapturedAudio(a.audioId, file.name, a.sha256, a.bytes, a.durationMs)))
                }
            }
        }
        return answer(utteranceId, Destination.PROJECT_DICTATION, projectId)
    }

    /** Drop: Undo, and the clip is deleted with its upload (only by his tap). */
    suspend fun drop(utteranceId: String): Boolean {
        if (!undo(utteranceId)) return false
        withContext(io) {
            store.transaction {
                store.cancelAudio(utteranceId)
                val a = store.record(utteranceId)?.audio
                if (a != null && store.ops().none { it.utteranceId == utteranceId && it.kind == OpKind.AUDIO }) {
                    store.audioFile(a.audioId).delete()
                }
            }
        }
        bump()
        return true
    }

    /**
     * He chose another destination (Re-route) or answered an ask ([kind]
     * answer). A filing op still queued is cancelled; the new destination
     * files at once (his tap). A correction after the first item left is
     * recorded and files too: the card says the first item stays. A whole
     * session is the exception: the chip names no day and no letter, so the
     * card shows both (or asks) and waits for his tap (review round 1, finding 2).
     */
    suspend fun reroute(
        utteranceId: String,
        destination: String,
        projectId: String? = null,
        kind: String = CorrectionKind.REROUTE,
    ): Boolean {
        val toRepeat = destination == Destination.HEALTH_SESSION_REPEAT
        var closed = false
        var ask: String? = null
        val next = withContext(io) {
            store.transaction {
                val rec = adoptRepeat(store.record(utteranceId) ?: return@transaction null)
                // Its undo is on the way to the server: the card waits for that answer first.
                if (rec.filed.ref != null && rec.filed.ref in filer.undoingRepeats()) return@transaction null
                val st = RouteCard.state(rec, clock(), deadlines[utteranceId])
                var mayHaveLanded = false
                val left = when (st) {
                    CardState.Landed -> true
                    CardState.Unconfirmed -> {
                        // The lost call leaves the outbox head, so the replacement can file (finding 11).
                        store.dropUnconfirmed(utteranceId)
                        filer.cancel(utteranceId)
                        mayHaveLanded = true
                        true
                    }
                    CardState.Failed, CardState.Undone, CardState.Heard -> false
                    else -> rec.filed.via == FiledVia.TRAINING || !filer.cancel(utteranceId)
                }
                if (rec.filed.via == FiledVia.NONE) closed = filer.closeSetCard(utteranceId)
                filer.clearRepeatConflictsForUtterance(utteranceId)
                if (mayHaveLanded) store.putCardNote(utteranceId, MAY_HAVE_LANDED)
                val config = store.config()
                val day = LocalDate.parse(rec.localDate)
                // A Floor action re-reads what he SAID (round 3, finding 1): the selection is the one his
                // utterance carried when it was routed (its item_key), never the card selected now.
                val routedFloor = rec.route.output?.takeIf { it.destination == Destination.FLOOR_ACTION }?.payload
                val heldKey = routedFloor?.str("item_key")
                val input = RouteInput(rec.transcript.text, rec.screen, rec.kind, config, day,
                    heldKey?.let { routedFloor.str("item_words") }, heldKey)
                val payload = correctedPayload(rec, destination, projectId, input, routedFloor)
                val project = if (destination == Destination.PROJECT_NOTE || destination == Destination.PROJECT_DICTATION) projectId else null
                if (left) late += utteranceId else late -= utteranceId
                if (toRepeat && payload.str("local_date") == null) {
                    ask = SessionRepeatGrammar.spoken(rec.transcript.text, day).ask ?: SessionRepeatGrammar.ASK_WHICH_DAY
                }
                store.update(utteranceId) { cur ->
                    RouteCard.corrected(cur, kind, destination, project, payload, store.nowText())
                        .let { if (mayHaveLanded) it.copy(filed = it.filed.copy(error = MAY_HAVE_LANDED)) else it }
                        .let { if (ask != null) asking(it) else it }
                }
            }
        } ?: return false
        timers.remove(utteranceId)?.cancel()
        deadlines.remove(utteranceId)
        asks.remove(utteranceId)
        repeatNotes.remove(utteranceId)
        ask?.let { asks[utteranceId] = it }
        if (closed) { setCardClosed(utteranceId); _events.tryEmit(CaptureEvent.SetCardClosed(listOf(utteranceId))) }
        bump()
        if (!toRepeat) fileTapped(next) else if (ask == null) previewHeld(next)
        return true
    }

    /** The preview of a repeat a chip chose: the day, the letter and any conflict on the card that waits for his tap. */
    private suspend fun previewHeld(rec: Utterance) {
        val uid = rec.utteranceId
        val payload = rec.final?.payload ?: return
        withContext(io) {
            val plan = planRepeat(rec.transcript.text, LocalDate.parse(rec.localDate), payload)
            store.transaction {
                // He may have filed, dropped or re-routed it while the preview was out.
                val cur = store.record(uid) ?: return@transaction
                if (cur.correction != rec.correction || cur.filed.via != FiledVia.NONE || cur.filed.state != FiledState.PENDING) {
                    return@transaction
                }
                if (plan.ask != null) {
                    asks[uid] = plan.ask
                    store.update(uid) { asking(it) }
                    return@transaction
                }
                plan.note?.let { repeatNotes[uid] = it }
                val shown = JsonObject(payload + plan.payload)
                if (shown != payload) store.update(uid) { c -> c.copy(final = c.final?.copy(payload = shown)) }
                plan.conflict?.let { c -> filer.holdConflict(store.record(uid) ?: return@let, c) }
            }
        }
        bump()
    }

    /** [rec] back to an ask card: nothing is filed from it as it stands. */
    private fun asking(rec: Utterance): Utterance = rec.copy(final = null, route = rec.route.copy(mode = RouteMode.ASK))

    /**
     * The payload a correction to [destination] files.
     *  - A project note (to another project, or back to a note) reuses the
     *    note text the record holds, exactly the text that was first sent
     *    under this utterance id, never one rebuilt from the transcript: the
     *    GPU refuses different text under the same id (round 3, finding 5).
     *  - A Floor action re-reads his original words; when they start with no
     *    Floor verb (the model routed them), the routed payload stands,
     *    without the target it resolved then.
     *  - Anything else is built from his words (RulesRouter.payloadFor).
     */
    private fun correctedPayload(
        rec: Utterance,
        destination: String,
        projectId: String?,
        input: RouteInput,
        routedFloor: JsonObject?,
    ): JsonObject {
        if (destination == Destination.PROJECT_NOTE) {
            storedNoteText(rec)?.let { text -> return buildJsonObject { put("text", text) } }
        }
        val (payload, _) = rules.payloadFor(destination, rec.transcript.text, projectId, input, grammarContext(), rec.audio != null)
        if (destination == Destination.FLOOR_ACTION && payload.str("action") == null && routedFloor != null) {
            return JsonObject(routedFloor - "target")
        }
        return payload
    }

    suspend fun answer(utteranceId: String, destination: String, projectId: String? = null): Boolean =
        reroute(utteranceId, destination, projectId, CorrectionKind.ANSWER)

    /**
     * His tap on a NeedsTap card: file what the router proposed, as it stands.
     * [replace]: the button he tapped said it replaces the session its day
     * holds. A card whose day holds another session files on that button only;
     * the permission is never stored before the tap (review round 1, finding 3).
     */
    suspend fun confirm(utteranceId: String, replace: Boolean = false): Boolean {
        val rec = withContext(io) { store.transaction { store.record(utteranceId)?.let { adoptRepeat(it) } } } ?: return false
        if (RouteCard.state(rec, clock(), deadlines[utteranceId]) != CardState.NeedsTap) return false
        val conflict = withContext(io) { utteranceId in filer.heldConflicts() }
        if (conflict && !replace) { bump(); return false }
        fileTapped(rec, replaceSession = conflict)
        return true
    }

    private suspend fun fileTapped(rec: Utterance, replaceSession: Boolean = false) {
        val f = rec.final ?: return
        if (f.destination == Destination.HEALTH_SET) {
            val v = SetRoute.values(f.payload, grammarContext())
            if (v == null || !SetRoute.complete(v, grammarContext())) {
                openSetCard(rec)
                return
            }
        }
        fileNow(rec.utteranceId, notBefore = null, replaceSession = replaceSession)
    }

    /** His Retry on an unconfirmed door call (D7): the op is queued again and the record says pending. */
    suspend fun retry(utteranceId: String): Boolean {
        val ok = withContext(io) {
            val op = store.ops().firstOrNull {
                it.utteranceId == utteranceId && it.kind == OpKind.DOOR && it.state == OpState.UNCONFIRMED
            } ?: return@withContext false
            if (!store.retry(op.opId)) return@withContext false
            store.update(utteranceId) { RouteCard.filed(it, it.filed.copy(state = FiledState.PENDING, error = null)) }
            true
        }
        bump()
        return ok
    }

    /**
     * Accept on the own card of the set [utteranceId] routed (round 3,
     * finding 3): exactly that set is written (Filer.acceptSetCard, with the
     * card's values as he left them) and exactly that record names it, in
     * one step. Returns the set id; null when the record no longer waits for
     * the card (undone, re-routed, filed) or the values would be refused.
     */
    suspend fun acceptSetCard(utteranceId: String, values: SetValues): String? {
        val setId = withContext(io) {
            store.transaction {
                val rec = store.record(utteranceId) ?: return@transaction null
                if (!waitsOnSetCard(rec)) return@transaction null
                val id = filer.acceptSetCard(rec, values) ?: return@transaction null
                store.update(utteranceId) { it.copy(filed = Filed(FiledState.PENDING, FiledVia.TRAINING, id, null, null, store.nowText())) }
                id
            }
        }
        if (setId != null) setCardClosed(utteranceId)
        bump()
        return setId
    }

    /** Cancel on the own card of the set [utteranceId] routed: its parse rows go as discarded and the record is undone. */
    suspend fun cancelSetCard(utteranceId: String): Boolean {
        val ok = withContext(io) {
            store.transaction {
                val rec = store.record(utteranceId)
                val had = filer.discardSetCard(utteranceId)
                if (rec != null && waitsOnSetCard(rec)) store.update(utteranceId) { RouteCard.undo(it, store.nowText()) }
                had
            }
        }
        setCardClosed(utteranceId)
        bump()
        return ok
    }

    /**
     * "Open set card" on [utteranceId]'s route card: the Train tab shows that
     * set's own card. A card missing from disk (a restart between the route
     * and the draft write) is rebuilt from the stored payload first.
     */
    suspend fun showSetCard(utteranceId: String) {
        val rec = withContext(io) { store.record(utteranceId) } ?: return
        if (!waitsOnSetCard(rec)) return
        openSetCard(rec)
    }

    /** The own card of the set [utteranceId] routed, rebuilt from its stored payload when it went missing. */
    suspend fun setCardDraft(utteranceId: String): com.ouroboros.ring.train.DraftRecord? = withContext(io) {
        filer.setCard(utteranceId) ?: store.record(utteranceId)?.takeIf { waitsOnSetCard(it) }?.let { rec ->
            filer.openSetCard(rec, setValuesOf(rec))
            filer.setCard(utteranceId)
        }
    }

    /** The Train tab closed [utteranceId]'s card (or it was resolved): it is no longer the one to show. */
    fun setCardClosed(utteranceId: String) {
        _setCard.compareAndSet(utteranceId, null)
    }

    /** A set route that waits for his tap on its own Train card: pending, not filed, and not one that files itself. */
    private fun waitsOnSetCard(rec: Utterance): Boolean {
        val f = rec.final ?: return false
        if (f.destination != Destination.HEALTH_SET) return false
        if (rec.filed.state != FiledState.PENDING || rec.filed.via != FiledVia.NONE) return false
        if (!RouteCard.isAutoRoute(rec)) return true
        // An auto route whose payload is not complete waits on the card too (routeStored).
        val v = SetRoute.values(f.payload, grammarContext())
        return v == null || !SetRoute.complete(v, grammarContext())
    }

    private fun setValuesOf(rec: Utterance): SetValues =
        rec.final?.payload?.let { SetRoute.values(it, grammarContext()) } ?: SetValues()

    /** The Train tab's own confirm card accepted a set: a record whose utterance id is among [parseIds] names the set. */
    suspend fun trainCardAccepted(setId: String, parseIds: List<String>) {
        withContext(io) {
            for (pid in parseIds.distinct()) {
                store.update(pid) { rec ->
                    // An undone or re-routed set stays as he left it.
                    if (rec.final?.destination != Destination.HEALTH_SET || rec.filed.via != FiledVia.NONE ||
                        rec.filed.state != FiledState.PENDING) null
                    else rec.copy(filed = Filed(FiledState.PENDING, FiledVia.TRAINING, setId, null, null, store.nowText()))
                }
            }
        }
        bump()
    }

    /** The Train confirm card was cancelled: the sets it held are undone. */
    suspend fun trainCardCancelled(parseIds: List<String>) {
        withContext(io) {
            for (pid in parseIds.distinct()) {
                store.update(pid) { rec ->
                    if (rec.final?.destination != Destination.HEALTH_SET || rec.filed.via != FiledVia.NONE ||
                        rec.filed.state != FiledState.PENDING) null
                    else RouteCard.undo(rec, store.nowText())
                }
            }
        }
        bump()
    }

    /** File [utteranceId]'s final destination now; [notBefore] for door and dictation ops. */
    private suspend fun fileNow(utteranceId: String, notBefore: Instant?, replaceSession: Boolean = false) {
        var openCard: String? = null
        withContext(io) {
            store.transaction {
                val rec = store.record(utteranceId) ?: return@transaction
                if (rec.filed.state != FiledState.PENDING || rec.filed.via != FiledVia.NONE || rec.final == null) return@transaction
                when (val o = filer.file(rec, notBefore, replaceSession)) {
                    is FileOutcome.Done -> store.update(utteranceId, o.ops) { it.copy(filed = o.filed) }
                    is FileOutcome.SetCard -> openCard = utteranceId
                    is FileOutcome.Ask -> {
                        asks[utteranceId] = o.line
                        store.update(utteranceId) { asking(it) }
                    }
                    is FileOutcome.Failed -> store.update(utteranceId) {
                        it.copy(filed = Filed(FiledState.FAILED, FiledVia.NONE, null, null, o.error, store.nowText()))
                    }
                }
                Unit
            }
        }
        openCard?.let { announceSetCard(it) }
        bump()
    }

    /** Write (or keep) the set's own card and tell the Train tab to show exactly that card. */
    private suspend fun openSetCard(rec: Utterance) {
        withContext(io) { filer.openSetCard(rec, setValuesOf(rec)) }
        announceSetCard(rec.utteranceId)
    }

    private fun announceSetCard(utteranceId: String) {
        _setCard.value = utteranceId
        _events.tryEmit(CaptureEvent.OpenSetCard(utteranceId))
    }

    // ------------------------------------------------------------ app start and polling

    /**
     * App start: re-arm the undo windows from the stored records. An auto
     * route whose ops are queued keeps its not_before; one shown but not
     * filed (the process died in its window) gets a fresh window, so he can
     * still undo it. Then the training half of filed.state is brought up to date.
     */
    suspend fun restore() {
        // A recording the last process did not finish is filed first, so its card is there too.
        withContext(io) { RecordingRecovery(store, zone, versionCode).recover() }
        // An utterance stored but never routed (the process died while routing) is routed again now;
        // no card stays at "Working out where this goes" after a restart (review round 2, finding 3).
        val heard = withContext(io) { store.records() }
            .filter { RouteCard.state(it, clock(), null) == CardState.Heard && it.utteranceId !in routing }
        for (rec in heard) {
            if (!routing.add(rec.utteranceId)) continue
            try { routeStored(rec.utteranceId) } finally { routing -= rec.utteranceId }
        }
        // A set route waiting for his tap whose own card is missing (the process died between the saved
        // route and the draft write) gets its card back from the stored payload, so "Open set card"
        // always opens that set (round 3, finding 3).
        withContext(io) {
            for (rec in store.records()) {
                if (waitsOnSetCard(rec) && filer.setCard(rec.utteranceId) == null) filer.openSetCard(rec, setValuesOf(rec))
            }
        }
        // A whole-session log already queued is past its window: no 10 seconds open for it again.
        val recs = withContext(io) { store.transaction { store.records().map { adoptRepeat(it) } } }
        val ops = withContext(io) { store.ops() }
        for (rec in recs) {
            if (!RouteCard.isAutoRoute(rec) || rec.filed.state != FiledState.PENDING) continue
            val uid = rec.utteranceId
            if (rec.filed.via != FiledVia.NONE) {
                ops.filter { it.utteranceId == uid && (it.kind == OpKind.DOOR || it.kind == OpKind.DICTATION) }
                    .mapNotNull { it.notBefore?.let { nb -> runCatching { Instant.parse(nb) }.getOrNull() } }
                    .maxOrNull()?.let { deadlines[uid] = it }
                continue
            }
            if (windowCanStart(rec)) startWindow(rec)
        }
        reconcile()
        bump()
    }

    /**
     * Training rows that left TrainRepo's outbox are landed; refused ones
     * failed; a 409 conflict returns to a visible tap card (with no permission
     * to replace on the record: the held conflict makes the card ask for it);
     * an undone whole-session log is undone once its undo is settled.
     */
    suspend fun reconcile() {
        var changed = false
        withContext(io) {
            for (seen in store.records()) {
                val repeat = seen.final?.destination == Destination.HEALTH_SESSION_REPEAT
                if (!repeat && seen.filed.via != FiledVia.TRAINING) continue
                val hit = store.transaction {
                    val rec = store.record(seen.utteranceId) ?: return@transaction false
                    (if (repeat) settleRepeat(rec) else null) ?: filer.reconcile(rec, store.nowText())?.let { f ->
                        store.update(rec.utteranceId) { RouteCard.filed(it, f) }
                    } != null
                }
                if (hit) changed = true
            }
        }
        // The undo of a whole-session log shows from the outbox, not from the record: look when that moved.
        val undoing = withContext(io) { filer.undoingRepeats() }
        if (undoing != lastUndoing) { lastUndoing = undoing; changed = true }
        val blocked = withContext(io) { filer.blockedRepeats() }
        if (blocked != lastBlocked) { lastBlocked = blocked; changed = true }
        if (changed) bump()
    }

    @Volatile private var lastUndoing: Set<String> = emptySet()
    @Volatile private var lastBlocked: Map<String, String> = emptyMap()

    /** The whole-session half of [reconcile], inside the store's lock: true when the record changed, null when not. */
    private fun settleRepeat(rec: Utterance): Boolean? {
        val uid = rec.utteranceId
        if (filer.queuedRepeat(rec) != null) { adoptRepeat(rec); return true }
        val ref = rec.filed.ref?.takeIf { rec.filed.via == FiledVia.TRAINING } ?: return null
        // Sent again after a refusal, and the process died before the record said so.
        if (filer.sentAgain(rec)) {
            store.update(uid) { it.copy(filed = Filed(FiledState.PENDING, FiledVia.TRAINING, ref, null, null, store.nowText())) }
            return true
        }
        filer.settledUndos()[ref]?.let { how ->
            store.update(uid) { RouteCard.undo(it, store.nowText(), undoWords(how)) }
            return true
        }
        filer.repeatConflict(rec) ?: return null
        store.update(uid) { it.copy(route = it.route.copy(mode = RouteMode.TAP), filed = Filed.PENDING_NONE) }
        return true
    }

    /** Plain preview line for a whole-session repeat card (source sets and any needs_load warning). */
    fun previewLine(utteranceId: String): String? = repeatNotes[utteranceId]

    // ------------------------------------------------------------ cards

    /** Reads files: call it (and [cards]) off the main thread. */
    fun card(utteranceId: String): CardView? = store.record(utteranceId)?.let {
        view(it, store.config().undoWindowS, store.dictations()[utteranceId], store.cardNotes()[utteranceId], RepeatFacts.of(filer))
    }

    /** What the training files say about whole-session logs, read once per pass over the cards. */
    private class RepeatFacts(
        val conflicts: Map<String, PendingRepeatConflict>,
        val undoing: Set<String>,
        val refusedUndos: Map<String, String>,
        val blocked: Map<String, String>,
    ) {
        companion object {
            fun of(filer: Filer) = RepeatFacts(filer.heldConflicts(), filer.undoingRepeats(), filer.refusedUndos(), filer.blockedRepeats())
        }
    }

    /**
     * The newest cards, newest first. Ordered by the store's sequence (the
     * order utterances were first stored), never by `at`, which keeps whole
     * seconds: two utterances in the same second still put the newer one in
     * the pinned slot (review round 2, improvement).
     */
    fun cards(limit: Int = 20): List<CardView> {
        val windowS = store.config().undoWindowS
        val dict = store.dictations()
        val notes = store.cardNotes()
        val repeats = RepeatFacts.of(filer)
        return store.records()
            .asReversed()
            .take(limit)
            .map { view(it, windowS, dict[it.utteranceId], notes[it.utteranceId], repeats) }
    }

    private fun view(
        rec: Utterance,
        windowS: Int,
        d: com.ouroboros.ring.bigbrain.DictationStatus?,
        savedNote: String?,
        repeats: RepeatFacts,
    ): CardView {
        val ref = rec.filed.ref?.takeIf { rec.filed.via == FiledVia.TRAINING }
        val undoing = ref != null && ref in repeats.undoing
        val conflict = repeats.conflicts[rec.utteranceId]?.takeIf {
            rec.final?.destination == Destination.HEALTH_SESSION_REPEAT && rec.filed.via == FiledVia.NONE && rec.filed.state == FiledState.PENDING
        }
        val undoRefused = if (undoing) null else ref?.let { repeats.refusedUndos[it] }
        val note = conflict?.plainMessage
            ?: undoRefused?.let { "The undo was refused, so this session is still logged: $it" }
            ?: ref?.let { repeats.blocked[it] }?.let { "Not going through. $it" }
            ?: savedNote
        val v = RouteCard.view(
            rec, clock(), deadlines[rec.utteranceId], windowS,
            firstItemStays = rec.utteranceId in late && note != MAY_HAVE_LANDED,
            note = note,
            dictationState = d?.state,
            requestIds = if (d?.requestsState == com.ouroboros.ring.bigbrain.RequestsState.DONE) d.requestIds else emptyList(),
            undoing = undoing,
            replaces = conflict != null,
        )
        val ask = asks[rec.utteranceId]
        return if (ask != null && v.state == CardState.Ask) v.copy(askLine = ask) else v
    }

    /** The undo deadline of an auto route once its window started. */
    fun deadline(utteranceId: String): Instant? = deadlines[utteranceId]

    private fun bump() { _version.value = _version.value + 1 }

    companion object {
        /** On the record and the card when a lost call was undone or re-routed (finding 11). */
        const val MAY_HAVE_LANDED = RouteCard.MAY_HAVE_LANDED

        /** What the record of an undone whole-session log says of how it ended (RouteCard.undoneLine). */
        private fun undoWords(how: RepeatUndo): String? = when (how) {
            RepeatUndo.TAKEN_BACK -> RouteCard.TAKEN_BACK
            RepeatUndo.NOT_LOGGED -> RouteCard.NOT_LOGGED
            RepeatUndo.NOT_SENT, RepeatUndo.UNDOING -> null
        }

        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull

        /**
         * The note text this record holds as a project note: its final route's
         * (what was filed), else the router's (a note re-routed elsewhere and
         * now back). Null when it was never a project note.
         */
        fun storedNoteText(rec: Utterance): String? =
            rec.final?.takeIf { it.destination == Destination.PROJECT_NOTE }?.payload?.str("text")?.takeIf { it.isNotBlank() }
                ?: rec.route.output?.takeIf { it.destination == Destination.PROJECT_NOTE }?.payload?.str("text")?.takeIf { it.isNotBlank() }
        private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toInt()

        private fun isHealth(d: String?) =
            d == Destination.HEALTH_SET || d == Destination.HEALTH_DAY ||
                d == Destination.HEALTH_NOTE || d == Destination.HEALTH_SESSION_REPEAT

        @Volatile private var instance: CaptureController? = null

        /** The one controller of the app. */
        fun get(context: Context): CaptureController =
            instance ?: synchronized(this) { instance ?: create(context.applicationContext).also { instance = it } }

        /** The controller when it exists (the dictation service's Stop). */
        fun peek(): CaptureController? = instance

        private fun create(app: Context): CaptureController {
            val store = CaptureSyncWorker.store(app)
            val train = TrainSyncWorker.repo(app)
            val ctx = { trainContext(train, LocalDate.now()) }
            val screens = ScreenVoices()
            val rules = RulesRouter(dueLetter = { d -> train.dueLetterFor(d) })
            val router = Router(
                screens = screens,
                rules = rules,
                gemma = { GemmaRouteLlm.orNull(app)?.let { GemmaRouter(it) } },
                grammarContext = ctx,
                recentProjects = { recentProjects(store) },
            )
            val filer = Filer(
                store = store,
                train = train,
                grammarContext = ctx,
                today = { train.cachedView(LocalDate.now()).today },
                onTrainAppend = { TrainSyncWorker.enqueue(app) },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            return CaptureController(
                store = store, router = router, filer = filer, screens = screens, rules = rules,
                grammarContext = ctx, scope = scope, versionCode = BuildConfig.VERSION_CODE,
                mic = Recorder(app, store.audioDir, scope), hooks = DictationService.hooks(app),
            )
        }

        /** The set grammar's context from the Train tab's cached plan for [date] and the sets logged so far. */
        fun trainContext(repo: TrainRepo, date: LocalDate, openExerciseId: String? = null): SetGrammar.Context {
            val exercises = repo.cachedView(date).today?.exercises.orEmpty()
            return SetParser.context(exercises, openExerciseId) { id ->
                val ex = exercises.firstOrNull { it.id == id } ?: return@context emptyList()
                repo.loggedFor(ex, date.toString()).map {
                    SetValues(id, it.setIndex, it.loadValue, it.unit, it.reps, it.distanceM, it.rir)
                }
            }
        }

        /** Project ids of his recent routes, newest first (the shortlist's second half). */
        fun recentProjects(store: CaptureStore): List<String> =
            store.records().asReversed().mapNotNull { it.final?.projectId }.distinct()
    }
}
