package com.ouroboros.ring.train

import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class TrainRepoTest {

    @get:Rule val tmp = TemporaryFolder()

    /** Scripted server. Records every body it receives. */
    private class FakeApi : TrainApi {
        var online = true
        /** False: posts succeed but GET /today fails (the connection drops between them). */
        var todayOnline = true
        var todayBody: String = TODAY_JSON
        var previewResponse: (RepeatPreviewRequest) -> PostResult = { PostResult.Ok(TrainingFixtures.text("repeat_preview_response.json")) }
        var setsResponse: (SetsBody) -> PostResult = { PostResult.Ok("""{"stored":${it.sets.size},"duplicate":0,"rejected":[]}""") }
        val setPosts = mutableListOf<SetsBody>()
        val eventPosts = mutableListOf<ComplianceBody>()
        val repeatPosts = mutableListOf<RepeatRequest>()
        val undoPosts = mutableListOf<RepeatUndoRequest>()
        var todayCalls = 0
        val stored = mutableSetOf<String>()
        var complianceResponse: (ComplianceBody) -> PostResult = {
            PostResult.Ok("""{"stored":${it.events.size},"duplicate":0,"rejected":[]}""")
        }
        var repeatResponse: suspend (RepeatRequest) -> PostResult = {
            PostResult.Ok(TrainingFixtures.text("repeat_commit_response.json"))
        }
        var undoResponse: (RepeatUndoRequest) -> PostResult = {
            PostResult.Ok(TrainingFixtures.text("repeat_undo_response.json"))
        }

        override suspend fun today(date: String, start: Boolean): PostResult {
            if (!online || !todayOnline) return PostResult.NetworkError("offline")
            todayCalls++
            return PostResult.Ok(todayBody)
        }

        override suspend fun postSets(body: SetsBody): PostResult {
            if (!online) return PostResult.NetworkError("offline")
            setPosts += body
            val r = setsResponse(body)
            if (r is PostResult.Ok) body.sets.forEach { stored += it.setId }
            return r
        }

        override suspend fun postCompliance(body: ComplianceBody): PostResult {
            if (!online) return PostResult.NetworkError("offline")
            eventPosts += body
            return complianceResponse(body)
        }

        override suspend fun postRepeat(body: RepeatRequest): PostResult {
            if (!online) return PostResult.NetworkError("offline")
            repeatPosts += body
            return repeatResponse(body)
        }

        override suspend fun previewRepeat(body: RepeatPreviewRequest): PostResult =
            if (!online) PostResult.NetworkError("offline") else previewResponse(body)

        override suspend fun undoRepeat(body: RepeatUndoRequest): PostResult {
            if (!online) return PostResult.NetworkError("offline")
            undoPosts += body
            return undoResponse(body)
        }
    }

    private fun set(id: String, date: String = "2026-12-04", unit: String = "kg") = TrainSetRow(
        setId = id, localDate = date, sessionLetter = "A", programVersion = 1,
        exerciseId = "trap_bar_deadlift", setIndex = 1, loadValue = 100.0, unit = unit,
        reps = 8, rir = 2, entry = "voice", loggedAt = "2026-12-04T15:00:00Z",
        original = SetValues("trap_bar_deadlift", 1, 100.0, "kg", 8, null, 2), parseId = "p-$id",
    )

    private fun parse(id: String, setId: String?) = TrainParseRow(
        parseId = id, transcript = "deadlift 100 kilos 8 reps two left", parser = "regex",
        outcome = "accepted", setId = setId,
    )

    private fun event(id: String) = TrainEventRow(
        eventId = id, localDate = "2026-12-04", kind = "done", item = "stretch", source = "tap",
    )

    @Test fun today_served_from_cache_when_offline() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        val friday = LocalDate.parse("2026-12-04")
        val fresh = repo.today(friday)
        assertEquals(TodaySource.FRESH, fresh.source)
        assertEquals("A", fresh.today!!.kind)

        api.online = false
        val same = TrainRepo(tmp.root, api).today(friday)
        assertEquals(TodaySource.CACHE, same.source)
        assertEquals("A", same.today!!.kind)
        assertEquals(2, same.today!!.exercises.size)
        assertNull(same.label)

        // A new training weekday offline: the cached next_session, labeled.
        val monday = repo.today(LocalDate.parse("2026-12-07"))
        assertEquals(TodaySource.NEXT_FROM_CACHE, monday.source)
        assertEquals("B", monday.today!!.kind)
        assertEquals("2026-12-07", monday.today!!.date)
        assertEquals(listOf("romanian_deadlift"), monday.today!!.exercises.map { it.id })
        assertEquals(TrainRepo.FROM_LAST_SYNC, monday.label)

        // A new rest weekday offline: rest.
        val saturday = repo.today(LocalDate.parse("2026-12-05"))
        assertEquals("rest", saturday.today!!.kind)
        assertEquals(TrainRepo.OFFLINE_MAY_DIFFER, saturday.label)

        // No cache at all.
        val empty = TrainRepo(tmp.newFolder("empty"), api).today(friday)
        assertEquals(TodaySource.NONE, empty.source)
        assertNull(empty.today)
    }

    @Test fun outbox_survives_restart() = runTest {
        val api = FakeApi()
        TrainRepo(tmp.root, api).appendSetWithParses(set("s1"), listOf(parse("p-s1", "s1")))
        TrainRepo(tmp.root, api).appendEvent(event("e1"))

        val reopened = TrainRepo(tmp.root, api)
        val pending = reopened.pending()
        assertEquals(listOf("set:s1", "parse:p-s1", "event:e1"), pending.map { it.type + ":" + it.id })
        assertEquals(100.0, pending[0].set!!.loadValue!!, 0.0)
        assertEquals("kg", pending[0].set!!.unit)
        assertEquals(1, reopened.pendingSets("2026-12-04").size)

        val res = reopened.sync()
        assertEquals(0, res.remaining)
        assertEquals(setOf("s1"), api.stored)
    }

    @Test fun sync_twice_sends_each_set_once() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.appendSetWithParses(set("s1"), listOf(parse("p-s1", "s1")))
        repo.appendSet(set("s2"))
        repo.appendEvent(event("e1"))

        val first = repo.sync()
        val second = repo.sync()
        assertEquals(4, first.sent)
        assertEquals(0, second.sent)
        assertEquals(1, api.setPosts.size)
        assertEquals(listOf("s1", "s2"), api.setPosts.flatMap { b -> b.sets.map { it.setId } })
        assertEquals(listOf("p-s1"), api.setPosts.flatMap { b -> b.parses.map { it.parseId } })
        assertEquals(1, api.eventPosts.size)
        assertTrue(repo.pending().isEmpty())

        // A set appended after a sync goes out on the next one, alone.
        repo.appendSet(set("s3"))
        repo.sync()
        assertEquals(listOf("s1", "s2", "s3"), api.setPosts.flatMap { b -> b.sets.map { it.setId } })
    }

    @Test fun failed_post_keeps_outbox() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.appendSet(set("s1"))
        repo.appendEvent(event("e1"))

        api.online = false
        val offline = repo.sync()
        assertTrue(offline.retry)
        assertEquals(2, offline.remaining)

        api.online = true
        api.setsResponse = { PostResult.ServerError(503) }
        val down = repo.sync()
        assertTrue(down.retry)
        assertEquals(2, repo.pending().size)

        api.setsResponse = { PostResult.Unauthorized }
        val refused = repo.sync()
        assertNotNull(refused.error)
        assertEquals(2, repo.pending().size)
        assertTrue(api.eventPosts.isEmpty())

        api.setsResponse = { PostResult.Ok("""{"stored":1,"duplicate":0,"rejected":[]}""") }
        val ok = repo.sync()
        assertEquals(0, ok.remaining)
        assertEquals(0, ok.rejected)
    }

    @Test fun rejected_rows_are_kept_and_counted() = runTest {
        val api = FakeApi()
        api.setsResponse = {
            PostResult.Ok("""{"stored":1,"duplicate":0,"rejected":[{"set_id":"bad","problems":["missing unit (kg or lb)"]}]}""")
        }
        val repo = TrainRepo(tmp.root, api)
        repo.appendSet(set("good"))
        repo.appendSet(set("bad"))
        val res = repo.sync()

        assertEquals(1, res.rejected)
        assertEquals(0, res.remaining)
        assertEquals(1, repo.rejectedCount())
        val kept = TrainRepo(tmp.root, api).rejected().single()
        assertEquals("bad", kept.id)
        assertEquals("bad", kept.set!!.setId)
        assertTrue(kept.problem!!.contains("missing unit"))

        // Nothing is re-sent, and the count survives a restart.
        repo.sync()
        assertEquals(1, api.setPosts.size)
        assertEquals(1, TrainRepo(tmp.root, api).rejectedCount())
    }

    @Test fun carry_set_posts_distance_with_null_reps() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.appendSet(set("c1").copy(exerciseId = "farmer_carry", reps = null, distanceM = 40.0, loadValue = 20.0))
        repo.sync()
        val wire = TrainJson.encodeToString(SetsBody.serializer(), api.setPosts.single())
        assertTrue(wire, wire.contains("\"reps\":null"))
        assertTrue(wire, wire.contains("\"distance_m\":40.0"))
        assertTrue(wire, wire.contains("\"schema\":\"training_set/1\""))
    }

    // ---------------- phase 2 review round 1 ----------------

    @Test fun acknowledged_set_stays_counted_when_refresh_fails() = runTest {
        // Finding 2: a cached plan with no sets; set 1 posts fine, then GET /today fails.
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        val friday = LocalDate.parse("2026-12-04")
        repo.today(friday)
        repo.appendSet(set("s1"))
        api.todayOnline = false
        val res = repo.syncAndRefresh(friday)
        assertTrue("a failed refresh asks for a retry", res.retry)
        assertTrue(repo.pending().isEmpty())
        assertEquals(setOf("s1"), api.stored)
        // The acknowledged row moved to the local logged file; the counter still sees it.
        val reopened = TrainRepo(tmp.root, api)
        assertEquals(listOf("s1"), reopened.localSets("2026-12-04").map { it.setId })
        val ex = reopened.cached()!!.exercises.first { it.id == "trap_bar_deadlift" }
        assertTrue(ex.logged.isEmpty())
        val merged = reopened.loggedFor(ex, "2026-12-04")
        assertEquals(1, merged.size)
        assertEquals(2, TrainRepo.nextSetIndex(merged))
        // An outbox row for the same date counts too, once.
        reopened.appendSet(set("s2").copy(setIndex = 2))
        assertEquals(3, TrainRepo.nextSetIndex(reopened.loggedFor(ex, "2026-12-04")))

        // A refresh that shows s1 drops it locally; the union still counts it once.
        api.todayOnline = true
        api.todayBody = TODAY_JSON.replace("\"last\":[],\"logged\":[]",
            "\"last\":[],\"logged\":[{\"set_id\":\"s1\",\"local_date\":\"2026-12-04\",\"set_index\":1,\"unit\":\"kg\"}]")
        api.setsResponse = { PostResult.Ok("{\"stored\":0,\"duplicate\":1,\"rejected\":[]}") }
        val ok = reopened.syncAndRefresh(friday)
        assertTrue(!ok.retry)
        // s1 shown by the server: dropped locally. s2 was acknowledged but not shown: kept.
        assertEquals(listOf("s2"), reopened.localSets("2026-12-04").map { it.setId })
        val fresh = reopened.cached()!!.exercises.first { it.id == "trap_bar_deadlift" }
        assertEquals(listOf("s1", "s2"), reopened.loggedFor(fresh, "2026-12-04").map { it.setId })
    }

    @Test fun union_deduplicates_by_set_id() {
        val server = listOf(LoggedSet(setId = "a", setIndex = 1), LoggedSet(setId = "b", setIndex = 2))
        val local = listOf(set("b").copy(setIndex = 2), set("c").copy(setIndex = 3), set("c").copy(setIndex = 3))
        val merged = TrainRepo.mergeLogged(server, local)
        assertEquals(listOf("a", "b", "c"), merged.map { it.setId })
        assertEquals(4, TrainRepo.nextSetIndex(merged))
        assertEquals(1, TrainRepo.nextSetIndex(emptyList()))
    }

    @Test fun recognized_utterance_survives_until_resolved() = runTest {
        // Finding 3: the card disappears (rotation, tab switch) before Accept or Cancel.
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        val values = SetValues("trap_bar_deadlift", 1, 100.0, "kg", 8, null, 2)
        val attempt = ParseAttempt("p1", "2026-12-04T15:00:00Z", "deadlift 100 kilos 8 reps two left", "regex",
            null, null, null, SetGrammar.Result.SetEntry(values))
        val note = ParseAttempt("p2", "2026-12-04T15:00:05Z", "hmm", "regex", null, null, null,
            SetGrammar.Result.NoMatch)
        val draft = ConfirmDraft(values.copy(rir = 3), attempts = listOf(attempt), notes = listOf(note))
            .persistable("2026-12-04")
        repo.saveDraft(draft.toRecord()!!)

        val record = TrainRepo(tmp.root, api).openDraft()!!
        assertEquals(listOf("pending"), record.attempts.map { it.parse.outcome })
        assertEquals("deadlift 100 kilos 8 reps two left", record.attempts.single().parse.transcript)
        val back = record.toDraft()
        assertEquals(values.copy(rir = 3), back.values)
        assertEquals(values, back.original)
        assertEquals("voice", back.entry)
        assertEquals(draft.setId, back.setId)
        assertEquals("2026-12-04", back.localDate)
        assertEquals(listOf("p2"), back.notes.map { it.parseId })

        // A tap-only card has nothing he said: nothing to persist.
        assertNull(ConfirmDraft(values).toRecord())

        // Cancel resolves it: the parse goes to the outbox as discarded and the draft is gone.
        repo.resolveDraft(back.attempts.map { OutboxLine.of(it.row("discarded")) })
        assertNull(TrainRepo(tmp.root, api).openDraft())
        assertEquals(listOf("parse:p1"), repo.pending().map { it.type + ":" + it.id })
        assertEquals("discarded", repo.pending().single().parse!!.outcome)
    }

    @Test fun stretch_video_from_daily_item_else_top_level() {
        // Finding 4: the server puts the video on daily[item=stretch]; an older server only at the top.
        val daily = TrainToday.serializer().decodeOrNull(
            """{"daily":[{"item":"stretch","target":1,"status":"pending","video":{"youtube_id":"CY6QP4ofwx4"}}]}""")!!
        assertEquals("CY6QP4ofwx4", daily.stretchVideo()?.youtubeId)
        val top = TrainToday.serializer().decodeOrNull(
            """{"daily":[{"item":"stretch","target":1,"status":"pending"}],
               "stretch":{"name":"Daily stretch","video":{"youtube_id":"top"}}}""")!!
        assertEquals("top", top.stretchVideo()?.youtubeId)
        assertEquals("Daily stretch", top.stretchName())
        assertNull(TrainToday.serializer().decodeOrNull("""{"daily":[]}""")!!.stretchVideo())
    }

    @Test fun cached_preview_is_the_plan_only_on_its_own_date() = runTest {
        // Round 2 finding 1: Friday's cache previews Monday B. Monday offline shows it as the plan;
        // any other date offline shows the cached session labeled, never silently as the plan.
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.today(LocalDate.parse("2026-12-04"))
        api.online = false

        val monday = repo.today(LocalDate.parse("2026-12-07"))
        assertEquals(TodaySource.NEXT_FROM_CACHE, monday.source)
        assertEquals(TrainRepo.FROM_LAST_SYNC, monday.label)

        for (later in listOf("2026-12-09", "2026-12-11", "2026-12-14")) {
            val v = repo.today(LocalDate.parse(later))
            assertEquals(later, TodaySource.STALE_CACHE, v.source)
            assertEquals(later, "offline - last synced plan, may differ", v.label)
            assertEquals(later, v.today!!.date)
            assertEquals("B", v.today!!.kind)
        }

        // A preview without a date is never the plan on any day.
        api.online = true
        api.todayBody = TODAY_JSON.replace("\"date\":\"2026-12-07\",", "")
        repo.today(LocalDate.parse("2026-12-04"))
        api.online = false
        val undated = repo.today(LocalDate.parse("2026-12-07"))
        assertEquals(TodaySource.STALE_CACHE, undated.source)
        assertEquals(TrainRepo.OFFLINE_MAY_DIFFER, undated.label)
    }

    @Test fun rejected_compliance_events_are_kept_and_counted() = runTest {
        // Round 2 finding 7: a 200 with an event_id in rejected[] keeps the event in train_rejected.jsonl.
        val api = FakeApi()
        api.complianceResponse = {
            PostResult.Ok("""{"stored":1,"duplicate":0,"rejected":[{"event_id":"e-bad","errors":["a done event names its item"]}]}""")
        }
        val repo = TrainRepo(tmp.root, api)
        repo.appendEvent(event("e-good"))
        repo.appendEvent(event("e-bad"))
        val res = repo.sync()
        assertEquals(1, res.rejected)
        assertEquals(1, res.sent)
        assertEquals(0, res.remaining)
        val kept = TrainRepo(tmp.root, api).rejected().single()
        assertEquals("e-bad", kept.id)
        assertEquals("e-bad", kept.event!!.eventId)
        assertTrue(kept.problem!!.contains("names its item"))
        assertEquals(1, TrainRepo(tmp.root, api).rejectedCount())
        // A rejection naming no event we sent is still kept and counted.
        api.complianceResponse = { PostResult.Ok("""{"stored":0,"duplicate":0,"rejected":[{"errors":["?"]}]}""") }
        repo.appendEvent(event("e-3"))
        assertEquals(1, repo.sync().rejected)
        assertEquals(2, repo.rejectedCount())
    }

    @Test fun walks_shown_cap_at_the_target() {
        assertEquals(3.0, walksShown(2.0, 2, 3.0)!!, 0.0)
        assertEquals(2.0, walksShown(1.0, 1, 3.0)!!, 0.0)
        assertEquals(1.0, walksShown(null, 1, 3.0)!!, 0.0)
        assertEquals(4.0, walksShown(4.0, 0, null)!!, 0.0)
    }

    @Test fun outbox_repeat_syncs_and_refreshes_today_and_post_send_undo_voids() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        val req = RepeatRequest(
            repeatId = "c7a1d4e2-3b5c-4f6a-8d9e-1a2b3c4d5e6f",
            localDate = "2026-12-16",
            sessionLetter = "A",
            entry = "voice",
            confirmOverwrite = false,
            utteranceId = "6f1c0c3e-5b1a-4c7e-9a43-0d2f8f3b7a10",
        )
        api.online = false
        repo.appendRepeat(req)
        assertEquals(1, TrainRepo(tmp.root, api).pendingRepeats().size)
        assertTrue(repo.sync().retry)
        assertEquals(1, repo.pending().size)

        // Back online: sync sends /training/session/repeat and refreshes /training/today.
        api.online = true
        val todayBefore = api.todayCalls
        val res = repo.sync()
        assertEquals(1, res.sent)
        assertEquals(0, res.remaining)
        assertEquals(listOf(req.repeatId), api.repeatPosts.map { it.repeatId })
        assertEquals(todayBefore + 1, api.todayCalls)
        assertNotNull(repo.cached())
        assertEquals(req.repeatId, repo.lastCommittedRepeat()?.repeatId)

        // Post-send undo calls /training/session/repeat/undo and refreshes /training/today.
        assertEquals(RepeatUndo.UNDOING, repo.requestRepeatUndo(req.repeatId, "wrong date"))
        assertEquals(RepeatStatus.State.UNDOING, repo.repeatStatuses().single().state)
        repo.sync()
        assertEquals(RepeatUndo.TAKEN_BACK, repo.settledUndo(req.repeatId))
        assertEquals("only the undone banner is left", RepeatStatus.State.UNDONE, repo.repeatStatuses().single().state)
        assertEquals(listOf(req.repeatId), api.undoPosts.map { it.repeatId })
        assertNull(repo.lastCommittedRepeat())
        assertEquals(todayBefore + 2, api.todayCalls)
    }

    @Test fun offline_repeat_409_conflict_surfaces_as_visible_conflict_and_can_overwrite() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        val req = RepeatRequest(
            repeatId = "c7a1d4e2-3b5c-4f6a-8d9e-1a2b3c4d5e6f",
            localDate = "2026-12-14",
            sessionLetter = "A",
            entry = "tap",
            confirmOverwrite = false,
        )
        repo.appendRepeat(req)
        api.repeatResponse = {
            if (!it.confirmOverwrite) PostResult.Invalid(409, TrainingFixtures.text("repeat_conflict_error.json"))
            else PostResult.Ok(TrainingFixtures.text("repeat_commit_response.json"))
        }

        val first = repo.sync()
        assertEquals(0, first.remaining)
        assertEquals(0, first.rejected)
        val conflict = TrainRepo(tmp.root, api).repeatConflicts().single()
        assertEquals(req.repeatId, conflict.request.repeatId)
        assertTrue(conflict.plainMessage.contains("Session B"))

        // User chooses Replace: re-queues with confirmOverwrite = true and clears the conflict card.
        assertTrue(repo.overwriteRepeatConflict(req.repeatId))
        assertTrue(repo.repeatConflicts().isEmpty())
        val second = repo.sync()
        assertEquals(1, second.sent)
        assertTrue(api.repeatPosts.last().confirmOverwrite)
    }

    private val rid = "c7a1d4e2-3b5c-4f6a-8d9e-1a2b3c4d5e6f"
    private fun tapLog(id: String = rid) = RepeatRequest(repeatId = id, localDate = "2026-12-16", sessionLetter = "A", entry = "tap")
    private fun duplicate(undone: Boolean = false) = PostResult.Ok(
        """{"schema":"training_repeat_response/1","repeat_id":"$rid","local_date":"2026-12-16","session_letter":"A",
            "program_version":2,"source_date":null,"source_kind":"targets","stored":0,"duplicate":true,"already_complete":false,
            "set_ids":["11111111-1111-5111-8111-111111111111","22222222-2222-5222-8222-222222222222"],"rederived_days":[],
            "next_session":null${if (undone) ",\"undone\":true" else ""}}""",
    )

    @Test fun undo_of_a_queued_log_removes_its_line_and_nothing_is_ever_sent() = runTest {
        val api = FakeApi().apply { online = false }
        val repo = TrainRepo(tmp.root, api)
        repo.queueRepeat(tapLog())
        // A pass with no network proves the request never left: the line still counts as unsent.
        assertTrue(repo.sync().retry)
        assertEquals(RepeatStatus.State.WAITING, repo.repeatStatuses().single().state)
        assertEquals(RepeatUndo.NOT_SENT, repo.requestRepeatUndo(rid))
        assertTrue(repo.pending().isEmpty())
        api.online = true
        TrainRepo(tmp.root, api).sync()
        assertTrue(api.repeatPosts.isEmpty())
        assertTrue(api.undoPosts.isEmpty())
        assertEquals(RepeatUndo.NOT_SENT, TrainRepo(tmp.root, api).settledUndo(rid))
    }

    @Test fun undo_while_the_log_is_in_flight_is_kept_and_goes_out_after_its_answer() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        val gate = CompletableDeferred<Unit>()
        api.repeatResponse = { gate.await(); PostResult.Ok(TrainingFixtures.text("repeat_commit_response.json")) }
        repo.queueRepeat(tapLog())
        val pass = async { repo.sync() }
        testScheduler.runCurrent()
        assertEquals(1, api.repeatPosts.size)

        assertEquals(RepeatUndo.UNDOING, repo.requestRepeatUndo(rid))
        assertTrue("no undo before the log answered", api.undoPosts.isEmpty())
        assertEquals(setOf(rid), TrainRepo(tmp.root, api).undoingIds())
        assertNull("not undone until the server says so", repo.settledUndo(rid))

        gate.complete(Unit)
        pass.await()
        assertEquals(listOf(rid), api.undoPosts.map { it.repeatId })
        assertEquals(RepeatUndo.TAKEN_BACK, repo.settledUndo(rid))
        assertTrue(repo.pending().isEmpty())
        assertNull(repo.lastCommittedRepeat())
    }

    @Test fun undo_after_a_lost_answer_waits_for_the_server_also_across_a_restart() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        api.repeatResponse = { PostResult.NetworkError("SocketTimeoutException: timeout") }
        repo.queueRepeat(tapLog())
        assertTrue(repo.sync().retry)
        assertEquals("it may have landed", RepeatUndo.UNDOING, repo.requestRepeatUndo(rid))

        val later = TrainRepo(tmp.root, api)
        assertEquals(RepeatStatus.State.UNDOING, later.repeatStatuses().single().state)
        api.repeatResponse = { duplicate() }
        later.sync()
        assertEquals(listOf(rid), api.undoPosts.map { it.repeatId })
        assertEquals(RepeatUndo.TAKEN_BACK, later.settledUndo(rid))
    }

    @Test fun an_undo_the_server_does_not_know_logged_nothing_and_a_missing_route_keeps_it_queued() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.queueRepeat(tapLog())
        repo.sync()
        repo.requestRepeatUndo(rid)
        api.undoResponse = { PostResult.Invalid(404, "<html>Not Found</html>") }
        assertNotNull(repo.sync().error)
        assertEquals("a server without the route is no answer", setOf(rid), repo.undoingIds())
        api.undoResponse = { PostResult.Invalid(404, """{"error":"unknown_repeat","detail":"No such repeat."}""") }
        repo.sync()
        assertEquals(RepeatUndo.NOT_LOGGED, repo.settledUndo(rid))
    }

    @Test fun every_acknowledged_log_leaves_the_undo_banner_a_duplicate_too() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        api.repeatResponse = { PostResult.ServerError(503) }
        repo.queueRepeat(tapLog())
        assertTrue(repo.sync().retry)
        api.repeatResponse = { duplicate() }
        repo.sync()
        val banner = TrainRepo(tmp.root, api).repeatStatuses().single()
        assertEquals(RepeatStatus.State.LOGGED, banner.state)
        assertEquals("Logged Session A for 2026-12-16 (2 sets).", banner.line)
    }

    @Test fun a_tap_on_log_is_on_disk_before_the_request_and_survives_the_process() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.saveRepeatSheetDraft(RepeatSheetDraft(rid, "2026-12-16", "A"))
        var queuedBefore = 0
        api.repeatResponse = {
            queuedBefore = TrainRepo(tmp.root, api).pendingRepeats().size
            awaitCancellation()
        }
        val app = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        var enqueued = 0
        RepeatSender(repo, app, UnconfinedTestDispatcher(testScheduler), onQueued = { enqueued++ }).log(tapLog())
        assertEquals("written before the request", 1, queuedBefore)
        assertEquals("the worker has it too", 1, enqueued)
        app.cancel() // the process dies with the request out
        testScheduler.runCurrent()

        val next = TrainRepo(tmp.root, api)
        assertNull("the sheet does not open again for a queued log", next.repeatSheetDraft())
        assertEquals(listOf(rid), next.pendingRepeats().map { it.repeatId })
        api.repeatResponse = { duplicate() }
        next.sync()
        assertEquals(rid, next.lastCommittedRepeat()?.repeatId)
    }

    @Test fun the_sender_says_how_an_undo_ended() = runTest {
        val api = FakeApi().apply { online = false }
        val repo = TrainRepo(tmp.root, api)
        val io = UnconfinedTestDispatcher(testScheduler)
        val sender = RepeatSender(repo, CoroutineScope(io), io)
        sender.log(tapLog())
        sender.undo(repo.repeatStatuses().single())
        val undone = repo.repeatStatuses().single()
        assertEquals("Undone: Session A for 2026-12-16. Nothing was sent.", undone.line)
        sender.close(undone)
        assertTrue("it said so once", TrainRepo(tmp.root, api).repeatStatuses().isEmpty())

        api.online = true
        val second = "d7a1d4e2-3b5c-4f6a-8d9e-1a2b3c4d5e6f"
        sender.log(tapLog(second))
        api.online = false
        sender.undo(repo.repeatStatuses().single())
        assertEquals("no claim while the server has not answered", RepeatStatus.State.UNDOING, repo.repeatStatuses().single().state)

        // The worker's pass gets the answer later, in another process: the banner still says so, once.
        api.online = true
        val later = TrainRepo(tmp.root, api)
        later.sync()
        val said = later.repeatStatuses().single()
        assertEquals("Undone: Session A for 2026-12-16. It was taken back on the server.", said.line)
        later.undoneShown(said.repeatId)
        assertTrue(TrainRepo(tmp.root, api).repeatStatuses().isEmpty())
        assertEquals("the ledger keeps it", RepeatUndo.TAKEN_BACK, later.settledUndo(second))
    }

    // ---------------- fix round 2 ----------------

    private fun refusal(status: Int, code: String, detail: String) =
        PostResult.Invalid(status, """{"error":"$code","detail":"$detail"}""")
    private val futureDate = refusal(422, "future_date", "2026-12-17 is after today (2026-12-16)")
    private fun acknowledged(id: String) = PostResult.Ok(TrainingFixtures.text("repeat_commit_response.json").replace(rid, id))

    @Test fun a_session_on_the_phones_own_today_waits_for_the_servers_date_and_is_never_refused() = runTest {
        // Just after midnight on the phone: the server's date is still the day before.
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api, phoneDay = { LocalDate.parse("2026-12-17") })
        val other = "d7a1d4e2-3b5c-4f6a-8d9e-1a2b3c4d5e6f"
        repo.queueRepeat(tapLog().copy(localDate = "2026-12-17"))
        repo.queueRepeat(tapLog(other).copy(localDate = "2026-12-14"))
        api.repeatResponse = { if (it.localDate == "2026-12-17") futureDate else acknowledged(it.repeatId) }
        val res = repo.syncAndRefresh(LocalDate.parse("2026-12-17"))
        assertTrue("it is tried again", res.later)
        assertEquals(0, res.rejected)
        assertNull(res.error)
        assertTrue(repo.refusedRepeats().isEmpty())
        assertEquals(listOf(rid), repo.pendingRepeats().map { it.repeatId })
        assertEquals("it holds back no other session", other, repo.lastCommittedRepeat()?.repeatId)
        assertTrue("nor the plan", api.todayCalls > 0)
        val waiting = TrainRepo(tmp.root, api).repeatStatuses().single { it.state == RepeatStatus.State.WAITING }
        assertTrue(waiting.line, waiting.line.contains("sent again later") && waiting.line.contains(TrainRepo.CLOCK_BEHIND))

        // The server's midnight passed: the same request goes through.
        api.repeatResponse = { acknowledged(it.repeatId) }
        assertTrue(!repo.sync().later)
        assertEquals(rid, repo.lastCommittedRepeat()?.repeatId)

        // A day after the phone's own today is a refusal, with both ways forward.
        repo.queueRepeat(tapLog("e7a1d4e2-3b5c-4f6a-8d9e-1a2b3c4d5e6f").copy(localDate = "2026-12-18"))
        api.repeatResponse = { futureDate }
        assertEquals(1, repo.sync().rejected)
        assertTrue(repo.refusedRepeats().single().canSend)
    }

    @Test fun undo_of_a_session_that_waits_for_the_servers_date_logs_nothing() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api, phoneDay = { LocalDate.parse("2026-12-16") })
        repo.queueRepeat(tapLog())
        api.repeatResponse = { futureDate }
        repo.sync()
        repo.requestRepeatUndo(rid)
        repo.sync()
        assertEquals(RepeatUndo.NOT_LOGGED, repo.settledUndo(rid))
        assertTrue(repo.pending().isEmpty())
    }

    @Test fun a_session_the_server_turns_away_says_it_is_not_going_through_and_stays() = runTest {
        val cases = mapOf(
            PostResult.Unauthorized to "token",
            PostResult.LengthRequired to "411",
            PostResult.Invalid(404, "Not Found") to "does not have this feature yet",
        )
        for ((answer, words) in cases) {
            val dir = tmp.newFolder()
            val api = FakeApi()
            val repo = TrainRepo(dir, api)
            repo.queueRepeat(tapLog())
            api.repeatResponse = { answer }
            assertNotNull(repo.sync().error)
            val status = TrainRepo(dir, api).repeatStatuses().single()
            assertEquals(RepeatStatus.State.WAITING, status.state)
            assertTrue("$answer", status.blocked)
            assertTrue("$answer: ${status.line}", status.line.contains("not going through") && status.line.contains(words))
            assertEquals("the session is kept", listOf(rid), repo.pendingRepeats().map { it.repeatId })
            assertEquals(mapOf(rid to ServerAnswer.why(answer)), repo.blockedRepeats())

            // Turned away before anything was read: undo needs no server.
            if (answer is PostResult.Unauthorized) assertEquals(RepeatUndo.NOT_SENT, repo.requestRepeatUndo(rid))
            else {
                api.repeatResponse = { acknowledged(it.repeatId) }
                RepeatSender(repo, CoroutineScope(UnconfinedTestDispatcher(testScheduler)), UnconfinedTestDispatcher(testScheduler)).retry()
                assertEquals(RepeatStatus.State.LOGGED, repo.repeatStatuses().single().state)
            }
        }
    }

    @Test fun sets_that_are_turned_away_explain_the_session_waiting_behind_them() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.appendSet(set("s1"))
        repo.queueRepeat(tapLog())
        api.setsResponse = { PostResult.Unauthorized }
        repo.sync()
        assertTrue(api.repeatPosts.isEmpty())
        assertTrue(repo.repeatStatuses().single().line.contains("not going through"))
    }

    @Test fun a_body_too_large_is_never_sent_again_as_it_was() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.queueRepeat(tapLog())
        api.repeatResponse = { PostResult.TooLarge }
        val res = repo.sync()
        assertTrue(!res.retry)
        assertEquals(1, res.rejected)
        assertTrue(repo.refusedRepeats().single().line.contains("too large"))
        repo.sync()
        assertEquals("not again by itself", 1, api.repeatPosts.size)

        // Sets go out in halves, and one that is too large alone does not hold back the rest.
        listOf("s1", "s2", "big", "s3").forEach { repo.appendSet(set(it)) }
        api.setsResponse = { b ->
            if (b.sets.size > 2 || b.sets.any { it.setId == "big" }) PostResult.TooLarge
            else PostResult.Ok("""{"stored":${b.sets.size},"duplicate":0,"rejected":[]}""")
        }
        val sets = repo.sync()
        assertEquals(setOf("s1", "s2", "s3"), api.stored)
        assertEquals(1, sets.rejected)
        assertTrue(repo.pending().isEmpty())
        assertEquals("no body twice", api.setPosts.size, api.setPosts.map { b -> b.sets.map { it.setId } }.distinct().size)
        assertEquals("big", repo.rejected().last().id)
    }

    @Test fun every_refused_session_can_be_sent_again_or_dropped() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        val io = UnconfinedTestDispatcher(testScheduler)
        val again = mutableListOf<Triple<String?, String, String>>()
        val sender = RepeatSender(repo, CoroutineScope(io), io, onSentAgain = { uid, was, id -> again += Triple(uid, was, id) })
        api.repeatResponse = { refusal(422, "before_program_start", "2026-12-16 is before the program start (2026-12-20)") }
        sender.log(tapLog().copy(utteranceId = "u-1"))
        val refused = repo.refusedRepeats().single()
        assertEquals("Session A for 2026-12-16 was not logged: 2026-12-16 is before the program start (2026-12-20).", refused.line)

        // Refused again: one row, still there.
        sender.sendAgain(refused)
        assertEquals(1, repo.refusedRepeats().size)
        assertEquals(2, api.repeatPosts.size)

        // Accepted: the same id, so the server logs it once, and the refusal is gone.
        api.repeatResponse = { acknowledged(it.repeatId) }
        sender.sendAgain(repo.refusedRepeats().single())
        assertEquals(listOf(rid, rid, rid), api.repeatPosts.map { it.repeatId })
        assertEquals(Triple("u-1", rid, rid), again.last())
        assertTrue(TrainRepo(tmp.root, api).refusedRepeats().isEmpty())
        assertTrue("nothing of it is left among the refused rows", repo.rejected().isEmpty())
        assertEquals(RepeatStatus.State.LOGGED, repo.repeatStatuses().single().state)
        assertTrue(repo.sentAgain(rid))

        // An id the server holds for another session: sent again under a new one.
        val other = "d7a1d4e2-3b5c-4f6a-8d9e-1a2b3c4d5e6f"
        api.repeatResponse = { refusal(409, "repeat_id_conflict", "this repeat_id already logged Session B on 2026-12-14") }
        sender.log(tapLog(other))
        assertTrue(!repo.refusedRepeats().single().line.contains("repeat_id"))
        api.repeatResponse = { acknowledged(it.repeatId) }
        sender.sendAgain(repo.refusedRepeats().single())
        assertTrue(api.repeatPosts.last().repeatId != other)
        assertTrue(repo.refusedRepeats().isEmpty())

        // Dropped: gone from the screen and never sent.
        api.repeatResponse = { refusal(422, "invalid_session", "the program has no session with that letter (it has A, B)") }
        sender.log(tapLog("e7a1d4e2-3b5c-4f6a-8d9e-1a2b3c4d5e6f"))
        val posts = api.repeatPosts.size
        sender.close(repo.refusedRepeats().single())
        repo.sync()
        assertTrue(repo.refusedRepeats().isEmpty())
        assertEquals(posts, api.repeatPosts.size)
    }

    @Test fun every_answer_to_an_undo_is_said() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.queueRepeat(tapLog())
        repo.sync()
        repo.requestRepeatUndo(rid)
        for ((answer, words) in mapOf(
            PostResult.Unauthorized to "token",
            PostResult.LengthRequired to "411",
            PostResult.Invalid(404, "Not Found") to "does not have this feature yet",
            PostResult.ServerError(503) to "503",
        )) {
            api.undoResponse = { answer }
            repo.sync()
            val status = repo.repeatStatuses().single()
            assertEquals(RepeatStatus.State.UNDOING, status.state)
            assertTrue("$answer: ${status.line}", status.line.contains(words))
            assertEquals("$answer", answer !is PostResult.ServerError, status.blocked)
        }

        // Refused: the session is still logged, and the undo can be sent again.
        api.undoResponse = { refusal(422, "invalid_request", "reason must be text or null") }
        repo.sync()
        val refused = repo.refusedRepeats().single()
        assertTrue(refused.line, refused.line.contains("still logged") && refused.line.contains("eason must be text"))
        assertEquals(RepeatStatus.State.LOGGED, repo.repeatStatuses().single().state)
        assertEquals(rid, repo.sendRefusedAgain(refused))
        api.undoResponse = { PostResult.Ok(TrainingFixtures.text("repeat_undo_response.json")) }
        repo.sync()
        assertEquals(RepeatStatus.State.UNDONE, repo.repeatStatuses().single().state)
        assertTrue(repo.refusedRepeats().isEmpty())
    }

    // ---------------- the repeat preview ----------------

    private fun previewSet(i: Int, load: Double?, reps: Int?, distance: Double? = null) = RepeatPreviewSet(i, load, "kg", reps, distance, 2)
    private fun block(vararg sets: RepeatPreviewSet, measure: String = "reps", perSide: Boolean = false) =
        RepeatPreviewExercise("db_bench", "Dumbbell bench press", measure, perSide, "prior_session", sets.toList())

    @Test fun the_preview_lists_sets_that_differ_and_sums_up_equal_ones() {
        assertEquals("Dumbbell bench press: 2 sets, 30 kg x 8 reps",
            formatPreviewExerciseLine(block(previewSet(1, 30.0, 8), previewSet(2, 30.0, 8))))
        assertEquals("Dumbbell bench press: 12 x 20 kg, 10 x 22.5 kg",
            formatPreviewExerciseLine(block(previewSet(1, 20.0, 12), previewSet(2, 22.5, 10))))
        assertEquals("only the last one differs", "Dumbbell bench press: 12 x 20 kg, 12 x 20 kg, 9 x 20 kg per side",
            formatPreviewExerciseLine(block(previewSet(1, 20.0, 12), previewSet(2, 20.0, 12), previewSet(3, 20.0, 9), perSide = true)))
        assertEquals("Dumbbell bench press: 40 m x 20 kg, 30 m x 24 kg",
            formatPreviewExerciseLine(block(previewSet(1, 20.0, null, 40.0), previewSet(2, 24.0, null, 30.0), measure = "distance_m")))
        assertEquals("Dumbbell bench press: 12 reps, 10 reps",
            formatPreviewExerciseLine(block(previewSet(1, null, 12), previewSet(2, null, 10))))
    }

    @Test fun skipped_exercises_read_as_names() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        repo.refreshToday(LocalDate.parse("2026-12-04"))
        java.io.File(tmp.root, IntakeController.PROFILE_CACHE_FILE).writeText(TrainingFixtures.text("profile_get_response.json"))
        val names = repo.exerciseNames()
        assertEquals("Skipped from older plan: One-arm dumbbell row, RDL, Unknown lift.",
            skippedExercisesLine(listOf("db_row", "romanian_deadlift", "unknown_lift"), names))
        assertNull(skippedExercisesLine(emptyList(), names))
    }

    @Test fun a_preview_that_does_not_come_says_why_and_never_stops_him_from_saving_a_past_day() {
        val today = LocalDate.parse("2026-12-17")
        fun problem(res: PostResult, day: String = "2026-12-17") = repeatPreviewProblem(res, "A", day, today)
        for ((answer, words) in mapOf(
            PostResult.NetworkError("offline") to "Offline right now",
            PostResult.ServerError(503) to "503",
            PostResult.Unauthorized to "token",
            PostResult.LengthRequired to "411",
            PostResult.Invalid(404, "Not Found") to "does not have this feature yet",
            PostResult.Invalid(200, "unreadable training_repeat_preview") to "could not be read",
            futureDate to TrainRepo.CLOCK_BEHIND,
        )) {
            assertTrue("$answer: ${problem(answer).text}", problem(answer).text.contains(words))
            assertTrue("$answer", problem(answer).canQueue)
        }
        val refused = problem(refusal(422, "before_program_start", "2026-12-01 is before the program start (2026-12-04)"), "2026-12-01")
        assertTrue(refused.text.startsWith("2026-12-01 is before the program start (2026-12-04)."))
        assertTrue(!refused.canQueue)
        assertTrue("a day ahead of the phone is no clock problem", !problem(futureDate, "2026-12-18").canQueue)
        assertTrue(!problem(PostResult.TooLarge).canQueue)
    }

    @Test fun a_refused_log_shows_its_day_letter_and_reason() = runTest {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        api.repeatResponse = { PostResult.Invalid(400, """{"error":"invalid_request","detail":"That day is before the program started."}""") }
        repo.queueRepeat(tapLog())
        assertEquals(1, repo.sync().rejected)
        val refused = repo.refusedRepeats().single()
        assertEquals("Session A for 2026-12-16 was not logged: That day is before the program started.", refused.line)
        assertEquals("it is not counted as a nameless row", 0, repo.refusedRowCount())
        repo.closeRefusedRepeat(refused)
        assertTrue(TrainRepo(tmp.root, api).refusedRepeats().isEmpty())
        assertEquals("the line itself is kept", 1, repo.rejectedCount())
    }

    @Test fun a_held_conflict_never_carries_the_permission_to_replace() {
        val repo = TrainRepo(tmp.root, FakeApi())
        repo.holdRepeatConflict(PendingRepeatConflict(tapLog().copy(confirmOverwrite = true), "Already has Session B."))
        assertEquals(false, TrainRepo(tmp.root, FakeApi()).repeatConflicts().single().request.confirmOverwrite)
        assertTrue(repo.overwriteRepeatConflict(rid))
        assertEquals("his tap on Replace gives it", true, repo.pendingRepeats().single().confirmOverwrite)
    }

    @Test fun repeat_sheet_draft_fixes_repeat_id_and_survives_restart() {
        val api = FakeApi()
        val repo = TrainRepo(tmp.root, api)
        val restDay = TrainToday(
            date = "2026-12-12",
            kind = "rest",
            weekdays = listOf("monday", "wednesday", "friday"),
            nextSession = NextSession(date = "2026-12-14", kind = "A"),
        )
        val draft = defaultRepeatDraft(restDay, LocalDate.parse("2026-12-12"))
        assertEquals("2026-12-11", draft.localDate)
        assertEquals("A", draft.sessionLetter)
        repo.saveRepeatSheetDraft(draft)

        val restored = TrainRepo(tmp.root, api).repeatSheetDraft()!!
        assertEquals(draft.repeatId, restored.repeatId)
        assertEquals("2026-12-11", restored.localDate)
        assertEquals("A", restored.sessionLetter)
    }

    companion object {
        val TODAY_JSON = """
            {"schema":"training_today/1","date":"2026-12-04","program_version":1,"kind":"A",
             "week_index":1,"deload":false,"caution":"Move slowly.",
             "warmup":[{"id":"warm_one","name":"Warm one","sets":2,"rep_min":10,"rep_max":15,"per_side":true}],
             "exercises":[
               {"id":"trap_bar_deadlift","name":"Trap-bar deadlift","aliases":["deadlift"],
                "load_step":{"kind":"fixed","unit":"kg","step":2.5},"sets":3,"measure":"reps",
                "rep_min":6,"rep_max":8,"rest_s":150,"figure":"hinge","cues":["a","b","c"],
                "target":{"load_kg":null,"display_load":null,"display_unit":"kg","reason":"first session sets the load"},
                "video":{"youtube_id":"x","state":"verified"},"last":[],"logged":[],"unknown_field":1},
               {"id":"farmer_carry","name":"Farmer carry","aliases":["farmer carry"],"measure":"distance_m",
                "distance_m":40,"sets":3,"rest_s":90,"load_step":{"kind":"ladder","unit":"kg","values":[10,12.5]}}
             ],
             "daily":[{"item":"steps","target":8000,"value":1200,"status":"pending"},
                      {"item":"stretch","target":1,"value":null,"status":"pending"}],
             "next_session":{"date":"2026-12-07","kind":"B","exercises":[
               {"id":"romanian_deadlift","name":"RDL","aliases":["deadlift"],"sets":3,"rep_min":8,"rep_max":10}]}}
        """.trimIndent()
    }
}
