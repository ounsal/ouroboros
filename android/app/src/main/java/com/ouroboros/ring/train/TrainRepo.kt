package com.ouroboros.ring.train

import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Where the shown plan came from. NEXT_FROM_CACHE: the cached next_session on
 * the date it was computed for. STALE_CACHE: offline on any other date, the
 * last synced session shown with the "may differ" label.
 */
enum class TodaySource { FRESH, CACHE, NEXT_FROM_CACHE, STALE_CACHE, NONE }

data class TodayView(
    val today: TrainToday?,
    val source: TodaySource,
    /** "from last sync" when the plan is not fresh from the server. */
    val label: String? = null,
)

/** Outcome of one outbox pass. */
data class SyncResult(
    val sent: Int,
    val rejected: Int,
    val remaining: Int,
    /** True when a network or server error left rows behind for a retry. */
    val retry: Boolean,
    /** A non-retryable problem (401, 4xx, not configured), else null. */
    val error: String?,
    /** A session log stays queued because the server's date is behind the phone's; everything else went on. */
    val later: Boolean = false,
)

/**
 * The Train tab's data layer (plan T10, decision 16; v4 repeat + profile).
 * Files only, in [dir]:
 *
 *  - train_today.json: the last training_today/1 the server returned.
 *  - train_outbox.jsonl: confirmed sets, parses, events and whole-session
 *    repeats with their undos, one JSON line each, keyed by client UUID. A line
 *    leaves only after a 200 (or moves to train_repeat_conflicts.json on a 409
 *    conflict); a repeat he undid before it was ever sent is removed.
 *  - train_rejected.jsonl: rows the server rejected as malformed, kept so
 *    nothing he said is lost; the tab shows their count, and each refused
 *    whole-session repeat by name with Send again and Drop.
 *  - train_logged.jsonl: set lines the server acknowledged, moved here from
 *    the outbox. They leave only when a successful refresh shows them in
 *    logged[], so the set counter and the next set index never lose a set.
 *  - train_draft.json: transcripts held from the moment recognition returns
 *    and the open confirm card (TrainDraft.kt, VoiceIntake.kt).
 *  - train_route_drafts.json: one confirm card per set routed from the
 *    app's mic that waits for his tap, keyed by its utterance id.
 *  - train_repeat_conflicts.json: whole-session repeats whose day already
 *    holds another session (the preview said so, or the server answered 409
 *    session_conflict), shown on visible cards until he replaces or dismisses
 *    them. The stored request never carries the permission to replace: only his
 *    tap on the button labelled so puts confirm_overwrite in the outbox.
 *  - train_repeat_draft.json: open "Log a whole session" sheet state so its
 *    fixed repeat_id and choices survive rotation and leaving the app.
 *  - train_repeat_last.json: the last committed whole-session repeats, each
 *    with one-tap post-send Undo on the Train tab.
 *  - train_repeat_undone.json: the repeats he undid and how it ended, so every
 *    card (and the next app start) says the same, no undone line is sent, and
 *    the Train tab says once that the undo worked.
 *
 * Plain JVM (java.io and the [TrainApi] interface), so it tests without a
 * device. One process-wide lock guards the files; sync passes run one at a
 * time.
 */
class TrainRepo(
    val dir: File,
    val api: TrainApi,
    private val clock: () -> Instant = { Instant.now() },
    /** The phone's own date: a session on or before it is never "in the future", whatever the server's date is. */
    private val phoneDay: () -> LocalDate = { LocalDate.now() },
) {
    private val todayFile get() = File(dir, TODAY_FILE)
    private val outboxFile get() = File(dir, OUTBOX_FILE)
    private val rejectedFile get() = File(dir, REJECTED_FILE)
    private val loggedFile get() = File(dir, LOGGED_FILE)
    private val draftFile get() = File(dir, DRAFT_FILE)
    private val routeDraftsFile get() = File(dir, ROUTE_DRAFTS_FILE)
    private val repeatConflictsFile get() = File(dir, REPEAT_CONFLICTS_FILE)
    private val repeatDraftFile get() = File(dir, REPEAT_DRAFT_FILE)
    private val repeatLastFile get() = File(dir, REPEAT_LAST_FILE)
    private val repeatUndoneFile get() = File(dir, REPEAT_UNDONE_FILE)

    // ---------------- today ----------------

    fun cached(): TrainToday? = synchronized(FILE_LOCK) {
        val f = todayFile
        if (!f.exists()) null else TrainToday.serializer().decodeOrNull(f.readText())
    }

    /** GET /training/today; a 200 replaces the cache. Returns the fresh plan or the failure. */
    suspend fun refreshToday(date: LocalDate, start: Boolean = false): Pair<TrainToday?, PostResult> {
        val res = api.today(date.toString(), start)
        if (res is PostResult.Ok) {
            val parsed = TrainToday.serializer().decodeOrNull(res.body)
            if (parsed != null) {
                synchronized(FILE_LOCK) {
                    writeAtomic(todayFile, TrainJson.encodeToString(TrainToday.serializer(), parsed))
                    dropShown(parsed)
                }
                return parsed to res
            }
            return null to PostResult.Invalid(200, "unreadable training_today")
        }
        return null to res
    }

    /** Fresh from the server when it answers, else the cached view. */
    suspend fun today(date: LocalDate, start: Boolean = false): TodayView {
        val (fresh, _) = refreshToday(date, start)
        return if (fresh != null) TodayView(fresh, TodaySource.FRESH) else cachedView(date)
    }

    /**
     * The plan for [date] from the cache alone (review round 2, finding 1).
     *  - Same day as the cache: the cached plan.
     *  - The date the cached next_session was computed for (its `date`): that
     *    preview is the plan, labeled "from last sync". The server reconciles
     *    the sets on arrival because each carries local_date and its letter.
     *  - Any other date: the cached session is shown, labeled "offline - last
     *    synced plan, may differ"; a preview is never reused silently for a
     *    later weekday. A non-session weekday shows rest with the same label.
     */
    fun cachedView(date: LocalDate): TodayView {
        val c = cached() ?: return TodayView(null, TodaySource.NONE)
        val d = date.toString()
        if (c.date == d) return TodayView(c, TodaySource.CACHE)
        val next = c.nextSession
        val daily = c.daily.map { it.copy(value = null, status = "pending") }
        val onItsDate = next != null && next.date == d
        val session = when {
            next != null && next.exercises.isNotEmpty() && (onItsDate || isTrainingWeekday(date, c)) -> TrainToday(
                date = d,
                programVersion = next.programVersion ?: c.programVersion,
                kind = next.kind ?: "A",
                weekIndex = next.weekIndex,
                deload = next.deload,
                caution = c.caution,
                warmup = c.warmup,
                exercises = next.exercises.map { it.copy(logged = emptyList()) },
                daily = daily,
                nextSession = null,
                weekdays = c.weekdays,
                stretch = c.stretch,
            )
            else -> null
        }
        if (session != null && onItsDate) return TodayView(session, TodaySource.NEXT_FROM_CACHE, FROM_LAST_SYNC)
        if (session != null) return TodayView(session, TodaySource.STALE_CACHE, OFFLINE_MAY_DIFFER)
        val rest = TrainToday(
            date = d, programVersion = c.programVersion, kind = "rest", caution = c.caution,
            warmup = emptyList(), exercises = emptyList(), daily = daily, nextSession = c.nextSession,
            weekdays = c.weekdays, stretch = c.stretch,
        )
        return TodayView(rest, TodaySource.STALE_CACHE, OFFLINE_MAY_DIFFER)
    }

    /**
     * Session letter ("A" or "B") due on [date] according to the cached plan,
     * or null when no session letter is known on disk.
     */
    fun dueLetterFor(date: LocalDate): String? {
        val v = cachedView(date).today
        if (v != null && (v.kind == "A" || v.kind == "B")) return v.kind
        val c = cached() ?: return null
        if (c.date == date.toString() && (c.kind == "A" || c.kind == "B")) return c.kind
        return c.nextSession?.kind?.takeIf { it == "A" || it == "B" }
    }

    private fun isTrainingWeekday(date: LocalDate, c: TrainToday): Boolean {
        val days = c.weekdays.mapNotNull { w -> runCatching { DayOfWeek.valueOf(w.trim().uppercase()) }.getOrNull() }
            .ifEmpty { DEFAULT_WEEKDAYS }
        return date.dayOfWeek in days
    }

    // ---------------- logged sets (the counter's local half) ----------------

    /** Every set this phone logged for [localDate]: acknowledged (logged file) then still in the outbox. */
    fun localSets(localDate: String): List<TrainSetRow> = synchronized(FILE_LOCK) {
        (readLines(loggedFile) + readLines(outboxFile)).mapNotNull { it.second?.set }.filter { it.localDate == localDate }
    }

    /** Server logged[] of [ex] plus the local sets of that exercise for [localDate], deduplicated by set_id. */
    fun loggedFor(ex: TrainExercise, localDate: String): List<LoggedSet> =
        mergeLogged(ex.logged, localSets(localDate).filter { it.exerciseId == ex.id })

    /** Drop logged-file rows whose set_id the fresh plan shows (caller holds FILE_LOCK). */
    private fun dropShown(t: TrainToday) {
        val shown = t.exercises.flatMap { it.logged }.mapNotNull { it.setId }.toSet()
        if (shown.isEmpty() || !loggedFile.exists()) return
        val lines = readLines(loggedFile)
        val keep = lines.filter { (_, l) -> l?.set?.setId !in shown || l?.set?.localDate != t.date }
        if (keep.size != lines.size) writeAtomic(loggedFile, keep.joinToString("") { it.first + "\n" })
    }

    // ---------------- draft ----------------

    fun saveDraft(record: DraftRecord) =
        writeAtomic(draftFile, TrainJson.encodeToString(DraftRecord.serializer(), record))

    fun openDraft(): DraftRecord? = synchronized(FILE_LOCK) {
        val f = draftFile
        if (!f.exists()) null else DraftRecord.serializer().decodeOrNull(f.readText())
    }

    /**
     * Read, change and write the draft in one step under the file lock, so a
     * tap edit never overwrites a transcript held meanwhile. [f] returning
     * null removes the file. Returns what was written.
     */
    fun updateDraft(f: (DraftRecord?) -> DraftRecord?): DraftRecord? = synchronized(FILE_LOCK) {
        val next = f(openDraft())
        if (next == null) draftFile.delete() else saveDraft(next)
        next
    }

    /**
     * Resolve the open card: its rows land in the outbox, then the card half
     * of the draft is cleared. A transcript still held (said while the card
     * was open, not parsed yet) stays; the file goes when nothing is held.
     */
    fun resolveDraft(lines: List<OutboxLine>) = synchronized(FILE_LOCK) {
        append(lines)
        updateDraft { cur ->
            val held = cur?.held.orEmpty()
            if (held.isEmpty()) null else DraftRecord(newId(), cur!!.localDate, held = held)
        }
    }

    /** Outbox rows for one held transcript, and the transcript leaves the draft (VoiceIntake). */
    fun resolveHeld(held: HeldTranscript, lines: List<OutboxLine>) = synchronized(FILE_LOCK) {
        append(lines)
        updateDraft { cur ->
            val rest = cur?.copy(held = cur.held.filter { it.parseId != held.parseId })
            if (rest == null || (!rest.hasCard && rest.held.isEmpty())) null else rest
        }
    }

    fun clearDraft() = resolveDraft(emptyList())

    // ---------------- route set cards ----------------

    /** Every route set card on disk, oldest first, by utterance id. */
    fun routeDrafts(): Map<String, DraftRecord> = synchronized(FILE_LOCK) { readRouteDrafts() }

    /** The card draft of the set [routeId] (an utterance id) routed, or null. */
    fun routeDraft(routeId: String): DraftRecord? = routeDrafts()[routeId]

    /** Read, change and write the card of [routeId] in one step under the file lock; [f] returning null removes it. */
    fun updateRouteDraft(routeId: String, f: (DraftRecord?) -> DraftRecord?): DraftRecord? = synchronized(FILE_LOCK) {
        val all = LinkedHashMap(readRouteDrafts())
        val next = f(all[routeId])
        if (next == null) all.remove(routeId) else all[routeId] = next
        if (all.isEmpty()) routeDraftsFile.delete()
        else writeAtomic(routeDraftsFile, TrainJson.encodeToString(RouteDrafts.serializer(), RouteDrafts(all)))
        next
    }

    /** Resolve the card of [routeId]: its rows land in the outbox, then the card goes. */
    fun resolveRouteDraft(routeId: String, lines: List<OutboxLine>) = synchronized(FILE_LOCK) {
        append(lines)
        updateRouteDraft(routeId) { null }
    }

    private fun readRouteDrafts(): Map<String, DraftRecord> {
        val f = routeDraftsFile
        if (!f.exists()) return emptyMap()
        return RouteDrafts.serializer().decodeOrNull(f.readText())?.drafts.orEmpty()
    }

    // ---------------- whole-session repeat & 409 conflicts ----------------

    fun appendRepeat(row: RepeatRequest) = append(listOf(OutboxLine.of(row)))

    /**
     * His tap on "Log Session" (review round 1, finding 5): the commit is in
     * the outbox and the sheet's draft is gone, in one step, before any
     * request. From here the sync sends it, whatever happens to the screen.
     */
    fun queueRepeat(row: RepeatRequest): Boolean = synchronized(FILE_LOCK) {
        val written = appendOnce(listOf(OutboxLine.of(row)))
        saveRepeatSheetDraft(null)
        written
    }

    /**
     * Undo of the whole-session repeat [repeatId], truthful in every state
     * (review round 1, finding 1), decided under the file lock:
     *  - still queued and never sent: its line is removed, nothing leaves;
     *  - held on a conflict card, or refused: nothing was logged;
     *  - in flight, answered, or its answer was lost: a server undo is queued
     *    beside it. [sync] sends that undo once the commit has answered.
     */
    fun requestRepeatUndo(repeatId: String, reason: String? = "user undo"): RepeatUndo = synchronized(FILE_LOCK) {
        settledUndo(repeatId)?.let { return it }
        val line = outboxLine(OutboxLine.REPEAT, repeatId)
        when {
            line != null && !line.tried -> settleUndo(repeatId, RepeatUndo.NOT_SENT)
            line == null && repeatConflict(repeatId) != null -> settleUndo(repeatId, RepeatUndo.NOT_LOGGED)
            line == null && readLines(rejectedFile).any { it.second?.type == OutboxLine.REPEAT && it.second?.id == repeatId } ->
                settleUndo(repeatId, RepeatUndo.NOT_LOGGED)
            else -> {
                if (outboxLine(OutboxLine.REPEAT_UNDO, repeatId) == null) {
                    append(listOf(OutboxLine.of(RepeatUndoRequest(repeatId = repeatId, reason = reason))))
                }
                RepeatUndo.UNDOING
            }
        }
    }

    /**
     * The undo of [repeatId] ended as [how]. The ledger is written first: a
     * process killed before the outbox is rewritten leaves a line the sync
     * refuses to send (see [claimRepeat]).
     */
    private fun settleUndo(repeatId: String, how: RepeatUndo): RepeatUndo = synchronized(FILE_LOCK) {
        val settled = readSettledUndos()
        val (day, letter) = dayAndLetter(repeatId)
        val undo = SettledUndo(repeatId, how, day, letter, shown = settled.any { it.repeatId == repeatId && it.shown })
        writeSettledUndos(settled.filterNot { it.repeatId == repeatId } + undo)
        dropLines { it.id == repeatId && (it.type == OutboxLine.REPEAT || it.type == OutboxLine.REPEAT_UNDO) }
        removeRepeatConflict(repeatId)
        dismissCommittedRepeat(repeatId)
        how
    }

    /** What [repeatId] logs, from wherever the phone holds it: the outbox, its banner, a conflict card, the refused rows. */
    private fun dayAndLetter(repeatId: String): Pair<String?, String?> {
        val banner = committedRepeats().firstOrNull { it.repeatId == repeatId }
        if (banner != null) return banner.localDate to banner.sessionLetter
        val req = outboxLine(OutboxLine.REPEAT, repeatId)?.repeat
            ?: repeatConflict(repeatId)?.request
            ?: rejected().firstOrNull { it.type == OutboxLine.REPEAT && it.id == repeatId }?.repeat
        return req?.localDate to req?.sessionLetter
    }

    private fun writeSettledUndos(undos: List<SettledUndo>) =
        writeAtomic(repeatUndoneFile, TrainJson.encodeToString(SettledUndosFile.serializer(), SettledUndosFile(undos.takeLast(UNDONE_KEPT))))

    /** The banner said that [repeatId] is undone: it goes, and does not come back. */
    fun undoneShown(repeatId: String) = synchronized(FILE_LOCK) {
        val undos = readSettledUndos()
        if (undos.any { it.repeatId == repeatId && !it.shown }) {
            writeSettledUndos(undos.map { if (it.repeatId == repeatId) it.copy(shown = true) else it })
        }
    }

    private fun readSettledUndos(): List<SettledUndo> {
        val f = repeatUndoneFile
        if (!f.exists()) return emptyList()
        return SettledUndosFile.serializer().decodeOrNull(f.readText())?.undos.orEmpty()
    }

    /** How each undone repeat ended, by repeat id. */
    fun settledUndos(): Map<String, RepeatUndo> = synchronized(FILE_LOCK) { readSettledUndos().associate { it.repeatId to it.how } }

    fun settledUndo(repeatId: String): RepeatUndo? = settledUndos()[repeatId]

    /** Repeats whose server undo is queued and not confirmed. */
    fun undoingIds(): Set<String> =
        pending().filter { it.type == OutboxLine.REPEAT_UNDO }.mapTo(HashSet()) { it.id }

    /** True when this repeat was queued, sent, refused or undone (not merely held on a conflict card). */
    fun knowsRepeat(repeatId: String): Boolean = synchronized(FILE_LOCK) {
        (readLines(outboxFile) + readLines(rejectedFile)).any { it.second?.type == OutboxLine.REPEAT && it.second?.id == repeatId } ||
            committedRepeats().any { it.repeatId == repeatId } || settledUndo(repeatId) != null
    }

    /**
     * The whole-session logs the Train tab shows, oldest first: logged with
     * Undo, on their way (with the reason when a try did not settle them),
     * being undone, or undone and not said yet ([undoneShown]).
     */
    fun repeatStatuses(): List<RepeatStatus> = synchronized(FILE_LOCK) {
        val queue = pending()
        val undos = queue.filter { it.type == OutboxLine.REPEAT_UNDO }.associateBy { it.id }
        val waiting = queue.filter { it.type == OutboxLine.REPEAT }.mapNotNull { l ->
            val r = l.repeat ?: return@mapNotNull null
            RepeatStatus(l.id, r.localDate, r.sessionLetter,
                if (l.id in undos) RepeatStatus.State.UNDOING else RepeatStatus.State.WAITING,
                waiting = l.waiting, blocked = l.blocked)
        }
        val logged = committedRepeats().filter { b -> waiting.none { it.repeatId == b.repeatId } }.map {
            val undo = undos[it.repeatId]
            RepeatStatus(it.repeatId, it.localDate, it.sessionLetter,
                if (undo != null) RepeatStatus.State.UNDOING else RepeatStatus.State.LOGGED, it.stored,
                waiting = undo?.waiting, blocked = undo?.blocked == true)
        }
        val undone = readSettledUndos().filter { !it.shown }.mapNotNull {
            RepeatStatus(it.repeatId, it.localDate ?: return@mapNotNull null, it.sessionLetter ?: return@mapNotNull null,
                RepeatStatus.State.UNDONE, how = it.how)
        }
        logged + waiting + undone
    }

    /** Why each queued whole-session log (or its undo) does not go through, by repeat id. */
    fun blockedRepeats(): Map<String, String> =
        pending().filter { it.blocked && (it.type == OutboxLine.REPEAT || it.type == OutboxLine.REPEAT_UNDO) }
            .mapNotNull { l -> l.waiting?.let { l.id to it } }.toMap()

    /** Every whole-session log (or undo) the server refused and he has neither sent again nor dropped: what it was and why. */
    fun refusedRepeats(): List<RefusedRepeat> = synchronized(FILE_LOCK) {
        val queued = pending().mapTo(HashSet()) { key(it) }
        val undone = readSettledUndos().mapTo(HashSet()) { it.repeatId }
        // One refused twice shows once, with the newest reason.
        rejected().filter { !it.seen && key(it) !in queued && it.id !in undone }.associateBy { key(it) }.values.mapNotNull { l ->
            val why = plainProblem(l.problem)
            val r = l.repeat
            when {
                l.type == OutboxLine.REPEAT && r != null ->
                    RefusedRepeat(l.type, l.id, "Session ${r.sessionLetter} for ${r.localDate} was not logged: $why", r.utteranceId)
                l.type == OutboxLine.REPEAT ->
                    RefusedRepeat(l.type, l.id, "A whole-session log could not be read on this phone, so it was not sent.", canSend = false)
                l.type == OutboxLine.REPEAT_UNDO ->
                    RefusedRepeat(l.type, l.id, "An undo was refused, so that session is still logged: $why")
                else -> null
            }
        }
    }

    /**
     * He tapped Send again on a refused log or undo: the line is back in the
     * outbox, then it leaves the refused rows. It keeps its id, so the server
     * still logs it once; only an id the server holds for another session is
     * replaced. Returns the id it is queued under, or null when it is gone.
     */
    fun sendRefusedAgain(refused: RefusedRepeat): String? = synchronized(FILE_LOCK) {
        val line = rejected().firstOrNull { it.type == refused.lineType && it.id == refused.repeatId && !it.seen } ?: return null
        val id = if (line.code == ServerAnswer.REPEAT_ID_CONFLICT) newId() else line.id
        if (outboxLine(line.type, id) == null) {
            append(listOf(line.copy(id = id, repeat = line.repeat?.copy(repeatId = id), tried = false, problem = null, code = null)))
        }
        dropRefused(line.type, line.id)
        id
    }

    /** The refused repeat [repeatId] was sent again: it is queued or logged, and no longer refused. */
    fun sentAgain(repeatId: String): Boolean = synchronized(FILE_LOCK) {
        outboxLine(OutboxLine.REPEAT, repeatId) != null ||
            (committedRepeats().any { it.repeatId == repeatId } &&
                rejected().none { it.type == OutboxLine.REPEAT && it.id == repeatId })
    }

    private fun dropRefused(type: String, id: String) {
        val lines = readLines(rejectedFile)
        val keep = lines.filter { (_, l) -> l == null || l.type != type || l.id != id }
        if (keep.size != lines.size) writeAtomic(rejectedFile, keep.joinToString("") { it.first + "\n" })
    }

    /** Refused rows other than whole-session logs, which show by name (the tab's count line). */
    fun refusedRowCount(): Int = rejected().count { it.type != OutboxLine.REPEAT && it.type != OutboxLine.REPEAT_UNDO }

    /** He dropped it: it leaves the screen and is never sent, the line stays in the rejected file. */
    fun closeRefusedRepeat(refused: RefusedRepeat) = synchronized(FILE_LOCK) {
        val lines = readLines(rejectedFile)
        writeAtomic(rejectedFile, lines.joinToString("") { (raw, l) ->
            (if (l != null && l.type == refused.lineType && l.id == refused.repeatId) encode(l.copy(seen = true)) else raw) + "\n"
        })
    }

    fun repeatConflicts(): List<PendingRepeatConflict> = synchronized(FILE_LOCK) { readRepeatConflicts() }

    fun repeatConflict(repeatId: String): PendingRepeatConflict? =
        repeatConflicts().firstOrNull { it.request.repeatId == repeatId }

    fun removeRepeatConflict(repeatId: String): Boolean = synchronized(FILE_LOCK) {
        val cur = readRepeatConflicts()
        val next = cur.filterNot { it.request.repeatId == repeatId }
        if (next.size == cur.size) return false
        writeRepeatConflicts(next)
        true
    }

    /** He tapped the button labelled Replace: queue it with confirmOverwrite=true (the line first, then the card goes). */
    fun overwriteRepeatConflict(repeatId: String): Boolean = synchronized(FILE_LOCK) {
        val cur = readRepeatConflicts()
        val hit = cur.firstOrNull { it.request.repeatId == repeatId } ?: return false
        append(listOf(OutboxLine.of(hit.request.copy(confirmOverwrite = true))))
        writeRepeatConflicts(cur.filterNot { it.request.repeatId == repeatId })
        true
    }

    /** Keep [conflict] for his decision. The stored request never carries the permission to replace. */
    fun holdRepeatConflict(conflict: PendingRepeatConflict) = synchronized(FILE_LOCK) {
        val cur = readRepeatConflicts().filterNot { it.request.repeatId == conflict.request.repeatId }
        writeRepeatConflicts(cur + conflict.copy(request = conflict.request.copy(confirmOverwrite = false)))
    }

    private fun readRepeatConflicts(): List<PendingRepeatConflict> {
        val f = repeatConflictsFile
        if (!f.exists()) return emptyList()
        return RepeatConflictsFile.serializer().decodeOrNull(f.readText())?.conflicts.orEmpty()
    }

    private fun writeRepeatConflicts(list: List<PendingRepeatConflict>) {
        if (list.isEmpty()) repeatConflictsFile.delete()
        else writeAtomic(repeatConflictsFile, TrainJson.encodeToString(RepeatConflictsFile.serializer(), RepeatConflictsFile(list)))
    }

    /** The open sheet as he left it; null once its repeat was queued (a late draft write never reopens it). */
    fun repeatSheetDraft(): RepeatSheetDraft? = synchronized(FILE_LOCK) {
        val f = repeatDraftFile
        if (!f.exists()) return null
        RepeatSheetDraft.serializer().decodeOrNull(f.readText())
            ?.takeIf { !knowsRepeat(it.repeatId) && repeatConflict(it.repeatId) == null }
    }

    fun saveRepeatSheetDraft(draft: RepeatSheetDraft?) = synchronized(FILE_LOCK) {
        if (draft == null) repeatDraftFile.delete()
        else writeAtomic(repeatDraftFile, TrainJson.encodeToString(RepeatSheetDraft.serializer(), draft))
    }

    /** The acknowledged repeats that still offer Undo on the Train tab, oldest first. */
    fun committedRepeats(): List<CommittedRepeatBanner> = synchronized(FILE_LOCK) {
        val f = repeatLastFile
        if (!f.exists()) emptyList() else CommittedRepeatsFile.serializer().decodeOrNull(f.readText())?.repeats.orEmpty()
    }

    fun lastCommittedRepeat(): CommittedRepeatBanner? = committedRepeats().lastOrNull()

    private fun saveCommittedRepeat(banner: CommittedRepeatBanner) = synchronized(FILE_LOCK) {
        writeCommittedRepeats(committedRepeats().filterNot { it.repeatId == banner.repeatId } + banner)
    }

    /** He closed the banner of [repeatId] (or it was undone). */
    fun dismissCommittedRepeat(repeatId: String) = synchronized(FILE_LOCK) {
        val cur = committedRepeats()
        val next = cur.filterNot { it.repeatId == repeatId }
        if (next.size != cur.size) writeCommittedRepeats(next)
    }

    private fun writeCommittedRepeats(list: List<CommittedRepeatBanner>) {
        if (list.isEmpty()) repeatLastFile.delete()
        else writeAtomic(repeatLastFile, TrainJson.encodeToString(CommittedRepeatsFile.serializer(),
            CommittedRepeatsFile(list.takeLast(BANNERS_KEPT))))
    }

    /** The exercise names this phone knows, by id: the cached plan's, the profile's own and its catalog's. */
    fun exerciseNames(): Map<String, String> = synchronized(FILE_LOCK) {
        val names = HashMap<String, String>()
        val f = File(dir, IntakeController.PROFILE_CACHE_FILE)
        val profile = if (f.exists()) TrainingProfileView.serializer().decodeTrainingContract(f.readText()) else null
        profile?.catalog?.forEach { names[it.id] = it.name }
        profile?.activeExercises?.values?.flatten()?.forEach { names[it.id] = it.name }
        val plan = cached()
        (plan?.warmup.orEmpty() + plan?.nextSession?.exercises.orEmpty() + plan?.exercises.orEmpty()).forEach { names[it.id] = it.name }
        names.filter { (id, name) -> id.isNotBlank() && name.isNotBlank() }
    }

    /** POST /training/session/repeat/preview. */
    suspend fun previewRepeat(localDate: String, sessionLetter: String): Pair<RepeatPreview?, PostResult> {
        val res = api.previewRepeat(RepeatPreviewRequest(localDate = localDate, sessionLetter = sessionLetter))
        if (res is PostResult.Ok) {
            val parsed = RepeatPreview.serializer().decodeTrainingContract(res.body)
                ?: return null to PostResult.Invalid(200, "unreadable training_repeat_preview")
            return parsed to res
        }
        return null to res
    }

    // ---------------- outbox ----------------

    fun appendSet(row: TrainSetRow) = append(listOf(OutboxLine.of(row)))
    fun appendParse(row: TrainParseRow) = append(listOf(OutboxLine.of(row)))
    fun appendEvent(row: TrainEventRow) = append(listOf(OutboxLine.of(row)))

    /** A confirmed set and its parse rows land in one write. */
    fun appendSetWithParses(row: TrainSetRow, parses: List<TrainParseRow>) =
        append(listOf(OutboxLine.of(row)) + parses.map { OutboxLine.of(it) })

    fun append(lines: List<OutboxLine>) {
        if (lines.isEmpty()) return
        synchronized(FILE_LOCK) {
            dir.mkdirs()
            outboxFile.appendText(lines.joinToString("") { encode(it) + "\n" })
        }
    }

    fun pending(): List<OutboxLine> = synchronized(FILE_LOCK) { readLines(outboxFile).mapNotNull { it.second } }

    /** Ids of every line this phone holds: outbox, acknowledged sets, conflicts and refused rows (a replay check). */
    fun knownIds(): Set<String> = synchronized(FILE_LOCK) {
        val ids = (readLines(outboxFile) + readLines(loggedFile) + readLines(rejectedFile))
            .mapNotNullTo(HashSet()) { it.second?.id }
        readRepeatConflicts().forEach { ids += it.request.repeatId }
        committedRepeats().forEach { ids += it.repeatId }
        readSettledUndos().forEach { ids += it.repeatId }
        ids
    }

    /**
     * Append [lines] unless their first line's id is already held (a filing
     * replayed after the process died between this write and the record of
     * it). Returns true when written. Under the file lock, so a replay racing
     * the first write still writes once.
     */
    fun appendOnce(lines: List<OutboxLine>): Boolean = synchronized(FILE_LOCK) {
        val first = lines.firstOrNull() ?: return false
        if (first.id in knownIds()) return false
        append(lines)
        true
    }

    fun pendingSets(localDate: String): List<TrainSetRow> =
        pending().mapNotNull { it.set }.filter { it.localDate == localDate }

    fun pendingEvents(localDate: String): List<TrainEventRow> =
        pending().mapNotNull { it.event }.filter { it.localDate == localDate }

    fun pendingRepeats(): List<RepeatRequest> =
        pending().mapNotNull { it.repeat }

    fun rejected(): List<OutboxLine> = synchronized(FILE_LOCK) { readLines(rejectedFile).mapNotNull { it.second } }

    fun rejectedCount(): Int = rejected().size

    /**
     * One worker pass: post the outbox, then refresh [date]. retry is true when
     * either step failed for a retryable reason, so a refresh that never came
     * back is tried again (the acknowledged sets stay in the logged file meanwhile).
     */
    suspend fun syncAndRefresh(date: LocalDate): SyncResult {
        // A log that waits for the server's date (later) does not hold back the refresh.
        val res = sync()
        if (res.retry || res.error != null) return res
        val (_, r) = refreshToday(date)
        return if (r is PostResult.Ok || !isRetryable(r)) res else res.copy(retry = true)
    }

    /**
     * Post the outbox: sets with their parses to /training/sets, events to
     * /training/compliance, whole-session repeats to /training/session/repeat,
     * and then the undos of repeats that have answered.
     * A batch's lines leave the outbox only after its 200; rows named in
     * rejected[] move to train_rejected.jsonl and are counted; a 409
     * session_conflict on a queued repeat moves to train_repeat_conflicts.json
     * so it comes back to a visible card, never lost. A batch too large for the
     * server (413) goes out again in halves, never as the same body; one row
     * that is too large alone is refused. When an answer stops the pass, every
     * queued repeat and undo carries the reason, so its card can say it.
     */
    suspend fun sync(): SyncResult = SYNC_LOCK.withLock {
        val lines = pending()
        var sent = 0
        var rejectedN = 0
        var repeatsChanged = false
        var retry = false
        var error: String? = null
        var later = false
        /** The answer that ended the pass before everything was sent. */
        var stop: PostResult? = null
        fun stopped(res: PostResult) {
            stop = res
            if (isRetryable(res)) retry = true else error = describe(res)
        }
        /** The server found [batch] too large: its halves go next, or its one row is refused. */
        fun tooLarge(batch: List<OutboxLine>, queue: ArrayDeque<List<OutboxLine>>) {
            if (batch.size > 1) batch.chunked((batch.size + 1) / 2).asReversed().forEach { queue.addFirst(it) }
            else {
                finish(batch.map { key(it) }.toSet(), batch.map { it.copy(problem = ServerAnswer.why(PostResult.TooLarge)) })
                rejectedN += batch.size
            }
        }

        val setLines = lines.filter { it.type == OutboxLine.SET || it.type == OutboxLine.PARSE }
        val setBatches = ArrayDeque(setLines.chunked(BATCH))
        while (setBatches.isNotEmpty()) {
            val batch = setBatches.removeFirst()
            val sets = batch.mapNotNull { it.set }
            val parses = batch.mapNotNull { it.parse }
            val res = api.postSets(SetsBody(sets, parses))
            if (res is PostResult.TooLarge) { tooLarge(batch, setBatches); continue }
            if (res !is PostResult.Ok) { stopped(res); break }
            val resp = SetsResponse.serializer().decodeOrNull(res.body) ?: SetsResponse()
            val problems = HashMap<String, String>()
            val unmatched = ArrayList<String>()
            for (e in resp.rejected) {
                val (id, problem) = rejectedId(e, sets.map { it.setId })
                if (id != null) problems[id] = problem else unmatched.add(problem)
            }
            val moved = batch.filter { it.id in problems }.map { it.copy(problem = problems[it.id]) } +
                unmatched.map { OutboxLine(type = "unmatched", id = "", problem = it) }
            finish(batch.map { key(it) }.toSet(), moved)
            rejectedN += moved.size
            sent += batch.count { it.id !in problems }
        }

        if (stop == null) {
            val eventBatches = ArrayDeque(lines.filter { it.type == OutboxLine.EVENT }.chunked(BATCH))
            while (eventBatches.isNotEmpty()) {
                val batch = eventBatches.removeFirst()
                val res = api.postCompliance(ComplianceBody(batch.mapNotNull { it.event }))
                if (res is PostResult.TooLarge) { tooLarge(batch, eventBatches); continue }
                if (res !is PostResult.Ok) { stopped(res); break }
                val events = batch.mapNotNull { it.event }
                val resp = ComplianceResponse.serializer().decodeOrNull(res.body) ?: ComplianceResponse()
                val problems = HashMap<String, String>()
                val unmatched = ArrayList<String>()
                for (e in resp.rejected) {
                    val (id, problem) = rejectedId(e, events.map { it.eventId })
                    if (id != null && batch.any { it.id == id }) problems[id] = problem else unmatched.add(problem)
                }
                val moved = batch.filter { it.id in problems }.map { it.copy(problem = problems[it.id]) } +
                    unmatched.map { OutboxLine(type = "unmatched", id = "", problem = it) }
                finish(batch.map { key(it) }.toSet(), moved)
                rejectedN += moved.size
                sent += batch.count { it.id !in problems }
            }
        }

        if (stop == null) {
            for (queued in lines.filter { it.type == OutboxLine.REPEAT }) {
                val line = claimRepeat(queued.id) ?: continue // undone meanwhile: it is not sent
                val req = line.repeat
                if (req == null) {
                    finish(setOf(key(line)), listOf(line.copy(problem = "missing repeat body")))
                    rejectedN++
                    continue
                }
                val res = api.postRepeat(req)
                when {
                    res is PostResult.Ok -> {
                        repeatAcknowledged(line, req, RepeatResponse.serializer().decodeTrainingContract(res.body))
                        repeatsChanged = true
                        sent++
                    }
                    // The server's date is behind his: the session is not in the future, so it stays and goes out later.
                    ServerAnswer.refusal(res)?.code == ServerAnswer.FUTURE_DATE && !afterToday(req.localDate) -> {
                        if (!repeatWaits(line)) later = true
                    }
                    res is PostResult.TooLarge || (res is PostResult.Invalid && res.code in ServerAnswer.REFUSED) ->
                        if (repeatRefused(line, req, res)) rejectedN++
                    else -> {
                        if (neverLeft(res) || ServerAnswer.notThrough(res)) repeatNeverLeft(line)
                        stopped(res)
                    }
                }
                if (stop != null) break
            }
        }

        // An undo goes out only after its commit has answered, so the server always knows what to take back.
        if (error == null) {
            for (line in pending().filter { it.type == OutboxLine.REPEAT_UNDO }) {
                if (outboxLine(OutboxLine.REPEAT, line.id) != null) continue
                val res = api.undoRepeat(line.undo ?: RepeatUndoRequest(repeatId = line.id))
                when {
                    res is PostResult.Ok -> { settleUndo(line.id, RepeatUndo.TAKEN_BACK); repeatsChanged = true }
                    // The server knows the route and has no such repeat: nothing of it is logged.
                    ServerAnswer.refusal(res)?.code == ServerAnswer.UNKNOWN_REPEAT -> settleUndo(line.id, RepeatUndo.NOT_LOGGED)
                    res is PostResult.TooLarge || (res is PostResult.Invalid && res.code in ServerAnswer.REFUSED) -> {
                        finish(setOf(key(line)), listOf(refusedCopy(line, res)))
                        rejectedN++
                    }
                    else -> { stopped(res); break }
                }
            }
        }

        stop?.let { res -> noteWaiting(ServerAnswer.why(res), blocked = !isRetryable(res)) }

        if (repeatsChanged && stop == null) {
            val refreshDate = cached()?.date?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: LocalDate.now()
            refreshToday(refreshDate)
        }

        SyncResult(sent = sent, rejected = rejectedN, remaining = pending().size, retry = retry, error = error, later = later)
    }

    /**
     * Drop the acknowledged lines from the outbox (keeping anything appended
     * meanwhile). Acknowledged set lines move to the logged file; rejected
     * lines move to the rejected file.
     */
    private fun finish(done: Set<String>, moved: List<OutboxLine>) = synchronized(FILE_LOCK) {
        dir.mkdirs()
        if (moved.isNotEmpty()) {
            rejectedFile.appendText(moved.joinToString("") { encode(it) + "\n" })
        }
        val refused = moved.map { key(it) }.toSet()
        val lines = readLines(outboxFile)
        val acked = lines.filter { (_, l) -> l != null && l.type == OutboxLine.SET && key(l) in done && key(l) !in refused }
        if (acked.isNotEmpty()) loggedFile.appendText(acked.joinToString("") { it.first + "\n" })
        val keep = lines.filter { (_, line) -> line == null || key(line) !in done }
        writeAtomic(outboxFile, keep.joinToString("") { it.first + "\n" })
    }

    /**
     * Mark the queued repeat [repeatId] as sent, just before its request, and
     * return it with how it stood before. From this write on an undo goes
     * through the server. Null when he undid it meanwhile: nothing is sent.
     */
    private fun claimRepeat(repeatId: String): OutboxLine? = synchronized(FILE_LOCK) {
        val line = outboxLine(OutboxLine.REPEAT, repeatId) ?: return null
        if (settledUndo(repeatId) != null) {
            dropLines { it.id == repeatId && it.type == OutboxLine.REPEAT }
            return null
        }
        if (!line.tried) markTried(repeatId, true)
        line
    }

    private fun markTried(repeatId: String, tried: Boolean) = synchronized(FILE_LOCK) {
        writeAtomic(outboxFile, readLines(outboxFile).joinToString("") { (raw, l) ->
            (if (l != null && l.type == OutboxLine.REPEAT && l.id == repeatId) encode(l.copy(tried = tried)) else raw) + "\n"
        })
    }

    /** The server answered the commit of [line] (a 2xx): the Undo banner, then the line leaves the outbox. */
    private fun repeatAcknowledged(line: OutboxLine, req: RepeatRequest, resp: RepeatResponse?) = synchronized(FILE_LOCK) {
        if (resp?.undone == true) {
            settleUndo(req.repeatId, RepeatUndo.TAKEN_BACK)
            return@synchronized
        }
        // Every acknowledged commit, a duplicate one too, leaves the Undo banner (review round 1, finding 5).
        saveCommittedRepeat(
            CommittedRepeatBanner(
                repeatId = req.repeatId,
                localDate = resp?.localDate ?: req.localDate,
                sessionLetter = resp?.sessionLetter ?: req.sessionLetter,
                stored = resp?.setCount ?: 0,
            ),
        )
        removeRepeatConflict(req.repeatId)
        dropRefused(OutboxLine.REPEAT, req.repeatId) // one he sent again
        finish(setOf(key(line)), emptyList())
    }

    /**
     * The server refused the commit of [line] with a 4xx: nothing was logged.
     * A session conflict comes back as a card, anything else as a refused
     * line; one he undid meanwhile is simply undone. True for a refused line.
     */
    private fun repeatRefused(line: OutboxLine, req: RepeatRequest, res: PostResult): Boolean = synchronized(FILE_LOCK) {
        val err = (res as? PostResult.Invalid)?.takeIf { it.code == 409 }
            ?.let { TrainingErrorResponse.serializer().decodeTrainingContract(it.detail) }
        when {
            outboxLine(OutboxLine.REPEAT_UNDO, req.repeatId) != null -> { settleUndo(req.repeatId, RepeatUndo.NOT_LOGGED); false }
            err != null && (err.error == "session_conflict" || err.conflict != null) -> {
                holdRepeatConflict(PendingRepeatConflict(request = req, detail = err.detail, conflict = err.conflict, at = now()))
                finish(setOf(key(line)), emptyList())
                false
            }
            else -> { finish(setOf(key(line)), listOf(refusedCopy(line, res))); true }
        }
    }

    /** [line] as it is kept among the refused rows: why, in plain words, and the server's code. */
    private fun refusedCopy(line: OutboxLine, res: PostResult): OutboxLine = line.copy(
        problem = ServerAnswer.why(res), code = ServerAnswer.refusal(res)?.code, waiting = null, blocked = false)

    /** True when [date] is after the phone's own today. */
    private fun afterToday(date: String): Boolean =
        runCatching { LocalDate.parse(date) }.getOrNull()?.isAfter(phoneDay()) ?: true

    /**
     * The server takes the repeat of [line] only once its own date has caught
     * up: the line stays queued and says so. One he undid meanwhile is undone
     * instead (nothing was logged). True when it was undone.
     */
    private fun repeatWaits(line: OutboxLine): Boolean = synchronized(FILE_LOCK) {
        if (outboxLine(OutboxLine.REPEAT_UNDO, line.id) != null) {
            settleUndo(line.id, RepeatUndo.NOT_LOGGED)
            return@synchronized true
        }
        noteWaiting(CLOCK_BEHIND, blocked = false) { it.id == line.id }
        false
    }

    /** Write on the queued repeats and undos [which] why the last try did not settle them. */
    private fun noteWaiting(why: String, blocked: Boolean, which: (OutboxLine) -> Boolean = { true }) = synchronized(FILE_LOCK) {
        var changed = false
        val lines = readLines(outboxFile).map { (raw, l) ->
            val repeat = l != null && (l.type == OutboxLine.REPEAT || l.type == OutboxLine.REPEAT_UNDO)
            if (!repeat || !which(l) || (l.waiting == why && l.blocked == blocked)) raw
            else { changed = true; encode(l.copy(waiting = why, blocked = blocked)) }
        }
        if (changed) writeAtomic(outboxFile, lines.joinToString("") { it + "\n" })
    }

    /** The request was never read by the server: the line is unsent again, and one he undid meanwhile is gone. */
    private fun repeatNeverLeft(before: OutboxLine) = synchronized(FILE_LOCK) {
        if (before.tried) return@synchronized // an earlier request may have landed
        if (outboxLine(OutboxLine.REPEAT_UNDO, before.id) != null) settleUndo(before.id, RepeatUndo.NOT_SENT)
        else markTried(before.id, false)
    }

    private fun outboxLine(type: String, id: String): OutboxLine? =
        readLines(outboxFile).firstOrNull { it.second?.type == type && it.second?.id == id }?.second

    private fun dropLines(gone: (OutboxLine) -> Boolean) {
        val lines = readLines(outboxFile)
        val keep = lines.filter { (_, l) -> l == null || !gone(l) }
        if (keep.size != lines.size) writeAtomic(outboxFile, keep.joinToString("") { it.first + "\n" })
    }

    private fun encode(l: OutboxLine): String = TrainJson.encodeToString(OutboxLine.serializer(), l)

    private fun key(l: OutboxLine) = l.type + ":" + l.id

    /** (raw text, parsed line or null when unreadable). Unreadable lines are kept, never dropped. */
    private fun readLines(f: File): List<Pair<String, OutboxLine?>> {
        if (!f.exists()) return emptyList()
        return f.readLines().filter { it.isNotBlank() }.map { it to OutboxLine.serializer().decodeOrNull(it) }
    }

    private fun writeAtomic(f: File, text: String) = synchronized(FILE_LOCK) {
        dir.mkdirs()
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    fun now(): String = clock().truncatedTo(ChronoUnit.SECONDS).toString()

    companion object {
        const val TODAY_FILE = "train_today.json"
        const val OUTBOX_FILE = "train_outbox.jsonl"
        const val REJECTED_FILE = "train_rejected.jsonl"
        const val LOGGED_FILE = "train_logged.jsonl"
        const val DRAFT_FILE = "train_draft.json"
        const val ROUTE_DRAFTS_FILE = "train_route_drafts.json"
        const val REPEAT_CONFLICTS_FILE = "train_repeat_conflicts.json"
        const val REPEAT_DRAFT_FILE = "train_repeat_draft.json"
        const val REPEAT_LAST_FILE = "train_repeat_last.json"
        const val REPEAT_UNDONE_FILE = "train_repeat_undone.json"
        const val FROM_LAST_SYNC = "from last sync"
        const val OFFLINE_MAY_DIFFER = "offline - last synced plan, may differ"
        private const val BATCH = 200
        /** Why a session on the phone's own today (or before) waits: never shown as a refusal. */
        const val CLOCK_BEHIND = "The server's date is still the day before."
        private const val BANNERS_KEPT = 10
        private const val UNDONE_KEPT = 200

        /** Decision 9's fixed weekdays, used when the server sends none. */
        val DEFAULT_WEEKDAYS = listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY)

        private val FILE_LOCK = Any()
        private val SYNC_LOCK = Mutex()

        fun newId(): String = UUID.randomUUID().toString()

        /** Server rows first, then local rows whose set_id the server (or an earlier local row) does not have. */
        fun mergeLogged(server: List<LoggedSet>, local: List<TrainSetRow>): List<LoggedSet> {
            val seen = server.mapNotNull { it.setId }.toMutableSet()
            val extra = local.filter { seen.add(it.setId) }.map {
                LoggedSet(it.setId, it.localDate, it.setIndex, it.loadValue, it.unit, null, it.reps, it.distanceM, it.rir)
            }
            return server + extra
        }

        /** The next default set index: one past the highest logged. */
        fun nextSetIndex(logged: List<LoggedSet>): Int = (logged.maxOfOrNull { it.setIndex } ?: 0) + 1

        /** The same body may go through later. Never a 413: the same body is too large again. */
        fun isRetryable(r: PostResult) = r is PostResult.NetworkError || r is PostResult.ServerError

        /** True when [r] proves the request never reached the server (no network, no route, no settings). */
        fun neverLeft(r: PostResult): Boolean = when (r) {
            is PostResult.NotConfigured -> true
            is PostResult.NetworkError -> NEVER_LEFT.containsMatchIn(r.message)
            else -> false
        }

        private val NEVER_LEFT = Regex(
            "^offline|UnknownHostException|ConnectException|NoRouteToHostException|connect timed out|failed to connect",
            RegexOption.IGNORE_CASE,
        )

        /** [problem] as a sentence end; an empty or machine-only body gives a plain line. */
        private fun plainProblem(problem: String?): String {
            val p = problem?.trim().orEmpty()
            if (p.isEmpty() || p.startsWith("{") || p.startsWith("<")) return "the server refused it without saying why."
            return ServerAnswer.sentence(p)
        }

        fun describe(r: PostResult): String = when (r) {
            is PostResult.Ok -> "ok"
            PostResult.Unauthorized -> "401: token refused"
            PostResult.LengthRequired -> "411: length required"
            PostResult.TooLarge -> "413: batch too large"
            is PostResult.Invalid -> "${r.code}: ${r.detail.take(120)}"
            is PostResult.ServerError -> "server error ${r.code}"
            is PostResult.NetworkError -> "offline: ${r.message.take(80)}"
            is PostResult.NotConfigured -> r.message
        }
    }
}
