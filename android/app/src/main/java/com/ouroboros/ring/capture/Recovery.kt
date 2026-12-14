package com.ouroboros.ring.capture

import com.ouroboros.ring.bigbrain.AppInfo
import com.ouroboros.ring.bigbrain.AudioBody
import com.ouroboros.ring.bigbrain.AudioReason
import com.ouroboros.ring.bigbrain.AudioRef
import com.ouroboros.ring.bigbrain.CaptureStore
import com.ouroboros.ring.bigbrain.Correction
import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.Filed
import com.ouroboros.ring.bigbrain.OpKind
import com.ouroboros.ring.bigbrain.OutboxOp
import com.ouroboros.ring.bigbrain.RecordingState
import com.ouroboros.ring.bigbrain.RouteInfo
import com.ouroboros.ring.bigbrain.RouteMode
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.bigbrain.Transcript
import com.ouroboros.ring.bigbrain.TranscriptSource
import com.ouroboros.ring.bigbrain.Utterance
import com.ouroboros.ring.bigbrain.UtteranceKind
import com.ouroboros.ring.route.RouteCard
import com.ouroboros.ring.route.Routed
import com.ouroboros.ring.route.RulesRouter
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

/**
 * Utterances whose recorder lives in this process: from the moment the
 * recording starts until its record is stored. Recovery never touches them.
 * After a process kill the set is empty, so every journal entry is stale.
 */
object LiveRecordings {
    private val ids = ConcurrentHashMap.newKeySet<String>()
    fun add(utteranceId: String) { ids += utteranceId }
    fun remove(utteranceId: String) { ids -= utteranceId }
    fun contains(utteranceId: String): Boolean = utteranceId in ids
}

/** rev 0 of a phone-utterance/1 for one mic press: the transcript and audio, no route yet. */
internal fun heardRecord(c: Captured, zone: ZoneId, versionCode: Int): Utterance {
    val zoned = c.startedAt.atZone(zone)
    val blank = c.transcript.isBlank()
    return Utterance(
        utteranceId = c.utteranceId,
        rev = 0,
        at = zoned.truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        localDate = zoned.toLocalDate().toString(),
        test = false,
        app = AppInfo(versionCode),
        screen = c.screen,
        kind = c.kind,
        audio = c.audio?.let { AudioRef(it.audioId, it.sha256, it.bytes, it.durationMs) },
        audioReason = if (c.audio == null) (c.audioReason ?: AudioReason.RECOGNIZER_ONLY) else null,
        transcript = Transcript(
            text = c.transcript,
            source = if (blank) TranscriptSource.NONE else TranscriptSource.DEVICE,
            recognizer = if (blank) null else RECOGNIZER,
            language = c.language,
        ),
        route = RouteInfo(RouterName.NONE, null, null, null, null, 0, RouteMode.ASK),
        calls = emptyList(),
        final = null,
        correction = Correction.NONE,
        filed = Filed.PENDING_NONE,
        shown = false,
    )
}

/** The upload op of a clip, written with (after) its record op. */
internal fun audioOpFor(store: CaptureStore, utteranceId: String, a: CapturedAudio): OutboxOp =
    store.audioOp(AudioBody(audioId = a.audioId, utteranceId = utteranceId, sha256 = a.sha256,
        bytes = a.bytes, durationMs = a.durationMs, file = a.fileName))

/**
 * Recovery of recordings a killed process left (review round 1, blocker 1).
 * Every recording has a journal entry (CaptureStore.recordings) from the
 * moment it starts. An entry whose recorder is not live in this process:
 *
 *  1. its WAV header is rebuilt from the file size (WavWriter.repair) and
 *     the entry is marked recorded;
 *  2. the record (no transcript, the audio ref) is stored with its audio op,
 *     routed as an ask for the project of a dictation, and the entry goes in
 *     the same locked step.
 *
 * The file is never deleted here unless it holds no samples at all. Runs at
 * app start (CaptureController.restore) and before each sync pass. Plain JVM.
 *
 * A stored record whose clip has no upload op (a partial write before the
 * store's single commit, review round 2, finding 3) gets its audio op back
 * while the WAV is still on the phone: the phone deletes its copy only on
 * the server's acknowledgement, so a present file is not acked. Never for a
 * clip refused for good (rejected), a live recorder, or a no-words clip
 * whose upload waits for his Send to GPU.
 */
class RecordingRecovery(
    private val store: CaptureStore,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val versionCode: Int = 0,
    private val live: (String) -> Boolean = { LiveRecordings.contains(it) },
) {
    /** Returns the records it stored. */
    fun recover(): List<Utterance> = store.transaction {
        val out = ArrayList<Utterance>()
        for (e in store.recordings()) {
            val uid = e.utteranceId
            if (live(uid)) continue
            if (store.record(uid) != null) { store.removeRecording(uid); continue }
            val file = File(store.audioDir, e.file)
            val info = WavWriter.repair(file)
            if (info == null || info.dataBytes == 0L) {
                file.delete()
                store.removeRecording(uid)
                continue
            }
            store.putRecording(e.copy(state = RecordingState.RECORDED))
            val audio = CapturedAudio(e.audioId, e.file, info.sha256, info.bytes, info.durationMs)
            val started = runCatching { Instant.parse(e.startedAt) }.getOrNull() ?: store.now()
            val c = Captured(utteranceId = uid, startedAt = started, screen = e.screen, kind = e.kind,
                transcript = "", audio = audio)
            val routed = Routed(RulesRouter.ask(RouterName.RULES, ASK_RECOVERED, 0.3), RouteMode.ASK, 0)
            val rec = RouteCard.routed(heardRecord(c, zone(), versionCode), routed)
            out += store.save(rec, listOf(audioOpFor(store, uid, audio)))
            store.removeRecording(uid)
        }
        requeueMissingAudio()
        out
    }

    /** Re-add the upload op of every stored clip that lost it; returns the utterance ids it re-queued. */
    fun requeueMissingAudio(): List<String> = store.transaction {
        val ops = store.ops()
        val rejected = store.rejected().map { it.op }.filter { it.kind == OpKind.AUDIO }.mapNotNull { it.utteranceId }.toSet()
        val out = ArrayList<String>()
        for (rec in store.records()) {
            val a = rec.audio ?: continue
            val uid = rec.utteranceId
            if (live(uid) || uid in rejected || heldClip(rec)) continue
            if (ops.any { it.utteranceId == uid && it.kind == OpKind.AUDIO }) continue
            val file = store.audioFile(a.audioId)
            if (!file.exists()) continue // acknowledged (the copy goes only then) or dropped by his tap
            // Ahead of the utterance's dictation op, so the audio uploads first (round 3, finding 6).
            store.enqueueAhead(audioOpFor(store, uid, CapturedAudio(a.audioId, file.name, a.sha256, a.bytes, a.durationMs))) {
                it.utteranceId == uid && it.kind == OpKind.DICTATION
            }
            out += uid
        }
        out
    }

    companion object {
        /** A short clip with no words: its upload waits for his Send to GPU (or Drop deletes it). */
        fun heldClip(rec: Utterance): Boolean =
            rec.kind == UtteranceKind.SHORT && rec.transcript.text.isBlank() &&
                rec.final?.destination != Destination.PROJECT_DICTATION

        const val ASK_RECOVERED = "Recovered after the app stopped. Which project is this dictation for?"
    }
}
