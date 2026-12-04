package com.ouroboros.ring.health

import kotlinx.coroutines.CancellationException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What the worker should do after a run. */
enum class SyncOutcome {
    /** Everything due was posted (or there was nothing to post). */
    SUCCESS,
    /** Server, tailnet or Health Connect trouble: retry with backoff. */
    RETRY,
    /** 401, 422 or a config problem: wait for the next period, last_error is set. */
    FAILED,
    /** Time box hit with a backfill unfinished: enqueue a continuation. */
    CONTINUE,
}

data class DeviceInfo(val model: String, val sdkInt: Int, val appVersionCode: Int)

/**
 * Reads Health Connect and posts hc-intake/1 batches.
 *
 * Per record type, with its own changes token and one atomic checkpoint
 * (TypeSync):
 *  - Backfill: take a changes token (pending) before any read, read
 *    ascending from the epoch, save the cursor after each 200, promote the
 *    pending token when the read ends. The backfill records whether history
 *    read was granted for all of it; when history read is granted later, a
 *    limited backfill is reopened from the epoch.
 *  - Steady state: getChanges, post, save nextChangesToken only after 200.
 *  - A changes feed the client cannot load (getChanges throws
 *    IllegalArgumentException on a bad changed record; noted in
 *    last_error): new token first (pending), then the backfill reopens
 *    from the epoch, so a valid record of any date written after the old
 *    token is read again. Deletions in the discarded feed cannot be seen:
 *    [watermark, now] goes to status.deletions_unresolved.
 *  - Expired token: new token first, then a recovery replay from the type's
 *    watermark minus 7 days. The window start and a resume cursor are saved,
 *    so a replay cut by the time box resumes where it stopped; the watermark
 *    moves only when the replay ends. Deletions inside the gap cannot be
 *    seen, so the gap is reported in status.deletions_unresolved. The
 *    replay selects by occurrence time, so an upsert written in the gap but
 *    dated before the replay start is missed as well: the same gap is
 *    reported in status.upserts_unresolved.
 *  - A run of a finished type without history read is recorded
 *    (backfill_history = false); when history read is granted again the
 *    backfill reopens from the epoch, keeping the live changes token.
 *  - Once per 24 h: re-read the last 48 h of every type as reconcile. The
 *    window and per-type progress are saved and the re-read continues until
 *    it finishes, with the cutoff fixed when it fell due.
 *
 * No checkpoint moves without a 200 for the batch that carries it: an empty
 * changes page or the end of a replay with nothing left to post commits only
 * after a heartbeat is acknowledged, and so does a record skipped as over
 * the contract body limit or a 1 ms window Health Connect cannot load
 * (see replay). A pass that ends on an unexpected error reports it in a
 * heartbeat and continues only if it moved unfinished work (backfill,
 * recovery or reconcile) closer to done and some is still open, or retries
 * if that heartbeat was lost to the network or a 5xx. Re-sent records are
 * dropped by the server by (record_id, last_modified). Every run posts at least one batch (a
 * heartbeat if nothing else), so the server can tell "needs a hand step"
 * from "phone silent".
 *
 * [background] is true when no activity of the app is in the foreground;
 * such a run without the background-read grant posts a status heartbeat
 * only and leaves every checkpoint alone.
 */
class HealthSyncEngine(
    private val source: HealthSource,
    private val poster: IntakePoster,
    private val state: HealthSyncState,
    private val device: DeviceInfo,
    private val background: Boolean = false,
    private val clock: () -> Instant = { Instant.now() },
    private val newBatchId: () -> String = { UUID.randomUUID().toString() },
    private val timeBox: Duration = Duration.ofMinutes(8),
    private val pageSize: Int = HcContract.TARGET_RECORDS,
    private val targetRecords: Int = HcContract.TARGET_RECORDS,
    private val targetBytes: Int = HcContract.TARGET_BYTES,
    private val maxBodyBytes: Int = HcContract.MAX_BODY_BYTES,
) {
    private class Stop(val outcome: SyncOutcome, val error: String) : Exception(error)
    private class TimeUp : Exception()

    private lateinit var deadline: Instant
    private var postedAny = false
    private var skipped = 0
    /** Minimal time windows skipped because Health Connect could not load a record in them. */
    private var unreadable = 0
    private var unreadableMessage = ""
    /** Types whose changes feed could not be loaded this pass (backfill reopened from the epoch). */
    private val feedUnreadable = linkedSetOf<String>()
    /** Records acknowledged this pass; persisted only after a checkpoint save, see persistPosted. */
    private var postedRecords = 0
    private var persistedPosted = 0
    private var priorError: String? = null
    private var runNote: String? = null
    private var baseStatus: HcStatus? = null
    private var history = false
    private val backfillDone = linkedMapOf<String, Boolean>()
    private val unresolved = linkedMapOf<String, String>()
    private val upsertsUnresolved = linkedMapOf<String, String>()
    /** Checkpoint moves read from empty final changes pages; applied only after an acknowledged heartbeat. */
    private val deferred = mutableListOf<suspend () -> Unit>()
    private var permitted: List<HcType> = emptyList()
    private var installId: String = ""

    suspend fun run(): SyncOutcome {
        val started = clock()
        deadline = started.plus(timeBox)
        postedAny = false
        skipped = 0
        unreadable = 0
        unreadableMessage = ""
        feedUnreadable.clear()
        postedRecords = 0
        persistedPosted = 0
        runNote = null
        baseStatus = null
        priorError = state.lastError()
        installId = state.installId()
        backfillDone.clear()
        unresolved.clear()
        upsertsUnresolved.clear()
        deferred.clear()
        state.setLastPassPosted(0)
        for (t in HcType.entries) {
            val ts = state.typeSync(t)
            backfillDone[t.wire] = ts.backfillDone
            ts.deletionsUnresolved?.let { unresolved[t.wire] = it }
            ts.upsertsUnresolved?.let { upsertsUnresolved[t.wire] = it }
        }

        var startCheckpoints: List<Any?>? = null
        val outcome = try {
            startCheckpoints = checkpoints()
            runInner()
        } catch (e: CancellationException) {
            throw e
        } catch (s: Stop) {
            state.setLastError(s.error)
            s.outcome
        } catch (e: TimeUp) {
            finishTimeBox()
        } catch (e: HealthSourceTransientException) {
            state.setLastError(e.message)
            SyncOutcome.RETRY
        } catch (e: SecurityException) {
            permissionRefused(e)
        } catch (e: Exception) {
            errorPass(e, startCheckpoints)
        }
        persistPosted()
        return outcome
    }

    /**
     * The checkpoints of unfinished work (backfill, recovery replay,
     * reconcile run): a pass that ends on an error after moving one of them
     * asks for a continuation. Watermarks and changes tokens are left out on
     * purpose: a quiet type's empty changes page moves them every pass, which
     * brings no failed work closer to done. A pass failing at the same spot
     * again moves none of these, so continuations cannot loop.
     */
    private suspend fun checkpoints(): List<Any?> =
        HcType.entries.map { t ->
            state.typeSync(t).let {
                listOf(it.backfillDone, it.backfillCursorMs, it.recoveryFromMs, it.recoveryCursorMs)
            }
        } + listOf(
            state.reconcileRun()?.let { listOf(it.fromMs, it.toMs, it.cursorType, it.cursorMs, it.doneTypes) },
            state.lastReconcile(),
        )

    /** Work a continuation could finish: an open reconcile run, backfill or recovery replay. */
    private suspend fun openWork(): Boolean =
        state.reconcileRun() != null ||
            permitted.any { t -> state.typeSync(t).let { !it.backfillDone || it.recoveryFromMs != null } }

    /**
     * An unexpected error ended the pass: save it on the phone first, report
     * it to the GPU in a status heartbeat if we can, and continue in a new
     * pass only if this one moved unfinished work closer to done and some is
     * still open (the next pass starts again from the saved checkpoints).
     * Otherwise, a report lost to the network or a 5xx asks for a retry with
     * backoff; an acknowledged report (or a terminal refusal) ends as FAILED.
     */
    private suspend fun errorPass(e: Exception, before: List<Any?>?): SyncOutcome {
        val note = "${e.javaClass.simpleName}: ${e.message ?: ""}".trim().take(500)
        runNote = note
        // Saved before the post: a cancellation during the heartbeat must not lose it.
        state.setLastError(listOfNotNull(note, skippedNote()).joinToString("; "))
        // True when the report did not reach the server for a reason worth retrying.
        var undelivered = false
        if (baseStatus != null) {
            try {
                heartbeat()
            } catch (c: CancellationException) {
                throw c
            } catch (s: Stop) {
                // Network or 5xx: retry delivery with backoff. A terminal refusal
                // (401 etc.) would only fail again; the error stays on the phone.
                undelivered = s.outcome == SyncOutcome.RETRY
            } catch (ignored: Exception) {
                // The status post failed too; the error stays on the phone.
            }
        }
        val progressed = before != null && checkpoints() != before
        return when {
            progressed && openWork() -> SyncOutcome.CONTINUE
            undelivered -> SyncOutcome.RETRY
            else -> SyncOutcome.FAILED
        }
    }

    /**
     * Stores the posted-record count for the Settings card. Called only after
     * a checkpoint (cursor or token) is saved and at the end of the run, never
     * between an acknowledged post and its checkpoint: a stop there would
     * resume from the older checkpoint and repost the acknowledged chunk.
     */
    private suspend fun persistPosted() {
        if (postedRecords == persistedPosted) return
        state.setLastPassPosted(postedRecords)
        persistedPosted = postedRecords
    }

    private suspend fun runInner(): SyncOutcome {
        // 1. Status first.
        val sdk = source.sdkStatus()
        if (sdk != HcContract.SDK_AVAILABLE) {
            baseStatus = HcStatus(
                hcSdkStatus = sdk,
                permissionsGranted = emptyList(),
                permissionsMissing = HcContract.ALL_PERMISSIONS,
                backgroundRead = false,
                historyRead = false,
                backfillDone = emptyMap(),
            )
            heartbeat()
            state.setLastError("Health Connect is $sdk")
            return SyncOutcome.SUCCESS
        }
        val granted = source.grantedPermissions()
        val bgAvailable = source.backgroundReadAvailable()
        val histAvailable = source.historyReadAvailable()
        val grantedList = HcContract.ALL_PERMISSIONS.filter { it in granted }
        val missing = HcContract.ALL_PERMISSIONS.filter { p ->
            p !in granted &&
                !(p == HcContract.PERM_BACKGROUND && !bgAvailable) &&
                !(p == HcContract.PERM_HISTORY && !histAvailable)
        }
        permitted = HcType.entries.filter { it.permission in granted }
        history = HcContract.PERM_HISTORY in granted
        baseStatus = HcStatus(
            hcSdkStatus = sdk,
            permissionsGranted = grantedList,
            permissionsMissing = missing,
            backgroundRead = HcContract.PERM_BACKGROUND in granted,
            historyRead = history,
            backfillDone = emptyMap(),
        )
        if (permitted.isEmpty()) {
            heartbeat()
            state.setLastError("no Health Connect read permission granted")
            return SyncOutcome.SUCCESS
        }
        if (background && HcContract.PERM_BACKGROUND !in granted) {
            // Reads would be refused; report it and leave every checkpoint alone.
            val note = "background read not granted; scheduled sync read nothing"
            runNote = note
            heartbeat()
            state.setLastError(note)
            return SyncOutcome.SUCCESS
        }
        // Reads are granted now: a permission error left by an earlier run is
        // stale and must not ride this run's posts (nor stay on the phone).
        if (isPermissionError(priorError)) {
            priorError = null
            state.setLastError(null)
        }

        // 2-4. Per type: backfill, or changes (with expired-token recovery).
        // 7. Types without permission are skipped (listed in permissions_missing).
        for (type in permitted) {
            checkTime()
            reopenIfHistoryGranted(type)
            markIfLimited(type)
            if (!state.typeSync(type).backfillDone) backfill(type) else changes(type)
        }
        flushDeferred()

        // 5. Daily reconcile, resumable: its window and per-type progress are saved.
        reconcile()

        if (!postedAny) heartbeat()
        succeed()
        return SyncOutcome.SUCCESS
    }

    private suspend fun finishTimeBox(): SyncOutcome = try {
        flushDeferred()
        if (!postedAny) heartbeat()
        succeed()
        if (openWork()) SyncOutcome.CONTINUE else SyncOutcome.SUCCESS
    } catch (s: Stop) {
        state.setLastError(s.error)
        s.outcome
    }

    /** A read was refused (permission revoked mid-run): say so to the GPU if we can. */
    private suspend fun permissionRefused(e: SecurityException): SyncOutcome {
        val note = "Health Connect refused a read: ${e.message ?: "SecurityException"}".take(500)
        runNote = note
        if (baseStatus != null) {
            try {
                heartbeat()
            } catch (ignored: Stop) {
                // The status post failed too; the error stays on the phone.
            }
        }
        state.setLastError(note)
        return SyncOutcome.FAILED
    }

    private suspend fun succeed() {
        state.setLastSuccess(clock())
        state.setLastError(skippedNote())
    }

    private fun checkTime() {
        if (!clock().isBefore(deadline)) throw TimeUp()
    }

    private suspend fun update(type: HcType, change: (TypeSync) -> TypeSync) {
        state.setTypeSync(type, change(state.typeSync(type)))
    }

    // ---- per-type steps ----

    /**
     * History read granted again after any run (backfill, changes or
     * recovery) read without it: read again from the epoch. The live changes
     * token is kept; the backfill promotes no new one.
     */
    private suspend fun reopenIfHistoryGranted(type: HcType) {
        val ts = state.typeSync(type)
        if (history && ts.backfillHistory == false) {
            state.setTypeSync(type, ts.copy(backfillDone = false, backfillCursorMs = null, backfillHistory = null))
            backfillDone[type.wire] = false
        }
    }

    /**
     * Without history read, Health Connect may hide older records from the
     * changes feed and from recovery reads, so a run without it is recorded;
     * the next run with the grant reopens the backfill.
     */
    private suspend fun markIfLimited(type: HcType) {
        val ts = state.typeSync(type)
        if (!history && ts.backfillDone && ts.backfillHistory != false) {
            state.setTypeSync(type, ts.copy(backfillHistory = false))
        }
    }

    private suspend fun backfill(type: HcType) {
        var ts = state.typeSync(type)
        if (ts.changesToken == null && ts.pendingToken == null) {
            val at = clock()
            ts = ts.copy(pendingToken = source.getChangesToken(type), pendingTokenAtMs = at.toEpochMilli())
        }
        // The access level this backfill read with: true only if every run of it had history read.
        ts = ts.copy(backfillHistory = (ts.backfillHistory ?: true) && history)
        state.setTypeSync(type, ts)
        val start = ts.backfillCursorMs?.let { Instant.ofEpochMilli(it) } ?: Instant.EPOCH
        replay(type, HcContract.KIND_BACKFILL, start, clock()) { ms -> update(type) { it.copy(backfillCursorMs = ms) } }
        update(type) { cur ->
            cur.copy(
                changesToken = cur.pendingToken ?: cur.changesToken,
                pendingToken = null,
                pendingTokenAtMs = null,
                backfillDone = true,
                backfillCursorMs = null,
                // A backfill from the epoch covers any recovery that was open.
                recoveryFromMs = null,
                recoveryCursorMs = null,
                watermarkMs = cur.pendingTokenAtMs ?: cur.watermarkMs,
            )
        }
        backfillDone[type.wire] = true
    }

    private suspend fun changes(type: HcType) {
        val ts = state.typeSync(type)
        if (ts.recoveryFromMs != null) {
            recover(type)
            return
        }
        var token = ts.changesToken
        if (token == null) {
            startRecovery(type)
            return
        }
        while (true) {
            checkTime()
            val readAt = clock()
            val page = try {
                source.getChanges(type, token!!)
            } catch (e: IllegalArgumentException) {
                // The client cannot load a changed record: the feed is stuck at this
                // token, and the records it would show may be dated anywhere. Read
                // the type again from the epoch (the backfill skips the unreadable
                // window and goes on), under a fresh token taken first.
                feedUnreadable += type.wire
                reopenFromEpoch(type)
                backfill(type)
                return
            }
            if (page.tokenExpired) {
                startRecovery(type)
                return
            }
            val commit: suspend () -> Unit = {
                update(type) { cur ->
                    cur.copy(
                        changesToken = page.nextToken,
                        watermarkMs = if (page.hasMore) cur.watermarkMs else readAt.toEpochMilli(),
                    )
                }
            }
            if (page.upserts.isEmpty() && page.deletions.isEmpty()) {
                // Nothing to carry the new token or watermark: neither moves until a
                // heartbeat sent after this read is acknowledged (one for all quiet types).
                if (!page.hasMore) {
                    deferred += commit
                    return
                }
                heartbeat()
            } else {
                postAll(HcContract.KIND_CHANGES, page.upserts, page.deletions) {}
            }
            commit()
            persistPosted()
            token = page.nextToken
            if (!page.hasMore) return
        }
    }

    /**
     * The changes feed cannot be loaded: take a fresh token first (pending,
     * promoted when the backfill ends) and reopen the backfill from the
     * epoch, dropping any recovery window. Every upsert is read again, so no
     * upsert gap is recorded; deletions in the discarded feed cannot be seen,
     * so [watermark or last success, now] is reported as a deletions gap.
     */
    private suspend fun reopenFromEpoch(type: HcType) {
        val now = clock()
        val fresh = source.getChangesToken(type)
        val ts = state.typeSync(type)
        val since = ts.watermarkMs?.let { Instant.ofEpochMilli(it) }
            ?: state.lastSuccess()
            ?: now.minus(Duration.ofDays(30))
        val gap = mergeGap(ts.deletionsUnresolved, since, now)
        state.setTypeSync(
            type,
            ts.copy(
                pendingToken = fresh,
                pendingTokenAtMs = now.toEpochMilli(),
                backfillDone = false,
                backfillCursorMs = null,
                backfillHistory = null,
                recoveryFromMs = null,
                recoveryCursorMs = null,
                deletionsUnresolved = gap,
            ),
        )
        unresolved[type.wire] = gap
        backfillDone[type.wire] = false
    }

    /** The token expired (or is missing): fix the recovery window, then replay it. */
    private suspend fun startRecovery(type: HcType) {
        val now = clock()
        val fresh = source.getChangesToken(type)
        val ts = state.typeSync(type)
        val since = ts.watermarkMs?.let { Instant.ofEpochMilli(it) }
            ?: state.lastSuccess()
            ?: now.minus(Duration.ofDays(30))
        val gap = mergeGap(ts.deletionsUnresolved, since, now)
        // The replay selects by when records occurred, not when they were written:
        // an upsert written in the gap but dated before the replay start is missed too.
        val upGap = mergeGap(ts.upsertsUnresolved, since, now)
        state.setTypeSync(
            type,
            ts.copy(
                pendingToken = fresh,
                pendingTokenAtMs = now.toEpochMilli(),
                recoveryFromMs = since.minus(Duration.ofDays(7)).toEpochMilli(),
                recoveryCursorMs = null,
                deletionsUnresolved = gap,
                upsertsUnresolved = upGap,
            ),
        )
        unresolved[type.wire] = gap
        upsertsUnresolved[type.wire] = upGap
        recover(type)
    }

    /** Replays the saved recovery window from its cursor; the watermark moves only at the end. */
    private suspend fun recover(type: HcType) {
        val ts = state.typeSync(type)
        val start = Instant.ofEpochMilli(ts.recoveryCursorMs ?: ts.recoveryFromMs!!)
        replay(type, HcContract.KIND_RECONCILE, start, clock()) { ms -> update(type) { it.copy(recoveryCursorMs = ms) } }
        update(type) { cur ->
            cur.copy(
                changesToken = cur.pendingToken ?: cur.changesToken,
                pendingToken = null,
                pendingTokenAtMs = null,
                recoveryFromMs = null,
                recoveryCursorMs = null,
                watermarkMs = cur.pendingTokenAtMs ?: cur.watermarkMs,
            )
        }
    }

    /**
     * Reads [start, end) ascending (start inclusive, end exclusive, as
     * TimeRangeFilter.between selects by start time) and posts it; after each
     * acknowledged batch the cursor moves to the start of its last record.
     * If the final read posted nothing and [ackEnd], a heartbeat is
     * acknowledged before the caller commits the end of the replay.
     *
     * A read that Health Connect cannot load (the Jetpack client throws
     * IllegalArgumentException when a stored record fails its own checks,
     * e.g. a StepsRecord with start == end) does not stop the replay. From
     * the start of the last record posted (everything before it is
     * acknowledged), fresh reads gallop forward in windows of 1, 2, 4... ms
     * until one throws, then halve inside that one, down to a window of
     * 1 ms that still throws. That window alone is skipped: counted in
     * last_error, acknowledged in a heartbeat, and only then does the cursor
     * move to its end; the rest is read as usual. Every window read to its
     * end moves the cursor to its end (all before it is acknowledged), so a
     * pass cut by the time box keeps its progress and the next pass gets
     * closer. Windows are whole milliseconds and never empty, so no read is
     * made with start >= end (which the filter itself rejects).
     */
    private suspend fun replay(
        type: HcType,
        kind: String,
        start: Instant,
        end: Instant,
        ackEnd: Boolean = true,
        cursor: suspend (Long) -> Unit,
    ) {
        // The cursor never moves backward (re-posted overlap is deduped by the server).
        var cursorMs = start.toEpochMilli()
        val advance: suspend (Long) -> Unit = { ms ->
            if (ms >= cursorMs) {
                cursorMs = ms
                cursor(ms)
            }
        }
        // Whether the last thing this replay did was acknowledged by the server.
        var tailAcked = false
        val endMs = ceilMillis(end)
        // Everything before `at` is read and acknowledged (or skipped and acknowledged).
        var at = start.toEpochMilli()
        // Gallop width in ms; 0 reads to the end.
        var step = 0L
        // Set while halving: a read up to here threw, so a bad record lies in [at, bound).
        var bound: Long? = null
        while (at < endMs) {
            val b = bound
            val to = when {
                b != null -> if (b - at <= 1) b else at + (b - at) / 2
                step == 0L -> endMs
                else -> minOf(endMs, at + step)
            }
            // Start of the last record posted from this window.
            var resumeMs = at
            var pageToken: String? = null
            var failure: IllegalArgumentException? = null
            do {
                checkTime()
                val page = try {
                    source.readRecords(type, Instant.ofEpochMilli(at), Instant.ofEpochMilli(to), pageToken, pageSize)
                } catch (e: IllegalArgumentException) {
                    failure = e
                    break
                }
                postAll(kind, page.records, emptyList()) { posted ->
                    posted.lastOrNull()?.let { r ->
                        val ms = HcTime.parse(r.start).toEpochMilli()
                        if (ms > resumeMs) resumeMs = ms
                        advance(ms)
                    }
                    persistPosted()
                }
                tailAcked = page.records.isNotEmpty()
                pageToken = page.nextPageToken
            } while (pageToken != null)

            if (failure == null) {
                if (to < endMs) {
                    // Read to its end: a pass stopped from here on resumes past it.
                    advance(to)
                    persistPosted()
                }
                at = to
                if (b != null) {
                    if (at >= b) bound = null // the window that threw read fine now: back to galloping
                } else if (step > 0) {
                    step = minOf(step * 2, endMs)
                }
                continue
            }
            if (to - resumeMs <= 1) {
                // At most 1 ms and it still throws: skip it, once the server has the count.
                skipUnreadable(failure)
                advance(to)
                persistPosted()
                tailAcked = true
                at = to
                bound = null
                step = 0L
            } else {
                at = resumeMs
                if (b == null && step == 0L) {
                    step = 1L // a read to the end threw: gallop from the resume point
                } else {
                    bound = to
                }
            }
        }
        if (!tailAcked && ackEnd) heartbeat()
    }

    /** Counts one unreadable window; the count reaches the server before any cursor moves past it. */
    private suspend fun skipUnreadable(e: IllegalArgumentException) {
        unreadable += 1
        unreadableMessage = (e.message ?: "").take(200)
        heartbeat()
    }

    private fun ceilMillis(t: Instant): Long {
        val ms = t.toEpochMilli()
        return if (Instant.ofEpochMilli(ms).isBefore(t)) ms + 1 else ms
    }

    /**
     * The 48 h re-read. Its window is fixed when it falls due and saved with
     * the types finished and a cursor, so a run cut short continues it (the
     * worker asks for a continuation) with the same cutoff until every
     * permitted type is done; only then does last_reconcile move.
     */
    private suspend fun reconcile() {
        var run = state.reconcileRun()
        if (run == null) {
            val now = clock()
            val lastRec = state.lastReconcile()
            if (lastRec != null && Duration.between(lastRec, now) < Duration.ofHours(24)) return
            run = ReconcileRun(fromMs = now.minus(Duration.ofHours(48)).toEpochMilli(), toMs = now.toEpochMilli())
            state.setReconcileRun(run)
        }
        for (type in permitted) {
            val cur = run!!
            if (type.wire in cur.doneTypes) continue
            checkTime()
            val start = cur.cursorMs?.takeIf { cur.cursorType == type.wire } ?: cur.fromMs
            replay(type, HcContract.KIND_RECONCILE, Instant.ofEpochMilli(start), Instant.ofEpochMilli(cur.toMs), ackEnd = false) { ms ->
                run = run!!.copy(cursorType = type.wire, cursorMs = ms)
                state.setReconcileRun(run)
            }
            run = run!!.copy(doneTypes = run!!.doneTypes + type.wire, cursorType = null, cursorMs = null)
            state.setReconcileRun(run)
        }
        state.setLastReconcile(Instant.ofEpochMilli(run!!.toMs))
        state.setReconcileRun(null)
    }

    // ---- posting ----

    private suspend fun heartbeat() {
        postChunk(HcContract.KIND_HEARTBEAT, emptyList(), emptyList())
    }

    /** Posts one heartbeat for the empty changes pages read so far, then applies their checkpoints. */
    private suspend fun flushDeferred() {
        if (deferred.isEmpty()) return
        heartbeat()
        deferred.forEach { it() }
        deferred.clear()
    }

    /**
     * Splits into batches of at most targetRecords items and about
     * targetBytes; a single larger record goes alone. onPosted runs after
     * each batch is fully accepted.
     */
    private suspend fun postAll(
        kind: String,
        records: List<HcRecord>,
        deletions: List<HcDeletion>,
        onPosted: suspend (List<HcRecord>) -> Unit,
    ) {
        var cur = ArrayList<HcRecord>()
        var curBytes = 0
        for (r in records) {
            val size = recordBytes(r)
            if (cur.isNotEmpty() && (cur.size + 1 > targetRecords || curBytes + size > targetBytes)) {
                postChunk(kind, cur, emptyList())
                onPosted(cur)
                cur = ArrayList()
                curBytes = 0
            }
            cur += r
            curBytes += size
        }
        if (cur.isNotEmpty() || deletions.isNotEmpty()) {
            // Deletions ride with the last record batch (they are tiny).
            var dels = deletions
            if (cur.size + dels.size > targetRecords) {
                if (cur.isNotEmpty()) {
                    postChunk(kind, cur, emptyList())
                    onPosted(cur)
                    cur = ArrayList()
                }
                while (dels.size > targetRecords) {
                    postChunk(kind, emptyList(), dels.take(targetRecords))
                    dels = dels.drop(targetRecords)
                }
            }
            if (cur.isNotEmpty() || dels.isNotEmpty()) {
                postChunk(kind, cur, dels)
                onPosted(cur)
            }
        }
    }

    /** One batch; on 413 halves it, and skips a single item that is still too large. */
    private suspend fun postChunk(kind: String, records: List<HcRecord>, deletions: List<HcDeletion>) {
        val body = batch(kind, records, deletions).encode()
        val items = records.size + deletions.size
        if (body.size > maxBodyBytes) {
            if (items <= 1) {
                // The contract's deliberate skip: counted in last_error, and the
                // count must reach the server before any checkpoint moves past it.
                skipped += items
                heartbeat()
                return
            }
            halve(kind, records, deletions)
            return
        }
        when (val r = poster.post(body)) {
            is PostResult.Ok -> {
                postedAny = true
                // In memory only: no suspension point between the ack and the checkpoint.
                postedRecords += records.size
            }
            is PostResult.TooLarge ->
                if (items <= 1) {
                    // Under our limit but still refused: not posted, so nothing advances past it.
                    val what = records.firstOrNull()?.let { "${it.type} record ${it.recordId}" }
                        ?: deletions.firstOrNull()?.let { "${it.type} deletion ${it.recordId}" }
                        ?: "heartbeat"
                    throw Stop(SyncOutcome.FAILED, "intake refused a single $what (413, ${body.size} bytes)".take(500))
                } else {
                    halve(kind, records, deletions)
                }
            is PostResult.Unauthorized ->
                throw Stop(SyncOutcome.FAILED, "intake rejected the token (401)")
            is PostResult.LengthRequired ->
                throw Stop(SyncOutcome.FAILED, "intake wants Content-Length (411)")
            is PostResult.Invalid ->
                throw Stop(SyncOutcome.FAILED, "intake rejected the batch (${r.code}): ${r.detail}".take(500))
            is PostResult.ServerError ->
                throw Stop(SyncOutcome.RETRY, "intake server error (${r.code})")
            is PostResult.NetworkError ->
                throw Stop(SyncOutcome.RETRY, "network: ${r.message}".take(500))
            is PostResult.NotConfigured ->
                throw Stop(SyncOutcome.FAILED, r.message)
        }
    }

    private suspend fun halve(kind: String, records: List<HcRecord>, deletions: List<HcDeletion>) {
        val n = records.size + deletions.size
        val mid = n / 2
        val r1 = records.take(mid)
        val d1 = deletions.take((mid - records.size).coerceAtLeast(0))
        val r2 = records.drop(mid)
        val d2 = deletions.drop(d1.size)
        postChunk(kind, r1, d1)
        postChunk(kind, r2, d2)
    }

    private fun batch(kind: String, records: List<HcRecord>, deletions: List<HcDeletion>): HcBatch =
        HcBatch(
            batchId = newBatchId(),
            kind = kind,
            sentAt = HcTime.format(clock()),
            device = HcDevice(
                installId = installId,
                model = device.model,
                sdkInt = device.sdkInt,
                appVersionCode = device.appVersionCode,
            ),
            status = baseStatus!!.copy(
                backfillDone = permitted.associate { it.wire to (backfillDone[it.wire] == true) },
                lastError = statusError(),
                deletionsUnresolved = unresolved.toMap(),
                upsertsUnresolved = upsertsUnresolved.toMap(),
            ),
            records = records,
            deletions = deletions,
        )

    private fun skippedNote(): String? =
        listOfNotNull(
            if (skipped > 0) "skipped $skipped record(s) over the ${maxBodyBytes / (1024 * 1024)} MiB body limit" else null,
            feedUnreadable.takeIf { it.isNotEmpty() }?.let {
                "changes feed unreadable for ${it.joinToString(", ")}; re-reading from the epoch"
            },
            if (unreadable > 0) {
                "skipped $unreadable unreadable record window(s) (IllegalArgumentException: $unreadableMessage)"
            } else {
                null
            },
        ).joinToString("; ").ifEmpty { null }

    private fun statusError(): String? =
        listOfNotNull(runNote, priorError, skippedNote()).distinct().joinToString("; ").ifEmpty { null }

    companion object {
        /**
         * The permission and availability errors this engine writes itself;
         * a run that finds reads granted drops them from the prior error.
         */
        fun isPermissionError(error: String?): Boolean {
            if (error == null) return false
            return error == "no Health Connect read permission granted" ||
                error.startsWith("background read not granted;") ||
                error.startsWith("Health Connect refused a read:") ||
                error.startsWith("Health Connect is ")
        }

        /** Merges an expiry gap into the stored "from/to" span (earliest from, latest to). */
        fun mergeGap(existing: String?, from: Instant, to: Instant): String {
            var f = from
            var t = to
            existing?.split("/")?.takeIf { it.size == 2 }?.let { parts ->
                runCatching { HcTime.parse(parts[0]) to HcTime.parse(parts[1]) }.getOrNull()?.let { (ef, et) ->
                    if (ef.isBefore(f)) f = ef
                    if (et.isAfter(t)) t = et
                }
            }
            return "${HcTime.format(f)}/${HcTime.format(t)}"
        }
    }

    private fun recordBytes(r: HcRecord): Int =
        HcJson.encodeToString(HcRecord.serializer(), r).toByteArray(Charsets.UTF_8).size + 1
}
