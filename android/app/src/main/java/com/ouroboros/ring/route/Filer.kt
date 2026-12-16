package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.CaptureStore
import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.DictationRequest
import com.ouroboros.ring.bigbrain.DoorTool
import com.ouroboros.ring.bigbrain.Filed
import com.ouroboros.ring.bigbrain.FiledState
import com.ouroboros.ring.bigbrain.FiledVia
import com.ouroboros.ring.bigbrain.McpClient
import com.ouroboros.ring.bigbrain.OpKind
import com.ouroboros.ring.bigbrain.OpState
import com.ouroboros.ring.bigbrain.OutboxOp
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.bigbrain.UtteranceKind
import com.ouroboros.ring.bigbrain.Utterance
import com.ouroboros.ring.floor.FloorModels
import com.ouroboros.ring.health.PostResult
import com.ouroboros.ring.train.DraftAttempt
import com.ouroboros.ring.train.DraftRecord
import com.ouroboros.ring.train.OutboxLine
import com.ouroboros.ring.train.PENDING_OUTCOME
import com.ouroboros.ring.train.PendingRepeatConflict
import com.ouroboros.ring.train.RepeatConflict
import com.ouroboros.ring.train.RepeatPreview
import com.ouroboros.ring.train.RepeatRequest
import com.ouroboros.ring.train.RepeatUndo
import com.ouroboros.ring.train.SessionRepeatGrammar
import com.ouroboros.ring.train.SetGrammar
import com.ouroboros.ring.train.SetRules
import com.ouroboros.ring.train.SetValues
import com.ouroboros.ring.train.confirmOutcome
import com.ouroboros.ring.train.TrainEventRow
import com.ouroboros.ring.train.TrainParseRow
import com.ouroboros.ring.train.TrainRepo
import com.ouroboros.ring.train.TrainSetRow
import com.ouroboros.ring.train.TrainToday
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate

/** What filing a final destination came to. */
sealed class FileOutcome {
    /** The record's new filed block and the outbox ops to append with that rev (none for health items). */
    data class Done(val filed: Filed, val ops: List<OutboxOp> = emptyList()) : FileOutcome()
    /** A set that is not complete: the Train confirm card holds it (draft written). */
    data class SetCard(val setId: String) : FileOutcome()
    /** It cannot be filed as it stands: one line asking. */
    data class Ask(val line: String) : FileOutcome()
    /** It can never be filed as it stands. */
    data class Failed(val error: String) : FileOutcome()
}

/** A Floor press resolved against the offered actions, or a question (floor.FloorResolve). */
sealed class FloorResolution {
    data class Press(val action: String, val target: String, val note: String?) : FloorResolution()
    data class Ask(val line: String) : FloorResolution()
}

/** A spoken Floor action (`{action, item_words, note}`) against the cached floor_list (floor.FloorResolve). */
fun interface FloorResolver {
    fun resolve(payload: JsonObject): FloorResolution
}

/**
 * Turns a final destination into filing (CONTRACT section 1):
 *
 *  - health_set: TrainRepo.appendSetWithParses, the same write a confirm tap
 *    makes, one row per set said (`2 by 25 pounds` is two sets); a set with
 *    no RIR, no load or no exercise of today's plan opens the Train confirm
 *    card instead ([openSetCard]), with the utterance id as its parse id.
 *  - health_day and health_note: TrainRepo.appendEvent (with its parse row).
 *  - task: a door op task_create.
 *  - project_note and project_dictation: a dictation op (the audio op was
 *    queued with the record when it was captured, so it goes first).
 *  - floor_action: a door op floor_act with the exact action and target
 *    once [floorResolver] matched one offered action (FloorResolve, set at
 *    app start); a question otherwise.
 *
 * Door and dictation ops carry [file]'s notBefore (the end of the undo
 * window for an auto route). Health items do not use the capture outbox:
 * the controller calls [file] at the end of the window and TrainRepo's own
 * outbox carries them. Plain JVM.
 */
class Filer(
    private val store: CaptureStore,
    private val train: TrainRepo,
    private val grammarContext: () -> SetGrammar.Context,
    private val today: () -> TrainToday? = { null },
    private val onTrainAppend: () -> Unit = {},
) {
    /** FloorResolve over the cached floor_list, set at app start. Null: a spoken Floor action asks. */
    @Volatile var floorResolver: FloorResolver? = null

    /**
     * [replaceSession]: he tapped the button that says a whole-session log
     * replaces the session its day already holds. It comes only from that
     * tap, never from the record.
     */
    fun file(rec: Utterance, notBefore: Instant?, replaceSession: Boolean = false): FileOutcome {
        val f = rec.final ?: return FileOutcome.Ask(RouteCard.askLine(rec))
        val p = f.payload
        return when (f.destination) {
            Destination.HEALTH_SET -> fileSet(rec, p)
            Destination.HEALTH_DAY -> fileDay(rec, p)
            Destination.HEALTH_NOTE -> fileNote(rec, p)
            Destination.HEALTH_SESSION_REPEAT -> fileRepeat(rec, p, replaceSession)
            Destination.TASK -> {
                val title = p.s("title") ?: return FileOutcome.Ask("What is the task?")
                val args = buildJsonObject {
                    put("title", title)
                    p.s("due")?.let { put("due", it) }
                    put("notes", p.s("notes") ?: "Said to the BIG BRAIN app, utterance ${rec.utteranceId}")
                }
                door(rec, DoorTool.TASK_CREATE, args, notBefore)
            }
            Destination.PROJECT_NOTE -> {
                val project = f.projectId ?: return FileOutcome.Ask(RulesRouter.ASK_WHICH_NOTE)
                val text = p.s("text") ?: rec.transcript.text.trim().ifBlank { null } ?: return FileOutcome.Ask(RulesRouter.ASK_NOTE_TEXT)
                val body = DictationRequest(
                    utteranceId = rec.utteranceId, projectId = project, kind = "note", saidAt = rec.at,
                    audioId = null, text = text.take(NOTE_MAX), language = rec.transcript.language,
                    wantsRequests = p.b("wants_requests") ?: false, test = rec.test,
                )
                phone(rec, body, notBefore)
            }
            Destination.PROJECT_DICTATION -> {
                val project = f.projectId ?: return FileOutcome.Ask(RulesRouter.ASK_WHICH_DICTATION)
                val audio = rec.audio ?: return FileOutcome.Failed("no recording to send")
                val body = DictationRequest(
                    utteranceId = rec.utteranceId, projectId = project, kind = UtteranceKind.DICTATION, saidAt = rec.at,
                    // The device heard only the opening words; the GPU transcript is the text (dictation_request.json).
                    audioId = audio.audioId, text = null,
                    language = rec.transcript.language, wantsRequests = p.b("wants_requests"), test = rec.test,
                )
                phone(rec, body, notBefore)
            }
            Destination.FLOOR_ACTION -> when (val r = resolveFloor(p)) {
                is FloorResolution.Ask -> FileOutcome.Ask(r.line)
                is FloorResolution.Press -> door(rec, DoorTool.FLOOR_ACT, FloorModels.actArgs(r.action, r.target, r.note), notBefore)
            }
            else -> FileOutcome.Ask(RouteCard.askLine(rec))
        }
    }

    /** A Floor action against the offered actions; asks while no resolver is set. */
    fun resolveFloor(payload: JsonObject): FloorResolution =
        floorResolver?.resolve(payload) ?: FloorResolution.Ask(RouteCard.FLOOR_LATER)

    /** The queued door and dictation ops of [utteranceId]: what Undo and Re-route cancel. */
    fun cancellable(utteranceId: String): List<OutboxOp> =
        store.ops().filter { it.utteranceId == utteranceId && (it.kind == OpKind.DOOR || it.kind == OpKind.DICTATION) }

    /**
     * Cancel the filing ops of [utteranceId]. False when one was already
     * claimed by a pass (it may have left the phone); queued ones are removed either way.
     */
    fun cancel(utteranceId: String): Boolean {
        var allGone = true
        for (op in cancellable(utteranceId)) {
            if (op.state != OpState.QUEUED || !store.cancel(op.opId)) allGone = false
        }
        return allGone
    }

    /**
     * The training half of filed.state: a row TrainRepo took is landed once
     * it left TrainRepo's outbox (a 200), failed when the server refused it.
     * Null when nothing changed.
     */
    fun reconcile(rec: Utterance, at: String): Filed? {
        val f = rec.filed
        if (f.via != FiledVia.TRAINING || f.state != FiledState.PENDING) return null
        val ref = f.ref ?: return null
        // The outbox first: a line leaves it only after its refusal, conflict or undo is on disk, so a pass
        // running meanwhile never makes a refused row look landed.
        if (train.pending().any { it.id == ref && it.type != OutboxLine.REPEAT_UNDO }) return null
        if (train.repeatConflict(ref) != null || train.settledUndo(ref) != null) return null
        val refused = train.rejected().firstOrNull { it.id == ref && it.type != OutboxLine.REPEAT_UNDO }
        if (refused != null) return f.copy(state = FiledState.FAILED, error = refused.problem ?: "refused by the server", at = at)
        return f.copy(state = FiledState.LANDED, error = null, at = at)
    }

    /** Server preview of a spoken whole-session repeat. */
    suspend fun previewRepeat(localDate: String, sessionLetter: String): Pair<RepeatPreview?, PostResult> =
        train.previewRepeat(localDate, sessionLetter)

    /** Session letter due on [date]: cached first, else a fresh GET /training/today. */
    suspend fun resolveDueLetter(date: LocalDate): String? =
        train.dueLetterFor(date) ?: run {
            train.refreshToday(date)
            train.dueLetterFor(date)
        }

    /** The repeats held for his decision (their day holds another session), by utterance id. */
    fun heldConflicts(): Map<String, PendingRepeatConflict> =
        train.repeatConflicts().mapNotNull { c -> c.request.utteranceId?.let { it to c } }.toMap()

    /** Keep the conflict the preview found for [rec]'s repeat, so the card asks the same thing after a restart. */
    fun holdConflict(rec: Utterance, conflict: RepeatConflict) {
        val p = rec.final?.payload ?: return
        train.holdRepeatConflict(PendingRepeatConflict(
            request = RepeatRequest(
                repeatId = repeatId(rec),
                localDate = p.s("local_date") ?: return,
                sessionLetter = p.s("session_letter") ?: return,
                entry = "voice",
                utteranceId = rec.utteranceId,
            ),
            detail = conflict.message,
            conflict = conflict,
            at = store.nowText(),
        ))
    }

    /**
     * The repeat [rec] already queued though the record does not name it (the
     * process died between the two writes): the filed block to record, or null.
     */
    fun queuedRepeat(rec: Utterance): Filed? {
        if (rec.final?.destination != Destination.HEALTH_SESSION_REPEAT) return null
        if (rec.filed.state != FiledState.PENDING || rec.filed.via != FiledVia.NONE) return null
        val id = listOf(repeatId(rec, overwrite = true), repeatId(rec)).firstOrNull { train.knowsRepeat(it) } ?: return null
        return Filed(FiledState.PENDING, FiledVia.TRAINING, id, null, null, store.nowText())
    }

    /** Undo of the queued or sent repeat [repeatId]: what it came to, or that the server undo is on its way. */
    fun undoRepeat(repeatId: String): RepeatUndo =
        train.requestRepeatUndo(repeatId, "voice undo").also { if (it == RepeatUndo.UNDOING) onTrainAppend() }

    fun undoingRepeats(): Set<String> = train.undoingIds()

    /** Why each queued whole-session log (or its undo) does not go through, by repeat id. */
    fun blockedRepeats(): Map<String, String> = train.blockedRepeats()

    /** A repeat whose record says refused, and that was sent again from the Train tab since. */
    fun sentAgain(rec: Utterance): Boolean =
        rec.filed.state == FiledState.FAILED && rec.filed.via == FiledVia.TRAINING && rec.filed.ref?.let { train.sentAgain(it) } == true

    fun settledUndos(): Map<String, RepeatUndo> = train.settledUndos()

    /** Why the server refused each undo it refused, by repeat id. */
    fun refusedUndos(): Map<String, String> =
        train.rejected().filter { it.type == OutboxLine.REPEAT_UNDO }.associate { it.id to (it.problem ?: "refused by the server") }

    /** Send what is queued now; the sync worker does the same when the phone is offline or the app is gone. */
    suspend fun syncTraining() { train.sync() }

    /** An offline-queued voice repeat that came back HTTP 409 session_conflict on sync. */
    fun repeatConflict(rec: Utterance): PendingRepeatConflict? {
        val f = rec.filed
        if (rec.final?.destination != Destination.HEALTH_SESSION_REPEAT) return null
        if (f.via != FiledVia.TRAINING || f.state != FiledState.PENDING) return null
        val ref = f.ref ?: return null
        return train.repeatConflict(ref)
    }

    fun clearRepeatConflictsForUtterance(utteranceId: String) {
        train.repeatConflicts()
            .filter { it.request.utteranceId == utteranceId }
            .forEach { train.removeRepeatConflict(it.request.repeatId) }
    }

    // ------------------------------------------------------------ health

    private fun fileSet(rec: Utterance, p: JsonObject): FileOutcome {
        val ctx = grammarContext()
        val v = SetRoute.values(p, ctx)
        if (v == null || !SetRoute.complete(v, ctx)) return openSetCard(rec, v ?: SetValues())
        val ex = ctx.exercises.first { it.id == v.exerciseId }
        val plan = today()
        val sets = (p.d("sets")?.toInt() ?: 1).coerceIn(1, SetRoute.MAX_SETS)
        val first = v.setIndex ?: 1
        val at = store.nowText()
        val lines = ArrayList<OutboxLine>()
        var firstId: String? = null
        for (i in 0 until sets) {
            // Ids from the utterance and the set ordinal: a replay writes the same ids and the server keeps one row.
            val setId = rowId(rec, "set", i)
            if (firstId == null) firstId = setId
            val values = v.copy(setIndex = first + i)
            // The first row's parse id is the utterance id: the training store names the utterance (D3).
            val parseId = if (i == 0) firstParseId(rec) else rowId(rec, "parse", i)
            lines += OutboxLine.of(TrainSetRow(
                setId = setId,
                localDate = rec.localDate,
                sessionLetter = plan?.kind?.takeIf { it == "A" || it == "B" },
                programVersion = plan?.programVersion,
                exerciseId = ex.id,
                setIndex = values.setIndex!!,
                loadValue = values.loadValue,
                unit = values.unit!!,
                reps = if (ex.isDistance) null else values.reps,
                distanceM = if (ex.isDistance) values.distanceM else null,
                rir = values.rir,
                entry = "voice",
                loggedAt = at,
                original = values,
                parseId = parseId,
            ))
            lines += OutboxLine.of(parseRow(rec, parseId, "accepted", setId))
        }
        if (train.appendOnce(lines)) onTrainAppend()
        return FileOutcome.Done(Filed(FiledState.PENDING, FiledVia.TRAINING, firstId, null, null, at))
    }

    private fun fileDay(rec: Utterance, p: JsonObject): FileOutcome {
        val item = p.s("item") ?: return FileOutcome.Ask("Which item: warm-up, stretch, walk or steps?")
        val kind = p.s("kind")?.takeIf { it == "done" || it == "missed" } ?: "done"
        return event(rec, kind, item, p.s("text") ?: rec.transcript.text, p.s("exercise_id"))
    }

    private fun fileNote(rec: Utterance, p: JsonObject): FileOutcome {
        // A health note is legal only on a card he saw (CONTRACT section 1).
        if (!rec.shown) return FileOutcome.Ask("Tap to file this note.")
        val text = p.s("text") ?: rec.transcript.text.trim().ifBlank { null } ?: return FileOutcome.Ask("What is the note?")
        return event(rec, "note", null, text, null)
    }

    private fun fileRepeat(rec: Utterance, p: JsonObject, replace: Boolean): FileOutcome {
        val letter = p.s("session_letter")?.uppercase()?.takeIf { it == "A" || it == "B" }
            ?: return FileOutcome.Ask(SessionRepeatGrammar.ASK_WHICH_SESSION)
        // A day he did not say is asked for, never assumed to be today.
        val dateStr = p.s("local_date") ?: return FileOutcome.Ask(SessionRepeatGrammar.ASK_WHICH_DAY)
        val targetDate = runCatching { LocalDate.parse(dateStr) }.getOrNull()
            ?: return FileOutcome.Failed("invalid repeat date")
        val maxDate = runCatching { LocalDate.parse(rec.localDate) }.getOrNull()
        if (maxDate != null && targetDate.isAfter(maxDate)) {
            return FileOutcome.Failed("cannot log a future session")
        }
        val at = store.nowText()
        val id = repeatId(rec, replace)
        val row = RepeatRequest(
            repeatId = id,
            localDate = targetDate.toString(),
            sessionLetter = letter,
            entry = "voice",
            confirmOverwrite = replace,
            utteranceId = rec.utteranceId,
        )
        // A conflict held under this very id was an answer, not a queued line: his tap sends it again.
        if (train.repeatConflict(id) != null) { train.appendRepeat(row); onTrainAppend() }
        else if (train.appendOnce(listOf(OutboxLine.of(row)))) onTrainAppend()
        clearRepeatConflictsForUtterance(rec.utteranceId)
        return FileOutcome.Done(Filed(FiledState.PENDING, FiledVia.TRAINING, id, null, null, at))
    }

    private fun event(rec: Utterance, kind: String, item: String?, text: String?, exerciseId: String?): FileOutcome {
        val at = store.nowText()
        val eventId = rowId(rec, "event", 0)
        val row = TrainEventRow(eventId = eventId, localDate = rec.localDate, kind = kind, item = item,
            exerciseId = exerciseId, text = text, source = "voice", at = at)
        // A replay after the process died between this write and the record of it writes nothing new.
        if (train.appendOnce(listOf(OutboxLine.of(row), OutboxLine.of(parseRow(rec, firstParseId(rec), "accepted", null))))) {
            onTrainAppend()
        }
        return FileOutcome.Done(Filed(FiledState.PENDING, FiledVia.TRAINING, eventId, null, null, at))
    }

    /**
     * Open the set's OWN Train confirm card with [values] (round 3, finding
     * 3): a draft keyed by the utterance id (TrainRepo route drafts), with
     * one attempt whose parse id is the utterance id and a set id derived
     * from the record, so a draft rebuilt after a restart logs the same set.
     * Two routed sets never share a card. A card already there is kept as he
     * left it. Nothing is filed; the card's Accept ([acceptSetCard]) files it.
     */
    fun openSetCard(rec: Utterance, values: SetValues): FileOutcome.SetCard {
        val attempt = DraftAttempt(parse = parseRow(rec, rec.utteranceId, PENDING_OUTCOME, null), values = values)
        val written = train.updateRouteDraft(rec.utteranceId) { cur ->
            cur ?: DraftRecord(setId = rowId(rec, "set", 0), localDate = rec.localDate, values = values, attempts = listOf(attempt))
        }
        return FileOutcome.SetCard(written!!.setId)
    }

    /** The own card of the set [utteranceId] routed, or null. */
    fun setCard(utteranceId: String): DraftRecord? = train.routeDraft(utteranceId)

    /**
     * Close the own card of the set [utteranceId] routed (Drop, Undo or
     * Re-route of its route card). No other set's card changes. True when
     * it had one.
     */
    fun closeSetCard(utteranceId: String): Boolean {
        var hit = false
        train.updateRouteDraft(utteranceId) { cur -> hit = cur != null; null }
        return hit
    }

    /**
     * Accept on the own card of [rec]'s set (round 3, finding 3): exactly
     * that set is written, with the card's set id and [values] as he left
     * them, plus the card's parse rows; the card goes in the same step.
     * Returns the set id, or null when the card is gone or the server's
     * rules would refuse the values (nothing is written then).
     */
    fun acceptSetCard(rec: Utterance, values: SetValues): String? {
        val d = train.routeDraft(rec.utteranceId) ?: return null
        val ex = grammarContext().exercises.firstOrNull { it.id == values.exerciseId } ?: return null
        if (SetRules.problems(values, ex.isDistance).isNotEmpty()) return null
        val index = values.setIndex ?: return null
        val unit = values.unit ?: return null
        val plan = today()
        val row = TrainSetRow(
            setId = d.setId,
            localDate = d.localDate,
            sessionLetter = plan?.kind?.takeIf { it == "A" || it == "B" },
            programVersion = plan?.programVersion,
            exerciseId = ex.id,
            setIndex = index,
            loadValue = values.loadValue,
            unit = unit,
            reps = if (ex.isDistance) null else values.reps,
            distanceM = if (ex.isDistance) values.distanceM else null,
            rir = values.rir,
            entry = "voice",
            loggedAt = store.nowText(),
            original = d.attempts.firstOrNull()?.values,
            parseId = d.attempts.firstOrNull()?.parse?.parseId,
        )
        val final = SetValues(row.exerciseId, row.setIndex, row.loadValue, row.unit, row.reps, row.distanceM, row.rir)
        val parses = d.attempts.map { a -> a.parse.copy(outcome = confirmOutcome(a.values, final) ?: "accepted", setId = d.setId) } +
            d.notes.map { it.parse.copy(outcome = "note", setId = d.setId) }
        train.resolveRouteDraft(rec.utteranceId, listOf(OutboxLine.of(row)) + parses.map { OutboxLine.of(it) })
        onTrainAppend()
        return d.setId
    }

    /** Cancel on the own card of [utteranceId]'s set: its parse rows go as discarded and the card goes. True when it had one. */
    fun discardSetCard(utteranceId: String): Boolean {
        val d = train.routeDraft(utteranceId) ?: return false
        val rows = d.attempts.map { it.parse.copy(outcome = "discarded") } + d.notes.map { it.parse.copy(outcome = "note") }
        train.resolveRouteDraft(utteranceId, rows.map { OutboxLine.of(it) })
        if (rows.isNotEmpty()) onTrainAppend()
        return true
    }

    /**
     * Set indexes of [exerciseId] on [localDate] already in TrainRepo (its
     * outbox and the sets acknowledged but not yet in the plan): a set being
     * routed or tapped never takes one of them.
     */
    fun loggedIndexes(exerciseId: String, localDate: String): Set<Int> =
        train.localSets(localDate).filter { it.exerciseId == exerciseId }.mapTo(HashSet()) { it.setIndex }

    /**
     * The utterance id names the training rows of its first filing; a filing
     * after a correction takes another id (derived from the correction), since
     * the server keeps the first row under an id and drops a repeat.
     */
    private fun firstParseId(rec: Utterance): String =
        if (rec.correction.kind == com.ouroboros.ring.bigbrain.CorrectionKind.NONE) rec.utteranceId else rowId(rec, "parse", 0)

    companion object {
        /** The GPU refuses a note text over 20000 characters. */
        const val NOTE_MAX = 20_000

        /**
         * The client id of a training row this utterance files: a name UUID of
         * the utterance id, its correction (a filing after a correction is a new
         * row), the destination, the row kind and its ordinal. The same record state always gives
         * the same id, so a filing replayed after an interruption is deduplicated
         * by the server's set_id / event_id / parse_id key (ON CONFLICT DO NOTHING).
         */
        fun rowId(rec: Utterance, kind: String, ordinal: Int): String {
            val c = rec.correction
            val seed = listOf(rec.utteranceId, c.kind, c.at ?: "", c.from?.destination ?: "", rec.final?.destination ?: "",
                kind, ordinal.toString())
                .joinToString("|")
            return java.util.UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString()
        }

        /**
         * Deterministic lowercase UUID4 for a voice whole-session repeat so
         * retries are idempotent and strict UUID4 validators accept repeat_id.
         */
        fun repeatId(rec: Utterance, overwrite: Boolean = false): String {
            val c = rec.correction
            val seed = listOf(
                rec.utteranceId,
                c.kind,
                c.at ?: "",
                c.from?.destination ?: "",
                rec.final?.destination ?: "",
                if (overwrite) "repeat_overwrite" else "repeat",
            ).joinToString("|")
            val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
            digest[6] = ((digest[6].toInt() and 0x0f) or 0x40).toByte()
            digest[8] = ((digest[8].toInt() and 0x3f) or 0x80).toByte()
            val hex = (0 until 16).joinToString("") { i -> "%02x".format(digest[i]) }
            return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
        }
    }

    private fun parseRow(rec: Utterance, parseId: String, outcome: String, setId: String?) = TrainParseRow(
        parseId = parseId,
        at = rec.at,
        transcript = rec.transcript.text,
        parser = if (rec.route.router == RouterName.GEMMA) "gemma" else "regex",
        model = rec.route.model,
        promptSha = rec.route.promptSha,
        output = rec.final?.payload,
        outcome = outcome,
        setId = setId,
    )

    // ------------------------------------------------------------ outbox ops

    private fun door(rec: Utterance, tool: String, args: JsonObject, notBefore: Instant?): FileOutcome {
        val op = store.doorOp(rec.utteranceId, tool, args, notBefore)
        return FileOutcome.Done(
            Filed(FiledState.PENDING, FiledVia.DOOR, null, McpClient.sessionFor(rec.utteranceId), null, null),
            listOf(op),
        )
    }

    private fun phone(rec: Utterance, body: DictationRequest, notBefore: Instant?): FileOutcome {
        val op = store.dictationOp(body, notBefore)
        return FileOutcome.Done(Filed(FiledState.PENDING, FiledVia.PHONE, rec.utteranceId, null, null, null), listOf(op))
    }

}
