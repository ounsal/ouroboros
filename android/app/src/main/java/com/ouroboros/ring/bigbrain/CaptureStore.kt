package com.ouroboros.ring.bigbrain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Op kinds of the phone outbox (CONTRACT section 6). */
object OpKind {
    const val RECORD = "record"
    const val AUDIO = "audio"
    const val DICTATION = "dictation"
    const val DOOR = "door"
}

/** Op states. Only `queued` is ever sent by a pass. */
object OpState {
    /** Waiting for its not_before and the next pass. */
    const val QUEUED = "queued"
    /** Claimed by a running pass. One found at the start of a pass is left over from a pass that died. */
    const val SENDING = "sending"
    /** A door call whose answer was lost after the request left (D7): held until he taps Retry. */
    const val UNCONFIRMED = "unconfirmed"
}

/**
 * One line of outbox.jsonl: `{op_id, utterance_id, kind, not_before,
 * attempts, state, body}` plus bookkeeping. body by kind: record, the
 * phone-utterance/1 rev it sends; audio, [AudioBody]; dictation, a
 * phone-dictation/1; door, [DoorBody].
 */
@Serializable
data class OutboxOp(
    @SerialName("op_id") val opId: String,
    @SerialName("utterance_id") val utteranceId: String?,
    val kind: String,
    @SerialName("not_before") val notBefore: String? = null,
    val attempts: Int = 0,
    val state: String = OpState.QUEUED,
    val body: JsonObject,
    @SerialName("created_at") val createdAt: String,
    val error: String? = null,
    @SerialName("checksum_failures") val checksumFailures: Int = 0,
) {
    fun due(now: Instant): Boolean = notBefore == null || (parseInstant(notBefore)?.let { !it.isAfter(now) } ?: true)

    /** When the op started waiting: its not_before, else when it was written. */
    fun waitingSince(): Instant? = notBefore?.let { parseInstant(it) } ?: parseInstant(createdAt)
}

/** body of an audio op: the open request plus the file under capture/audio. */
@Serializable
data class AudioBody(
    @SerialName("audio_id") val audioId: String,
    @SerialName("utterance_id") val utteranceId: String,
    val sha256: String,
    val bytes: Long,
    val mime: String = AUDIO_MIME,
    @SerialName("duration_ms") val durationMs: Long,
    val file: String,
) {
    fun open() = AudioOpen(audioId = audioId, utteranceId = utteranceId, sha256 = sha256, bytes = bytes, mime = mime, durationMs = durationMs)
}

/** body of a door op: one tools/call and the Mcp-Session-Id it goes with. */
@Serializable
data class DoorBody(
    val tool: String,
    val arguments: JsonObject,
    val session: String,
)

/** States of a recording journal entry. */
object RecordingState {
    /** The recorder holds the file; written when recording starts. */
    const val RECORDING = "recording"
    /** The header is whole again (finished or repaired); the record is about to be written. */
    const val RECORDED = "recorded"
}

/**
 * A line of recordings.json, written the moment a recording starts and
 * removed in the write that stores its phone-utterance/1 record (with the
 * audio op). An entry left behind by a killed process names a WAV the app
 * still owns: recovery repairs its header and files it.
 */
@Serializable
data class RecordingEntry(
    @SerialName("utterance_id") val utteranceId: String,
    @SerialName("audio_id") val audioId: String,
    /** File name under capture/audio. */
    val file: String,
    @SerialName("started_at") val startedAt: String,
    val screen: Screen,
    val kind: String,
    val state: String = RecordingState.RECORDING,
)

/** A line of rejected.jsonl: an op the server refused for good, with its words. */
@Serializable
data class RejectedOp(val op: OutboxOp, val error: String, val at: String)

/** What the last pass left for the outbox line and Settings. */
@Serializable
data class CaptureSyncStatus(
    @SerialName("last_pass_at") val lastPassAt: String? = null,
    @SerialName("last_ok_at") val lastOkAt: String? = null,
    val error: String? = null,
)

data class OutboxSummary(
    /** Ops past their not_before, unconfirmed ones included. */
    val waiting: Int,
    /** Every op in the outbox, undo windows included. */
    val total: Int,
    val unconfirmed: Int,
    /** Age of the oldest waiting op, null when none waits. */
    val oldestAge: Duration?,
)

/**
 * The capture data layer (D8): files under filesDir/capture, never Room.
 *
 *  - utterances.jsonl: the current rev of every phone-utterance/1 record.
 *  - outbox.jsonl: ops (record, audio, dictation, door), in the order written.
 *  - rejected.jsonl: ops the server refused, kept with the error.
 *  - config.json: the last phone-config/1 the GPU served.
 *  - dictations.json: the last known server state of each sent dictation or note.
 *  - sync_status.json: when the last pass ran and its error line.
 *  - audio/<audio_id>.wav: recordings until the GPU acknowledges them.
 *  - recordings.json: recordings in progress (the journal that survives a kill).
 *  - card_notes.json: one line a card keeps showing (first filing may have landed).
 *
 * Every step is atomic under one process-wide lock: its writes are staged
 * and land in one commit (one temp file and rename for a single file, a
 * commit file rolled forward after a kill for several). A record op follows
 * every record change: [save] and [update] bump the rev and append the op
 * (and any extra ops, such as the audio upload) in the same commit, so there
 * is never a record without its upload (review round 2, finding 3). Plain JVM,
 * so it tests without a device. [onAppend] runs after an op is added (the
 * app enqueues the sync worker there).
 */
class CaptureStore(
    val dir: File,
    private val clock: () -> Instant = { Instant.now() },
    private val onAppend: () -> Unit = {},
) {
    private val utterancesFile get() = File(dir, UTTERANCES_FILE)
    private val outboxFile get() = File(dir, OUTBOX_FILE)
    private val rejectedFile get() = File(dir, REJECTED_FILE)
    private val configFile get() = File(dir, CONFIG_FILE)
    private val dictationsFile get() = File(dir, DICTATIONS_FILE)
    private val statusFile get() = File(dir, STATUS_FILE)
    private val recordingsFile get() = File(dir, RECORDINGS_FILE)
    private val notesFile get() = File(dir, NOTES_FILE)

    val audioDir: File get() = File(dir, AUDIO_DIR)

    fun audioFile(audioId: String): File = File(audioDir, "$audioId.wav")

    fun now(): Instant = clock()
    fun nowText(): String = isoSeconds(clock())

    /**
     * Run [block] under the store's lock as one step (the lock is
     * reentrant). Every file it writes is staged and lands in one commit when
     * the outermost step ends: either all of its writes (the record, its ops,
     * the journal entry) or none (review round 2, finding 3). A step that
     * throws writes nothing.
     */
    fun <T> transaction(block: () -> T): T = locked(block)

    // The writes of the step now running (file name under [dir] -> new text), and how deep it is nested.
    private val staged = LinkedHashMap<String, String>()
    private var depth = 0
    private val commitFile get() = File(dir, COMMIT_FILE)

    private inline fun <T> locked(block: () -> T): T = synchronized(LOCK) {
        if (depth == 0) rollForward()
        depth++
        try {
            block()
        } catch (e: Throwable) {
            if (depth == 1) staged.clear()
            throw e
        } finally {
            depth--
            if (depth == 0) commit()
        }
    }

    /**
     * Land the staged writes. One file is replaced alone (temp file and
     * rename). Several are written first as one commit file (the one atomic
     * rename that is the commit point), then each file is replaced and the
     * commit file deleted. A kill after the commit file landed is rolled
     * forward by the next step ([rollForward]); a kill before it leaves the
     * old files whole.
     */
    private fun commit() {
        if (staged.isEmpty()) return
        val batch = LinkedHashMap(staged)
        staged.clear()
        if (batch.size == 1) {
            val (name, text) = batch.entries.single()
            replaceFile(File(dir, name), text)
            return
        }
        replaceFile(commitFile, ContractJson.encodeToString(BATCH, batch))
        applyBatch(batch)
        commitFile.delete()
    }

    /** A commit file a killed process left: its writes all land now. */
    private fun rollForward() {
        val f = commitFile
        if (!f.exists()) return
        runCatching { ContractJson.decodeFromString(BATCH, f.readText()) }.getOrNull()?.let { applyBatch(it) }
        f.delete()
    }

    private fun applyBatch(batch: Map<String, String>) {
        for ((name, text) in batch) {
            if (name.contains('/') || name.contains('\\') || name.startsWith(".")) continue
            replaceFile(File(dir, name), text)
        }
    }

    // ------------------------------------------------------------ records

    /**
     * Every record, in the order its utterance was first stored: a new
     * utterance is appended and a new rev replaces its line in place, so the
     * list order is a monotonic sequence (newest last) that orders utterances
     * started in the same second.
     */
    fun records(): List<Utterance> = locked {
        readJsonl(utterancesFile).mapNotNull { Utterance.serializer().decodeContract(it) }
    }

    fun record(utteranceId: String): Utterance? = records().firstOrNull { it.utteranceId == utteranceId }

    /**
     * Store [rec] as the next rev of its utterance (rev 1 when new; any rev
     * on [rec] is replaced) and append its record op, then [extra] ops, in
     * one write. Returns the stored record.
     */
    fun save(rec: Utterance, extra: List<OutboxOp> = emptyList()): Utterance {
        val stored = locked { saveLocked(rec, extra) }
        onAppend()
        return stored
    }

    /** Read, change and save one record in one step. Null when the record is unknown or [f] returns null. */
    fun update(utteranceId: String, extra: List<OutboxOp> = emptyList(), f: (Utterance) -> Utterance?): Utterance? {
        val stored = locked {
            val cur = record(utteranceId) ?: return null
            val next = f(cur) ?: return null
            saveLocked(next, extra)
        }
        onAppend()
        return stored
    }

    private fun saveLocked(rec: Utterance, extra: List<OutboxOp>): Utterance {
        val all = readJsonl(utterancesFile).map { it to Utterance.serializer().decodeContract(it) }
        val prev = all.firstOrNull { it.second?.utteranceId == rec.utteranceId }?.second
        val next = rec.copy(rev = (prev?.rev ?: 0) + 1)
        val nextLine = Utterance.serializer().encodeContract(next)
        var replaced = false
        val out = all.map { (raw, u) ->
            if (u?.utteranceId == rec.utteranceId) { replaced = true; nextLine } else raw
        }.let { if (replaced) it else it + nextLine }
        // One commit with the ops (saveLocked runs inside locked): never a record without its upload.
        writeAtomic(utterancesFile, out.joinToString("") { it + "\n" })
        appendOps(listOf(recordOp(next)) + extra)
        return next
    }

    // ------------------------------------------------------------ outbox

    fun ops(): List<OutboxOp> = locked { readOps() }

    fun op(opId: String): OutboxOp? = ops().firstOrNull { it.opId == opId }

    fun enqueue(ops: List<OutboxOp>) {
        if (ops.isEmpty()) return
        locked { appendOps(ops) }
        onAppend()
    }

    fun enqueue(op: OutboxOp) = enqueue(listOf(op))

    /**
     * Queue [op] just before the first op [ahead] matches (at the end when
     * none does). Recovery puts a re-added audio op ahead of its utterance's
     * dictation op this way (round 3, finding 6).
     */
    fun enqueueAhead(op: OutboxOp, ahead: (OutboxOp) -> Boolean) {
        locked {
            val ops = readOps()
            val at = ops.indexOfFirst(ahead)
            writeOps(if (at < 0) ops + op else ops.subList(0, at) + op + ops.subList(at, ops.size))
        }
        onAppend()
    }

    /**
     * Remove a queued op before it is sent (Undo or Re-route inside the
     * window). False when it is gone or a pass already holds it: then it may
     * have left the phone.
     */
    fun cancel(opId: String): Boolean = locked {
        val ops = readOps()
        val op = ops.firstOrNull { it.opId == opId } ?: return false
        if (op.state != OpState.QUEUED) return false
        writeOps(ops.filter { it.opId != opId })
        true
    }

    /** Cancel every queued op of [utteranceId] except record ops; returns the removed ops. */
    fun cancelPending(utteranceId: String): List<OutboxOp> = locked {
        val ops = readOps()
        val gone = ops.filter { it.utteranceId == utteranceId && it.kind != OpKind.RECORD && it.state == OpState.QUEUED }
        if (gone.isNotEmpty()) writeOps(ops - gone.toSet())
        gone
    }

    /** Cancel the queued audio ops of [utteranceId] (his Drop of a clip); returns the removed ops. */
    fun cancelAudio(utteranceId: String): List<OutboxOp> = locked {
        val ops = readOps()
        val gone = ops.filter { it.utteranceId == utteranceId && it.kind == OpKind.AUDIO && it.state == OpState.QUEUED }
        if (gone.isNotEmpty()) writeOps(ops - gone.toSet())
        gone
    }

    /**
     * Remove the unconfirmed door ops of [utteranceId] (Undo or Re-route of a
     * call whose answer was lost): they can no longer block the ops behind
     * them. The first filing may have landed; the caller says so on the card.
     */
    fun dropUnconfirmed(utteranceId: String): List<OutboxOp> = locked {
        val ops = readOps()
        val gone = ops.filter { it.utteranceId == utteranceId && it.kind == OpKind.DOOR && it.state == OpState.UNCONFIRMED }
        if (gone.isNotEmpty()) writeOps(ops - gone.toSet())
        gone
    }

    /** True while a pass holds an op of [utteranceId] or one waits unconfirmed. */
    fun inFlight(utteranceId: String): Boolean =
        ops().any { it.utteranceId == utteranceId && it.state != OpState.QUEUED }

    /** His Retry on an unconfirmed door call: back to queued, sent by the next pass. */
    fun retry(opId: String): Boolean {
        val ok = locked {
            val ops = readOps()
            val op = ops.firstOrNull { it.opId == opId } ?: return@locked false
            if (op.state != OpState.UNCONFIRMED) return@locked false
            writeOps(ops.map { if (it.opId == opId) it.copy(state = OpState.QUEUED, notBefore = null, error = null) else it })
            true
        }
        if (ok) onAppend()
        return ok
    }

    /** A pass takes a queued, due op: state sending, one more attempt. Null when it is gone, held or not due. */
    fun claim(opId: String): OutboxOp? = locked {
        val ops = readOps()
        val op = ops.firstOrNull { it.opId == opId } ?: return null
        if (op.state != OpState.QUEUED || !op.due(clock())) return null
        val claimed = op.copy(state = OpState.SENDING, attempts = op.attempts + 1)
        writeOps(ops.map { if (it.opId == opId) claimed else it })
        claimed
    }

    /** The op got its final good answer: it leaves the outbox. */
    fun finish(opId: String) = locked {
        val ops = readOps()
        if (ops.any { it.opId == opId }) writeOps(ops.filter { it.opId != opId })
    }

    /** Back to queued for a later pass (network, server error, 401). */
    fun requeue(opId: String, error: String? = null, checksumFailures: Int? = null) = replace(opId) {
        it.copy(state = OpState.QUEUED, error = error, checksumFailures = checksumFailures ?: it.checksumFailures)
    }

    /** Held until he taps Retry (D7). */
    fun markUnconfirmed(opId: String, error: String?) = replace(opId) { it.copy(state = OpState.UNCONFIRMED, error = error) }

    /** Refused for good: the op moves to rejected.jsonl with the words. */
    fun reject(opId: String, error: String) = locked {
        val ops = readOps()
        val op = ops.firstOrNull { it.opId == opId } ?: return@locked
        val line = RejectedOp(op.copy(error = error), error.take(500), nowText())
        writeAtomic(rejectedFile, (readText(rejectedFile) ?: "") + ContractJson.encodeToString(RejectedOp.serializer(), line) + "\n")
        writeOps(ops.filter { it.opId != opId })
    }

    fun rejected(): List<RejectedOp> = locked {
        readJsonl(rejectedFile).mapNotNull { RejectedOp.serializer().decodeContract(it) }
    }

    /**
     * Ops a dead pass left in state sending. A door op may have reached the
     * door, so it becomes unconfirmed (D7); any other op is idempotent on the
     * server and goes back to queued. Call only while no pass runs. Returns
     * the door ops that became unconfirmed.
     */
    fun recoverInterrupted(): List<OutboxOp> = locked {
        val ops = readOps()
        if (ops.none { it.state == OpState.SENDING }) return emptyList()
        val unconfirmed = ArrayList<OutboxOp>()
        val out = ops.map {
            when {
                it.state != OpState.SENDING -> it
                it.kind == OpKind.DOOR -> it.copy(state = OpState.UNCONFIRMED, error = "interrupted after the request may have left")
                    .also { u -> unconfirmed += u }
                else -> it.copy(state = OpState.QUEUED)
            }
        }
        writeOps(out)
        unconfirmed
    }

    fun summary(now: Instant = clock()): OutboxSummary {
        val ops = ops()
        val waiting = ops.filter { it.state == OpState.UNCONFIRMED || it.due(now) }
        val oldest = waiting.mapNotNull { it.waitingSince() }.minOrNull()
        return OutboxSummary(
            waiting = waiting.size,
            total = ops.size,
            unconfirmed = ops.count { it.state == OpState.UNCONFIRMED },
            oldestAge = oldest?.let { Duration.between(it, now).coerceAtLeast(Duration.ZERO) },
        )
    }

    /**
     * The Capture tab's line: the last pass's error (a refused token), else
     * `N waiting, oldest M min` once the oldest waiting op is over 2 minutes
     * old; null when nothing is worth a line.
     */
    fun waitingLine(now: Instant = clock()): String? {
        syncStatus().error?.let { return it }
        val s = summary(now)
        val age = s.oldestAge ?: return null
        if (age < STALL) return null
        return "${s.waiting} waiting, oldest ${age.toMinutes()} min"
    }

    // ------------------------------------------------------------ config, dictations, status

    /** The cached phone-config/1, else the contract's defaults with no projects. */
    fun config(): PhoneConfig = locked {
        val t = readText(configFile)
        if (t == null) PhoneConfig.DEFAULT else PhoneConfig.serializer().decodeContract(t) ?: PhoneConfig.DEFAULT
    }

    /** Keep a served config. False (cache untouched) when it does not decode. */
    fun saveConfig(text: String): Boolean {
        val parsed = PhoneConfig.serializer().decodeContract(text) ?: return false
        writeAtomic(configFile, PhoneConfig.serializer().encodeContract(parsed))
        return true
    }

    fun dictations(): Map<String, DictationStatus> = locked {
        val t = readText(dictationsFile)
        if (t == null) emptyMap()
        else runCatching { ContractJson.decodeFromString(DICTATION_MAP, t) }.getOrDefault(emptyMap())
    }

    fun putDictation(utteranceId: String, status: DictationStatus) = locked {
        val next = dictations() + (utteranceId to status)
        writeAtomic(dictationsFile, ContractJson.encodeToString(DICTATION_MAP, next))
    }

    /** Dictations and notes the server has not finished with: polled on each pass. */
    fun openDictations(): Map<String, DictationStatus> = dictations().filterValues { !it.finished }

    fun syncStatus(): CaptureSyncStatus = locked {
        val t = readText(statusFile)
        if (t == null) CaptureSyncStatus() else CaptureSyncStatus.serializer().decodeContract(t) ?: CaptureSyncStatus()
    }

    fun saveSyncStatus(s: CaptureSyncStatus) = writeAtomic(statusFile, CaptureSyncStatus.serializer().encodeContract(s))

    // ------------------------------------------------------------ recording journal

    fun recordings(): List<RecordingEntry> = locked {
        val t = readText(recordingsFile)
        if (t == null) emptyList()
        else runCatching { ContractJson.decodeFromString(RECORDING_LIST, t) }.getOrDefault(emptyList())
    }

    fun recording(utteranceId: String): RecordingEntry? = recordings().firstOrNull { it.utteranceId == utteranceId }

    /** Write or replace the entry of its utterance. */
    fun putRecording(e: RecordingEntry) = locked {
        val next = recordings().filter { it.utteranceId != e.utteranceId } + e
        writeAtomic(recordingsFile, ContractJson.encodeToString(RECORDING_LIST, next))
    }

    fun removeRecording(utteranceId: String) = locked {
        val cur = recordings()
        if (cur.any { it.utteranceId == utteranceId }) {
            writeAtomic(recordingsFile, ContractJson.encodeToString(RECORDING_LIST, cur.filter { it.utteranceId != utteranceId }))
        }
    }

    // ------------------------------------------------------------ card notes

    /** One line per utterance the card keeps showing (first filing may have landed, audio upload failed). */
    fun cardNotes(): Map<String, String> = locked {
        val t = readText(notesFile)
        if (t == null) emptyMap()
        else runCatching { ContractJson.decodeFromString(NOTE_MAP, t) }.getOrDefault(emptyMap())
    }

    fun putCardNote(utteranceId: String, line: String) = locked {
        writeAtomic(notesFile, ContractJson.encodeToString(NOTE_MAP, cardNotes() + (utteranceId to line)))
    }

    fun removeCardNote(utteranceId: String) = locked {
        val cur = cardNotes()
        if (utteranceId in cur) writeAtomic(notesFile, ContractJson.encodeToString(NOTE_MAP, cur - utteranceId))
    }

    // ------------------------------------------------------------ op builders

    fun recordOp(rec: Utterance) = OutboxOp(
        opId = newId(), utteranceId = rec.utteranceId, kind = OpKind.RECORD,
        body = ContractJson.encodeToJsonElement(Utterance.serializer(), rec).jsonObject, createdAt = nowText(),
    )

    fun audioOp(body: AudioBody) = OutboxOp(
        opId = newId(), utteranceId = body.utteranceId, kind = OpKind.AUDIO,
        body = ContractJson.encodeToJsonElement(AudioBody.serializer(), body).jsonObject, createdAt = nowText(),
    )

    /**
     * [notBefore]: the end of an auto route's undo window, else null. Kept to
     * the millisecond (rounded up), so the op is never sendable before the
     * card's deadline.
     */
    fun dictationOp(body: DictationRequest, notBefore: Instant? = null) = OutboxOp(
        opId = newId(), utteranceId = body.utteranceId, kind = OpKind.DICTATION, notBefore = notBefore?.let { isoMillisUp(it) },
        body = ContractJson.encodeToJsonElement(DictationRequest.serializer(), body).jsonObject, createdAt = nowText(),
    )

    /** A door tools/call; [utteranceId] null for a press with no utterance (session phone:floor). */
    fun doorOp(utteranceId: String?, tool: String, arguments: JsonObject, notBefore: Instant? = null) = OutboxOp(
        opId = newId(), utteranceId = utteranceId, kind = OpKind.DOOR, notBefore = notBefore?.let { isoMillisUp(it) },
        body = ContractJson.encodeToJsonElement(
            DoorBody.serializer(),
            DoorBody(tool, arguments, utteranceId?.let { McpClient.sessionFor(it) } ?: McpClient.SESSION_FLOOR),
        ).jsonObject,
        createdAt = nowText(),
    )

    // ------------------------------------------------------------ files

    private fun replace(opId: String, f: (OutboxOp) -> OutboxOp) = locked {
        val ops = readOps()
        if (ops.none { it.opId == opId }) return@locked
        writeOps(ops.map { if (it.opId == opId) f(it) else it })
    }

    /** Unreadable lines are kept in the file (never dropped) but not offered to a pass. */
    private fun readOps(): List<OutboxOp> =
        readJsonl(outboxFile).mapNotNull { OutboxOp.serializer().decodeContract(it) }

    private fun writeOps(ops: List<OutboxOp>) {
        val unreadable = readJsonl(outboxFile).filter { OutboxOp.serializer().decodeContract(it) == null }
        val text = (unreadable + ops.map { OutboxOp.serializer().encodeContract(it) }).joinToString("") { it + "\n" }
        writeAtomic(outboxFile, text)
    }

    private fun appendOps(ops: List<OutboxOp>) {
        if (ops.isEmpty()) return
        writeOps(readOps() + ops)
    }

    private fun readJsonl(f: File): List<String> =
        readText(f)?.lines()?.filter { it.isNotBlank() } ?: emptyList()

    /** A file as the running step sees it: its staged text, else the file on disk; null when there is none. */
    private fun readText(f: File): String? = locked { staged[f.name] ?: if (f.exists()) f.readText() else null }

    /** Stage [text] as the whole new content of [f]; it lands with the step's other writes (see [commit]). */
    private fun writeAtomic(f: File, text: String) = locked { staged[f.name] = text }

    /** Replace one file whole: temp file and rename. */
    private fun replaceFile(f: File, text: String) {
        dir.mkdirs()
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) throw java.io.IOException("could not replace ${f.name}")
        }
    }

    companion object {
        const val DIR = "capture"
        const val UTTERANCES_FILE = "utterances.jsonl"
        const val OUTBOX_FILE = "outbox.jsonl"
        const val REJECTED_FILE = "rejected.jsonl"
        const val CONFIG_FILE = "config.json"
        const val DICTATIONS_FILE = "dictations.json"
        const val STATUS_FILE = "sync_status.json"
        const val AUDIO_DIR = "audio"
        const val RECORDINGS_FILE = "recordings.json"
        const val NOTES_FILE = "card_notes.json"
        /** The writes of one step while they land (several files, one commit point). */
        const val COMMIT_FILE = "commit.json"

        /** The outbox line shows once the oldest waiting op is older than this. */
        val STALL: Duration = Duration.ofMinutes(2)

        private val LOCK = Any()
        private val DICTATION_MAP = MapSerializer(String.serializer(), DictationStatus.serializer())
        private val NOTE_MAP = MapSerializer(String.serializer(), String.serializer())
        private val RECORDING_LIST = ListSerializer(RecordingEntry.serializer())
        private val BATCH = MapSerializer(String.serializer(), String.serializer())

        /** filesDir/capture. */
        fun dirIn(filesDir: File): File = File(filesDir, DIR)

        fun newId(): String = UUID.randomUUID().toString()
    }
}

internal fun isoSeconds(t: Instant): String = t.truncatedTo(ChronoUnit.SECONDS).toString()

/** [t] to the millisecond, rounded up: a not_before never earlier than the deadline it stands for. */
internal fun isoMillisUp(t: Instant): String {
    val ms = t.truncatedTo(ChronoUnit.MILLIS)
    return (if (ms == t) ms else ms.plusMillis(1)).toString()
}

internal fun parseInstant(s: String): Instant? =
    runCatching { Instant.parse(s) }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(s).toInstant() }.getOrNull()
