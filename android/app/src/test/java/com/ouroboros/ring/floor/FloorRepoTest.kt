package com.ouroboros.ring.floor

import com.ouroboros.ring.bigbrain.AudioOpen
import com.ouroboros.ring.bigbrain.CaptureStore
import com.ouroboros.ring.bigbrain.CaptureSync
import com.ouroboros.ring.bigbrain.DictationRequest
import com.ouroboros.ring.bigbrain.DoorClient
import com.ouroboros.ring.bigbrain.DoorResult
import com.ouroboros.ring.bigbrain.DoorTool
import com.ouroboros.ring.bigbrain.Fixtures
import com.ouroboros.ring.bigbrain.McpClient
import com.ouroboros.ring.bigbrain.OpState
import com.ouroboros.ring.bigbrain.PhoneApi
import com.ouroboros.ring.bigbrain.UtterancesPost
import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.test.runTest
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
import java.time.Instant

class FloorRepoTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = Instant.parse("2026-12-14T14:42:00Z")
    private val store by lazy { CaptureStore(tmp.root, clock = { now }) }

    /** The intake is down; only the door matters here (a press still goes through the door). */
    private object NoPhone : PhoneApi {
        private val off = PostResult.NetworkError("offline")
        override suspend fun config() = off
        override suspend fun postUtterances(body: UtterancesPost) = off
        override suspend fun utteranceStatus(utteranceId: String) = off
        override suspend fun openAudio(body: AudioOpen) = off
        override suspend fun putChunk(audioId: String, offset: Long, bytes: ByteArray) = off
        override suspend fun audioState(audioId: String) = off
        override suspend fun postDictation(body: DictationRequest) = off
    }

    private class FakeDoor : DoorClient {
        val calls = mutableListOf<Triple<String, JsonObject, String>>()
        var list: DoorResult = DoorResult.Ok(Fixtures.json("floor_list_result.json").jsonObject)
        var act: DoorResult = DoorResult.Ok(JsonObject(mapOf("ok" to JsonPrimitive(true),
            "message" to JsonPrimitive("Spec approved. The factory starts it within 10 minutes."))))

        override suspend fun call(tool: String, arguments: JsonObject, session: String): DoorResult {
            calls += Triple(tool, arguments, session)
            return if (tool == DoorTool.FLOOR_LIST) list else act
        }

        fun count(tool: String) = calls.count { it.first == tool }
    }

    private val door = FakeDoor()
    private val sync by lazy { CaptureSync(store, NoPhone, door) }
    private val repo by lazy { FloorRepo(store, door, pass = { sync.pass() }) }

    private val offline = DoorResult.NotSent("ConnectException: refused")
    private val actFixture = Fixtures.json("door_floor_act_call.json").jsonObject["params"]!!.jsonObject

    @Test fun a_refresh_is_floor_list_and_is_cached_with_its_time() = runTest {
        val v = repo.refresh()
        assertFalse(v.fromCache)
        assertEquals(now, v.fetchedAt)
        assertEquals(listOf("spec:physics-verifier"), v.items.map { it.key })
        val (tool, args, session) = door.calls.single()
        assertEquals(DoorTool.FLOOR_LIST, tool)
        assertEquals(JsonObject(emptyMap()), args)
        assertEquals(McpClient.SESSION_FLOOR, session)
        // A new repo (an app restart) reads the cache from the file.
        val again = FloorRepo(store, door).cached()
        assertTrue(again.fromCache)
        assertEquals(now, again.fetchedAt)
        assertEquals(v.items, again.items)
    }

    @Test fun offline_shows_the_cached_list_with_its_time_and_queues_nothing() = runTest {
        repo.refresh()
        val fetched = now
        now = now.plusSeconds(3600)
        door.list = offline
        val v = repo.refresh()
        assertTrue(v.fromCache)
        assertEquals(fetched, v.fetchedAt)
        assertEquals(FloorRepo.OFFLINE, v.problem)
        assertEquals(1, v.items.size)
        assertEquals("from 9:42 AM", FloorModels.fromLine(v.fetchedAt, now, java.time.ZoneId.of("America/New_York")))
        assertTrue(store.ops().isEmpty())
    }

    @Test fun never_loaded_and_offline_is_an_empty_unloaded_view() = runTest {
        door.list = offline
        val v = repo.refresh()
        assertFalse(v.loaded)
        assertTrue(v.items.isEmpty())
        assertNull(repo.items())
        assertTrue(store.ops().isEmpty())
    }

    @Test fun a_press_sends_the_exact_arguments_and_the_list_refreshes_after_it() = runTest {
        repo.refresh()
        val o = repo.press("hold", "spec:physics-verifier", "waiting on the lawyer")
        assertEquals(PressState.LANDED, o.state)
        assertEquals("Spec approved. The factory starts it within 10 minutes.", o.line)
        val act = door.calls.single { it.first == DoorTool.FLOOR_ACT }
        assertEquals(actFixture["arguments"], act.second)
        assertEquals(McpClient.SESSION_FLOOR, act.third)
        // floor_list once before, once after the press.
        assertEquals(2, door.count(DoorTool.FLOOR_LIST))
        assertNotNull(o.view)
        assertTrue(store.ops().isEmpty())
    }

    @Test fun a_refused_press_shows_the_doors_words_and_refreshes_the_list() = runTest {
        repo.refresh()
        val words = "refused: that action is no longer offered for this item"
        door.act = DoorResult.ToolError(words)
        door.list = DoorResult.Ok(Fixtures.json("floor_list_result.json").jsonObject.let {
            JsonObject(it + ("items" to kotlinx.serialization.json.JsonArray(emptyList())))
        })
        val o = repo.press("approve", "spec:physics-verifier", null)
        assertEquals(PressState.REFUSED, o.state)
        assertEquals(words, o.line)
        assertEquals(2, door.count(DoorTool.FLOOR_LIST))
        assertTrue(o.view!!.items.isEmpty())
        assertTrue(store.ops().isEmpty())
        assertEquals(words, store.rejected().single().error)
    }

    @Test fun offline_the_same_press_is_queued_once() = runTest {
        repo.refresh()
        door.act = offline
        door.list = offline
        val first = repo.press("approve", "spec:physics-verifier", null)
        val second = repo.press("approve", "spec:physics-verifier", null)
        repo.refresh()
        assertEquals(PressState.QUEUED, first.state)
        assertEquals(PressState.QUEUED, second.state)
        assertEquals(first.opId, second.opId)
        assertEquals(1, repo.pressOps().size)
        assertEquals(1, store.ops().size)
        // The second press made no call; back online, the next pass sends the one op and it leaves the outbox.
        assertEquals(1, door.count(DoorTool.FLOOR_ACT))
        door.act = DoorResult.Ok(JsonObject(mapOf("ok" to JsonPrimitive(true))))
        sync.pass()
        assertEquals(2, door.count(DoorTool.FLOOR_ACT))
        assertTrue(repo.pressIds().isEmpty())
    }

    @Test fun hold_without_a_note_asks_and_sends_nothing() = runTest {
        repo.refresh()
        val o = repo.press("hold", "spec:physics-verifier", "  ")
        assertEquals(PressState.ASK, o.state)
        assertTrue(o.line.startsWith("Hold needs a note"))
        assertEquals(0, door.count(DoorTool.FLOOR_ACT))
        assertTrue(store.ops().isEmpty())
    }

    @Test fun an_action_that_is_not_offered_is_never_sent() = runTest {
        repo.refresh()
        val o = repo.press("approve", "spec:something-else", null)
        assertEquals(PressState.REFUSED, o.state)
        assertEquals(FloorRepo.NOT_OFFERED, o.line)
        assertEquals(0, door.count(DoorTool.FLOOR_ACT))
        assertTrue(store.ops().isEmpty())
    }

    @Test fun a_start_waits_for_the_second_agent() = runTest {
        door.list = DoorResult.Ok(Json.parse("""{"ok": true, "items": [{"key": "spec:x", "title": "X", "actions": [
            {"action": "start", "label": "Start", "target": "spec:x@v1", "note_required": false, "job": null, "needs_approval": true}]}]}"""))
        repo.refresh()
        // The door's pending answer (approval.py): isError true with ok false and pending true.
        door.act = McpClient.classify(200, """{"jsonrpc": "2.0", "id": 3, "result": {"content": [{"type": "text", "text": "{}"}],
            "structuredContent": {"ok": false, "pending": true, "id": "p1", "expires": "2026-12-15T00:00:00Z", "action": "floor.door.start"},
            "isError": true}}""")
        val o = repo.press("start", "spec:x@v1", null)
        assertEquals(PressState.WAITING, o.state)
        assertTrue(o.line.contains(FloorRepo.WAITING_LINE))
    }

    @Test fun an_unconfirmed_press_is_held_until_retry() = runTest {
        repo.refresh()
        door.act = DoorResult.Unconfirmed("SocketTimeoutException: read timed out")
        val o = repo.press("approve", "spec:physics-verifier", null)
        assertEquals(PressState.UNCONFIRMED, o.state)
        assertEquals(OpState.UNCONFIRMED, store.op(o.opId!!)!!.state)
        // A pass does not retry it on its own.
        sync.pass()
        assertEquals(1, door.count(DoorTool.FLOOR_ACT))
        // Pressing again queues nothing new.
        assertEquals(PressState.UNCONFIRMED, repo.press("approve", "spec:physics-verifier", null).state)
        assertEquals(1, store.ops().size)
        door.act = DoorResult.Ok(JsonObject(mapOf("ok" to JsonPrimitive(true))))
        val r = repo.retry(o.opId!!)
        assertEquals(PressState.LANDED, r.state)
        assertEquals(2, door.count(DoorTool.FLOOR_ACT))
        assertTrue(store.ops().isEmpty())
    }

    @Test fun a_press_the_worker_sent_first_settles_from_the_store() = runTest {
        repo.refresh()
        val byWorker = FloorRepo(store, door, pass = { sync.pass(); null })
        val o = byWorker.press("approve", "spec:physics-verifier", null)
        assertEquals(PressState.LANDED, o.state)
        assertEquals("Approve sent for Physics verifier.", o.line)
    }

    @Test fun a_refused_phone_keeps_the_press_and_says_why() = runTest {
        repo.refresh()
        door.act = DoorResult.Unauthorized
        val o = repo.press("approve", "spec:physics-verifier", null)
        assertEquals(PressState.STOPPED, o.state)
        assertTrue(o.line.contains(CaptureSync.DOOR_REFUSED))
        assertEquals(1, store.ops().size)
        door.list = DoorResult.Unauthorized
        assertEquals(CaptureSync.DOOR_REFUSED, repo.refresh().problem)
    }

    @Test fun a_refused_refresh_shows_the_doors_words_over_the_cache() = runTest {
        repo.refresh()
        door.list = DoorResult.ToolError("Factory status is unavailable. Try again later.")
        val v = repo.refresh()
        assertTrue(v.fromCache)
        assertEquals("Factory status is unavailable. Try again later.", v.problem)
        assertEquals(1, v.items.size)
    }

    private object Json {
        fun parse(text: String): JsonObject = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject
    }
}
