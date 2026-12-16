package com.ouroboros.ring.capture

import com.ouroboros.ring.bigbrain.AudioBody
import com.ouroboros.ring.bigbrain.CaptureStore
import com.ouroboros.ring.bigbrain.ContractJson
import com.ouroboros.ring.bigbrain.CorrectionKind
import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.DictationRequest
import com.ouroboros.ring.bigbrain.DoorBody
import com.ouroboros.ring.bigbrain.FiledState
import com.ouroboros.ring.bigbrain.FiledVia
import com.ouroboros.ring.bigbrain.Fixtures
import com.ouroboros.ring.bigbrain.OpKind
import com.ouroboros.ring.bigbrain.OpState
import com.ouroboros.ring.bigbrain.PhoneConfig
import com.ouroboros.ring.bigbrain.RecordingEntry
import com.ouroboros.ring.bigbrain.RecordingState
import com.ouroboros.ring.bigbrain.RouteMode
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.bigbrain.Screen
import com.ouroboros.ring.bigbrain.Utterance
import com.ouroboros.ring.bigbrain.UtteranceKind
import com.ouroboros.ring.bigbrain.decodeContract
import com.ouroboros.ring.bigbrain.encodeContract
import com.ouroboros.ring.route.CardState
import com.ouroboros.ring.route.Filer
import com.ouroboros.ring.route.RouteCard
import com.ouroboros.ring.route.RouteKit
import com.ouroboros.ring.route.Router
import com.ouroboros.ring.route.RulesRouter
import com.ouroboros.ring.health.PostResult
import com.ouroboros.ring.train.ComplianceBody
import com.ouroboros.ring.train.RepeatPreviewRequest
import com.ouroboros.ring.train.RepeatRequest
import com.ouroboros.ring.train.RepeatUndoRequest
import com.ouroboros.ring.train.SessionRepeatGrammar
import com.ouroboros.ring.train.SetLlm
import com.ouroboros.ring.train.SetsBody
import com.ouroboros.ring.train.TrainApi
import com.ouroboros.ring.train.TrainRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.ZoneOffset

/** backgroundScope holds the controller's timers; advanceTimeBy plus runCurrent runs them (advanceUntilIdle skips background work). */
@OptIn(ExperimentalCoroutinesApi::class)
class CaptureControllerTest {

    @get:Rule val tmp = TemporaryFolder()

    private val base = Instant.parse("2026-12-14T12:00:00Z")

    private class FakeSession(val mic: FakeMic) : MicSession {
        var dictation = false
        var stopped = false
        var result: MicResult? = null
        override fun stop() {
            stopped = true
            mic.listener!!.onEnded(result ?: MicResult(mic.lastText, LANGUAGE, null, "recognizer_only"))
        }
        override fun toDictation() { dictation = true }
    }

    private class FakeMic : Mic {
        var listener: MicListener? = null
        var session: FakeSession? = null
        val starts = mutableListOf<Boolean>()
        var lastText = ""
        override fun start(dictation: Boolean, listener: MicListener): MicSession {
            this.listener = listener
            starts += dictation
            return FakeSession(this).also { session = it }
        }
        fun partial(t: String) { lastText = t; listener!!.onPartial(t) }
        fun final(t: String) { lastText = t; listener!!.onFinal(t) }
    }

    private class FakeHooks : DictationHooks {
        val started = mutableListOf<Instant>()
        var ended = 0
        override fun started(at: Instant) { started += at }
        override fun ended() { ended++ }
    }

    private class Kit(
        val controller: CaptureController,
        val store: CaptureStore,
        val train: TrainRepo,
        val mic: FakeMic,
        val hooks: FakeHooks,
        val screens: ScreenVoices,
    )

    private fun TestScope.kit(
        config: PhoneConfig = RouteKit.config,
        llm: SetLlm? = null,
        trainApi: TrainApi = RouteKit.NoServer,
    ): Kit {
        val clock = { base.plusMillis(testScheduler.currentTime) }
        val store = CaptureStore(File(tmp.root, "capture"), clock)
        store.saveConfig(PhoneConfig.serializer().encodeContract(config))
        val train = TrainRepo(tmp.root, trainApi, clock)
        val screens = ScreenVoices()
        val ctx = { RouteKit.ctx() }
        val rules = RulesRouter(dueLetter = { d -> train.dueLetterFor(d) })
        val router = Router(screens, rules, { llm?.let { com.ouroboros.ring.route.GemmaRouter(it, clock) } }, ctx, clock = clock)
        val filer = Filer(store, train, ctx)
        val mic = FakeMic()
        val hooks = FakeHooks()
        val c = CaptureController(
            store = store, router = router, filer = filer, screens = screens, rules = rules,
            grammarContext = ctx, scope = backgroundScope, io = UnconfinedTestDispatcher(testScheduler),
            clock = clock, zone = { ZoneOffset.UTC }, versionCode = 7, mic = mic, hooks = hooks,
        )
        return Kit(c, store, train, mic, hooks, screens)
    }

    private fun said(t: String, screen: Screen = RouteKit.capture, kind: String = UtteranceKind.SHORT, audio: CapturedAudio? = null) =
        Captured(startedAt = base, screen = screen, kind = kind, transcript = t, audio = audio)

    private fun Kit.doorOps(uid: String) = store.ops().filter { it.utteranceId == uid && it.kind == OpKind.DOOR }
    private fun Kit.filingOps(uid: String) =
        store.ops().filter { it.utteranceId == uid && (it.kind == OpKind.DOOR || it.kind == OpKind.DICTATION) }
    private fun Kit.recordRevs(uid: String) = store.ops().filter { it.utteranceId == uid && it.kind == OpKind.RECORD }
        .map { (it.body["rev"] as JsonPrimitive).content.toInt() }

    @Test fun the_transcript_is_stored_before_routing_and_shown_waits_for_the_card() = runTest {
        val k = kit()
        val audio = CapturedAudio("0b9d6a52-1c7f-4e0e-8a55-3f1f1c9e2d01", "0b9d6a52-1c7f-4e0e-8a55-3f1f1c9e2d01.wav", "ab", 262188, 8192)
        val c = said("remind me to call the accountant tomorrow", audio = audio)
        var seenBeforeRouting: Utterance? = null
        k.screens.register("capture", ScreenVoice { seenBeforeRouting = k.store.record(c.utteranceId); null })
        val rec = k.controller.onUtterance(c)!!
        val first = seenBeforeRouting!!
        assertEquals(1, first.rev)
        assertEquals("remind me to call the accountant tomorrow", first.transcript.text)
        assertEquals(RouterName.NONE, first.route.router)
        assertNull(first.final)
        assertFalse(first.shown)
        assertEquals("2026-12-14T12:00:00Z", first.at)
        assertEquals("2026-12-14", first.localDate)
        assertEquals(7, first.app.versionCode)
        assertEquals("android-on-device", first.transcript.recognizer)
        // The audio op follows the first record op, before any routing.
        val ops = k.store.ops().filter { it.utteranceId == c.utteranceId }
        assertEquals(listOf(OpKind.RECORD, OpKind.AUDIO, OpKind.RECORD), ops.map { it.kind })
        assertEquals(audio.fileName, ContractJson.decodeFromJsonElement(AudioBody.serializer(), ops[1].body).file)

        assertEquals(2, rec.rev)
        assertEquals(RouterName.RULES, rec.route.router)
        assertEquals(RouteMode.AUTO, rec.route.mode)
        assertEquals(Destination.TASK, rec.final!!.destination)
        assertFalse(rec.shown)
        assertTrue(k.doorOps(c.utteranceId).isEmpty())
        // Nothing is queued while the card has not composed, however long it waits.
        advanceTimeBy(60_000); runCurrent()
        assertTrue(k.doorOps(c.utteranceId).isEmpty())

        k.controller.markShown(c.utteranceId)
        val shown = k.store.record(c.utteranceId)!!
        assertTrue(shown.shown)
        assertEquals(listOf(1, 2, 3, 4), k.recordRevs(c.utteranceId))
        assertEquals(4, shown.rev) // rev 3 shown, rev 4 the door op queued (filed via door)
        assertEquals(FiledVia.DOOR, shown.filed.via)
        // Every rev has its record op; a second compose writes nothing.
        k.controller.markShown(c.utteranceId)
        assertEquals(4, k.store.record(c.utteranceId)!!.rev)
    }

    @Test fun an_auto_route_files_after_ten_seconds_and_not_before() = runTest {
        val k = kit()
        // A health item: TrainRepo is written by the controller's timer at the window's end.
        val day = k.controller.onUtterance(said("stretching done"))!!
        assertEquals(Destination.HEALTH_DAY, day.final!!.destination)
        assertEquals(RouteMode.AUTO, day.route.mode)
        k.controller.markShown(day.utteranceId)
        assertEquals(CardState.Auto, k.controller.card(day.utteranceId)!!.state)
        advanceTimeBy(9_999); runCurrent()
        assertTrue(k.train.pending().isEmpty())
        assertEquals(FiledVia.NONE, k.store.record(day.utteranceId)!!.filed.via)
        assertEquals(1, k.controller.card(day.utteranceId)!!.secondsLeft)
        advanceTimeBy(1); runCurrent()
        val ev = k.train.pending().mapNotNull { it.event }.single()
        assertEquals("stretch", ev.item)
        val filed = k.store.record(day.utteranceId)!!.filed
        assertEquals(FiledVia.TRAINING, filed.via)
        assertEquals(ev.eventId, filed.ref)
        assertEquals(CardState.Filing, k.controller.card(day.utteranceId)!!.state)

        // A door route: queued when shown, with not_before at the window's end.
        val task = k.controller.onUtterance(said("remind me to call the accountant tomorrow"))!!
        k.controller.markShown(task.utteranceId)
        val shownAt = base.plusMillis(testScheduler.currentTime)
        val op = k.doorOps(task.utteranceId).single()
        assertEquals(shownAt.plusSeconds(10).toString(), op.notBefore)
        assertFalse(op.due(shownAt.plusMillis(9_999)))
        assertTrue(op.due(shownAt.plusSeconds(10)))
        assertNull(k.store.claim(op.opId))
        advanceTimeBy(10_000); runCurrent()
        assertNotNull(k.store.claim(op.opId))
    }

    @Test fun a_destination_served_as_tap_never_auto_files() = runTest {
        val k = kit(RouteKit.configWith(Destination.TASK, RouteMode.TAP))
        val rec = k.controller.onUtterance(said("remind me to call the accountant tomorrow"))!!
        assertEquals(RouteMode.TAP, rec.route.mode)
        k.controller.markShown(rec.utteranceId)
        advanceTimeBy(120_000); runCurrent()
        assertTrue(k.filingOps(rec.utteranceId).isEmpty())
        assertEquals(CardState.NeedsTap, k.controller.card(rec.utteranceId)!!.state)
        // His tap files it at once.
        assertTrue(k.controller.confirm(rec.utteranceId))
        assertNull(k.doorOps(rec.utteranceId).single().notBefore)
        assertEquals(CorrectionKind.NONE, k.store.record(rec.utteranceId)!!.correction.kind)
    }

    @Test fun undo_inside_the_window_leaves_no_op_and_a_record_with_correction_undo() = runTest {
        val k = kit()
        val task = k.controller.onUtterance(said("remind me to call the accountant tomorrow"))!!
        k.controller.markShown(task.utteranceId)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(1, k.filingOps(task.utteranceId).size)
        assertTrue(k.controller.undo(task.utteranceId))
        assertTrue(k.filingOps(task.utteranceId).isEmpty())
        val rec = k.store.record(task.utteranceId)!!
        assertEquals(CorrectionKind.UNDO, rec.correction.kind)
        assertEquals(Destination.TASK, rec.correction.from!!.destination)
        assertEquals(FiledState.UNDONE, rec.filed.state)
        assertEquals(CardState.Undone, k.controller.card(task.utteranceId)!!.state)
        advanceTimeBy(60_000); runCurrent()
        assertTrue(k.store.ops().none { it.utteranceId == task.utteranceId && it.kind != OpKind.RECORD })

        // A health item undone in its window never reaches TrainRepo.
        val day = k.controller.onUtterance(said("stretching done"))!!
        k.controller.markShown(day.utteranceId)
        advanceTimeBy(3_000); runCurrent()
        assertTrue(k.controller.undo(day.utteranceId))
        advanceTimeBy(60_000); runCurrent()
        assertTrue(k.train.pending().isEmpty())
        // After the window there is nothing left to undo.
        val late = k.controller.onUtterance(said("stretching done"))!!
        k.controller.markShown(late.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        assertFalse(k.controller.undo(late.utteranceId))
        assertEquals(1, k.train.pending().mapNotNull { it.event }.size)
    }

    @Test fun reroute_cancels_the_first_op_and_files_the_second() = runTest {
        val k = kit()
        val note = k.controller.onUtterance(said("note for pusula call the accountant tomorrow about the Texas filing"))!!
        assertEquals(Destination.PROJECT_NOTE, note.final!!.destination)
        k.controller.markShown(note.utteranceId)
        assertEquals(OpKind.DICTATION, k.filingOps(note.utteranceId).single().kind)
        advanceTimeBy(4_000); runCurrent()
        assertTrue(k.controller.reroute(note.utteranceId, Destination.TASK))
        val ops = k.filingOps(note.utteranceId)
        assertEquals(listOf(OpKind.DOOR), ops.map { it.kind })
        assertNull(ops.single().notBefore)
        val body = ContractJson.decodeFromJsonElement(DoorBody.serializer(), ops.single().body)
        assertEquals("task_create", body.tool)
        assertEquals("2026-12-15", body.arguments["due"]!!.jsonPrimitive.content)
        assertEquals("Call the accountant about the Texas filing", body.arguments["title"]!!.jsonPrimitive.content)
        val rec = k.store.record(note.utteranceId)!!
        assertEquals(CorrectionKind.REROUTE, rec.correction.kind)
        assertEquals(Destination.PROJECT_NOTE, rec.correction.from!!.destination)
        assertEquals("pusula", rec.correction.from!!.projectId)
        assertEquals(Destination.TASK, rec.final!!.destination)
        assertEquals(FiledVia.DOOR, rec.filed.via)
        assertFalse(k.controller.card(note.utteranceId)!!.firstItemStays)
    }

    @Test fun a_correction_after_the_item_left_files_the_new_one_and_says_the_first_stays() = runTest {
        val k = kit()
        val day = k.controller.onUtterance(said("stretching done"))!!
        k.controller.markShown(day.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        assertTrue(k.controller.reroute(day.utteranceId, Destination.HEALTH_NOTE))
        val events = k.train.pending().mapNotNull { it.event }
        assertEquals(listOf("done", "note"), events.map { it.kind })
        assertTrue(k.controller.card(day.utteranceId)!!.firstItemStays)
    }

    @Test fun a_set_without_rir_opens_the_confirm_card() = runTest {
        val k = kit()
        val events = mutableListOf<CaptureEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { k.controller.events.collect { events += it } }
        val rec = k.controller.onUtterance(said("dumbbell press 25 pounds 8 reps"))!!
        assertEquals(Destination.HEALTH_SET, rec.final!!.destination)
        assertEquals(RouteMode.TAP, rec.route.mode)
        val draft = k.train.routeDraft(rec.utteranceId)!!
        assertTrue(draft.hasCard)
        assertEquals(rec.utteranceId, draft.attempts.single().parse.parseId)
        assertTrue(events.contains(CaptureEvent.OpenSetCard(rec.utteranceId)))
        assertTrue(k.train.pending().isEmpty())
        val card = k.controller.card(rec.utteranceId)!!
        assertEquals(CardState.NeedsTap, card.state)
        assertTrue(card.onSetCard)
        // Accept on the card: the record names the set.
        k.controller.trainCardAccepted(draft.setId, listOf(rec.utteranceId))
        val after = k.store.record(rec.utteranceId)!!
        assertEquals(FiledVia.TRAINING, after.filed.via)
        assertEquals(draft.setId, after.filed.ref)

        // A complete set files with undo and tells the Train tab to start the rest timer.
        val full = k.controller.onUtterance(said("2 by 25 pounds dumbbell press, 8 reps, 2 left"))!!
        assertEquals(RouteMode.AUTO, full.route.mode)
        assertTrue(events.contains(CaptureEvent.SetRouted("db_press")))
        k.controller.markShown(full.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(2, k.train.pending().mapNotNull { it.set }.size)
    }

    @Test fun the_basis_transcripts_on_the_train_screen_never_become_a_note() = runTest {
        val k = kit()
        k.screens.register(ScreenVoices.TRAIN, RouteKit.trainVoice(RouteKit.plan()))
        val stretch = k.controller.onUtterance(said("Stretch", RouteKit.train))!!
        assertEquals(Destination.HEALTH_DAY, stretch.final!!.destination)
        assertEquals("health", stretch.screen.tab)
        assertEquals("train", stretch.screen.detail)
        k.controller.markShown(stretch.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        k.screens.register(ScreenVoices.TRAIN, RouteKit.trainVoice(RouteKit.plan(stretchStatus = "done")))
        val okay = k.controller.onUtterance(said("Okay", RouteKit.train))!!
        assertNull(okay.final)
        assertEquals(RouteMode.ASK, okay.route.mode)
        k.controller.markShown(okay.utteranceId)
        assertEquals(CardState.Ask, k.controller.card(okay.utteranceId)!!.state)
        advanceTimeBy(60_000); runCurrent()
        val events = k.train.pending().mapNotNull { it.event }
        assertEquals(listOf("done"), events.map { it.kind })
        assertTrue(events.none { it.kind == "note" })
        // Every record of the two was shown before anything was filed.
        assertTrue(k.store.records().all { it.shown })
    }

    @Test fun dictation_for_big_brain_starts_a_dictation_for_bigbrain() = runTest {
        val k = kit()
        k.controller.tap()
        assertEquals(listOf(false), k.mic.starts)
        assertTrue(k.controller.state.value is MicState.Listening)
        k.mic.partial("dictation for")
        assertTrue(k.controller.state.value is MicState.Dictating)
        assertTrue(k.mic.session!!.dictation)
        assertEquals(1, k.hooks.started.size)
        k.mic.final("dictation for big brain")
        // The recognizer's end does not end a dictation: only Stop does.
        assertFalse(k.mic.session!!.stopped)
        advanceTimeBy(15 * 60_000L); runCurrent()
        assertTrue(k.controller.state.value is MicState.Dictating)
        val audioId = "e1f2a3b4-c5d6-4e7f-8a9b-0c1d2e3f4a5b"
        k.mic.session!!.result = MicResult("dictation for big brain", LANGUAGE,
            CapturedAudio(audioId, "$audioId.wav", "e3b0", 28_800_044, 900_000), null)
        k.controller.tap() // the mic's second tap is Stop
        runCurrent()
        assertEquals(1, k.hooks.ended)
        val rec = k.store.records().single()
        assertEquals(UtteranceKind.DICTATION, rec.kind)
        assertEquals("dictation for big brain", rec.transcript.text)
        assertEquals(Destination.PROJECT_DICTATION, rec.final!!.destination)
        assertEquals("bigbrain", rec.final!!.projectId)
        assertEquals(RouterName.RULES, rec.route.router)
        assertEquals(RouteMode.AUTO, rec.route.mode)
        assertEquals(audioId, rec.audio!!.audioId)
        k.controller.markShown(rec.utteranceId)
        val ops = k.store.ops().filter { it.utteranceId == rec.utteranceId && it.kind != OpKind.RECORD }
        assertEquals(listOf(OpKind.AUDIO, OpKind.DICTATION), ops.map { it.kind })
        assertNotNull(ops[1].notBefore)
        val body = ContractJson.decodeFromJsonElement(DictationRequest.serializer(), ops[1].body)
        assertEquals("bigbrain", body.projectId)
        assertEquals(audioId, body.audioId)
        assertEquals(UtteranceKind.DICTATION, body.kind)
        assertTrue(k.controller.state.value is MicState.Idle)
    }

    @Test fun a_short_utterance_past_dictation_min_s_becomes_a_dictation_and_a_long_press_starts_one() = runTest {
        val k = kit()
        k.controller.tap()
        k.mic.partial("so the thing about the floor page")
        advanceTimeBy(19_999); runCurrent()
        assertTrue(k.controller.state.value is MicState.Listening)
        advanceTimeBy(1); runCurrent()
        assertTrue(k.controller.state.value is MicState.Dictating)
        assertTrue(k.mic.session!!.dictation)
        k.controller.stop()
        runCurrent()
        assertEquals(UtteranceKind.DICTATION, k.store.records().single().kind)

        // A short one that ends on its final before 20 seconds stays short.
        k.controller.tap()
        k.mic.final("remind me to buy milk")
        k.mic.session!!.stop()
        advanceTimeBy(30_000); runCurrent()
        assertEquals(listOf(UtteranceKind.DICTATION, UtteranceKind.SHORT), k.store.records().map { it.kind })

        k.controller.longPress()
        assertEquals(true, k.mic.starts.last())
        assertTrue(k.controller.state.value is MicState.Dictating)
    }

    @Test fun on_the_fallback_path_the_dictation_phrase_keeps_recording_until_stop_and_a_cut_clip_is_never_a_dictation() = runTest {
        // Review round 3, finding 4: no on-device recognizer; the default recognizer's final result is
        // "dictation for Pusula" after a pause, which used to end the short session with a 2.5 s clip.
        val k = kit()
        k.controller.tap()
        val audioId = "0a1b2c3d-4e5f-4a6b-8c7d-8e9f0a1b2c3d"
        // The Recorder reports the file at the press, before any word is heard.
        k.mic.listener!!.onRecording(audioId, "$audioId.wav")
        val uid = k.store.recordings().single().utteranceId
        assertEquals(UtteranceKind.SHORT, k.store.recordings().single().kind)
        k.mic.final("dictation for Pusula")
        // The capture does not end: it is a dictation now, of the same file and the same utterance.
        assertTrue(k.controller.state.value is MicState.Dictating)
        assertTrue(k.mic.session!!.dictation)
        assertFalse(k.mic.session!!.stopped)
        assertEquals(UtteranceKind.DICTATION, k.store.recording(uid)!!.kind)
        assertEquals(audioId, k.store.recording(uid)!!.audioId)
        // He goes on after the pause; nothing is filed until his Stop.
        advanceTimeBy(5 * 60_000L); runCurrent()
        assertTrue(k.controller.state.value is MicState.Dictating)
        assertTrue(k.store.records().isEmpty())
        k.mic.session!!.result = MicResult("dictation for Pusula", LANGUAGE,
            CapturedAudio(audioId, "$audioId.wav", "e3b0", 9_600_044, 300_000), null)
        k.controller.stop(); runCurrent()
        val rec = k.store.records().single()
        assertEquals(uid, rec.utteranceId)
        assertEquals(UtteranceKind.DICTATION, rec.kind)
        assertEquals(Destination.PROJECT_DICTATION, rec.final!!.destination)
        assertEquals("pusula", rec.final!!.projectId)
        assertEquals(300_000L, rec.audio!!.durationMs)

        // On every path: a clip that ended because the short session ended is never filed as a dictation.
        val cut = k.controller.onUtterance(said("dictation for Pusula", audio = k.wav(2_500, 3_000)))!!
        assertEquals(UtteranceKind.SHORT, cut.kind)
        assertNull(cut.final)
        assertEquals(RouteMode.ASK, cut.route.mode)
        assertEquals(RulesRouter.ASK_DICTATION_CUT, cut.route.output!!.ask)
        k.controller.markShown(cut.utteranceId)
        advanceTimeBy(60_000); runCurrent()
        assertTrue(k.filingOps(cut.utteranceId).isEmpty())
    }

    @Test fun nothing_heard_writes_no_record() = runTest {
        val k = kit()
        k.controller.tap()
        k.mic.session!!.stop()
        runCurrent()
        assertTrue(k.store.records().isEmpty())
        assertEquals(MicState.Line("Nothing heard"), k.controller.state.value)
    }

    @Test fun with_no_model_the_rules_still_make_a_card_and_the_rest_asks() = runTest {
        val k = kit(llm = null)
        val other = k.controller.onUtterance(said("the thing about the red bike"))!!
        assertEquals(RouteMode.ASK, other.route.mode)
        k.controller.markShown(other.utteranceId)
        assertEquals(CardState.Ask, k.controller.card(other.utteranceId)!!.state)
        // His answer by tap files it.
        assertTrue(k.controller.answer(other.utteranceId, Destination.HEALTH_NOTE))
        val rec = k.store.record(other.utteranceId)!!
        assertEquals(CorrectionKind.ANSWER, rec.correction.kind)
        assertEquals("note", k.train.pending().mapNotNull { it.event }.single().kind)
    }

    @Test fun an_unconfirmed_door_call_waits_for_retry() = runTest {
        val k = kit()
        val task = k.controller.onUtterance(said("remind me to call the accountant tomorrow"))!!
        k.controller.markShown(task.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        val op = k.doorOps(task.utteranceId).single()
        k.store.claim(op.opId)
        k.store.markUnconfirmed(op.opId, "read timeout")
        k.store.update(task.utteranceId) { it.copy(filed = it.filed.copy(state = FiledState.UNCONFIRMED)) }
        assertEquals(CardState.Unconfirmed, k.controller.card(task.utteranceId)!!.state)
        assertTrue(k.controller.retry(task.utteranceId))
        assertEquals(OpState.QUEUED, k.store.op(op.opId)!!.state)
        assertEquals(FiledState.PENDING, k.store.record(task.utteranceId)!!.filed.state)
    }

    @Test fun restore_re_arms_a_window_the_process_lost() = runTest {
        val k = kit()
        val day = k.controller.onUtterance(said("stretching done"))!!
        k.controller.markShown(day.utteranceId)
        // The process dies in the window: a new controller on the same files.
        val k2 = kit()
        k2.controller.restore()
        advanceTimeBy(9_000); runCurrent()
        // The old controller's timer also fires at 10 s; only one event may land.
        advanceTimeBy(2_000); runCurrent()
        assertEquals(1, k2.train.pending().mapNotNull { it.event }.size)
        assertEquals(FiledVia.TRAINING, k2.store.record(day.utteranceId)!!.filed.via)
    }

    @Test fun the_record_matches_the_contract_shape() = runTest {
        val k = kit()
        val rec = k.controller.onUtterance(said("2 by 25 pounds dumbbell press, 8 reps, 2 left"))!!
        val text = Utterance.serializer().encodeContract(rec)
        assertNotNull(Utterance.serializer().decodeContract(text))
        val fixture = Utterance.serializer().decodeContract(Fixtures.text("utterance_short_set.json"))!!
        assertEquals(fixture.route.output!!.payload["load_value"], rec.route.output!!.payload["load_value"])
        assertEquals(fixture.route.output!!.payload["sets"], rec.route.output!!.payload["sets"])
        assertEquals(fixture.route.output!!.payload["rir"], rec.route.output!!.payload["rir"])
        assertEquals(fixture.route.output!!.confidence, rec.route.output!!.confidence, 1e-9)
        assertTrue(text.all { it.code < 128 })
    }

    // ------------------------------------------------------------ review round 1

    private fun tone(ms: Int, amplitude: Int): ByteArray {
        val n = 16 * ms
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (amplitude * Math.sin(2 * Math.PI * 220 * i / 16_000.0)).toInt()
            out[2 * i] = (v and 0xff).toByte(); out[2 * i + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }

    /** A finished WAV under the capture audio folder, as the Recorder leaves it. */
    private fun Kit.wav(ms: Int, amplitude: Int): CapturedAudio {
        val id = java.util.UUID.randomUUID().toString()
        val f = File(store.audioDir, "$id.wav")
        val w = WavWriter(f)
        w.append(tone(ms, amplitude))
        val info = w.finish()
        return CapturedAudio(id, f.name, info.sha256, info.bytes, info.durationMs)
    }

    private fun Utterance.setIndex() = (final!!.payload["set_index"] as JsonPrimitive).content.toInt()

    @Test fun a_kill_during_dictation_leaves_a_journal_and_restore_files_the_recording() = runTest {
        val k = kit()
        k.controller.longPress()
        val audioId = "9f1e2d3c-4b5a-4968-8776-655443322110"
        val file = File(k.store.audioDir, "$audioId.wav")
        // The recorder reports the file the moment it starts: the journal holds it before any Stop.
        k.mic.listener!!.onRecording(audioId, file.name)
        val entry = k.store.recordings().single()
        assertEquals(RecordingState.RECORDING, entry.state)
        assertEquals(UtteranceKind.DICTATION, entry.kind)
        assertEquals(file.name, entry.file)
        val uid = entry.utteranceId
        // Three seconds of samples on disk, the header still saying zero; then the process dies.
        file.parentFile!!.mkdirs()
        val pcm = tone(3_000, 3_000)
        file.writeBytes(WavWriter.header(0) + pcm)
        // While the recorder lives (a sync pass during the dictation), recovery leaves it alone.
        assertTrue(RecordingRecovery(k.store).recover().isEmpty())
        assertTrue(k.store.records().isEmpty())
        LiveRecordings.remove(uid) // the kill: nothing in this process records it any more

        val k2 = kit()
        k2.controller.restore()
        val rec = k2.store.record(uid)!!
        assertEquals(UtteranceKind.DICTATION, rec.kind)
        assertEquals(audioId, rec.audio!!.audioId)
        assertEquals(44L + pcm.size, rec.audio!!.bytes)
        assertEquals(3_000L, rec.audio!!.durationMs)
        assertEquals(WavWriter.sha256(file), rec.audio!!.sha256)
        assertArrayEquals("the header is whole again", WavWriter.header(pcm.size.toLong()), file.readBytes().copyOfRange(0, 44))
        val audioOp = k2.store.ops().single { it.utteranceId == uid && it.kind == OpKind.AUDIO }
        assertEquals(file.name, ContractJson.decodeFromJsonElement(AudioBody.serializer(), audioOp.body).file)
        assertTrue(k2.store.recordings().isEmpty())
        val card = k2.controller.card(uid)!!
        assertEquals(CardState.Ask, card.state)
        assertEquals(RecordingRecovery.ASK_RECOVERED, card.askLine)
        // His project answer files it as a dictation of that audio.
        assertTrue(k2.controller.answer(uid, Destination.PROJECT_DICTATION, "bigbrain"))
        val d = k2.store.ops().single { it.utteranceId == uid && it.kind == OpKind.DICTATION }
        assertEquals(audioId, ContractJson.decodeFromJsonElement(DictationRequest.serializer(), d.body).audioId)
        // Nothing twice.
        k2.controller.restore()
        assertEquals(1, k2.store.records().size)
        assertTrue(file.exists())
    }

    @Test fun a_normal_stop_takes_the_journal_entry_with_the_record() = runTest {
        val k = kit()
        k.controller.tap()
        val a = k.wav(1_200, 3_000)
        k.mic.listener!!.onRecording(a.audioId, a.fileName)
        val uid = k.store.recordings().single().utteranceId
        k.mic.final("remind me to buy milk")
        k.mic.session!!.result = MicResult("remind me to buy milk", LANGUAGE, a, null)
        k.mic.session!!.stop()
        runCurrent()
        assertTrue(k.store.recordings().isEmpty())
        assertFalse(LiveRecordings.contains(uid))
        assertEquals(uid, k.store.records().single().utteranceId)
        assertTrue(RecordingRecovery(k.store).recover().isEmpty())
    }

    // ------------------------------------------------------------ review round 2

    @Test fun a_record_whose_audio_op_went_missing_gets_it_back_while_the_wav_is_on_the_phone() = runTest {
        // Finding 3: a partial write (an older build) left the record and its WAV but no upload.
        val k = kit()
        val a = k.wav(1_500, 3_000)
        val c = said("remind me to buy milk", audio = a)
        k.store.save(heardRecord(c, ZoneOffset.UTC, 7))
        // The journal entry also survived: recovery must not just drop it and strand the WAV.
        k.store.putRecording(RecordingEntry(c.utteranceId, a.audioId, a.fileName, base.toString(), RouteKit.capture, UtteranceKind.SHORT))
        assertTrue(k.store.ops().none { it.kind == OpKind.AUDIO })
        val k2 = kit()
        k2.controller.restore()
        val op = k2.store.ops().single { it.utteranceId == c.utteranceId && it.kind == OpKind.AUDIO }
        assertEquals(a.fileName, ContractJson.decodeFromJsonElement(AudioBody.serializer(), op.body).file)
        assertTrue(k2.store.recordings().isEmpty())
        // Once, not on every pass.
        assertTrue(RecordingRecovery(k2.store).requeueMissingAudio().isEmpty())
        assertEquals(1, k2.store.ops().count { it.kind == OpKind.AUDIO })

        // Acknowledged (the copy is gone): nothing to re-add. A no-words clip waits for Send to GPU.
        val acked = k2.wav(1_500, 3_000)
        val ca = said("stretching done", audio = acked)
        k2.store.save(heardRecord(ca, ZoneOffset.UTC, 7))
        File(k2.store.audioDir, acked.fileName).delete()
        val held = k2.wav(1_500, 3_000)
        k2.store.save(heardRecord(said("", audio = held), ZoneOffset.UTC, 7))
        assertTrue(RecordingRecovery(k2.store).requeueMissingAudio().isEmpty())
    }

    @Test fun an_utterance_stored_but_never_routed_is_routed_again_on_restart() = runTest {
        // Finding 3: the process died after the transcript was saved, before its route.
        val k = kit()
        val c = said("remind me to call the accountant tomorrow")
        k.store.save(heardRecord(c, ZoneOffset.UTC, 7))
        assertEquals(CardState.Heard, k.controller.card(c.utteranceId)!!.state)
        val k2 = kit()
        k2.controller.restore()
        val rec = k2.store.record(c.utteranceId)!!
        assertEquals(Destination.TASK, rec.final!!.destination)
        assertTrue(k2.controller.card(c.utteranceId)!!.state != CardState.Heard)
        k2.controller.markShown(c.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, k2.doorOps(c.utteranceId).size)
    }

    @Test fun when_routing_fails_after_a_restart_the_card_offers_reroute_and_drop() = runTest {
        val k = kit()
        val c = said("the thing about the red bike", audio = k.wav(1_500, 3_000))
        k.store.save(heardRecord(c, ZoneOffset.UTC, 7), listOf(audioOpFor(k.store, c.utteranceId, c.audio!!)))
        val k2 = kit()
        k2.screens.register("capture", object : ScreenVoice {
            override suspend fun route(input: com.ouroboros.ring.route.RouteInput): com.ouroboros.ring.route.RouteDecision? =
                throw IllegalStateException("router broke")
        })
        k2.controller.restore()
        val card = k2.controller.card(c.utteranceId)!!
        assertEquals(CardState.Ask, card.state)
        assertTrue(card.unrouted)
        assertTrue(card.canReroute)
        assertEquals(com.ouroboros.ring.route.RouteCard.ASK_UNROUTED, card.askLine)
        // Re-route by his tap files it; or Drop cancels it.
        assertTrue(k2.controller.answer(c.utteranceId, Destination.TASK))
        assertEquals(Destination.TASK, k2.store.record(c.utteranceId)!!.final!!.destination)
        assertEquals(1, k2.doorOps(c.utteranceId).size)

        val d = said("the other thing", audio = k.wav(1_500, 3_000))
        k.store.save(heardRecord(d, ZoneOffset.UTC, 7), listOf(audioOpFor(k.store, d.utteranceId, d.audio!!)))
        k2.controller.restore()
        assertTrue(k2.controller.card(d.utteranceId)!!.unrouted)
        assertTrue(k2.controller.drop(d.utteranceId))
        assertEquals(CardState.Undone, k2.controller.card(d.utteranceId)!!.state)
    }

    @Test fun two_utterances_in_the_same_second_put_the_newer_one_in_the_pinned_slot() = runTest {
        // Review round 2, improvement: the second started 700 ms after the first, in the same second.
        val k = kit()
        val a = k.controller.onUtterance(said("remind me to call the accountant tomorrow").copy(startedAt = base.plusMillis(100)))!!
        val b = k.controller.onUtterance(said("remind me to buy milk").copy(startedAt = base.plusMillis(800)))!!
        assertEquals(a.at, b.at)
        assertEquals(listOf(b.utteranceId, a.utteranceId), k.controller.cards().map { it.utteranceId })
        assertEquals(b.utteranceId, k.controller.cards(1).single().utteranceId)
    }

    @Test fun a_clip_with_sound_but_no_words_is_kept_until_send_to_gpu_or_drop() = runTest {
        val k = kit()
        k.controller.tap()
        val a = k.wav(1_500, 4_000)
        k.mic.session!!.result = MicResult("", LANGUAGE, a, null)
        k.mic.session!!.stop()
        runCurrent()
        val rec = k.store.records().single()
        assertEquals(RouteMode.ASK, rec.route.mode)
        assertEquals(Destination.UNCLEAR, rec.route.output!!.destination)
        val card = k.controller.card(rec.utteranceId)!!
        assertTrue(card.noWords)
        assertEquals("Could not make out words", card.askLine)
        assertTrue("never deleted without his action", File(k.store.audioDir, a.fileName).exists())
        assertTrue("the upload waits for Send to GPU", k.store.ops().none { it.kind == OpKind.AUDIO })
        // Send to GPU: the clip uploads, then the dictation for the project he picked.
        assertTrue(k.controller.sendToGpu(rec.utteranceId, "bigbrain"))
        val ops = k.store.ops().filter { it.utteranceId == rec.utteranceId && it.kind != OpKind.RECORD }
        assertEquals(listOf(OpKind.AUDIO, OpKind.DICTATION), ops.map { it.kind })
        val body = ContractJson.decodeFromJsonElement(DictationRequest.serializer(), ops[1].body)
        assertEquals("bigbrain", body.projectId)
        assertEquals(a.audioId, body.audioId)

        // Drop: deleted, nothing uploads.
        k.controller.tap()
        val b = k.wav(2_000, 4_000)
        k.mic.session!!.result = MicResult("", LANGUAGE, b, null)
        k.mic.session!!.stop()
        runCurrent()
        val dropped = k.store.records().last()
        assertTrue(k.controller.drop(dropped.utteranceId))
        assertFalse(File(k.store.audioDir, b.fileName).exists())
        assertTrue(k.store.ops().none { it.utteranceId == dropped.utteranceId && it.kind != OpKind.RECORD })
        assertEquals(CardState.Undone, k.controller.card(dropped.utteranceId)!!.state)

        // Only a truly silent or very short clip says Nothing heard and is deleted.
        for (silent in listOf(k.wav(3_000, 20), k.wav(700, 4_000))) {
            k.controller.tap()
            k.mic.session!!.result = MicResult("", LANGUAGE, silent, null)
            k.mic.session!!.stop()
            runCurrent()
            assertEquals(MicState.Line("Nothing heard"), k.controller.state.value)
            assertFalse(File(k.store.audioDir, silent.fileName).exists())
        }
        assertEquals(2, k.store.records().size)
    }

    @Test fun the_undo_window_is_kept_to_the_millisecond() = runTest {
        val k = kit()
        val task = k.controller.onUtterance(said("remind me to call the accountant tomorrow"))!!
        advanceTimeBy(950); runCurrent()
        k.controller.markShown(task.utteranceId) // the window opens at 12:00:00.950
        val op = k.doorOps(task.utteranceId).single()
        assertEquals("2026-12-14T12:00:10.950Z", op.notBefore)
        advanceTimeBy(9_999); runCurrent() // 12:00:10.949
        assertEquals(CardState.Auto, k.controller.card(task.utteranceId)!!.state)
        assertNull("never sendable before the card's deadline", k.store.claim(op.opId))
        advanceTimeBy(1); runCurrent()
        assertNotNull(k.store.claim(op.opId))
    }

    @Test fun the_placeholder_card_does_not_consume_shown() = runTest {
        val k = kit()
        val c = said("remind me to call the accountant tomorrow")
        // The "Working out where this goes" card composes while the router still works.
        k.screens.register("capture", ScreenVoice { k.controller.markShown(c.utteranceId); null })
        val rec = k.controller.onUtterance(c)!!
        assertFalse(rec.shown)
        assertNull(k.controller.deadline(c.utteranceId))
        assertTrue(k.doorOps(c.utteranceId).isEmpty())
        // The card with its final route composes: shown, the window starts, the op is queued.
        k.controller.markShown(c.utteranceId)
        assertTrue(k.store.record(c.utteranceId)!!.shown)
        assertNotNull(k.controller.deadline(c.utteranceId))
        assertEquals(1, k.doorOps(c.utteranceId).size)
    }

    @Test fun two_quick_sets_never_share_an_index() = runTest {
        val k = kit()
        val a = k.controller.onUtterance(said("25 pounds dumbbell press, 8 reps, 2 left"))!!
        val b = k.controller.onUtterance(said("25 pounds dumbbell press, 8 reps, 2 left"))!!
        val c = k.controller.onUtterance(said("2 by 25 pounds dumbbell press, 8 reps, 2 left"))!!
        assertEquals(RouteMode.AUTO, b.route.mode)
        assertEquals(listOf(1, 2, 3), listOf(a, b, c).map { it.setIndex() })
        for (r in listOf(a, b, c)) k.controller.markShown(r.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(listOf(1, 2, 3, 4), k.train.pending().mapNotNull { it.set }.map { it.setIndex }.sorted())
    }

    @Test fun drop_on_a_set_route_card_closes_its_train_draft_and_tap_mode_opens_one() = runTest {
        val k = kit()
        val events = mutableListOf<CaptureEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { k.controller.events.collect { events += it } }
        val rec = k.controller.onUtterance(said("dumbbell press 25 pounds 8 reps"))!!
        assertTrue(k.train.routeDraft(rec.utteranceId)!!.hasCard)
        k.controller.markShown(rec.utteranceId)
        assertTrue(k.controller.undo(rec.utteranceId))
        assertNull("the Train card closed", k.train.routeDraft(rec.utteranceId))
        assertTrue(events.contains(CaptureEvent.SetCardClosed(listOf(rec.utteranceId))))
        // A late Accept from a card that was still on screen does not revive it.
        k.controller.trainCardAccepted("set-x", listOf(rec.utteranceId))
        assertEquals(FiledState.UNDONE, k.store.record(rec.utteranceId)!!.filed.state)

        // A complete set in server-configured tap mode: "Open set card" has a draft to open.
        val k2 = kit(RouteKit.configWith(Destination.HEALTH_SET, RouteMode.TAP))
        val full = k2.controller.onUtterance(said("25 pounds dumbbell press, 8 reps, 2 left"))!!
        assertEquals(RouteMode.TAP, full.route.mode)
        assertTrue(k2.controller.card(full.utteranceId)!!.onSetCard)
        val draft = k2.train.routeDraft(full.utteranceId)!!
        assertTrue(draft.hasCard)
        assertTrue(draft.attempts.any { it.parse.parseId == full.utteranceId })
        assertEquals(2, draft.values.rir)
    }

    @Test fun dropping_a_sets_route_card_closes_only_its_own_card() = runTest {
        // Review round 2, finding 4: tap mode, a 25 lb set for 8 reps, then a 35 lb set for 12 reps.
        val k = kit(RouteKit.configWith(Destination.HEALTH_SET, RouteMode.TAP))
        val first = k.controller.onUtterance(said("25 pounds dumbbell press, 8 reps, 2 left"))!!
        val second = k.controller.onUtterance(said("35 pounds dumbbell press, 12 reps, 1 left"))!!
        assertEquals(listOf(1, 2), listOf(first, second).map { it.setIndex() })
        assertEquals(35.0, k.train.routeDraft(second.utteranceId)!!.values.loadValue!!, 0.0)
        // Drop the second: its card goes; the first card keeps exactly its own values.
        assertTrue(k.controller.drop(second.utteranceId))
        assertNull(k.train.routeDraft(second.utteranceId))
        val left = k.train.routeDraft(first.utteranceId)!!
        assertEquals(listOf(first.utteranceId), left.attempts.map { it.parse.parseId })
        assertEquals(25.0, left.values.loadValue!!, 0.0)
        assertEquals(8, left.values.reps)
        assertEquals(2, left.values.rir)
        assertEquals(1, left.values.setIndex)
        // Dropping the last one closes its card too.
        assertTrue(k.controller.drop(first.utteranceId))
        assertTrue(k.train.routeDrafts().isEmpty())
    }

    @Test fun each_routed_set_has_its_own_card_and_accept_writes_and_links_exactly_that_set() = runTest {
        // Review round 3, finding 3: tap mode, a 25 lb set for 8 reps and a 35 lb set for 12 reps.
        val k = kit(RouteKit.configWith(Destination.HEALTH_SET, RouteMode.TAP))
        val events = mutableListOf<CaptureEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { k.controller.events.collect { events += it } }
        val first = k.controller.onUtterance(said("25 pounds dumbbell press, 8 reps, 2 left"))!!
        val second = k.controller.onUtterance(said("35 pounds dumbbell press, 12 reps, 1 left"))!!
        assertTrue(events.containsAll(listOf(CaptureEvent.OpenSetCard(first.utteranceId), CaptureEvent.OpenSetCard(second.utteranceId))))
        // Two cards, each holding only its own set; the tab's own draft is not touched.
        val a = k.train.routeDraft(first.utteranceId)!!
        val b = k.train.routeDraft(second.utteranceId)!!
        assertEquals(listOf(first.utteranceId), a.attempts.map { it.parse.parseId })
        assertEquals(listOf(second.utteranceId), b.attempts.map { it.parse.parseId })
        assertEquals(25.0, a.values.loadValue!!, 0.0)
        assertEquals(8, a.values.reps)
        assertEquals(35.0, b.values.loadValue!!, 0.0)
        assertEquals(12, b.values.reps)
        assertTrue(a.setId != b.setId)
        assertNull(k.train.openDraft())
        // "Open set card" on the first card opens the first set's own draft.
        k.controller.showSetCard(first.utteranceId)
        assertEquals(first.utteranceId, k.controller.setCard.value)
        assertEquals(a, k.controller.setCardDraft(first.utteranceId))
        assertEquals(CaptureEvent.OpenSetCard(first.utteranceId), events.last())
        // Accept writes exactly that set and links exactly that route record.
        val setId = k.controller.acceptSetCard(first.utteranceId, a.values)
        assertEquals(a.setId, setId)
        val sets = k.train.pending().mapNotNull { it.set }
        assertEquals(1, sets.size)
        assertEquals(a.setId, sets[0].setId)
        assertEquals(25.0, sets[0].loadValue!!, 0.0)
        assertEquals(8, sets[0].reps)
        assertEquals(1, sets[0].setIndex)
        assertEquals(first.utteranceId, sets[0].parseId)
        assertEquals(listOf(first.utteranceId to a.setId),
            k.train.pending().mapNotNull { it.parse }.map { it.parseId to it.setId })
        val linked = k.store.record(first.utteranceId)!!
        assertEquals(FiledVia.TRAINING, linked.filed.via)
        assertEquals(a.setId, linked.filed.ref)
        val other = k.store.record(second.utteranceId)!!
        assertEquals(FiledVia.NONE, other.filed.via)
        assertEquals(FiledState.PENDING, other.filed.state)
        assertNull(k.train.routeDraft(first.utteranceId))
        assertNull(k.controller.setCard.value)
        assertTrue(k.controller.card(second.utteranceId)!!.onSetCard)
        // The second card's Accept files the second set as he left it, under its own set id.
        val edited = b.values.copy(reps = 11)
        assertEquals(b.setId, k.controller.acceptSetCard(second.utteranceId, edited))
        val both = k.train.pending().mapNotNull { it.set }
        assertEquals(listOf(25.0 to 8, 35.0 to 11), both.map { it.loadValue!! to it.reps })
        assertEquals(listOf(1, 2), both.map { it.setIndex })
        assertEquals(b.setId, k.store.record(second.utteranceId)!!.filed.ref)
        // A second Accept on a card already resolved writes nothing.
        assertNull(k.controller.acceptSetCard(first.utteranceId, a.values))
        assertEquals(2, k.train.pending().mapNotNull { it.set }.size)
    }

    @Test fun after_a_restart_a_tap_mode_set_whose_card_is_missing_gets_it_back_from_its_payload() = runTest {
        // Review round 3, finding 3: the process died between the saved route and the draft write.
        val k = kit(RouteKit.configWith(Destination.HEALTH_SET, RouteMode.TAP))
        val rec = k.controller.onUtterance(said("25 pounds dumbbell press, 8 reps, 2 left"))!!
        k.train.updateRouteDraft(rec.utteranceId) { null }
        // The next process (a new controller over the same files) restores.
        val k2 = kit(RouteKit.configWith(Destination.HEALTH_SET, RouteMode.TAP))
        k2.controller.restore()
        val d = k2.train.routeDraft(rec.utteranceId)!!
        assertEquals(listOf(rec.utteranceId), d.attempts.map { it.parse.parseId })
        assertEquals(25.0, d.values.loadValue!!, 0.0)
        assertEquals(8, d.values.reps)
        assertEquals(2, d.values.rir)
        assertEquals(1, d.values.setIndex)
        assertTrue(k2.controller.card(rec.utteranceId)!!.onSetCard)
        // "Open set card" rebuilds a missing card too, with the same set id.
        k2.train.updateRouteDraft(rec.utteranceId) { null }
        assertEquals(d.setId, k2.controller.setCardDraft(rec.utteranceId)!!.setId)
        // Undone sets get no card back.
        assertTrue(k2.controller.undo(rec.utteranceId))
        k2.controller.restore()
        assertNull(k2.train.routeDraft(rec.utteranceId))
    }

    @Test fun the_train_tabs_done_takes_its_index_from_the_voice_reservation() = runTest {
        // Review round 2, finding 4: Done pressed while a voice set is inside its undo window.
        val k = kit()
        val voice = k.controller.onUtterance(said("25 pounds dumbbell press, 8 reps, 2 left"))!!
        k.controller.markShown(voice.utteranceId)
        assertEquals(1, voice.setIndex())
        val ex = voice.final!!.payload["exercise_id"]!!.jsonPrimitive.content
        // The Train log has nothing yet, so the tab suggests set 1; the reservation gives 2 and the row is written under it.
        val done = k.controller.reserveTapSet(ex, voice.localDate, 1) { index ->
            k.train.append(listOf(com.ouroboros.ring.train.OutboxLine.of(com.ouroboros.ring.train.TrainSetRow(
                setId = "tap-1", localDate = voice.localDate, sessionLetter = null, programVersion = null,
                exerciseId = ex, setIndex = index, loadValue = 25.0, unit = "lb", reps = 8, distanceM = null, rir = 2,
                entry = "tap", loggedAt = k.store.nowText(), original = null, parseId = null))))
            index
        }
        assertEquals(2, done)
        // A voice set routed after the Done skips both.
        val next = k.controller.onUtterance(said("25 pounds dumbbell press, 8 reps, 2 left"))!!
        assertEquals(3, next.setIndex())
        advanceTimeBy(10_000); runCurrent()
        val indexes = k.train.pending().mapNotNull { it.set }.filter { it.exerciseId == ex }.map { it.setIndex }
        assertEquals(indexes.distinct(), indexes)
    }

    @Test fun rerouting_or_undoing_an_unconfirmed_call_drops_it_and_says_it_may_have_landed() = runTest {
        val k = kit()
        fun lost(uid: String): String {
            val op = k.doorOps(uid).single()
            k.store.claim(op.opId)
            k.store.markUnconfirmed(op.opId, "read timeout")
            k.store.update(uid) { it.copy(filed = it.filed.copy(state = FiledState.UNCONFIRMED)) }
            return op.opId
        }
        val task = k.controller.onUtterance(said("remind me to call the accountant tomorrow"))!!
        k.controller.markShown(task.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        val opId = lost(task.utteranceId)
        assertTrue(k.controller.reroute(task.utteranceId, Destination.PROJECT_NOTE, "pusula"))
        assertNull("the lost call left the outbox head", k.store.op(opId))
        val ops = k.filingOps(task.utteranceId)
        assertEquals(listOf(OpKind.DICTATION), ops.map { it.kind })
        assertEquals(OpState.QUEUED, ops.single().state)
        val revs = k.store.ops().filter { it.utteranceId == task.utteranceId && it.kind == OpKind.RECORD }
            .map { Utterance.serializer().decodeContract(it.body.toString())!! }
        assertTrue("the record says so", revs.any { it.filed.error == CaptureController.MAY_HAVE_LANDED })
        val card = k.controller.card(task.utteranceId)!!
        assertEquals(CaptureController.MAY_HAVE_LANDED, card.note)
        assertFalse(card.firstItemStays)

        val other = k.controller.onUtterance(said("remind me to water the plants tomorrow"))!!
        k.controller.markShown(other.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        val opId2 = lost(other.utteranceId)
        assertTrue(k.controller.card(other.utteranceId)!!.canUndo)
        assertTrue(k.controller.undo(other.utteranceId))
        assertNull(k.store.op(opId2))
        val undone = k.store.record(other.utteranceId)!!
        assertEquals(FiledState.UNDONE, undone.filed.state)
        assertEquals(CaptureController.MAY_HAVE_LANDED, undone.filed.error)
        assertEquals(CaptureController.MAY_HAVE_LANDED, k.controller.card(other.utteranceId)!!.note)
    }

    @Test fun the_floor_action_chip_re_resolves_what_he_said_and_never_the_card_selected_now() = runTest {
        // Review round 3, finding 1: the Verifier question is open; he selects Simulation, then taps the Floor chip.
        val k = kit()
        val verifier = floorItem("spec:physics-verifier", "Physics Verifier", "hold")
        val simulation = floorItem("spec:physics-simulation", "Physics Simulation", "approve")
        var selected: com.ouroboros.ring.bigbrain.FloorItem? = null
        k.screens.register(ScreenVoices.FLOOR, com.ouroboros.ring.floor.FloorScreenVoice({ listOf(verifier, simulation) }, { selected }))
        k.controller.filer.floorResolver = com.ouroboros.ring.floor.FloorResolve({ listOf(verifier, simulation) })
        val asked = k.controller.onUtterance(said("approve Physics Verifier", RouteKit.floor))!!
        assertNull(asked.final)
        k.controller.markShown(asked.utteranceId)
        assertEquals("Physics Verifier does not offer Approve now", k.controller.card(asked.utteranceId)!!.askLine)
        // He selects Physics Simulation on the Floor tab, then taps the chip on the open question.
        selected = simulation
        k.controller.selectedFloorItem = simulation.title
        k.controller.selectedFloorKey = simulation.key
        k.controller.answer(asked.utteranceId, Destination.FLOOR_ACTION)
        advanceTimeBy(60_000); runCurrent()
        assertTrue("nothing pressed", k.doorOps(asked.utteranceId).isEmpty())
        val card = k.controller.card(asked.utteranceId)!!
        assertEquals(CardState.Ask, card.state)
        assertEquals("Physics Verifier does not offer Approve now", card.askLine)

        // A bare "approve" said while Verifier was selected keeps that card on the chip, not the one selected now.
        selected = verifier
        k.controller.selectedFloorItem = verifier.title
        k.controller.selectedFloorKey = verifier.key
        val bare = k.controller.onUtterance(said("approve", RouteKit.floor))!!
        k.controller.markShown(bare.utteranceId)
        assertEquals("Physics Verifier no longer offers Approve", k.controller.card(bare.utteranceId)!!.askLine)
        selected = simulation
        k.controller.selectedFloorItem = simulation.title
        k.controller.selectedFloorKey = simulation.key
        k.controller.answer(bare.utteranceId, Destination.FLOOR_ACTION)
        advanceTimeBy(60_000); runCurrent()
        assertTrue(k.doorOps(bare.utteranceId).isEmpty())
        assertEquals("Physics Verifier no longer offers Approve", k.controller.card(bare.utteranceId)!!.askLine)
    }

    private fun floorItem(key: String, title: String, vararg actions: String): com.ouroboros.ring.bigbrain.FloorItem {
        val acts = actions.joinToString(",") {
            """{"action": "$it", "label": "${it.replaceFirstChar { c -> c.uppercaseChar() }}", "target": "$key@v1",
               "note_required": ${it == "hold" || it == "reject"}, "job": null, "needs_approval": false}"""
        }
        return com.ouroboros.ring.floor.FloorModels.decodeText(
            """{"ok": true, "items": [{"key": "$key", "title": "$title", "actions": [$acts]}]}""")!!.items.single()
    }

    @Test fun re_route_moves_a_filed_project_note_to_another_project_with_the_text_first_sent() = runTest {
        // Review round 3, finding 5: the contract's Gemma note payload, whose text differs from the transcript.
        val note = "Ask the pilot school for the October numbers."
        val k = kit(llm = RouteKit.FakeLlm(RouteKit.gemmaJson("project_note", 0.95, """{"text":"$note"}""", project = "pusula")))
        val rec = k.controller.onUtterance(said("for pusula ask the pilot school about the october numbers"))!!
        assertEquals(Destination.PROJECT_NOTE, rec.final!!.destination)
        k.controller.markShown(rec.utteranceId)
        if (k.controller.card(rec.utteranceId)!!.state == CardState.NeedsTap) k.controller.confirm(rec.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        val first = k.filingOps(rec.utteranceId).single()
        assertEquals(note, ContractJson.decodeFromJsonElement(DictationRequest.serializer(), first.body).text)
        // The GPU took it: the op left and the card reads filed.
        k.store.claim(first.opId); k.store.finish(first.opId)
        k.store.update(rec.utteranceId) { it.copy(filed = it.filed.copy(state = FiledState.SENT)) }
        val card = k.controller.card(rec.utteranceId)!!
        assertEquals(CardState.Landed, card.state)
        // Re-route offers the Project note chip, so he can keep it a note and pick another project.
        assertTrue(Destination.PROJECT_NOTE in com.ouroboros.ring.route.RouteCard.rerouteChoices(card.destination, card.state, card.record.audio != null))
        assertTrue(k.controller.reroute(rec.utteranceId, Destination.PROJECT_NOTE, "bigbrain"))
        val moved = ContractJson.decodeFromJsonElement(DictationRequest.serializer(), k.filingOps(rec.utteranceId).single().body)
        assertEquals("bigbrain", moved.projectId)
        assertEquals("note", moved.kind)
        assertEquals(rec.utteranceId, moved.utteranceId)
        assertEquals("the text first sent, never one rebuilt from the transcript", note, moved.text)
        assertEquals(note, k.store.record(rec.utteranceId)!!.final!!.payload["text"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------ v4 whole-session repeat

    private class ScriptedRepeatApi : TrainApi {
        var online = true
        /** Set: a commit that arrived waits here for its answer. */
        var gate: CompletableDeferred<Unit>? = null
        var previewBody: String = """
            {"schema":"training_repeat_preview/1","local_date":"2026-12-11","session_letter":"A","program_version":2,
             "source_date":"2026-12-05","source_kind":"prior_session","source_complete":true,"already_logged_count":0,
             "already_complete":false,"sets_to_log":[
               {"exercise_id":"kettlebell_swing","exercise_name":"Kettlebell swing","measure":"reps","per_side":false,
                "source":"targets","sets":[{"set_index":1,"load_value":null,"unit":"kg","reps":15,"distance_m":null,"rir":3}]}
             ],"total_sets_to_log":1,"skipped_exercises":[],"needs_load":["kettlebell_swing"],
             "conflict":null,"next_session_after":{"date":"2026-12-14","kind":"B"}}
        """.trimIndent()
        var todayBody: String = """
            {"schema":"training_today/1","date":"2026-12-14","program_version":2,"kind":"B","exercises":[],"daily":[]}
        """.trimIndent()
        var postRepeatResult: (RepeatRequest) -> PostResult = { req ->
            PostResult.Ok(
                """{"schema":"training_repeat_response/1","repeat_id":"${req.repeatId}","local_date":"${req.localDate}",
                    "session_letter":"${req.sessionLetter}","program_version":2,"source_date":"2026-12-05",
                    "source_kind":"prior_session","stored":4,"duplicate":false,"already_complete":false,
                    "set_ids":["11111111-1111-5111-8111-111111111111"],"rederived_days":[],
                    "next_session":{"date":"2026-12-16","kind":"A","program_version":2,"week_index":2,"deload":false}}""",
            )
        }
        /** Set: what the preview answers instead of [previewBody]. */
        var previewResult: PostResult? = null
        val previews = mutableListOf<RepeatPreviewRequest>()
        val commits = mutableListOf<RepeatRequest>()
        val undos = mutableListOf<RepeatUndoRequest>()

        override suspend fun today(date: String, start: Boolean): PostResult =
            if (!online) PostResult.NetworkError("offline") else PostResult.Ok(todayBody)

        override suspend fun postSets(body: SetsBody): PostResult = PostResult.Ok("{}")
        override suspend fun postCompliance(body: ComplianceBody): PostResult = PostResult.Ok("{}")

        override suspend fun previewRepeat(body: RepeatPreviewRequest): PostResult {
            if (!online) return PostResult.NetworkError("offline")
            previews += body
            return previewResult ?: PostResult.Ok(previewBody)
        }

        override suspend fun postRepeat(body: RepeatRequest): PostResult {
            if (!online) return PostResult.NetworkError("offline")
            commits += body
            gate?.await()
            return postRepeatResult(body)
        }

        override suspend fun undoRepeat(body: RepeatUndoRequest): PostResult {
            if (!online) return PostResult.NetworkError("offline")
            undos += body
            return PostResult.Ok(
                """{"schema":"training_repeat_undo_response/1","repeat_id":"${body.repeatId}",
                    "local_date":"2026-12-11","voided":4,"already_undone":false,"rederived_days":[],
                    "next_session":{"date":"2026-12-14","kind":"A","program_version":2,"week_index":2,"deload":false}}""",
            )
        }
    }

    @Test fun voice_repeat_previews_auto_files_after_10s_and_supports_pre_and_post_send_undo() = runTest {
        val api = ScriptedRepeatApi()
        val k = kit(trainApi = api)
        k.screens.register(ScreenVoices.TRAIN, RouteKit.trainVoice(RouteKit.plan(session = true)))

        // 1. Pre-send 10s undo on Train screen cancels before anything reaches TrainRepo or leaves phone.
        val cancelled = k.controller.onUtterance(said("repeat last A", RouteKit.train))!!
        assertEquals(Destination.HEALTH_SESSION_REPEAT, cancelled.final!!.destination)
        assertEquals(RouteMode.AUTO, cancelled.route.mode)
        assertTrue(k.controller.previewLine(cancelled.utteranceId)!!.contains("Kettlebell swing"))
        k.controller.markShown(cancelled.utteranceId)
        advanceTimeBy(4_000); runCurrent()
        assertTrue(k.train.pending().isEmpty())
        assertTrue(k.controller.undo(cancelled.utteranceId))
        advanceTimeBy(20_000); runCurrent()
        assertTrue(k.train.pending().isEmpty())
        assertTrue(api.commits.isEmpty())
        assertEquals(CardState.Undone, k.controller.card(cancelled.utteranceId)!!.state)

        // 2. Global mic: files after 10s, syncs to server, and post-send undo calls /training/session/repeat/undo.
        val filed = k.controller.onUtterance(said("did session A Friday, same as last time", RouteKit.capture))!!
        assertEquals(Destination.HEALTH_SESSION_REPEAT, filed.final!!.destination)
        assertEquals("A", filed.final!!.payload["session_letter"]!!.jsonPrimitive.content)
        assertEquals("2026-12-11", filed.final!!.payload["local_date"]!!.jsonPrimitive.content)
        assertEquals(RouteMode.AUTO, filed.route.mode)
        k.controller.markShown(filed.utteranceId)
        advanceTimeBy(10_000); runCurrent()

        val queued = k.train.pendingRepeats().single()
        assertEquals("2026-12-11", queued.localDate)
        assertEquals("A", queued.sessionLetter)
        k.train.sync()
        k.controller.reconcile()
        assertEquals(CardState.Landed, k.controller.card(filed.utteranceId)!!.state)
        assertEquals(1, api.commits.size)

        // Post-send undo calls /training/session/repeat/undo.
        assertTrue(k.controller.undo(filed.utteranceId))
        runCurrent()
        assertEquals(listOf(queued.repeatId), api.undos.map { it.repeatId })
        assertEquals(CardState.Undone, k.controller.card(filed.utteranceId)!!.state)
    }

    @Test fun voice_repeat_waits_for_tap_on_server_preview_conflict_or_unclear_letter_or_day() = runTest {
        val api = ScriptedRepeatApi()
        api.previewBody = """
            {"schema":"training_repeat_preview/1","local_date":"2026-12-11","session_letter":"A","program_version":2,
             "source_date":"2026-12-05","source_kind":"prior_session","source_complete":true,"already_logged_count":0,
             "already_complete":false,"sets_to_log":[],"total_sets_to_log":4,"skipped_exercises":[],"needs_load":[],
             "conflict":{"letter":"B","sets_logged":16,"full_session":true,"message":"2026-12-11 already has a full Session B (16 sets)."},
             "next_session_after":{"date":"2026-12-14","kind":"B"}}
        """.trimIndent()
        val k = kit(trainApi = api)

        // Conflict on server preview -> downgrades to TAP, never auto-files after 10s, shows plain conflict note.
        val conflictRec = k.controller.onUtterance(said("did session A Friday, same as last time"))!!
        assertEquals(RouteMode.TAP, conflictRec.route.mode)
        k.controller.markShown(conflictRec.utteranceId)
        advanceTimeBy(30_000); runCurrent()
        assertTrue("must wait for his tap on a conflict", k.train.pending().isEmpty())
        val card = k.controller.card(conflictRec.utteranceId)!!
        assertEquals(CardState.NeedsTap, card.state)
        assertEquals(RouteCard.REPLACE_AND_FILE, card.fileLabel)
        assertTrue(card.note!!.contains("Session B"))

        // His tap confirms overwrite.
        assertTrue(k.controller.confirm(conflictRec.utteranceId, replace = true))
        assertTrue(k.train.pendingRepeats().single().confirmOverwrite)

        // Unclear letter ("same as last time" without letter) -> resolves due session B and waits for tap.
        api.previewBody = api.previewBody.replace(
            "\"conflict\":{\"letter\":\"B\",\"sets_logged\":16,\"full_session\":true,\"message\":\"2026-12-11 already has a full Session B (16 sets).\"}",
            "\"conflict\":null",
        )
        k.train.today(java.time.LocalDate.parse("2026-12-14"))
        val noLetter = k.controller.onUtterance(said("same as last time"))!!
        assertEquals(Destination.HEALTH_SESSION_REPEAT, noLetter.final!!.destination)
        assertEquals("B", noLetter.final!!.payload["session_letter"]!!.jsonPrimitive.content)
        assertEquals(RouteMode.TAP, noLetter.route.mode)
        k.controller.markShown(noLetter.utteranceId)
        advanceTimeBy(30_000); runCurrent()
        assertEquals(1, k.train.pendingRepeats().size) // still only the earlier confirmed one

        // Unclear day ("did session A the other day, same as last time") -> waits for tap.
        val vagueDay = k.controller.onUtterance(said("did session A the other day, same as last time"))!!
        assertEquals(RouteMode.TAP, vagueDay.route.mode)
    }

    @Test fun offline_voice_repeat_queues_and_409_comes_back_to_visible_card() = runTest {
        val api = ScriptedRepeatApi()
        api.online = false
        val k = kit(trainApi = api)

        val rec = k.controller.onUtterance(said("logged session A same as last time"))!!
        assertEquals(Destination.HEALTH_SESSION_REPEAT, rec.final!!.destination)
        assertEquals(RouteMode.AUTO, rec.route.mode)
        k.controller.markShown(rec.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, k.train.pendingRepeats().size)

        // Server comes back online and answers HTTP 409 session_conflict on sync.
        api.online = true
        api.postRepeatResult = { req ->
            if (!req.confirmOverwrite) {
                PostResult.Invalid(
                    409,
                    """{"error":"session_conflict","detail":"2026-12-14 already has Session B logged (17 sets)",
                        "conflict":{"letter":"B","sets_logged":17,"full_session":true,"message":"2026-12-14 already has a full Session B (17 sets)."}}""",
                )
            } else {
                PostResult.Ok(
                    """{"schema":"training_repeat_response/1","repeat_id":"${req.repeatId}","local_date":"${req.localDate}",
                        "session_letter":"${req.sessionLetter}","program_version":2,"source_date":"2026-12-05",
                        "source_kind":"prior_session","stored":4,"duplicate":false,"already_complete":false,
                        "set_ids":[],"rederived_days":[],"next_session":null}""",
                )
            }
        }
        k.train.sync()
        assertEquals(1, k.train.repeatConflicts().size)

        // Reconcile brings the 409 back to a visible NeedsTap card, never lost.
        k.controller.reconcile()
        val conflictCard = k.controller.card(rec.utteranceId)!!
        assertEquals(CardState.NeedsTap, conflictCard.state)
        assertEquals(RouteCard.REPLACE_AND_FILE, conflictCard.fileLabel)
        assertTrue(conflictCard.note!!.contains("Session B"))

        // Tapping Replace and file queues confirm_overwrite=true and lands cleanly.
        assertTrue(k.controller.confirm(rec.utteranceId, replace = true))
        k.train.sync()
        k.controller.reconcile()
        assertEquals(CardState.Landed, k.controller.card(rec.utteranceId)!!.state)
        assertTrue(k.train.repeatConflicts().isEmpty())
    }

    /** A voice repeat whose 10 seconds ended with no network: its line is queued, nothing was sent. */
    private suspend fun TestScope.queuedRepeat(k: Kit, api: ScriptedRepeatApi): Utterance {
        api.online = false
        val rec = k.controller.onUtterance(said("did session A Friday, same as last time"))!!
        assertEquals(RouteMode.AUTO, rec.route.mode)
        k.controller.markShown(rec.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, k.train.pendingRepeats().size)
        return rec
    }

    private fun Kit.card(rec: Utterance) = controller.card(rec.utteranceId)!!

    @Test fun a_voice_repeat_is_not_lost_to_a_server_whose_date_is_behind() = runTest {
        val api = ScriptedRepeatApi()
        val behind = PostResult.Invalid(422, """{"error":"future_date","detail":"2026-12-14 is after today (2026-12-13)"}""")
        api.previewResult = behind
        val k = kit(trainApi = api)
        val rec = k.controller.onUtterance(said("logged session A same as last time"))!!
        assertEquals("no question about a day that is not ahead", RouteMode.AUTO, rec.route.mode)
        k.controller.markShown(rec.utteranceId)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, k.train.pendingRepeats().size)
    }

    @Test fun a_refused_voice_repeat_sent_again_from_the_tab_lands_on_its_card_too() = runTest {
        val api = ScriptedRepeatApi()
        val k = kit(trainApi = api)
        val rec = queuedRepeat(k, api)
        api.online = true
        val ok = api.postRepeatResult
        api.postRepeatResult = { PostResult.Unauthorized }
        k.train.sync(); k.controller.reconcile()
        assertEquals(CardState.Filing, k.card(rec).state)
        assertTrue(k.card(rec).note, k.card(rec).note!!.contains("Not going through"))

        api.postRepeatResult = { PostResult.Invalid(422, """{"error":"before_program_start","detail":"Too early."}""") }
        k.train.sync(); k.controller.reconcile()
        assertEquals(CardState.Failed, k.card(rec).state)

        api.postRepeatResult = ok
        val refused = k.train.refusedRepeats().single()
        assertEquals(rec.utteranceId, refused.utteranceId)
        val id = k.train.sendRefusedAgain(refused)!!
        k.controller.onRepeatSentAgain(refused.utteranceId, refused.repeatId, id)
        assertEquals(CardState.Filing, k.card(rec).state)
        k.train.sync(); k.controller.reconcile()
        assertEquals(CardState.Landed, k.card(rec).state)
    }

    @Test fun a_refused_voice_repeat_sent_again_lands_also_when_the_process_died_in_between() = runTest {
        val api = ScriptedRepeatApi()
        val first = kit(trainApi = api)
        val rec = queuedRepeat(first, api)
        api.online = true
        val ok = api.postRepeatResult
        api.postRepeatResult = { PostResult.Invalid(422, """{"error":"before_program_start","detail":"Too early."}""") }
        first.train.sync(); first.controller.reconcile()
        api.postRepeatResult = ok
        first.train.sendRefusedAgain(first.train.refusedRepeats().single())

        val k = kit(trainApi = api)
        k.train.sync()
        k.controller.reconcile(); k.controller.reconcile()
        assertEquals(CardState.Landed, k.card(rec).state)
    }

    @Test fun a_queued_repeat_offers_undo_at_once_and_undo_sends_nothing() = runTest {
        val api = ScriptedRepeatApi()
        val k = kit(trainApi = api)
        val rec = queuedRepeat(k, api)
        assertEquals(CardState.Filing, k.card(rec).state)
        assertTrue(k.card(rec).canUndo)

        assertTrue(k.controller.undo(rec.utteranceId))
        assertEquals(CardState.Undone, k.card(rec).state)
        assertEquals("Undone. Nothing was sent.", RouteCard.undoneLine(k.card(rec).record))
        api.online = true
        k.train.sync(); k.controller.reconcile()
        assertTrue(api.commits.isEmpty())
        assertTrue(api.undos.isEmpty())
        assertEquals(CardState.Undone, k.card(rec).state)
    }

    @Test fun a_restart_never_reopens_the_window_of_a_queued_repeat() = runTest {
        val api = ScriptedRepeatApi()
        val rec = queuedRepeat(kit(trainApi = api), api)
        val k = kit(trainApi = api)
        k.controller.restore()
        k.controller.markShown(rec.utteranceId)
        assertEquals(CardState.Filing, k.card(rec).state)
        assertNull(k.controller.deadline(rec.utteranceId))
        assertTrue(k.card(rec).canUndo)
        assertTrue(k.controller.undo(rec.utteranceId))
        assertTrue(k.train.pending().isEmpty())
    }

    @Test fun a_repeat_queued_just_before_the_process_died_is_not_offered_again() = runTest {
        val api = ScriptedRepeatApi()
        api.online = false
        val first = kit(trainApi = api)
        val rec = first.controller.onUtterance(said("did session A Friday, same as last time"))!!
        // The outbox write landed and the record's did not.
        first.train.appendRepeat(RepeatRequest(repeatId = Filer.repeatId(rec), localDate = "2026-12-11", sessionLetter = "A",
            entry = "voice", utteranceId = rec.utteranceId))
        val k = kit(trainApi = api)
        k.controller.restore()
        k.controller.markShown(rec.utteranceId)
        assertNull(k.controller.deadline(rec.utteranceId))
        assertEquals(CardState.Filing, k.card(rec).state)
        assertTrue(k.controller.undo(rec.utteranceId))
        assertTrue("the queued line is the one undone", k.train.pending().isEmpty())
    }

    @Test fun undo_of_a_repeat_in_flight_says_undoing_until_the_server_confirms() = runTest {
        val api = ScriptedRepeatApi()
        val k = kit(trainApi = api)
        val rec = queuedRepeat(k, api)
        api.online = true
        val gate = CompletableDeferred<Unit>().also { api.gate = it }
        backgroundScope.launch { k.train.sync() }
        runCurrent()
        assertEquals(1, api.commits.size)

        assertTrue(k.controller.undo(rec.utteranceId))
        runCurrent()
        assertEquals(CardState.Undoing, k.card(rec).state)
        assertFalse(k.card(rec).canReroute)
        assertTrue(api.undos.isEmpty())
        assertEquals("a restart says the same", CardState.Undoing, kit(trainApi = api).card(rec).state)

        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(api.commits.single().repeatId), api.undos.map { it.repeatId })
        assertEquals(CardState.Undone, k.card(rec).state)
        assertEquals("Undone. The logged session was taken back on the server.", RouteCard.undoneLine(k.card(rec).record))
    }

    @Test fun undo_of_a_landed_repeat_while_offline_waits_for_the_server() = runTest {
        val api = ScriptedRepeatApi()
        val k = kit(trainApi = api)
        val rec = queuedRepeat(k, api)
        api.online = true
        k.train.sync(); k.controller.reconcile()
        assertEquals(CardState.Landed, k.card(rec).state)
        api.online = false
        assertTrue(k.controller.undo(rec.utteranceId))
        runCurrent()
        assertEquals(CardState.Undoing, k.card(rec).state)
        api.online = true
        k.train.sync(); k.controller.reconcile()
        assertEquals(CardState.Undone, k.card(rec).state)
    }

    @Test fun a_repeat_from_the_model_waits_for_his_tap_with_day_and_letter() = runTest {
        val api = ScriptedRepeatApi()
        val llm = RouteKit.FakeLlm(RouteKit.gemmaJson("health_session_repeat", 0.98, """{"session_letter":"A","local_date":"2026-12-11"}"""))
        val k = kit(llm = llm, trainApi = api)
        val rec = k.controller.onUtterance(said("the A workout on Friday went like the one before"))!!
        assertEquals(RouterName.GEMMA, rec.route.router)
        k.controller.markShown(rec.utteranceId)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(CardState.NeedsTap, k.card(rec).state)
        assertTrue("the model never files a session by itself", k.train.pending().isEmpty())
        assertEquals("A", rec.final!!.payload["session_letter"]!!.jsonPrimitive.content)
        assertEquals("2026-12-11", rec.final!!.payload["local_date"]!!.jsonPrimitive.content)
        assertTrue(k.controller.confirm(rec.utteranceId))
        assertEquals("2026-12-11", k.train.pendingRepeats().single().localDate)
    }

    @Test fun a_repeat_from_a_chip_waits_for_his_tap_and_never_takes_today_for_tomorrow() = runTest {
        val api = ScriptedRepeatApi()
        val k = kit(trainApi = api)
        val ahead = k.controller.onUtterance(said("remind me to do session A tomorrow"))!!
        assertTrue(k.controller.reroute(ahead.utteranceId, Destination.HEALTH_SESSION_REPEAT))
        runCurrent()
        assertEquals(CardState.Ask, k.card(ahead).state)
        assertEquals(SessionRepeatGrammar.ASK_FUTURE_DATE, k.card(ahead).askLine)

        val negated = k.controller.onUtterance(said("remind me that I didn't do session A yesterday"))!!
        assertTrue(k.controller.reroute(negated.utteranceId, Destination.HEALTH_SESSION_REPEAT))
        runCurrent()
        assertEquals(SessionRepeatGrammar.ASK_NOT_DONE, k.card(negated).askLine)

        val done = k.controller.onUtterance(said("remind me the A workout was on Friday"))!!
        assertTrue(k.controller.reroute(done.utteranceId, Destination.HEALTH_SESSION_REPEAT))
        advanceTimeBy(60_000); runCurrent()
        assertTrue("a chip never files a session at once", k.train.pending().isEmpty())
        val card = k.card(done)
        assertEquals(CardState.NeedsTap, card.state)
        assertEquals("A", card.record.final!!.payload["session_letter"]!!.jsonPrimitive.content)
        assertEquals("2026-12-11", card.record.final!!.payload["local_date"]!!.jsonPrimitive.content)
        assertTrue(k.controller.confirm(done.utteranceId))
        assertEquals("A", k.train.pendingRepeats().single().sessionLetter)
    }

    @Test fun a_conflict_card_comes_back_after_a_restart_and_only_its_labelled_button_replaces() = runTest {
        val api = ScriptedRepeatApi()
        val message = "2026-12-11 already has a full Session B (16 sets)."
        val conflict = """{"letter":"B","sets_logged":16,"full_session":true,"message":"$message"}"""
        api.previewBody = api.previewBody.replace("\"conflict\":null", "\"conflict\":$conflict")
        val first = kit(trainApi = api)
        val rec = first.controller.onUtterance(said("did session A Friday, same as last time"))!!

        val k = kit(trainApi = api)
        k.controller.restore()
        val card = k.card(rec)
        assertEquals(CardState.NeedsTap, card.state)
        assertEquals(message, card.note)
        assertEquals("Replace and file", card.fileLabel)
        assertFalse("no permission stored before his tap", "confirm_overwrite" in card.record.final!!.payload)

        assertFalse("a tap that did not say replace files nothing", k.controller.confirm(rec.utteranceId))
        assertTrue(k.train.pending().isEmpty())
        assertTrue(k.controller.confirm(rec.utteranceId, replace = true))
        assertTrue(k.train.pendingRepeats().single().confirmOverwrite)
        assertTrue(k.train.repeatConflicts().isEmpty())
    }

    @Test fun a_conflict_found_on_sync_stores_no_permission_either() = runTest {
        val api = ScriptedRepeatApi()
        val k = kit(trainApi = api)
        val rec = queuedRepeat(k, api)
        api.online = true
        api.postRepeatResult = { PostResult.Invalid(409, """{"error":"session_conflict","detail":"That day has Session B.",
            "conflict":{"letter":"B","sets_logged":17,"full_session":true,"message":"That day has Session B."}}""") }
        k.train.sync(); k.controller.reconcile()
        val later = kit(trainApi = api)
        later.controller.restore()
        val card = later.card(rec)
        assertEquals("Replace and file", card.fileLabel)
        assertEquals("That day has Session B.", card.note)
        assertFalse("confirm_overwrite" in card.record.final!!.payload)
        assertFalse(later.controller.confirm(rec.utteranceId))
        assertTrue(later.controller.undo(rec.utteranceId))
        assertEquals("Undone. Nothing was logged.", RouteCard.undoneLine(later.card(rec).record))
    }
}
