package com.ouroboros.ring.bigbrain

import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant

/** One door op's answer in a pass, for the tabs (S7 refreshes Floor after a press). */
data class DoorOutcome(
    val opId: String,
    val utteranceId: String?,
    val tool: String,
    val arguments: JsonObject,
    val result: DoorResult,
)

/** Outcome of one pass. */
data class PassResult(
    /** Ops that got their final good answer. */
    val sent: Int,
    /** Ops refused for good (moved to rejected.jsonl). */
    val rejected: Int,
    /** Ops still in the outbox. */
    val remaining: Int,
    /** A network or server error (or a connect failure to the door) left work for a retry. */
    val retry: Boolean,
    /** One line when the pass stopped or could not work: a refused token, no configuration. */
    val error: String?,
    /** The earliest not_before still in the future, so the worker can come back then. */
    val nextDueAt: Instant?,
    val door: List<DoorOutcome> = emptyList(),
)

/**
 * One sync pass over the capture outbox (plan S5; CONTRACT sections 4 to 6):
 *
 *  1. Ops a dead pass left in state sending are recovered (door ops become unconfirmed, D7).
 *  2. GET /phone/config into config.json.
 *  3. Record ops, in the order written, batched into POST /phone/utterances.
 *  4. Audio, dictation and door ops in the order written, except that an
 *     utterance's audio ops always go before its dictation op. An op waits
 *     while an earlier non-record op of its utterance is still in the outbox
 *     (so a dictation waits for its audio), while its not_before is in the
 *     future, and while it is unconfirmed. A line leaves only on its final
 *     answer; a dictation answered 409 `audio not complete` is not final and
 *     waits for its audio.
 *  5. Open dictations are polled.
 *  6. Record ops written by steps 4 and 5 (each filed-state change is a rev).
 *
 * Phone routes: 200 removes the op; 401 stops the pass with
 * `GPU refused this phone`; 5xx and network errors keep it for a retry; any
 * other 4xx moves it to rejected.jsonl. Door calls follow McpClient's
 * results: a 401 stops the pass with `the door refused this phone`; NotSent
 * is retried; Unconfirmed is held until he taps Retry. An audio file is
 * deleted only after the server reports complete with the phone's sha256.
 */
class CaptureSync(
    private val store: CaptureStore,
    private val phone: PhoneApi,
    private val door: DoorClient,
) {
    private class Pass {
        var sent = 0
        var rejected = 0
        var retry = false
        var error: String? = null
        var stopped = false
        /** The intake did not answer: no more /phone calls this pass. */
        var phoneDown = false
        /** The door could not be reached: no more door calls this pass. */
        var doorDown = false
        val door = ArrayList<DoorOutcome>()

        fun stop(line: String) { error = line; stopped = true }
    }

    suspend fun pass(): PassResult = PASS_LOCK.withLock {
        val p = Pass()
        for (op in store.recoverInterrupted()) {
            setFiled(op.utteranceId) { it.copy(state = FiledState.UNCONFIRMED, error = op.error) }
        }
        refreshConfig(p)
        if (!p.stopped) sendRecords(p)
        if (!p.stopped) sendOthers(p)
        if (!p.stopped) pollDictations(p)
        if (!p.stopped) sendRecords(p)

        val now = store.now()
        val prev = store.syncStatus()
        store.saveSyncStatus(
            CaptureSyncStatus(
                lastPassAt = isoSeconds(now),
                lastOkAt = if (p.error == null && !p.retry) isoSeconds(now) else prev.lastOkAt,
                error = p.error,
            ),
        )
        val ops = store.ops()
        PassResult(
            sent = p.sent,
            rejected = p.rejected,
            remaining = ops.size,
            retry = p.retry,
            error = p.error,
            nextDueAt = ops.filter { it.state == OpState.QUEUED && !it.due(now) }.mapNotNull { it.waitingSince() }.minOrNull(),
            door = p.door,
        )
    }

    // ------------------------------------------------------------ config

    private suspend fun refreshConfig(p: Pass) {
        when (val r = phone.config()) {
            is PostResult.Ok -> store.saveConfig(r.body)
            else -> phoneFailure(p, r)
        }
    }

    // ------------------------------------------------------------ records

    private suspend fun sendRecords(p: Pass) {
        if (p.phoneDown) return
        val due = store.ops().filter { it.kind == OpKind.RECORD && it.state == OpState.QUEUED }
        for (batch in batches(due)) {
            val claimed = batch.mapNotNull { store.claim(it.opId) }
            if (claimed.isEmpty()) continue
            postRecords(p, claimed)
            if (p.stopped || p.phoneDown) return
        }
    }

    /** At most [MAX_RECORDS] records and about [MAX_BATCH_BYTES] of JSON per POST, order kept. */
    private fun batches(ops: List<OutboxOp>): List<List<OutboxOp>> {
        val out = ArrayList<List<OutboxOp>>()
        var cur = ArrayList<OutboxOp>()
        var bytes = 0
        for (op in ops) {
            val size = op.body.toString().length + 2
            if (cur.isNotEmpty() && (cur.size >= MAX_RECORDS || bytes + size > MAX_BATCH_BYTES)) {
                out += cur; cur = ArrayList(); bytes = 0
            }
            cur += op; bytes += size
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    private suspend fun postRecords(p: Pass, claimed: List<OutboxOp>) {
        when (val r = phone.postUtterances(UtterancesPost(records = claimed.map { it.body }))) {
            is PostResult.Ok -> {
                val resp = UtterancesPostResponse.serializer().decodeContract(r.body)
                val refused = resp?.rejected.orEmpty()
                for (op in claimed) {
                    val rev = (op.body["rev"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                    val hit = refused.firstOrNull { it.utteranceId == op.utteranceId && (it.rev == null || it.rev == rev) }
                    if (hit != null) {
                        store.reject(op.opId, hit.error.ifBlank { "record rejected" }); p.rejected++
                    } else {
                        store.finish(op.opId); p.sent++
                    }
                }
            }
            PostResult.TooLarge -> if (claimed.size > 1) {
                // Split and send the halves; each half is claimed again.
                claimed.forEach { store.requeue(it.opId) }
                val half = claimed.size / 2
                for (part in listOf(claimed.subList(0, half), claimed.subList(half, claimed.size))) {
                    val again = part.mapNotNull { store.claim(it.opId) }
                    if (again.isNotEmpty()) postRecords(p, again)
                    if (p.stopped || p.phoneDown) return
                }
            } else {
                store.reject(claimed[0].opId, "413: record too large"); p.rejected++
            }
            else -> {
                if (isFinal(r)) {
                    claimed.forEach { store.reject(it.opId, words(r)); p.rejected++ }
                } else {
                    claimed.forEach { store.requeue(it.opId, words(r)) }
                    phoneFailure(p, r)
                }
            }
        }
    }

    // ------------------------------------------------------------ audio, dictation, door

    private suspend fun sendOthers(p: Pass) {
        val blocked = HashSet<String>()
        for (snap in audioFirst(store.ops().filter { it.kind != OpKind.RECORD })) {
            if (p.stopped) return
            val uid = snap.utteranceId
            val skip = (uid != null && uid in blocked) ||
                snap.state != OpState.QUEUED || !snap.due(store.now()) ||
                (snap.kind == OpKind.DOOR && p.doorDown) ||
                (snap.kind != OpKind.DOOR && p.phoneDown)
            if (!skip) {
                val op = store.claim(snap.opId)
                if (op != null) {
                    when (op.kind) {
                        OpKind.AUDIO -> sendAudio(p, op)
                        OpKind.DICTATION -> sendDictation(p, op)
                        OpKind.DOOR -> sendDoor(p, op)
                        else -> store.reject(op.opId, "unknown op kind ${op.kind}").also { p.rejected++ }
                    }
                }
            }
            if (uid != null && store.op(snap.opId) != null) blocked += uid
        }
    }

    /**
     * The ops in file order, except that an utterance's audio ops go before
     * its dictation op wherever they sit in the file (round 3, finding 6): a
     * recovered audio op appended behind its dictation still uploads first,
     * and the dictation then waits on it like any later op of its utterance.
     */
    private fun audioFirst(ops: List<OutboxOp>): List<OutboxOp> {
        val out = ArrayList<OutboxOp>(ops.size)
        val moved = HashSet<String>()
        for ((i, op) in ops.withIndex()) {
            if (op.opId in moved) continue
            val uid = op.utteranceId
            if (op.kind == OpKind.DICTATION && uid != null) {
                for (a in ops.subList(i + 1, ops.size)) {
                    if (a.kind == OpKind.AUDIO && a.utteranceId == uid && moved.add(a.opId)) out += a
                }
            }
            out += op
        }
        return out
    }

    private suspend fun sendAudio(p: Pass, op: OutboxOp) {
        val body = runCatching { ContractJson.decodeFromJsonElement(AudioBody.serializer(), op.body) }.getOrNull()
            ?: return store.reject(op.opId, "unreadable audio op").also { p.rejected++ }
        val file = File(store.audioDir, body.file)
        var checksumFailures = op.checksumFailures
        var chunkBytes = store.config().chunkBytes
        var lastWasChunk = false
        var r: PostResult = phone.openAudio(body.open())
        // Bound the loop: a server that stops moving `received` forward ends the attempt.
        var best = -1L
        var stuck = 0
        while (stuck <= MAX_STUCK) {
            val received: Long
            when {
                r is PostResult.Ok -> {
                    val state = AudioState.serializer().decodeContract(r.body)
                        ?: return requeueRetry(p, op, "unreadable audio state", checksumFailures)
                    if (state.state == AudioUploadState.COMPLETE) {
                        if (state.sha256.equals(body.sha256, ignoreCase = true)) {
                            // The acknowledgement: only now may the phone delete its copy.
                            file.delete()
                            store.finish(op.opId); p.sent++
                        } else {
                            store.reject(op.opId, "server holds this audio id with another sha256"); p.rejected++
                        }
                        return
                    }
                    if (state.chunkBytes > 0) chunkBytes = state.chunkBytes
                    received = state.received
                }
                r is PostResult.Invalid && r.code == 409 && lastWasChunk -> {
                    // Wrong offset: continue from the server's count, or ask for it.
                    val n = ErrorResponse.serializer().decodeContract(r.detail)?.received
                    if (n == null) {
                        r = phone.audioState(body.audioId); lastWasChunk = false
                        continue
                    }
                    received = n
                }
                r is PostResult.Invalid && r.code == 422 && lastWasChunk -> {
                    // Checksum mismatch at completion: the server discarded the file; resend from 0.
                    checksumFailures++
                    if (checksumFailures >= MAX_CHECKSUM_ROUNDS) {
                        store.reject(op.opId, "checksum mismatch $checksumFailures times"); p.rejected++
                        return
                    }
                    r = phone.openAudio(body.open()); lastWasChunk = false
                    best = -1L
                    continue
                }
                else -> {
                    if (isFinal(r) || r == PostResult.TooLarge) audioFailed(p, op, body, words(r))
                    else { store.requeue(op.opId, words(r), checksumFailures); phoneFailure(p, r) }
                    return
                }
            }
            if (received > best) { best = received; stuck = 0 } else stuck++
            val next = nextChunk(body, file, received, chunkBytes)
                ?: return store.reject(op.opId, "audio file missing on the phone").also { p.rejected++ }
            r = phone.putChunk(body.audioId, next.first, next.second); lastWasChunk = true
        }
        requeueRetry(p, op, "audio upload did not settle", checksumFailures)
    }

    /**
     * The intake refused this upload for good (413 or another 4xx): it is
     * marked failed (rejected.jsonl), never retried, and no longer blocks the
     * ops behind it. The card says so. A project dictation needs the audio,
     * so its queued dictation op fails with it; any other filing (a note's
     * text, a task) goes on without the clip. The file stays on the phone.
     */
    private fun audioFailed(p: Pass, op: OutboxOp, body: AudioBody, why: String) {
        store.reject(op.opId, why); p.rejected++
        val uid = body.utteranceId
        store.putCardNote(uid, AUDIO_FAILED + why)
        for (d in store.ops().filter { it.utteranceId == uid && it.kind == OpKind.DICTATION && it.state == OpState.QUEUED }) {
            val req = runCatching { ContractJson.decodeFromJsonElement(DictationRequest.serializer(), d.body) }.getOrNull()
            if (req?.audioId == null) continue
            store.reject(d.opId, AUDIO_FAILED + why); p.rejected++
            setFiled(uid) { it.copy(state = FiledState.FAILED, via = FiledVia.PHONE, error = AUDIO_FAILED + why, at = store.nowText()) }
        }
    }

    /** The bytes from [offset], at most [chunk] of them; null when the file is gone. */
    private fun nextChunk(body: AudioBody, file: File, offset: Long, chunk: Long): Pair<Long, ByteArray>? {
        if (!file.exists()) return null
        val len = minOf(maxOf(1L, chunk), maxOf(0L, body.bytes - offset)).toInt()
        val buf = ByteArray(len)
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < offset + len) return null
            raf.seek(offset)
            raf.readFully(buf)
        }
        return offset to buf
    }

    private suspend fun sendDictation(p: Pass, op: OutboxOp) {
        val body = runCatching { ContractJson.decodeFromJsonElement(DictationRequest.serializer(), op.body) }.getOrNull()
            ?: return store.reject(op.opId, "unreadable dictation op").also { p.rejected++ }
        when (val r = phone.postDictation(body)) {
            is PostResult.Ok -> {
                val resp = DictationResponse.serializer().decodeContract(r.body)
                val state = resp?.state ?: DictationState.QUEUED
                store.finish(op.opId); p.sent++
                store.putDictation(
                    body.utteranceId,
                    DictationStatus(
                        state = state, kind = body.kind, projectId = body.projectId, messageId = null,
                        durationS = null, transcriptChars = null, requestsState = RequestsState.PENDING,
                        requestIds = emptyList(), error = null,
                    ),
                )
                setFiled(body.utteranceId) {
                    it.copy(
                        state = if (state == DictationState.FILED) FiledState.LANDED else FiledState.SENT,
                        via = FiledVia.PHONE, ref = body.utteranceId, error = null, at = store.nowText(),
                    )
                }
            }
            else -> if (audioNotComplete(r) && audioStillComing(body)) {
                // Not refused: the GPU wants the audio first (round 3, finding 6). The dictation stays
                // queued behind its audio op and is sent again once the upload completes.
                store.requeue(op.opId, words(r)); p.retry = true
            } else if (isFinal(r)) {
                store.reject(op.opId, words(r)); p.rejected++
                setFiled(body.utteranceId) { it.copy(state = FiledState.FAILED, via = FiledVia.PHONE, error = words(r), at = store.nowText()) }
            } else {
                store.requeue(op.opId, words(r)); phoneFailure(p, r)
            }
        }
    }

    private suspend fun sendDoor(p: Pass, op: OutboxOp) {
        val body = runCatching { ContractJson.decodeFromJsonElement(DoorBody.serializer(), op.body) }.getOrNull()
            ?: return store.reject(op.opId, "unreadable door op").also { p.rejected++ }
        val res = door.call(body.tool, body.arguments, body.session)
        p.door += DoorOutcome(op.opId, op.utteranceId, body.tool, body.arguments, res)
        val target = (body.arguments["target"] as? JsonPrimitive)?.contentOrNull
        when (res) {
            is DoorResult.Ok -> {
                store.finish(op.opId); p.sent++
                val ref = if (body.tool == DoorTool.FLOOR_ACT) target
                    else (res.structured["id"] as? JsonPrimitive)?.contentOrNull
                setFiled(op.utteranceId) {
                    it.copy(
                        state = if (res.pending) FiledState.WAITING else FiledState.LANDED,
                        via = FiledVia.DOOR, ref = ref, doorCallId = body.session, error = null, at = store.nowText(),
                    )
                }
            }
            is DoorResult.ToolError -> {
                store.reject(op.opId, res.words); p.rejected++
                setFiled(op.utteranceId) {
                    it.copy(state = FiledState.FAILED, via = FiledVia.DOOR, doorCallId = body.session, error = res.words, at = store.nowText())
                }
            }
            DoorResult.Unauthorized -> {
                store.requeue(op.opId, "401")
                p.stop(DOOR_REFUSED)
            }
            is DoorResult.NotSent -> {
                store.requeue(op.opId, res.reason)
                p.doorDown = true; p.retry = true
            }
            is DoorResult.Unconfirmed -> {
                store.markUnconfirmed(op.opId, res.reason)
                setFiled(op.utteranceId) {
                    it.copy(state = FiledState.UNCONFIRMED, via = FiledVia.DOOR, doorCallId = body.session, error = res.reason, at = store.nowText())
                }
            }
            is DoorResult.NotConfigured -> {
                store.requeue(op.opId, res.reason)
                p.doorDown = true
                if (p.error == null) p.error = res.reason
            }
        }
    }

    // ------------------------------------------------------------ dictation polling

    private suspend fun pollDictations(p: Pass) {
        for ((uid, _) in store.openDictations()) {
            if (p.stopped || p.phoneDown) return
            when (val r = phone.utteranceStatus(uid)) {
                is PostResult.Ok -> {
                    val st = UtteranceStatus.serializer().decodeContract(r.body)?.dictation ?: continue
                    store.putDictation(uid, st)
                    when (st.state) {
                        DictationState.FILED -> setFiled(uid) { f ->
                            if (f.state == FiledState.LANDED) null else f.copy(state = FiledState.LANDED, error = null, at = store.nowText())
                        }
                        DictationState.FAILED -> setFiled(uid) { f ->
                            if (f.state == FiledState.FAILED) null
                            else f.copy(state = FiledState.FAILED, error = st.error ?: "the GPU could not file it", at = store.nowText())
                        }
                    }
                }
                is PostResult.Invalid -> Unit // 404 before the record arrived: ask again next pass
                else -> phoneFailure(p, r)
            }
        }
    }

    // ------------------------------------------------------------ helpers

    /** Write a new rev when the filed block changes. [f] returning null or the same block changes nothing. */
    private fun setFiled(utteranceId: String?, f: (Filed) -> Filed?) {
        if (utteranceId == null) return
        store.update(utteranceId) { rec ->
            val next = f(rec.filed)
            if (next == null || next == rec.filed) null else rec.copy(filed = next)
        }
    }

    private fun requeueRetry(p: Pass, op: OutboxOp, why: String, checksumFailures: Int? = null) {
        store.requeue(op.opId, why, checksumFailures)
        p.retry = true
    }

    /** A /phone answer that is not final: stop on 401, else mark the intake down for this pass. */
    private fun phoneFailure(p: Pass, r: PostResult) {
        when (r) {
            PostResult.Unauthorized -> p.stop(GPU_REFUSED)
            is PostResult.NotConfigured -> { p.phoneDown = true; if (p.error == null) p.error = r.message }
            is PostResult.NetworkError, is PostResult.ServerError, PostResult.TooLarge -> { p.phoneDown = true; p.retry = true }
            else -> Unit
        }
    }

    /** The intake's 409 `audio not complete` on a dictation: the upload has not finished, so it waits and retries. */
    private fun audioNotComplete(r: PostResult): Boolean =
        r is PostResult.Invalid && r.code == 409 &&
            ErrorResponse.serializer().decodeContract(r.detail)?.error == AUDIO_NOT_COMPLETE

    /**
     * The dictation's audio can still reach the GPU: its upload was not
     * refused for good. It is still queued, or still on the phone (recovery
     * re-adds a lost op), or already acknowledged and the intake has not
     * caught up. Only a refused upload makes the 409 final.
     */
    private fun audioStillComing(body: DictationRequest): Boolean {
        if (body.audioId == null) return false
        return store.rejected().none { it.op.utteranceId == body.utteranceId && it.op.kind == OpKind.AUDIO }
    }

    /** Any 4xx other than 401 (and 413, which a record batch splits): refused for good. */
    private fun isFinal(r: PostResult): Boolean = r is PostResult.Invalid || r is PostResult.LengthRequired

    private fun words(r: PostResult): String = when (r) {
        is PostResult.Ok -> "ok"
        PostResult.Unauthorized -> "401"
        PostResult.LengthRequired -> "411: length required"
        PostResult.TooLarge -> "413: too large"
        is PostResult.Invalid -> ErrorResponse.serializer().decodeContract(r.detail)
            ?.let { e -> listOfNotNull(e.error, e.detail).joinToString(": ") }
            ?: "${r.code}: ${r.detail.take(200)}"
        is PostResult.ServerError -> "server error ${r.code}"
        is PostResult.NetworkError -> "offline: ${r.message.take(80)}"
        is PostResult.NotConfigured -> r.message
    }

    companion object {
        const val GPU_REFUSED = "GPU refused this phone"
        const val DOOR_REFUSED = "the door refused this phone"
        const val AUDIO_FAILED = "Audio upload failed: "
        /** The `error` of the intake's 409 on a dictation whose audio has not finished uploading. */
        const val AUDIO_NOT_COMPLETE = "audio not complete"
        const val MAX_RECORDS = 200
        /** Under the intake's 4194304-byte body limit with room for the envelope. */
        const val MAX_BATCH_BYTES = 3_500_000
        const val MAX_CHECKSUM_ROUNDS = 3
        /** Answers in a row that do not move the server's received count forward. */
        private const val MAX_STUCK = 8

        private val PASS_LOCK = Mutex()
    }
}
