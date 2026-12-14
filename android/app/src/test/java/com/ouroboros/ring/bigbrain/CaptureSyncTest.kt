package com.ouroboros.ring.bigbrain

import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

class CaptureSyncTest {

    @get:Rule val tmp = TemporaryFolder()

    /** The /phone routes in memory, with a small audio server (chunked, resumable, sha-checked). */
    private class FakePhone : PhoneApi {
        var online = true
        var unauthorized = false
        var configBody = Fixtures.text("config_response.json")
        val calls = mutableListOf<String>()
        val utterancePosts = mutableListOf<UtterancesPost>()
        var utterancesAnswer: (UtterancesPost) -> PostResult = {
            PostResult.Ok("""{"stored": ${it.records.size}, "duplicate": 0, "stale": 0, "rejected": []}""")
        }

        var chunkBytes = 8L
        val opened = HashMap<String, AudioOpen>()
        val received = HashMap<String, ByteArrayOutputStream>()
        val complete = HashSet<String>()
        val puts = mutableListOf<Long>()
        /** Fail the checksum at completion this many more times. */
        var corrupt = 0
        /** Report this sha256 on completion instead of the real one. */
        var reportSha: String? = null

        val dictations = mutableListOf<DictationRequest>()
        var dictationAnswer: (DictationRequest) -> PostResult = {
            PostResult.Ok("""{"utterance_id": "${it.utteranceId}", "state": "${if (it.kind == "note") "filed" else "queued"}", "duplicate": false}""")
        }
        val statusCalls = mutableListOf<String>()
        var statusAnswer: (String) -> PostResult = { PostResult.Invalid(404, """{"error":"unknown utterance"}""") }

        private fun gate(name: String): PostResult? {
            calls += name
            return when {
                !online -> PostResult.NetworkError("offline")
                unauthorized -> PostResult.Unauthorized
                else -> null
            }
        }

        fun sha(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        private fun state(id: String): PostResult {
            val o = opened[id] ?: return PostResult.Invalid(404, """{"error":"unknown audio"}""")
            val got = received[id]?.toByteArray() ?: ByteArray(0)
            val done = id in complete
            val s = if (done) (reportSha ?: sha(got)) else o.sha256
            return PostResult.Ok(
                """{"audio_id": "$id", "state": "${if (done) "complete" else "open"}", "received": ${got.size}, "bytes": ${o.bytes}, "sha256": "$s", "chunk_bytes": $chunkBytes}""",
            )
        }

        override suspend fun config() = gate("config") ?: PostResult.Ok(configBody)

        override suspend fun postUtterances(body: UtterancesPost) =
            gate("utterances") ?: run { utterancePosts += body; utterancesAnswer(body) }

        override suspend fun utteranceStatus(utteranceId: String) =
            gate("status") ?: run { statusCalls += utteranceId; statusAnswer(utteranceId) }

        override suspend fun openAudio(body: AudioOpen) = gate("open") ?: run {
            opened[body.audioId] = body
            state(body.audioId)
        }

        override suspend fun putChunk(audioId: String, offset: Long, bytes: ByteArray) = gate("chunk") ?: run {
            puts += offset
            val o = opened[audioId] ?: return@run PostResult.Invalid(404, """{"error":"unknown audio"}""")
            val buf = received.getOrPut(audioId) { ByteArrayOutputStream() }
            if (offset != buf.size().toLong()) return@run PostResult.Invalid(409, """{"error":"wrong offset","received":${buf.size()}}""")
            if (bytes.size > chunkBytes) return@run PostResult.TooLarge
            buf.write(bytes)
            if (buf.size().toLong() == o.bytes) {
                if (corrupt > 0 || sha(buf.toByteArray()) != o.sha256) {
                    if (corrupt > 0) corrupt--
                    buf.reset()
                    return@run PostResult.Invalid(422, """{"error":"checksum"}""")
                }
                complete += audioId
            }
            state(audioId)
        }

        override suspend fun audioState(audioId: String) = gate("audio_state") ?: state(audioId)

        override suspend fun postDictation(body: DictationRequest) =
            gate("dictation") ?: run { dictations += body; dictationAnswer(body) }
    }

    private class FakeDoor : DoorClient {
        val calls = mutableListOf<Triple<String, JsonObject, String>>()
        var answer: (String, JsonObject) -> DoorResult = { _, _ ->
            DoorResult.Ok(JsonObject(mapOf("ok" to JsonPrimitive(true), "id" to JsonPrimitive("dGFzazE"))))
        }

        override suspend fun call(tool: String, arguments: JsonObject, session: String): DoorResult {
            calls += Triple(tool, arguments, session)
            return answer(tool, arguments)
        }
    }

    private val clock = TestClock()
    private val phone = FakePhone()
    private val door = FakeDoor()
    private val dir get() = File(tmp.root, "capture")
    private fun store() = CaptureStore(dir, clock = { clock.now })
    private fun sync(s: CaptureStore = store()) = CaptureSync(s, phone, door)

    /** Every record rev the phone posted for [id], in order. */
    private fun postedRevs(id: String) = phone.utterancePosts.flatMap { it.records }
        .filter { it["utterance_id"]!!.jsonPrimitive.content == id }.map { it["rev"]!!.jsonPrimitive.int }

    private fun postedFiled(id: String) = phone.utterancePosts.flatMap { it.records }
        .filter { it["utterance_id"]!!.jsonPrimitive.content == id }
        .map { Utterance.serializer().decodeContract(it.toString())!!.filed.state }

    // ------------------------------------------------------------ records and the window

    @Test
    fun aRecordOpIsSentOnceAndLeaves() = runTest {
        val s = store()
        s.save(TestRecords.utterance("u1"))
        val r = sync(s).pass()
        assertEquals(1, r.sent)
        assertEquals(0, r.remaining)
        assertNull(r.error)
        assertEquals(listOf(1), postedRevs("u1"))
        sync(s).pass()
        assertEquals("nothing sent twice", listOf(1), postedRevs("u1"))
        assertEquals(2, store().config().projects.size)
    }

    @Test
    fun anOpInsideItsUndoWindowIsNotSent() = runTest {
        val s = store()
        s.save(TestRecords.utterance("u1"), listOf(s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs(), clock.now.plusSeconds(10))))
        val r = sync(s).pass()
        assertTrue(door.calls.isEmpty())
        assertEquals(clock.now.plusSeconds(10), r.nextDueAt)
        clock.plusSeconds(9)
        sync(s).pass()
        assertTrue("not before the window closes", door.calls.isEmpty())
        clock.plusSeconds(1)
        sync(s).pass()
        assertEquals(1, door.calls.size)
        assertEquals("phone:u1", door.calls[0].third)
    }

    @Test
    fun aCancelledOpIsNeverSent() = runTest {
        val s = store()
        val op = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs(), clock.now.plusSeconds(10))
        s.save(TestRecords.utterance("u1"), listOf(op))
        sync(s).pass()
        assertTrue(s.cancel(op.opId))
        s.update("u1") { it.copy(correction = Correction(CorrectionKind.UNDO, s.nowText(), null), filed = it.filed.copy(state = FiledState.UNDONE)) }
        clock.plusSeconds(60)
        sync(s).pass()
        sync(s).pass()
        assertTrue(door.calls.isEmpty())
        assertEquals(listOf(1, 2), postedRevs("u1"))
        assertEquals(FiledState.UNDONE, postedFiled("u1").last())
    }

    @Test
    fun aRecordOpFollowsEveryChange() = runTest {
        val s = store()
        s.save(TestRecords.utterance("u1"), listOf(s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())))
        val r = sync(s).pass()
        assertEquals(0, r.remaining)
        val rec = s.record("u1")!!
        assertEquals(2, rec.rev)
        assertEquals(FiledState.LANDED, rec.filed.state)
        assertEquals(FiledVia.DOOR, rec.filed.via)
        assertEquals("dGFzazE", rec.filed.ref)
        assertEquals("phone:u1", rec.filed.doorCallId)
        assertEquals("the landed rev left in the same pass", listOf(1, 2), postedRevs("u1"))
        assertEquals(listOf(FiledState.PENDING, FiledState.LANDED), postedFiled("u1"))
    }

    // ------------------------------------------------------------ door results

    @Test
    fun anUnconfirmedDoorOpIsNotRetriedByAPass() = runTest {
        val s = store()
        val op = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())
        s.save(TestRecords.utterance("u1"), listOf(op))
        door.answer = { _, _ -> DoorResult.Unconfirmed("SocketTimeoutException: Read timed out") }
        val r = sync(s).pass()
        assertFalse("unconfirmed is not a retry", r.retry)
        assertEquals(OpState.UNCONFIRMED, s.op(op.opId)!!.state)
        assertEquals(FiledState.UNCONFIRMED, s.record("u1")!!.filed.state)

        door.answer = { _, _ -> DoorResult.Ok(JsonObject(mapOf("ok" to JsonPrimitive(true), "id" to JsonPrimitive("t2")))) }
        clock.plusSeconds(3600)
        sync(s).pass()
        sync(s).pass()
        assertEquals("never re-sent without his Retry", 1, door.calls.size)

        assertTrue(s.retry(op.opId))
        sync(s).pass()
        assertEquals(2, door.calls.size)
        assertEquals(FiledState.LANDED, s.record("u1")!!.filed.state)
        assertEquals("t2", s.record("u1")!!.filed.ref)
    }

    @Test
    fun aDoorOpInterruptedMidSendBecomesUnconfirmed() = runTest {
        val s = store()
        val op = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())
        s.save(TestRecords.utterance("u1"), listOf(op))
        s.claim(op.opId) // a pass died holding it
        sync(s).pass()
        assertTrue(door.calls.isEmpty())
        assertEquals(OpState.UNCONFIRMED, s.op(op.opId)!!.state)
        assertEquals(FiledState.UNCONFIRMED, s.record("u1")!!.filed.state)
    }

    @Test
    fun aDoorOpThatNeverConnectedIsRetried() = runTest {
        val s = store()
        val op = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())
        s.save(TestRecords.utterance("u1"), listOf(op))
        door.answer = { _, _ -> DoorResult.NotSent("ConnectException: refused") }
        val r = sync(s).pass()
        assertTrue(r.retry)
        assertEquals(OpState.QUEUED, s.op(op.opId)!!.state)
        assertEquals(FiledState.PENDING, s.record("u1")!!.filed.state)
        door.answer = { _, _ -> DoorResult.Ok(JsonObject(mapOf("ok" to JsonPrimitive(true), "id" to JsonPrimitive("t1")))) }
        sync(s).pass()
        assertEquals(2, door.calls.size)
        assertNull(s.op(op.opId))
    }

    @Test
    fun aDoorRefusalFailsTheOpWithTheDoorsWords() = runTest {
        val s = store()
        val args = JsonObject(mapOf("action" to JsonPrimitive("hold"), "target" to JsonPrimitive("spec:x")))
        s.save(TestRecords.utterance("u1"), listOf(s.doorOp("u1", DoorTool.FLOOR_ACT, args)))
        door.answer = { _, _ -> DoorResult.ToolError("refused: that action is no longer offered for this item") }
        val r = sync(s).pass()
        assertEquals(1, r.rejected)
        assertEquals(DoorTool.FLOOR_ACT, r.door.single().tool)
        val rec = s.record("u1")!!
        assertEquals(FiledState.FAILED, rec.filed.state)
        assertEquals("refused: that action is no longer offered for this item", rec.filed.error)
        assertEquals(1, s.rejected().size)
    }

    @Test
    fun aPendingFloorPressIsWaitingWithItsTarget() = runTest {
        val s = store()
        val args = JsonObject(mapOf("action" to JsonPrimitive("start"), "target" to JsonPrimitive("spec:x")))
        s.save(TestRecords.utterance("u1"), listOf(s.doorOp("u1", DoorTool.FLOOR_ACT, args)))
        door.answer = { _, _ -> DoorResult.Ok(JsonObject(mapOf("ok" to JsonPrimitive(false), "pending" to JsonPrimitive(true))), pending = true) }
        sync(s).pass()
        val rec = s.record("u1")!!
        assertEquals(FiledState.WAITING, rec.filed.state)
        assertEquals("spec:x", rec.filed.ref)
    }

    @Test
    fun aDoor401StopsThePassWithOneLine() = runTest {
        val s = store()
        val a = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())
        val b = s.doorOp("u2", DoorTool.TASK_CREATE, TestRecords.taskArgs())
        s.enqueue(listOf(a, b))
        door.answer = { _, _ -> DoorResult.Unauthorized }
        val r = sync(s).pass()
        assertEquals(CaptureSync.DOOR_REFUSED, r.error)
        assertEquals("the pass stopped at the first 401", 1, door.calls.size)
        assertEquals(2, s.ops().size)
        assertTrue(s.ops().all { it.state == OpState.QUEUED })
        assertEquals(CaptureSync.DOOR_REFUSED, s.waitingLine())
    }

    // ------------------------------------------------------------ phone routes

    @Test
    fun aPhone401StopsThePassWithOneLine() = runTest {
        val s = store()
        s.save(TestRecords.utterance("u1"), listOf(s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())))
        phone.unauthorized = true
        val r = sync(s).pass()
        assertEquals(CaptureSync.GPU_REFUSED, r.error)
        assertEquals(listOf("config"), phone.calls)
        assertTrue("nothing else ran", door.calls.isEmpty())
        assertEquals(2, r.remaining)
        assertEquals(CaptureSync.GPU_REFUSED, s.syncStatus().error)

        phone.unauthorized = false
        val ok = sync(s).pass()
        assertNull(ok.error)
        assertNull("the line clears on a good pass", s.syncStatus().error)
    }

    @Test
    fun offlineKeepsEverythingForARetry() = runTest {
        val s = store()
        s.save(TestRecords.utterance("u1"))
        phone.online = false
        val r = sync(s).pass()
        assertTrue(r.retry)
        assertEquals(1, r.remaining)
        assertEquals(OpState.QUEUED, s.ops().single().state)
        phone.online = true
        assertEquals(0, sync(s).pass().remaining)
    }

    @Test
    fun aRefusedRecordMovesToRejectedAndTheRestIsStored() = runTest {
        val s = store()
        s.save(TestRecords.utterance("u1"))
        s.save(TestRecords.utterance("u2"))
        phone.utterancesAnswer = {
            PostResult.Ok("""{"stored": 1, "duplicate": 0, "stale": 0, "rejected": [{"utterance_id": "u2", "rev": 1, "error": "bad screen"}]}""")
        }
        val r = sync(s).pass()
        assertEquals(1, r.sent)
        assertEquals(1, r.rejected)
        assertEquals("bad screen", s.rejected().single().error)
        assertTrue(s.ops().isEmpty())
    }

    @Test
    fun anOther4xxRejectsAndA413SplitsTheBatch() = runTest {
        val s = store()
        s.save(TestRecords.utterance("u1"))
        s.save(TestRecords.utterance("u2"))
        phone.utterancesAnswer = { if (it.records.size > 1) PostResult.TooLarge else PostResult.Ok("""{"stored":1,"duplicate":0,"stale":0,"rejected":[]}""") }
        val r = sync(s).pass()
        assertEquals(2, r.sent)
        assertEquals(listOf(2, 1, 1), phone.utterancePosts.map { it.records.size })

        s.save(TestRecords.utterance("u3"))
        phone.utterancesAnswer = { PostResult.Invalid(422, """{"error":"records missing"}""") }
        val r2 = sync(s).pass()
        assertEquals(1, r2.rejected)
        assertEquals("records missing", s.rejected().single().error)
    }

    // ------------------------------------------------------------ audio and dictation

    private fun writeAudio(s: CaptureStore, id: String, size: Int): Pair<AudioBody, ByteArray> {
        val bytes = ByteArray(size) { (it * 7 % 256).toByte() }
        s.audioDir.mkdirs()
        s.audioFile(id).writeBytes(bytes)
        return AudioBody(id, "u1", phone.sha(bytes), size.toLong(), durationMs = 1000, file = "$id.wav") to bytes
    }

    @Test
    fun anAudioUploadResumesFromTheServersCount() = runTest {
        val s = store()
        val (body, bytes) = writeAudio(s, "a1", 30)
        // The server already holds the first 16 bytes from an earlier, broken pass.
        phone.opened["a1"] = body.open()
        phone.received["a1"] = ByteArrayOutputStream().apply { write(bytes, 0, 16) }
        s.enqueue(s.audioOp(body))

        val r = sync(s).pass()
        assertEquals(listOf(16L, 24L), phone.puts)
        assertTrue(phone.received["a1"]!!.toByteArray().contentEquals(bytes))
        assertFalse("deleted after a matching complete", s.audioFile("a1").exists())
        assertEquals(0, r.remaining)
    }

    @Test
    fun aWrongOffsetContinuesFromTheServersReceived() = runTest {
        val s = store()
        val (body, bytes) = writeAudio(s, "a1", 20)
        s.enqueue(s.audioOp(body))
        // The server answers open with 0 but holds 8 bytes by the time the chunk arrives.
        phone.opened["a1"] = body.open()
        var first = true
        val real = phone
        val racing = object : PhoneApi by real {
            override suspend fun openAudio(body: AudioOpen): PostResult {
                val r = real.openAudio(body)
                if (first) { first = false; real.received["a1"] = ByteArrayOutputStream().apply { write(bytes, 0, 8) } }
                return r
            }
        }
        CaptureSync(s, racing, door).pass()
        assertEquals(listOf(0L, 8L, 16L), phone.puts)
        assertFalse(s.audioFile("a1").exists())
        assertTrue(s.ops().isEmpty())
    }

    @Test
    fun theFileStaysUntilTheShaMatches() = runTest {
        val s = store()
        val (body, _) = writeAudio(s, "a1", 12)
        s.enqueue(s.audioOp(body))
        phone.reportSha = "0".repeat(64)
        val r = sync(s).pass()
        assertTrue("another sha256: the phone keeps its copy", s.audioFile("a1").exists())
        assertEquals(1, r.rejected)
    }

    @Test
    fun aChecksumMismatchResendsFromZeroAndFailsOnTheThird() = runTest {
        val s = store()
        val (body, _) = writeAudio(s, "a1", 12)
        s.enqueue(s.audioOp(body))
        phone.corrupt = 1
        sync(s).pass()
        assertEquals("sent twice from 0", listOf(0L, 8L, 0L, 8L), phone.puts)
        assertFalse(s.audioFile("a1").exists())

        val (body2, _) = writeAudio(s, "a2", 12)
        s.enqueue(s.audioOp(body2.copy(utteranceId = "u2")))
        phone.corrupt = 3
        phone.puts.clear()
        val r = sync(s).pass()
        assertEquals(1, r.rejected)
        assertEquals(6, phone.puts.size)
        assertTrue("the file is kept when it never matched", s.audioFile("a2").exists())
        assertTrue(s.rejected().last().error.contains("checksum"))
    }

    @Test
    fun audioGoesBeforeItsDictationAndTheDictationIsPolledToLanded() = runTest {
        val s = store()
        val (body, _) = writeAudio(s, "a1", 20)
        val d = DictationRequest(
            utteranceId = "u1", projectId = "bigbrain", kind = "dictation", saidAt = "2026-12-14T07:00:00-05:00",
            audioId = "a1", text = null, language = "en-US", wantsRequests = null, test = false,
        )
        s.save(TestRecords.utterance("u1"), listOf(s.audioOp(body), s.dictationOp(d)))

        phone.online = true
        val offlineAudio = object : PhoneApi by phone {
            override suspend fun openAudio(body: AudioOpen): PostResult = PostResult.NetworkError("offline")
        }
        CaptureSync(s, offlineAudio, door).pass()
        assertTrue("no dictation before its audio", phone.dictations.isEmpty())

        sync(s).pass()
        assertEquals(1, phone.dictations.size)
        assertEquals(FiledState.SENT, s.record("u1")!!.filed.state)
        assertEquals(FiledVia.PHONE, s.record("u1")!!.filed.via)
        assertEquals("u1", s.record("u1")!!.filed.ref)
        assertEquals(setOf("u1"), s.openDictations().keys)

        phone.statusAnswer = { PostResult.Ok(Fixtures.text("utterance_status_response.json").replace("d4e5f6a7-b8c9-4d0e-9f1a-2b3c4d5e6f70", "u1")) }
        sync(s).pass()
        assertEquals(FiledState.LANDED, s.record("u1")!!.filed.state)
        assertEquals(listOf("a1b2c3d4", "0f9e8d7c"), s.dictations()["u1"]!!.requestIds)
        assertTrue("finished: polling stops", s.openDictations().isEmpty())
        val polls = phone.statusCalls.size
        sync(s).pass()
        assertEquals(polls, phone.statusCalls.size)
        assertEquals(FiledState.LANDED, postedFiled("u1").last())
    }

    @Test
    fun anAudio413FailsTheUploadForGoodAndNoLongerBlocksTheNote() = runTest {
        val s = store()
        // A short project note: its clip is training audio only, so the note goes without it.
        val (body, _) = writeAudio(s, "a1", 20)
        val note = DictationRequest.serializer().decodeContract(Fixtures.text("dictation_note_request.json"))!!.copy(utteranceId = "u1")
        s.save(TestRecords.utterance("u1"), listOf(s.audioOp(body), s.dictationOp(note)))
        // A project dictation needs its audio: it fails with it.
        val (body2, _) = writeAudio(s, "a2", 20)
        val dict = DictationRequest(
            utteranceId = "u2", projectId = "bigbrain", kind = "dictation", saidAt = "2026-12-14T07:00:00-05:00",
            audioId = "a2", text = null, language = "en-US", wantsRequests = null, test = false,
        )
        s.save(TestRecords.utterance("u2"), listOf(s.audioOp(body2.copy(utteranceId = "u2")), s.dictationOp(dict)))
        var opens = 0
        val tooLarge = object : PhoneApi by phone {
            override suspend fun openAudio(body: AudioOpen): PostResult { opens++; return PostResult.TooLarge }
        }
        val r = CaptureSync(s, tooLarge, door).pass()
        assertTrue("the uploads are no longer queued", s.ops().none { it.kind == OpKind.AUDIO })
        assertEquals(2, s.rejected().count { it.op.kind == OpKind.AUDIO && it.error.contains("413") })
        assertFalse("a refused upload is not a retry", r.retry)
        assertEquals("the note went in the same pass", listOf("u1"), phone.dictations.map { it.utteranceId })
        assertEquals(FiledState.LANDED, s.record("u1")!!.filed.state)
        assertTrue(s.cardNotes()["u1"]!!.startsWith(CaptureSync.AUDIO_FAILED))
        val failed = s.record("u2")!!
        assertEquals(FiledState.FAILED, failed.filed.state)
        assertTrue(failed.filed.error!!.contains("413"))
        assertTrue("nothing of u2 waits", s.ops().none { it.utteranceId == "u2" && it.kind != OpKind.RECORD })
        assertTrue("the phone keeps the files", s.audioFile("a1").exists() && s.audioFile("a2").exists())
        // Never retried.
        CaptureSync(s, tooLarge, door).pass()
        assertEquals(2, opens)
    }

    @Test
    fun aRecoveredAudioOpGoesAheadOfItsDictationAndA409AudioNotCompleteWaitsForTheUpload() = runTest {
        // Review round 3, finding 6: a saved record and an intact WAV with no audio op; he chose Pusula offline.
        val s = store()
        // The intake as it is: a dictation whose audio is not complete is answered 409 "audio not complete".
        val notComplete = """{"error": "audio not complete", "detail": "upload the audio before the dictation", "received": 0}"""
        phone.dictationAnswer = { d ->
            if (d.audioId != null && d.audioId !in phone.complete) PostResult.Invalid(409, notComplete)
            else PostResult.Ok("""{"utterance_id": "${d.utteranceId}", "state": "queued", "duplicate": false}""")
        }
        fun dictation(uid: String, audioId: String) = DictationRequest(
            utteranceId = uid, projectId = "pusula", kind = "dictation", saidAt = "2026-12-14T07:00:00-05:00",
            audioId = audioId, text = null, language = "en-US", wantsRequests = null, test = false,
        )
        fun record(uid: String, body: AudioBody) = TestRecords.utterance(uid).copy(
            kind = "dictation",
            audio = AudioRef(body.audioId, body.sha256, body.bytes, body.durationMs),
            final = FinalRoute("project_dictation", "pusula", JsonObject(emptyMap())),
        )
        val (b1, _) = writeAudio(s, "a1", 20)
        s.save(record("u1", b1), listOf(s.dictationOp(dictation("u1", "a1"))))
        // Recovery re-adds the missing audio op AHEAD of the dictation op of the same utterance.
        assertEquals(listOf("u1"), com.ouroboros.ring.capture.RecordingRecovery(s, live = { false }).requeueMissingAudio())
        assertEquals(listOf(OpKind.AUDIO, OpKind.DICTATION),
            s.ops().filter { it.utteranceId == "u1" && it.kind != OpKind.RECORD }.map { it.kind })

        // An audio op sitting behind its dictation in the file (written before this fix) still goes first.
        val (b2, _) = writeAudio(s, "a2", 20)
        s.save(record("u2", b2.copy(utteranceId = "u2")), listOf(s.dictationOp(dictation("u2", "a2"))))
        s.enqueue(s.audioOp(b2.copy(utteranceId = "u2")))

        val r = sync(s).pass()
        for (uid in listOf("u1", "u2")) {
            assertEquals(uid, FiledState.SENT, s.record(uid)!!.filed.state)
            assertTrue(uid, s.ops().none { it.utteranceId == uid && it.kind != OpKind.RECORD })
        }
        assertTrue("nothing refused", s.rejected().isEmpty())
        assertEquals(0, r.rejected)
        assertEquals("each dictation was sent once, after its audio", listOf("u1", "u2"), phone.dictations.map { it.utteranceId })

        // A 409 "audio not complete" is not terminal: the dictation waits for its audio and is sent again.
        val (b3, _) = writeAudio(s, "a3", 20)
        s.save(record("u3", b3.copy(utteranceId = "u3")), listOf(s.audioOp(b3.copy(utteranceId = "u3")), s.dictationOp(dictation("u3", "a3"))))
        var lag = 1
        val lagging = object : PhoneApi by phone {
            override suspend fun postDictation(body: DictationRequest): PostResult {
                phone.dictations += body
                // The intake has not marked the upload complete yet.
                return if (lag-- > 0) PostResult.Invalid(409, notComplete) else phone.dictationAnswer(body)
            }
        }
        val first = CaptureSync(s, lagging, door).pass()
        assertTrue("a retry, not a refusal", first.retry)
        assertTrue(s.rejected().isEmpty())
        assertEquals(OpState.QUEUED, s.ops().single { it.utteranceId == "u3" && it.kind == OpKind.DICTATION }.state)
        assertTrue(s.record("u3")!!.filed.state != FiledState.FAILED)
        CaptureSync(s, lagging, door).pass()
        assertEquals(FiledState.SENT, s.record("u3")!!.filed.state)
        assertTrue(s.ops().none { it.utteranceId == "u3" && it.kind != OpKind.RECORD })

        // Once the audio upload was refused for good, nothing will come: then the 409 is final.
        val (b4, _) = writeAudio(s, "a4", 20)
        s.save(record("u4", b4.copy(utteranceId = "u4")), listOf(s.audioOp(b4.copy(utteranceId = "u4"))))
        val tooLarge = object : PhoneApi by phone {
            override suspend fun openAudio(body: AudioOpen): PostResult = PostResult.TooLarge
        }
        CaptureSync(s, tooLarge, door).pass()
        s.enqueue(s.dictationOp(dictation("u4", "a4")))
        sync(s).pass()
        assertEquals(FiledState.FAILED, s.record("u4")!!.filed.state)
        assertTrue(s.ops().none { it.utteranceId == "u4" && it.kind != OpKind.RECORD })
    }

    @Test
    fun aNoteLandsAtOnceAndARefusedDictationFails() = runTest {
        val s = store()
        val note = DictationRequest.serializer().decodeContract(Fixtures.text("dictation_note_request.json"))!!.copy(utteranceId = "u1")
        s.save(TestRecords.utterance("u1"), listOf(s.dictationOp(note)))
        sync(s).pass()
        assertEquals(FiledState.LANDED, s.record("u1")!!.filed.state)

        val bad = note.copy(utteranceId = "u2", projectId = "nosuch")
        s.save(TestRecords.utterance("u2"), listOf(s.dictationOp(bad)))
        phone.dictationAnswer = { PostResult.Invalid(422, Fixtures.text("error_response.json")) }
        sync(s).pass()
        val rec = s.record("u2")!!
        assertEquals(FiledState.FAILED, rec.filed.state)
        assertEquals("unknown project: project_id nosuch is not in the registry", rec.filed.error)
    }
}
