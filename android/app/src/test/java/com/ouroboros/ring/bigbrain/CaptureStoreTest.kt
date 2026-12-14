package com.ouroboros.ring.bigbrain

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

/** Records and a settable clock for the capture tests. */
internal object TestRecords {
    /** The smoke record of utterances_post_request.json under a new id. */
    fun utterance(id: String): Utterance {
        val post = UtterancesPost.serializer().decodeContract(Fixtures.text("utterances_post_request.json"))!!
        return Utterance.serializer().decodeContract(post.records[0].toString())!!.copy(utteranceId = id)
    }

    fun taskArgs(title: String = "Call the accountant") =
        JsonObject(mapOf("title" to JsonPrimitive(title), "due" to JsonPrimitive("2026-12-15")))
}

internal class TestClock(var now: Instant = Instant.parse("2026-12-14T12:00:00Z")) {
    fun plusSeconds(s: Long) { now = now.plusSeconds(s) }
}

class CaptureStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun notBeforeKeepsTheMillisecondsAndRoundsUp() {
        // Review round 1, finding 6: a window opened at x.950 ends at x+10.950, never x+10.
        val s = store()
        val at = Instant.parse("2026-12-14T12:00:10.950Z")
        val op = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs(), at)
        assertEquals("2026-12-14T12:00:10.950Z", op.notBefore)
        assertFalse(op.due(Instant.parse("2026-12-14T12:00:10.949Z")))
        assertTrue(op.due(at))
        val d = DictationRequest.serializer().decodeContract(Fixtures.text("dictation_note_request.json"))!!
        assertEquals("2026-12-14T12:00:10.951Z", s.dictationOp(d, Instant.parse("2026-12-14T12:00:10.950200Z")).notBefore)
        assertEquals("2026-12-14T12:00:10Z", s.dictationOp(d, Instant.parse("2026-12-14T12:00:10Z")).notBefore)
    }

    private val clock = TestClock()
    private var appended = 0

    private fun store(dir: File = File(tmp.root, "capture")) =
        CaptureStore(dir, clock = { clock.now }, onAppend = { appended++ })

    @Test
    fun saveBumpsTheRevAndAppendsARecordOpEachTime() {
        val s = store()
        val r1 = s.save(TestRecords.utterance("u1").copy(rev = 99))
        assertEquals("the store assigns revs", 1, r1.rev)
        val r2 = s.update("u1") { it.copy(shown = true) }!!
        assertEquals(2, r2.rev)
        assertTrue(s.record("u1")!!.shown)

        val ops = s.ops()
        assertEquals(2, ops.size)
        assertTrue(ops.all { it.kind == OpKind.RECORD && it.utteranceId == "u1" })
        assertEquals(listOf(1, 2), ops.map { it.body["rev"]!!.jsonPrimitive.int })
        assertEquals(true, ops[1].body["shown"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(2, appended)
        assertEquals(1, s.records().size)
    }

    @Test
    fun updateOfAnUnknownRecordChangesNothing() {
        val s = store()
        assertNull(s.update("nope") { it })
        s.save(TestRecords.utterance("u1"))
        assertNull("f returning null writes no rev", s.update("u1") { null })
        assertEquals(1, s.record("u1")!!.rev)
        assertEquals(1, s.ops().size)
    }

    @Test
    fun theOutboxSurvivesARestart() {
        val dir = File(tmp.root, "capture")
        val a = store(dir)
        a.save(TestRecords.utterance("u1"))
        val door = a.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs(), notBefore = clock.now.plusSeconds(10))
        a.enqueue(door)

        val b = store(dir)
        assertEquals(listOf(OpKind.RECORD, OpKind.DOOR), b.ops().map { it.kind })
        val back = b.op(door.opId)!!
        assertEquals("2026-12-14T12:00:10Z", back.notBefore)
        assertEquals("phone:u1", ContractJson.decodeFromJsonElement(DoorBody.serializer(), back.body).session)
        assertEquals("u1", b.record("u1")!!.utteranceId)
    }

    @Test
    fun claimHonorsNotBeforeAndState() {
        val s = store()
        val op = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs(), notBefore = clock.now.plusSeconds(10))
        s.enqueue(op)
        assertNull("inside the undo window", s.claim(op.opId))
        clock.plusSeconds(10)
        val c = s.claim(op.opId)
        assertNotNull(c)
        assertEquals(OpState.SENDING, c!!.state)
        assertEquals(1, c.attempts)
        assertNull("a held op is not claimed twice", s.claim(op.opId))
    }

    @Test
    fun cancelRemovesOnlyAQueuedOp() {
        val s = store()
        val a = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs(), notBefore = clock.now.plusSeconds(10))
        val b = s.doorOp("u2", DoorTool.TASK_CREATE, TestRecords.taskArgs())
        s.enqueue(listOf(a, b))
        assertTrue(s.cancel(a.opId))
        assertNull(s.op(a.opId))
        assertFalse("already gone", s.cancel(a.opId))

        s.claim(b.opId)
        assertFalse("a pass holds it: it may have left", s.cancel(b.opId))
        assertNotNull(s.op(b.opId))
        assertTrue(s.inFlight("u2"))
    }

    @Test
    fun cancelPendingKeepsRecordOps() {
        val s = store()
        s.save(TestRecords.utterance("u1"), listOf(s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())))
        val gone = s.cancelPending("u1")
        assertEquals(listOf(OpKind.DOOR), gone.map { it.kind })
        assertEquals(listOf(OpKind.RECORD), s.ops().map { it.kind })
    }

    @Test
    fun retryOnlyLiftsAnUnconfirmedOp() {
        val s = store()
        val op = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())
        s.enqueue(op)
        assertFalse(s.retry(op.opId))
        s.claim(op.opId)
        s.markUnconfirmed(op.opId, "read timeout")
        assertEquals(OpState.UNCONFIRMED, s.op(op.opId)!!.state)
        assertNull("an unconfirmed op is not claimed", s.claim(op.opId))
        assertTrue(s.retry(op.opId))
        assertEquals(OpState.QUEUED, s.op(op.opId)!!.state)
    }

    @Test
    fun recoverTurnsAnInterruptedDoorOpUnconfirmedAndRequeuesTheRest() {
        val s = store()
        val door = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())
        val rec = s.recordOp(TestRecords.utterance("u2"))
        s.enqueue(listOf(door, rec))
        s.claim(door.opId); s.claim(rec.opId)
        val un = s.recoverInterrupted()
        assertEquals(listOf(door.opId), un.map { it.opId })
        assertEquals(OpState.UNCONFIRMED, s.op(door.opId)!!.state)
        assertEquals(OpState.QUEUED, s.op(rec.opId)!!.state)
        assertTrue(s.recoverInterrupted().isEmpty())
    }

    @Test
    fun rejectMovesTheOpWithItsWords() {
        val s = store()
        val op = s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs())
        s.enqueue(op)
        s.reject(op.opId, "refused: no")
        assertTrue(s.ops().isEmpty())
        val r = s.rejected().single()
        assertEquals(op.opId, r.op.opId)
        assertEquals("refused: no", r.error)
    }

    @Test
    fun anUnreadableLineIsKeptButNotOffered() {
        val dir = File(tmp.root, "capture")
        val s = store(dir)
        s.enqueue(s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs()))
        File(dir, CaptureStore.OUTBOX_FILE).appendText("{not json\n")
        assertEquals(1, s.ops().size)
        val op = s.ops()[0]
        s.claim(op.opId)
        s.finish(op.opId)
        assertTrue(s.ops().isEmpty())
        assertTrue(File(dir, CaptureStore.OUTBOX_FILE).readText().contains("{not json"))
    }

    @Test
    fun waitingLineAfterTwoMinutesAndNotForTheUndoWindow() {
        val s = store()
        s.enqueue(s.doorOp("u1", DoorTool.TASK_CREATE, TestRecords.taskArgs(), notBefore = clock.now.plusSeconds(10)))
        assertNull(s.waitingLine())
        assertEquals(0, s.summary().waiting)
        assertEquals(1, s.summary().total)
        clock.plusSeconds(60)
        assertNull("under 2 minutes", s.waitingLine())
        clock.plusSeconds(130)
        assertEquals("1 waiting, oldest 3 min", s.waitingLine())

        s.saveSyncStatus(CaptureSyncStatus(error = CaptureSync.GPU_REFUSED))
        assertEquals(CaptureSync.GPU_REFUSED, s.waitingLine())
    }

    @Test
    fun configFallsBackToTheContractDefaults() {
        val s = store()
        assertEquals(PhoneConfig.DEFAULT, s.config())
        assertFalse(s.saveConfig("{\"schema\": \"phone-config/1\"}"))
        assertEquals(PhoneConfig.DEFAULT, s.config())
        assertTrue(s.saveConfig(Fixtures.text("config_response.json")))
        assertEquals(2, s.config().projects.size)
        assertEquals(2, store().config().projects.size)
    }

    @Test
    fun dictationStatusesPersistAndOpenOnesAreListed() {
        val s = store()
        val open = DictationStatus("queued", "dictation", "bigbrain", null, null, null, "pending", emptyList(), null)
        s.putDictation("u1", open)
        s.putDictation("u2", open.copy(state = "filed", requestsState = "done"))
        assertEquals(setOf("u1", "u2"), store().dictations().keys)
        assertEquals(setOf("u1"), s.openDictations().keys)
    }

    @Test
    fun opBuildersCarryTheirBodies() {
        val s = store()
        val audio = s.audioOp(AudioBody("a1", "u1", "00", 10, durationMs = 5, file = "a1.wav"))
        assertEquals("a1.wav", audio.body["file"]!!.jsonPrimitive.content)
        val d = DictationRequest.serializer().decodeContract(Fixtures.text("dictation_request.json"))!!
        val dop = s.dictationOp(d, notBefore = clock.now.plusSeconds(10))
        Fixtures.assertSame(Fixtures.json("dictation_request.json"), dop.body, "dictation op body")
        val press = s.doorOp(null, DoorTool.FLOOR_ACT, JsonObject(emptyMap()))
        assertEquals(McpClient.SESSION_FLOOR, press.body["session"]!!.jsonPrimitive.content)
        assertEquals(File(s.dir, "audio/a1.wav"), s.audioFile("a1"))
        assertTrue(press.body.jsonObject.containsKey("arguments"))
    }

    // ------------------------------------------------------------ review round 2, finding 3

    private fun audioOpOf(s: CaptureStore, uid: String) = s.audioOp(AudioBody(audioId = "a-$uid", utteranceId = uid,
        sha256 = "e3b0", bytes = 44, durationMs = 0, file = "a-$uid.wav"))

    @Test
    fun aKillBetweenTheRecordAndItsUploadNeverLeavesARecordWithoutTheUpload() {
        val dir = File(tmp.root, "capture")
        val s = store(dir)
        // The outbox write fails after the record landed (a kill there, in effect): it cannot be written.
        val obstacle = File(dir, CaptureStore.OUTBOX_FILE + ".tmp").also { it.mkdirs() }
        runCatching { s.transaction { s.save(TestRecords.utterance("u1"), listOf(audioOpOf(s, "u1"))) } }
        obstacle.delete()
        // The next process sees the record and its upload together.
        val after = store(dir)
        assertEquals(listOf("u1"), after.records().map { it.utteranceId })
        assertEquals(listOf(OpKind.RECORD, OpKind.AUDIO), after.ops().filter { it.utteranceId == "u1" }.map { it.kind })
        assertFalse(File(dir, CaptureStore.COMMIT_FILE).exists())

        // A kill before the commit point leaves neither.
        val commitObstacle = File(dir, CaptureStore.COMMIT_FILE + ".tmp").also { it.mkdirs() }
        runCatching { after.save(TestRecords.utterance("u2"), listOf(audioOpOf(after, "u2"))) }
        commitObstacle.delete()
        val third = store(dir)
        assertNull(third.record("u2"))
        assertTrue(third.ops().none { it.utteranceId == "u2" })
    }

    @Test
    fun aStepThatThrowsWritesNothingAndOneThatEndsWritesEverything() {
        val s = store()
        s.putRecording(RecordingEntry("u1", "a-u1", "a-u1.wav", "2026-12-14T12:00:00Z", Screen("capture", null), UtteranceKind.SHORT))
        runCatching {
            s.transaction {
                s.save(TestRecords.utterance("u1"), listOf(audioOpOf(s, "u1")))
                s.removeRecording("u1")
                // Inside the step the writes are already visible.
                assertNotNull(s.record("u1"))
                error("killed")
            }
        }
        assertNull(s.record("u1"))
        assertTrue(s.ops().isEmpty())
        assertEquals(listOf("u1"), s.recordings().map { it.utteranceId })
        s.transaction {
            s.save(TestRecords.utterance("u1"), listOf(audioOpOf(s, "u1")))
            s.removeRecording("u1")
        }
        assertNotNull(s.record("u1"))
        assertEquals(2, s.ops().size)
        assertTrue(s.recordings().isEmpty())
    }
}
