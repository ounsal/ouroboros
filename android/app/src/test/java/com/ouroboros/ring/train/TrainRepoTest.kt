package com.ouroboros.ring.train

import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate

class TrainRepoTest {

    @get:Rule val tmp = TemporaryFolder()

    /** Scripted server. Records every body it receives. */
    private class FakeApi : TrainApi {
        var online = true
        /** False: posts succeed but GET /today fails (the connection drops between them). */
        var todayOnline = true
        var todayBody: String = TODAY_JSON
        var setsResponse: (SetsBody) -> PostResult = { PostResult.Ok("""{"stored":${it.sets.size},"duplicate":0,"rejected":[]}""") }
        val setPosts = mutableListOf<SetsBody>()
        val eventPosts = mutableListOf<ComplianceBody>()
        val stored = mutableSetOf<String>()
        var complianceResponse: (ComplianceBody) -> PostResult = {
            PostResult.Ok("""{"stored":${it.events.size},"duplicate":0,"rejected":[]}""")
        }

        override suspend fun today(date: String, start: Boolean): PostResult =
            if (!online || !todayOnline) PostResult.NetworkError("offline") else PostResult.Ok(todayBody)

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
