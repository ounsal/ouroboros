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
)

/**
 * The Train tab's data layer (plan T10, decision 16). Files only, in [dir]:
 *
 *  - train_today.json: the last training_today/1 the server returned.
 *  - train_outbox.jsonl: confirmed sets, parses and events, one JSON line
 *    each, keyed by client UUID. A line leaves only after a 200.
 *  - train_rejected.jsonl: rows the server rejected as malformed, kept so
 *    nothing he said is lost; the tab shows their count.
 *  - train_logged.jsonl: set lines the server acknowledged, moved here from
 *    the outbox. They leave only when a successful refresh shows them in
 *    logged[], so the set counter and the next set index never lose a set
 *    (the union of server logged[] and local logged+outbox rows, by set_id).
 *  - train_draft.json: transcripts held from the moment recognition returns
 *    and the open confirm card (TrainDraft.kt, VoiceIntake.kt).
 *  - train_route_drafts.json: one confirm card per set routed from the
 *    app's mic that waits for his tap, keyed by its utterance id.
 *
 * Plain JVM (java.io and the [TrainApi] interface), so it tests without a
 * device. One process-wide lock guards the files; sync passes run one at a
 * time.
 */
class TrainRepo(
    private val dir: File,
    private val api: TrainApi,
    private val clock: () -> Instant = { Instant.now() },
) {
    private val todayFile get() = File(dir, TODAY_FILE)
    private val outboxFile get() = File(dir, OUTBOX_FILE)
    private val rejectedFile get() = File(dir, REJECTED_FILE)
    private val loggedFile get() = File(dir, LOGGED_FILE)
    private val draftFile get() = File(dir, DRAFT_FILE)
    private val routeDraftsFile get() = File(dir, ROUTE_DRAFTS_FILE)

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
     * A crash between the two writes leaves the card to resolve again; the
     * set and parse ids are fixed in the draft, so the server deduplicates.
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
    //
    // Each set routed from the app's mic that waits for his tap has its OWN
    // card draft, keyed by its utterance id (round 3, finding 3), in
    // train_route_drafts.json. It never shares the tab's own draft above, so
    // two routed sets never merge: Accept writes that set only.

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

    /**
     * Resolve the card of [routeId]: its rows land in the outbox, then the
     * card goes. A crash between the two leaves the card to resolve again
     * with the same set and parse ids (the server deduplicates).
     */
    fun resolveRouteDraft(routeId: String, lines: List<OutboxLine>) = synchronized(FILE_LOCK) {
        append(lines)
        updateRouteDraft(routeId) { null }
    }

    private fun readRouteDrafts(): Map<String, DraftRecord> {
        val f = routeDraftsFile
        if (!f.exists()) return emptyMap()
        return RouteDrafts.serializer().decodeOrNull(f.readText())?.drafts.orEmpty()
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
            val text = lines.joinToString("") { TrainJson.encodeToString(OutboxLine.serializer(), it) + "\n" }
            outboxFile.appendText(text)
        }
    }

    fun pending(): List<OutboxLine> = synchronized(FILE_LOCK) { readLines(outboxFile).mapNotNull { it.second } }

    /** Ids of every line this phone holds: outbox, acknowledged sets and refused rows (a replay check). */
    fun knownIds(): Set<String> = synchronized(FILE_LOCK) {
        (readLines(outboxFile) + readLines(loggedFile) + readLines(rejectedFile)).mapNotNullTo(HashSet()) { it.second?.id }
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

    fun rejected(): List<OutboxLine> = synchronized(FILE_LOCK) { readLines(rejectedFile).mapNotNull { it.second } }

    fun rejectedCount(): Int = rejected().size

    /**
     * One worker pass: post the outbox, then refresh [date]. retry is true when
     * either step failed for a retryable reason, so a refresh that never came
     * back is tried again (the acknowledged sets stay in the logged file meanwhile).
     */
    suspend fun syncAndRefresh(date: LocalDate): SyncResult {
        val res = sync()
        if (res.retry || res.error != null) return res
        val (_, r) = refreshToday(date)
        return if (r is PostResult.Ok || !isRetryable(r)) res else res.copy(retry = true)
    }

    /**
     * Post the outbox: sets with their parses to /training/sets, events to
     * /training/compliance, in batches. A batch's lines leave the outbox only
     * after its 200; rows named in rejected[] (sets, parses and events) move
     * to train_rejected.jsonl and are counted.
     * The first failure stops the pass and keeps everything not yet sent.
     */
    suspend fun sync(): SyncResult = SYNC_LOCK.withLock {
        val lines = pending()
        var sent = 0
        var rejectedN = 0
        var retry = false
        var error: String? = null

        val setLines = lines.filter { it.type == OutboxLine.SET || it.type == OutboxLine.PARSE }
        for (batch in setLines.chunked(BATCH)) {
            val sets = batch.mapNotNull { it.set }
            val parses = batch.mapNotNull { it.parse }
            val res = api.postSets(SetsBody(sets, parses))
            if (res !is PostResult.Ok) {
                if (isRetryable(res)) retry = true else error = describe(res)
                break
            }
            val resp = SetsResponse.serializer().decodeOrNull(res.body) ?: SetsResponse()
            val problems = HashMap<String, String>()
            val unmatched = ArrayList<String>()
            for (e in resp.rejected) {
                val (id, problem) = rejectedId(e, sets.map { it.setId })
                if (id != null) problems[id] = problem else unmatched.add(problem)
            }
            // A rejection that names no row we sent is still kept and counted, with the server's text.
            val moved = batch.filter { it.id in problems }.map { it.copy(problem = problems[it.id]) } +
                unmatched.map { OutboxLine(type = "unmatched", id = "", problem = it) }
            finish(batch.map { key(it) }.toSet(), moved)
            rejectedN += moved.size
            sent += batch.count { it.id !in problems }
        }

        if (!retry && error == null) {
            val eventLines = lines.filter { it.type == OutboxLine.EVENT }
            for (batch in eventLines.chunked(BATCH)) {
                val res = api.postCompliance(ComplianceBody(batch.mapNotNull { it.event }))
                if (res !is PostResult.Ok) {
                    if (isRetryable(res)) retry = true else error = describe(res)
                    break
                }
                val events = batch.mapNotNull { it.event }
                val resp = ComplianceResponse.serializer().decodeOrNull(res.body) ?: ComplianceResponse()
                val problems = HashMap<String, String>()
                val unmatched = ArrayList<String>()
                for (e in resp.rejected) {
                    val (id, problem) = rejectedId(e, events.map { it.eventId })
                    if (id != null && batch.any { it.id == id }) problems[id] = problem else unmatched.add(problem)
                }
                // Refused events are kept and counted, like refused sets (review round 2, finding 7).
                val moved = batch.filter { it.id in problems }.map { it.copy(problem = problems[it.id]) } +
                    unmatched.map { OutboxLine(type = "unmatched", id = "", problem = it) }
                finish(batch.map { key(it) }.toSet(), moved)
                rejectedN += moved.size
                sent += batch.count { it.id !in problems }
            }
        }
        SyncResult(sent = sent, rejected = rejectedN, remaining = pending().size, retry = retry, error = error)
    }

    /**
     * Drop the acknowledged lines from the outbox (keeping anything appended
     * meanwhile). Acknowledged set lines move to the logged file; rejected
     * lines move to the rejected file. The logged file is written first, so a
     * crash can only leave a set in both places (deduplicated by set_id).
     */
    private fun finish(done: Set<String>, moved: List<OutboxLine>) = synchronized(FILE_LOCK) {
        dir.mkdirs()
        if (moved.isNotEmpty()) {
            rejectedFile.appendText(moved.joinToString("") { TrainJson.encodeToString(OutboxLine.serializer(), it) + "\n" })
        }
        val refused = moved.map { key(it) }.toSet()
        val lines = readLines(outboxFile)
        val acked = lines.filter { (_, l) -> l != null && l.type == OutboxLine.SET && key(l) in done && key(l) !in refused }
        if (acked.isNotEmpty()) loggedFile.appendText(acked.joinToString("") { it.first + "\n" })
        val keep = lines.filter { (_, line) -> line == null || key(line) !in done }
        writeAtomic(outboxFile, keep.joinToString("") { it.first + "\n" })
    }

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
        const val FROM_LAST_SYNC = "from last sync"
        const val OFFLINE_MAY_DIFFER = "offline - last synced plan, may differ"
        private const val BATCH = 200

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

        fun isRetryable(r: PostResult) = r is PostResult.NetworkError || r is PostResult.ServerError ||
            r is PostResult.TooLarge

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
