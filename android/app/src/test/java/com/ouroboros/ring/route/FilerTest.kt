package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.CaptureStore
import com.ouroboros.ring.bigbrain.ContractJson
import com.ouroboros.ring.bigbrain.Correction
import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.DoorBody
import com.ouroboros.ring.bigbrain.Filed
import com.ouroboros.ring.bigbrain.FiledState
import com.ouroboros.ring.bigbrain.FiledVia
import com.ouroboros.ring.bigbrain.FinalRoute
import com.ouroboros.ring.bigbrain.Fixtures
import com.ouroboros.ring.bigbrain.OpKind
import com.ouroboros.ring.bigbrain.Utterance
import com.ouroboros.ring.bigbrain.decodeContract
import com.ouroboros.ring.health.PostResult
import com.ouroboros.ring.train.ComplianceBody
import com.ouroboros.ring.train.RepeatRequest
import com.ouroboros.ring.train.SessionRepeatGrammar
import com.ouroboros.ring.train.SetsBody
import com.ouroboros.ring.train.TrainApi
import com.ouroboros.ring.train.TrainRepo
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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

class FilerTest {

    @get:Rule val tmp = TemporaryFolder()

    private val clock = { Instant.parse("2026-12-14T12:42:11Z") }
    private val store by lazy { CaptureStore(File(tmp.root, "capture"), clock) }
    private var api: TrainApi = RouteKit.NoServer
    private val train by lazy { TrainRepo(tmp.root, object : TrainApi {
        override suspend fun today(date: String, start: Boolean) = api.today(date, start)
        override suspend fun postSets(body: SetsBody) = api.postSets(body)
        override suspend fun postCompliance(body: ComplianceBody) = api.postCompliance(body)
        override suspend fun postRepeat(body: RepeatRequest) = api.postRepeat(body)
    }, clock) }
    private val filer by lazy { Filer(store, train, { RouteKit.ctx() }) }

    private fun fixture(name: String) = Utterance.serializer().decodeContract(Fixtures.text(name))!!

    /** A fixture record turned back to the moment before filing, with [final]. */
    private fun ready(name: String, final: FinalRoute? = null, shown: Boolean = true): Utterance {
        val f = fixture(name)
        return f.copy(final = final ?: f.final, filed = Filed.PENDING_NONE, correction = Correction.NONE, shown = shown)
    }

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun a_complete_set_files_one_row_per_set_through_train_repo() {
        val rec = ready("utterance_short_set.json")
        val o = filer.file(rec, null) as FileOutcome.Done
        assertTrue(o.ops.isEmpty())
        val pending = train.pending()
        val sets = pending.mapNotNull { it.set }
        assertEquals(listOf(1, 2), sets.map { it.setIndex })
        assertTrue(sets.all { it.exerciseId == "db_press" && it.loadValue == 25.0 && it.unit == "lb" && it.reps == 8 && it.rir == 2 })
        assertTrue(sets.all { it.entry == "voice" && it.localDate == "2026-12-14" })
        val parses = pending.mapNotNull { it.parse }
        assertEquals(2, parses.size)
        assertEquals(rec.utteranceId, parses[0].parseId)
        assertEquals(rec.utteranceId, sets[0].parseId)
        assertTrue(parses.all { it.outcome == "accepted" && it.parser == "regex" })
        assertEquals(Filed(FiledState.PENDING, FiledVia.TRAINING, sets[0].setId, null, null, "2026-12-14T12:42:11Z"), o.filed)
    }

    @Test fun a_set_without_rir_opens_the_confirm_card_and_files_nothing() {
        val f = fixture("utterance_short_set.json").final!!
        val noRir = JsonObject(f.payload - "rir")
        val rec = ready("utterance_short_set.json", f.copy(payload = noRir))
        val o = filer.file(rec, null)
        assertTrue(o is FileOutcome.SetCard)
        assertTrue(train.pending().isEmpty())
        // The set's own card, keyed by its utterance id (round 3, finding 3); the tab's own draft is untouched.
        assertNull(train.openDraft())
        val draft = train.routeDraft(rec.utteranceId)!!
        assertTrue(draft.hasCard)
        assertEquals((o as FileOutcome.SetCard).setId, draft.setId)
        assertEquals(rec.utteranceId, draft.attempts.single().parse.parseId)
        assertEquals(null, draft.values.rir)
        assertEquals("db_press", draft.values.exerciseId)
        // The same utterance again does not add a second attempt.
        filer.file(rec, null)
        assertEquals(1, train.routeDraft(rec.utteranceId)!!.attempts.size)
    }

    @Test fun a_filing_replayed_after_an_interruption_writes_the_same_ids_once() {
        // The process died after TrainRepo took the rows and before the record said filed: the
        // restored window files the same record state again (review round 1, finding 8).
        val day = ready("utterance_short_set.json", FinalRoute(Destination.HEALTH_DAY, null,
            obj("""{"kind":"done","item":"stretch","text":"Stretch"}""")))
        val first = filer.file(day, null) as FileOutcome.Done
        val again = filer.file(day, null) as FileOutcome.Done
        val events = train.pending().mapNotNull { it.event }
        assertEquals(1, events.size)
        assertEquals(first.filed.ref, again.filed.ref)
        assertEquals(events.single().eventId, again.filed.ref)
        // The id is derived from the utterance, not random: a fresh Filer on the same record agrees.
        assertEquals(Filer.rowId(day, "event", 0), events.single().eventId)

        val set = ready("utterance_short_set.json")
        val s1 = filer.file(set, null) as FileOutcome.Done
        val s2 = filer.file(set, null) as FileOutcome.Done
        val sets = train.pending().mapNotNull { it.set }
        assertEquals(listOf(1, 2), sets.map { it.setIndex })
        assertEquals(s1.filed.ref, s2.filed.ref)
        assertEquals(listOf(Filer.rowId(set, "set", 0), Filer.rowId(set, "set", 1)), sets.map { it.setId })
        // A filing after a correction is a new row under another id.
        val corrected = set.copy(correction = Correction("reroute", "2026-12-14T12:43:00Z", null))
        assertFalse(Filer.rowId(corrected, "set", 0) == Filer.rowId(set, "set", 0))
    }

    @Test fun day_items_and_notes_are_training_events() {
        val day = ready("utterance_short_set.json", FinalRoute(Destination.HEALTH_DAY, null,
            obj("""{"kind":"done","item":"stretch","text":"Stretch"}""")))
        val o = filer.file(day, null) as FileOutcome.Done
        val ev = train.pending().mapNotNull { it.event }.single()
        assertEquals("done", ev.kind)
        assertEquals("stretch", ev.item)
        assertEquals("voice", ev.source)
        assertEquals(ev.eventId, o.filed.ref)
        assertEquals(day.utteranceId, train.pending().mapNotNull { it.parse }.single().parseId)

        val note = FinalRoute(Destination.HEALTH_NOTE, null, obj("""{"text":"the gym was loud"}"""))
        val unseen = ready("utterance_short_set.json", note, shown = false)
        assertTrue(filer.file(unseen, null) is FileOutcome.Ask)
        val seen = ready("utterance_short_set.json", note, shown = true)
        assertTrue(filer.file(seen, null) is FileOutcome.Done)
        assertEquals("note", train.pending().mapNotNull { it.event }.last().kind)
    }

    @Test fun a_task_is_the_exact_door_call_of_the_contract() {
        val rec = ready("utterance_task_reroute.json")
        val nb = Instant.parse("2026-12-14T14:06:02Z")
        val o = filer.file(rec, nb) as FileOutcome.Done
        val op = o.ops.single()
        assertEquals(OpKind.DOOR, op.kind)
        assertEquals("2026-12-14T14:06:02Z", op.notBefore)
        val body = ContractJson.decodeFromJsonElement(DoorBody.serializer(), op.body)
        val call = obj(Fixtures.text("door_task_call.json"))["params"]!!.jsonObject
        assertEquals((call["name"] as JsonPrimitive).content, body.tool)
        assertEquals(call["arguments"], body.arguments)
        assertEquals("phone:" + rec.utteranceId, body.session)
        assertEquals(Filed(FiledState.PENDING, FiledVia.DOOR, null, "phone:" + rec.utteranceId, null, null), o.filed)
    }

    @Test fun notes_and_dictations_are_the_exact_dictation_bodies_of_the_contract() {
        val dict = ready("utterance_dictation.json")
        val d = filer.file(dict, null) as FileOutcome.Done
        assertEquals(OpKind.DICTATION, d.ops.single().kind)
        assertEquals(obj(Fixtures.text("dictation_request.json")), d.ops.single().body)
        assertEquals(FiledVia.PHONE, d.filed.via)
        assertEquals(dict.utteranceId, d.filed.ref)

        val want = obj(Fixtures.text("dictation_note_request.json"))
        val note = fixture("utterance_short_set.json").copy(
            utteranceId = (want["utterance_id"] as JsonPrimitive).content,
            at = (want["said_at"] as JsonPrimitive).content,
            audio = null,
            final = FinalRoute(Destination.PROJECT_NOTE, "pusula", obj("""{"text":"Ask the pilot school for the October numbers."}""")),
            filed = Filed.PENDING_NONE,
        )
        val n = filer.file(note, null) as FileOutcome.Done
        assertEquals(want, n.ops.single().body)

        val noAudio = dict.copy(audio = null)
        assertTrue(filer.file(noAudio, null) is FileOutcome.Failed)
    }

    @Test fun a_floor_action_asks_until_the_floor_tab_resolves_it() {
        val payload = obj("""{"action":"hold","item_words":"physics verifier","note":"waiting on the lawyer"}""")
        val rec = ready("utterance_short_set.json", FinalRoute(Destination.FLOOR_ACTION, null, payload))
        val ask = filer.file(rec, null)
        assertEquals(FileOutcome.Ask(RouteCard.FLOOR_LATER), ask)
        filer.floorResolver = FloorResolver { p ->
            FloorResolution.Press((p["action"] as JsonPrimitive).content, "spec:physics-verifier", (p["note"] as JsonPrimitive).content)
        }
        val o = filer.file(rec, null) as FileOutcome.Done
        val body = ContractJson.decodeFromJsonElement(DoorBody.serializer(), o.ops.single().body)
        val call = obj(Fixtures.text("door_floor_act_call.json"))["params"]!!.jsonObject
        assertEquals("floor_act", body.tool)
        assertEquals(call["arguments"], body.arguments)
    }

    @Test fun cancel_removes_queued_filing_ops_only() {
        val rec = ready("utterance_task_reroute.json")
        val o = filer.file(rec, Instant.parse("2026-12-14T14:06:02Z")) as FileOutcome.Done
        store.enqueue(o.ops)
        assertEquals(1, filer.cancellable(rec.utteranceId).size)
        assertTrue(filer.cancel(rec.utteranceId))
        assertTrue(filer.cancellable(rec.utteranceId).isEmpty())
        // A claimed op may have left: cancel says so.
        val o2 = filer.file(rec, null) as FileOutcome.Done
        store.enqueue(o2.ops)
        assertNotNull(store.claim(o2.ops.single().opId))
        assertFalse(filer.cancel(rec.utteranceId))
    }

    @Test fun training_rows_land_after_their_200_and_fail_when_refused() = runTest {
        val rec = ready("utterance_short_set.json")
        val filed = (filer.file(rec, null) as FileOutcome.Done).filed
        val withFiled = rec.copy(filed = filed)
        assertEquals(null, filer.reconcile(withFiled, "t"))
        api = object : TrainApi {
            override suspend fun today(date: String, start: Boolean): PostResult = PostResult.NetworkError("x")
            override suspend fun postSets(body: SetsBody): PostResult = PostResult.Ok("""{"stored": 4, "duplicate": 0, "rejected": []}""")
            override suspend fun postCompliance(body: ComplianceBody): PostResult = PostResult.Ok("{}")
        }
        train.sync()
        assertEquals(FiledState.LANDED, filer.reconcile(withFiled, "t")!!.state)

        val second = ready("utterance_task_reroute.json", FinalRoute(Destination.HEALTH_SET, null,
            obj("""{"exercise":"dumbbell press","reps":8,"load_value":25,"unit":"lb","rir":2}""")))
        val f2 = (filer.file(second, null) as FileOutcome.Done).filed
        api = object : TrainApi {
            override suspend fun today(date: String, start: Boolean): PostResult = PostResult.NetworkError("x")
            override suspend fun postSets(body: SetsBody): PostResult =
                PostResult.Ok("""{"stored": 0, "duplicate": 0, "rejected": [{"set_id": "${f2.ref}", "errors": ["unknown exercise"]}]}""")
            override suspend fun postCompliance(body: ComplianceBody): PostResult = PostResult.Ok("{}")
        }
        train.sync()
        val failed = filer.reconcile(second.copy(filed = f2), "t")!!
        assertEquals(FiledState.FAILED, failed.state)
        assertTrue(failed.error!!.contains("unknown exercise"))
    }

    @Test fun session_repeat_files_deterministic_uuid4_once_and_refuses_future_dates() = runTest {
        val uuid4 = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        val rec = ready(
            "utterance_short_set.json",
            FinalRoute(Destination.HEALTH_SESSION_REPEAT, null, obj("""{"session_letter":"A","local_date":"2026-12-11"}""")),
        )
        val first = filer.file(rec, null) as FileOutcome.Done
        val replay = filer.file(rec, null) as FileOutcome.Done
        assertEquals(first.filed.ref, replay.filed.ref)
        assertTrue("repeat_id must be a lowercase UUID4", uuid4.matches(first.filed.ref!!))
        val queued = train.pendingRepeats().single()
        assertEquals(first.filed.ref, queued.repeatId)
        assertEquals("A", queued.sessionLetter)
        assertEquals("2026-12-11", queued.localDate)
        assertEquals("voice", queued.entry)
        assertFalse(queued.confirmOverwrite)
        assertEquals(rec.utteranceId, queued.utteranceId)

        // Future date in payload is refused without queuing.
        val future = ready(
            "utterance_short_set.json",
            FinalRoute(Destination.HEALTH_SESSION_REPEAT, null, obj("""{"session_letter":"A","local_date":"2026-12-20"}""")),
        )
        assertTrue(filer.file(future, null) is FileOutcome.Failed)
        assertEquals(1, train.pendingRepeats().size)
    }

    @Test fun a_repeat_without_a_day_asks_and_the_record_never_gives_the_permission_to_replace() {
        val noDay = ready(
            "utterance_short_set.json",
            FinalRoute(Destination.HEALTH_SESSION_REPEAT, null, obj("""{"session_letter":"A","local_date":null}""")),
        )
        assertEquals("a day he did not say is never today", FileOutcome.Ask(SessionRepeatGrammar.ASK_WHICH_DAY), filer.file(noDay, null))
        assertTrue(train.pending().isEmpty())

        val stored = ready(
            "utterance_short_set.json",
            FinalRoute(Destination.HEALTH_SESSION_REPEAT, null,
                obj("""{"session_letter":"A","local_date":"2026-12-11","confirm_overwrite":true}""")),
        )
        filer.file(stored, null)
        assertFalse("only his tap replaces a session", train.pendingRepeats().single().confirmOverwrite)
    }
}
