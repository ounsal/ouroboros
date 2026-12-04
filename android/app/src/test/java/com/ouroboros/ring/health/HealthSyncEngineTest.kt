package com.ouroboros.ring.health

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class HealthSyncEngineTest {

    // ---- fakes ----

    private class FakeSource : HealthSource {
        var sdk = HcContract.SDK_AVAILABLE
        var granted: Set<String> = HcContract.ALL_PERMISSIONS.toSet()
        val records = HcType.entries.associateWith { mutableListOf<HcRecord>() }
        val changes = mutableMapOf<String, ChangesPage>()
        val log = mutableListOf<String>()
        val reads = mutableListOf<Triple<HcType, Instant, Instant>>()
        /** Without the history grant, records that start before this are invisible. */
        var historyFloor: Instant? = null
        /** Thrown by getChanges and readRecords, to model a revoked permission. */
        var refuse: Exception? = null
        /** Thrown by the readRecords call with this 1-based index, to model a quota hit. */
        var failReadAt: Int = 0
        var failWith: Exception? = null
        /** Records the client cannot load (e.g. Steps with start == end): a read whose window holds one throws. */
        val badInstants = mutableMapOf<HcType, MutableList<Instant>>()
        /** When true, only the page whose span holds a bad record throws (earlier pages read fine). */
        var badFailsPageOnly = false
        var badReads = 0
        /** getChanges for these tokens throws, as the client does on a changed record it cannot load. */
        val badTokens = mutableSetOf<String>()
        /** Thrown by every readRecords call (a failure at the same spot every pass). */
        var failAllReads: Exception? = null
        var invertedReads = 0
        private var readCalls = 0
        private var tokenSeq = 0

        override fun sdkStatus() = sdk
        override suspend fun grantedPermissions() = granted
        override fun backgroundReadAvailable() = true
        override fun historyReadAvailable() = true

        override suspend fun getChangesToken(type: HcType): String {
            val t = "tok-${++tokenSeq}"
            log += "token:${type.wire}:$t"
            return t
        }

        override suspend fun getChanges(type: HcType, token: String): ChangesPage {
            log += "changes:${type.wire}:$token"
            refuse?.let { throw it }
            if (token in badTokens) throw IllegalArgumentException("startTime must be before endTime.")
            return changes[token] ?: ChangesPage(emptyList(), emptyList(), token, hasMore = false, tokenExpired = false)
        }

        override suspend fun readRecords(
            type: HcType,
            start: Instant,
            end: Instant,
            pageToken: String?,
            pageSize: Int,
        ): RecordsPage {
            log += "read:${type.wire}:${HcTime.format(start)}:${pageToken ?: "-"}"
            refuse?.let { throw it }
            failAllReads?.let { throw it }
            if (++readCalls == failReadAt) throw failWith!!
            // TimeRangeFilter.between rejects an empty or inverted window.
            if (!start.isBefore(end)) invertedReads += 1
            require(start.isBefore(end)) { "end time needs be after start time" }
            if (pageToken == null) reads += Triple(type, start, end)
            val floor = historyFloor?.takeIf { HcContract.PERM_HISTORY !in granted }
            // Start inclusive, end exclusive, by record start time, as the real filter.
            val inWindow = { s: Instant -> !s.isBefore(start) && s.isBefore(end) }
            val visible = { s: Instant -> floor == null || !s.isBefore(floor) }
            val all = records.getValue(type)
                .filter { val s = HcTime.parse(it.start); inWindow(s) && visible(s) }
                .sortedBy { it.start }
            val from = pageToken?.toInt() ?: 0
            val page = all.drop(from).take(pageSize)
            // The Jetpack client fails a read that holds a record it cannot load.
            val bad = badInstants[type].orEmpty().filter { inWindow(it) && visible(it) }
            if (bad.isNotEmpty()) {
                val fails = if (!badFailsPageOnly) {
                    true
                } else {
                    // Only the page whose span holds it: [this page's start, next page's first record).
                    val lo = if (from == 0) start else HcTime.parse(all[from].start)
                    val hi = if (from + pageSize < all.size) HcTime.parse(all[from + pageSize].start) else end
                    bad.any { !it.isBefore(lo) && it.isBefore(hi) }
                }
                if (fails) {
                    badReads += 1
                    throw IllegalArgumentException("startTime must be before endTime.")
                }
            }
            val next = if (from + pageSize < all.size) (from + pageSize).toString() else null
            return RecordsPage(page, next)
        }
    }

    private class FakePoster : IntakePoster {
        val sent = mutableListOf<HcBatch>()
        val accepted = mutableListOf<HcBatch>()
        var respond: (HcBatch) -> PostResult = { PostResult.Ok("{}") }

        override suspend fun post(body: ByteArray): PostResult {
            val b = HcJson.decodeFromString(HcBatch.serializer(), body.decodeToString())
            sent += b
            val r = respond(b)
            if (r is PostResult.Ok) accepted += b
            return r
        }
    }

    private class MemState : HealthSyncState {
        val types = mutableMapOf<HcType, TypeSync>()
        var success: Instant? = null
        var reconcile: Instant? = null
        var reconcileRun: ReconcileRun? = null
        var error: String? = null
        var passPosted: Int? = null
        /** When set, the first nonzero setLastPassPosted throws this (Android stopping the job there). */
        var stopOnPassPosted: Exception? = null
        /** The Steps cursor as saved when stopOnPassPosted fired. */
        var cursorAtStop: Instant? = null

        fun ts(t: HcType) = types[t] ?: TypeSync()
        fun edit(t: HcType, f: (TypeSync) -> TypeSync) { types[t] = f(ts(t)) }
        fun token(t: HcType) = ts(t).changesToken
        fun pending(t: HcType) = ts(t).pendingToken
        fun cursor(t: HcType) = ts(t).backfillCursorMs?.let { Instant.ofEpochMilli(it) }
        fun done(t: HcType) = ts(t).backfillDone

        override suspend fun installId() = "install-1"
        override suspend fun typeSync(type: HcType) = ts(type)
        override suspend fun setTypeSync(type: HcType, value: TypeSync) { types[type] = value }
        override suspend fun lastSuccess() = success
        override suspend fun setLastSuccess(at: Instant) { success = at }
        override suspend fun lastReconcile() = reconcile
        override suspend fun setLastReconcile(at: Instant) { reconcile = at }
        override suspend fun reconcileRun() = reconcileRun
        override suspend fun setReconcileRun(run: ReconcileRun?) { reconcileRun = run }
        override suspend fun lastError() = error
        override suspend fun setLastError(error: String?) { this.error = error }
        override suspend fun lastPassPosted() = passPosted
        override suspend fun setLastPassPosted(count: Int) {
            stopOnPassPosted?.takeIf { count > 0 }?.let {
                stopOnPassPosted = null
                cursorAtStop = cursor(HcType.STEPS)
                throw it
            }
            passPosted = count
        }
    }

    // ---- helpers ----

    private val now: Instant = Instant.parse("2026-12-05T14:00:00Z")
    private var clockNow = now
    private var tick: Duration = Duration.ZERO

    private val source = FakeSource()
    private val poster = FakePoster()
    private val state = MemState()
    private var seq = 0

    private fun engine(
        pageSize: Int = 500,
        timeBox: Duration = Duration.ofMinutes(8),
        background: Boolean = false,
        maxBodyBytes: Int = HcContract.MAX_BODY_BYTES,
        targetRecords: Int = HcContract.TARGET_RECORDS,
    ) = HealthSyncEngine(
        source = source,
        poster = poster,
        state = state,
        device = DeviceInfo("SM-S928U1", 36, 2),
        background = background,
        maxBodyBytes = maxBodyBytes,
        targetRecords = targetRecords,
        clock = { val n = clockNow; clockNow = clockNow.plus(tick); n },
        newBatchId = { "batch-${++seq}" },
        timeBox = timeBox,
        pageSize = pageSize,
    )

    private fun steps(n: Int, start: Instant, count: Long = 100) = HcRecord(
        recordId = "id-$n",
        type = HcType.STEPS.wire,
        origin = "com.fitbit.FitbitMobile",
        lastModified = HcTime.format(start.plusSeconds(60)),
        start = HcTime.format(start),
        end = HcTime.format(start.plusSeconds(900)),
        startZoneOffsetS = -18000,
        endZoneOffsetS = -18000,
        record = HcPayload.steps(StepsPayload(count, HcMetadata())),
    )

    /** Only Steps permitted, backfill done, token t0, reconcile not due. */
    private fun steadySteps() {
        source.granted = setOf("READ_STEPS")
        state.edit(HcType.STEPS) { it.copy(backfillDone = true, backfillHistory = true) }
        state.edit(HcType.STEPS) { it.copy(changesToken = "t0") }
        state.reconcile = now
        state.success = now.minusSeconds(3600)
        state.edit(HcType.STEPS) { it.copy(watermarkMs = now.minusSeconds(3600).toEpochMilli()) }
    }

    private fun changesPage() = ChangesPage(
        upserts = listOf(steps(1, now.minusSeconds(1800))),
        deletions = listOf(HcDeletion("gone-1", "Steps")),
        nextToken = "t1",
        hasMore = false,
        tokenExpired = false,
    )

    // ---- token advance ----

    @Test
    fun tokenDoesNotAdvanceOn500() = runTest {
        steadySteps()
        source.changes["t0"] = changesPage()
        poster.respond = { PostResult.ServerError(500) }
        assertEquals(SyncOutcome.RETRY, engine().run())
        assertEquals("t0", state.token(HcType.STEPS))
        assertTrue(state.error!!.contains("500"))
    }

    @Test
    fun tokenDoesNotAdvanceOnNetworkError() = runTest {
        steadySteps()
        source.changes["t0"] = changesPage()
        poster.respond = { PostResult.NetworkError("ConnectException") }
        assertEquals(SyncOutcome.RETRY, engine().run())
        assertEquals("t0", state.token(HcType.STEPS))
    }

    @Test
    fun tokenDoesNotAdvanceOn401AndRunStops() = runTest {
        steadySteps()
        source.granted = setOf("READ_STEPS", "READ_WEIGHT")
        state.edit(HcType.WEIGHT) { it.copy(backfillDone = true, backfillHistory = true) }
        state.edit(HcType.WEIGHT) { it.copy(changesToken = "w0") }
        source.changes["t0"] = changesPage()
        poster.respond = { PostResult.Unauthorized }
        assertEquals(SyncOutcome.FAILED, engine().run())
        assertEquals("t0", state.token(HcType.STEPS))
        assertTrue(state.error!!.contains("401"))
        assertEquals(1, poster.sent.size)
        assertFalse(source.log.any { it.startsWith("changes:Weight") })
    }

    @Test
    fun tokenDoesNotAdvanceOn422() = runTest {
        steadySteps()
        source.changes["t0"] = changesPage()
        poster.respond = { PostResult.Invalid(422, "{\"error\":\"invalid\",\"detail\":\"bad\"}") }
        assertEquals(SyncOutcome.FAILED, engine().run())
        assertEquals("t0", state.token(HcType.STEPS))
        assertTrue(state.error!!.contains("422"))
        assertEquals(now.minusSeconds(3600), state.success)
    }

    @Test
    fun tokenAdvancesOn200() = runTest {
        steadySteps()
        state.error = "old trouble"
        source.changes["t0"] = changesPage()
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals("t1", state.token(HcType.STEPS))
        assertEquals(1, poster.accepted.size)
        val b = poster.accepted.single()
        assertEquals(HcContract.KIND_CHANGES, b.kind)
        assertEquals(listOf("id-1"), b.records.map { it.recordId })
        assertEquals(listOf(HcDeletion("gone-1", "Steps")), b.deletions)
        assertEquals("old trouble", b.status.lastError)
        assertEquals(listOf("READ_STEPS"), b.status.permissionsGranted)
        assertEquals(11, b.status.permissionsMissing.size)
        assertNull(state.error)
        assertEquals(now, state.success)
    }

    @Test
    fun changesLoopWhileHasMore() = runTest {
        steadySteps()
        source.changes["t0"] = changesPage().copy(hasMore = true)
        source.changes["t1"] = ChangesPage(listOf(steps(2, now.minusSeconds(900))), emptyList(), "t2", false, false)
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals("t2", state.token(HcType.STEPS))
        assertEquals(2, poster.accepted.size)
    }

    @Test
    fun quietRunPostsAHeartbeat() = runTest {
        steadySteps()
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(listOf(HcContract.KIND_HEARTBEAT), poster.accepted.map { it.kind })
        assertTrue(poster.accepted.single().records.isEmpty())
    }

    // ---- backfill ----

    @Test
    fun pendingTokenIsTakenFirstAndPromotedAfterBackfill() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        source.records.getValue(HcType.STEPS) += listOf(steps(1, now.minusSeconds(7200)), steps(2, now.minusSeconds(3600)))
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 1).run())
        val firstToken = source.log.indexOfFirst { it.startsWith("token:Steps") }
        val firstRead = source.log.indexOfFirst { it.startsWith("read:Steps") }
        assertTrue(firstToken in 0 until firstRead)
        assertEquals("tok-1", state.token(HcType.STEPS))
        assertNull(state.pending(HcType.STEPS))
        assertEquals(true, state.done(HcType.STEPS))
        assertEquals(listOf(HcContract.KIND_BACKFILL, HcContract.KIND_BACKFILL), poster.accepted.map { it.kind })
        assertEquals(Instant.EPOCH, source.reads.first().second)
        // backfill_done flips in the status once the type completes
        assertEquals(false, poster.accepted.first().status.backfillDone["Steps"])
    }

    @Test
    fun backfillResumesFromTheCursor() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        val t1 = now.minusSeconds(3 * 3600)
        val t2 = now.minusSeconds(2 * 3600)
        val t3 = now.minusSeconds(3600)
        source.records.getValue(HcType.STEPS) += listOf(steps(1, t1), steps(2, t2), steps(3, t3))
        var calls = 0
        poster.respond = { if (++calls <= 2) PostResult.Ok("{}") else PostResult.ServerError(503) }

        assertEquals(SyncOutcome.RETRY, engine(pageSize = 1).run())
        assertEquals(t2, state.cursor(HcType.STEPS))
        assertEquals("tok-1", state.pending(HcType.STEPS))
        assertNull(state.token(HcType.STEPS))
        assertFalse(state.done(HcType.STEPS))

        poster.respond = { PostResult.Ok("{}") }
        source.reads.clear()
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 1).run())
        assertEquals(t2, source.reads.first().second)
        // pending token reused, not replaced, on resume
        assertEquals(1, source.log.count { it.startsWith("token:Steps") })
        assertEquals("tok-1", state.token(HcType.STEPS))
        assertEquals(true, state.done(HcType.STEPS))
        assertEquals(listOf("id-2", "id-3"), poster.accepted.drop(2).flatMap { b -> b.records.map { it.recordId } })
    }

    @Test
    fun timeBoxStopsCleanlyAndAsksForAContinuation() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        for (i in 1..10) source.records.getValue(HcType.STEPS) += steps(i, now.minusSeconds(3600L * (11 - i)))
        tick = Duration.ofMinutes(1)
        assertEquals(SyncOutcome.CONTINUE, engine(pageSize = 1).run())
        assertFalse(state.done(HcType.STEPS))
        assertTrue(state.cursor(HcType.STEPS) != null)
        assertTrue(poster.accepted.size in 1..9)
    }

    // ---- expired token and reconcile ----

    @Test
    fun expiredTokenTriggersTheWindowReread() = runTest {
        steadySteps()
        val lastOk = now.minus(Duration.ofDays(40))
        state.edit(HcType.STEPS) { it.copy(watermarkMs = lastOk.toEpochMilli()) }
        source.changes["t0"] = ChangesPage(emptyList(), emptyList(), "t0", hasMore = false, tokenExpired = true)
        source.records.getValue(HcType.STEPS) += listOf(
            steps(1, now.minus(Duration.ofDays(60))),
            steps(2, now.minus(Duration.ofDays(45))),
            steps(3, now.minus(Duration.ofDays(1))),
        )
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        val tokenAt = source.log.indexOfFirst { it.startsWith("token:Steps") }
        val readAt = source.log.indexOfFirst { it.startsWith("read:Steps") }
        assertTrue(tokenAt in 0 until readAt)
        assertEquals(lastOk.minus(Duration.ofDays(7)), source.reads.single().second)
        assertEquals("tok-1", state.token(HcType.STEPS))
        assertNull(state.pending(HcType.STEPS))
        val b = poster.accepted.single()
        assertEquals(HcContract.KIND_RECONCILE, b.kind)
        assertEquals(listOf("id-2", "id-3"), b.records.map { it.recordId })
        // the replay ended: watermark moves to when the fresh token was taken
        assertEquals(now.toEpochMilli(), state.ts(HcType.STEPS).watermarkMs)
        assertNull(state.ts(HcType.STEPS).recoveryFromMs)
    }

    @Test
    fun dailyReconcileRereadsTheLast48Hours() = runTest {
        steadySteps()
        state.reconcile = now.minus(Duration.ofHours(25))
        source.records.getValue(HcType.STEPS) += listOf(
            steps(1, now.minus(Duration.ofHours(72))),
            steps(2, now.minus(Duration.ofHours(30))),
        )
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(now.minus(Duration.ofHours(48)), source.reads.single().second)
        // the quiet changes page is acknowledged by its heartbeat first
        assertEquals(listOf(HcContract.KIND_HEARTBEAT, HcContract.KIND_RECONCILE), poster.accepted.map { it.kind })
        assertEquals(listOf("id-2"), poster.accepted.last().records.map { it.recordId })
        assertTrue(state.reconcile!! >= now)
        assertNull(state.reconcileRun)
    }

    // ---- 413 ----

    @Test
    fun a413HalvesTheBatch() = runTest {
        steadySteps()
        val ups = (1..4).map { steps(it, now.minusSeconds(600L * it)) }
        source.changes["t0"] = ChangesPage(ups, emptyList(), "t1", false, false)
        poster.respond = { b -> if (b.records.size > 1) PostResult.TooLarge else PostResult.Ok("{}") }
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(listOf(4, 2, 1, 1, 2, 1, 1), poster.sent.map { it.records.size })
        assertEquals(setOf("id-1", "id-2", "id-3", "id-4"), poster.accepted.flatMap { b -> b.records.map { it.recordId } }.toSet())
        assertEquals(poster.sent.size, poster.sent.map { it.batchId }.toSet().size)
        assertEquals("t1", state.token(HcType.STEPS))
    }

    @Test
    fun batchesStayWithinTheRecordTarget() = runTest {
        steadySteps()
        val ups = (1..1203).map { steps(it, now.minusSeconds(it.toLong())) }
        source.changes["t0"] = ChangesPage(ups, emptyList(), "t1", false, false)
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(listOf(500, 500, 203), poster.accepted.map { it.records.size })
    }

    // ---- status first ----

    @Test
    fun noPermissionsGivesAHeartbeatOnly() = runTest {
        source.granted = emptySet()
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        val b = poster.sent.single()
        assertEquals(HcContract.KIND_HEARTBEAT, b.kind)
        assertTrue(b.records.isEmpty() && b.deletions.isEmpty())
        assertEquals(HcContract.ALL_PERMISSIONS, b.status.permissionsMissing)
        assertTrue(source.log.isEmpty())
        assertTrue(state.types.isEmpty())
    }

    @Test
    fun unavailableHealthConnectGivesAHeartbeatOnly() = runTest {
        source.sdk = HcContract.SDK_UNAVAILABLE
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        val b = poster.sent.single()
        assertEquals(HcContract.KIND_HEARTBEAT, b.kind)
        assertEquals("unavailable", b.status.hcSdkStatus)
        assertTrue(source.log.isEmpty())
    }

    @Test
    fun batchEnvelopeFollowsTheContract() = runTest {
        steadySteps()
        source.changes["t0"] = changesPage()
        engine().run()
        val b = poster.accepted.single()
        assertEquals("hc-intake/1", b.contract)
        assertEquals("install-1", b.device.installId)
        assertEquals(2, b.device.appVersionCode)
        assertEquals("2026-12-05T14:00:00.000Z", b.sentAt)
        assertEquals(JsonPrimitive(100L), (b.records.single().record as JsonObject)["count"])
    }

    // ---- finding 2: recovery window and resume checkpoint per type ----

    @Test
    fun recoveryCutByTheTimeBoxResumesItsFixedWindow() = runTest {
        steadySteps()
        val lastOk = now.minus(Duration.ofDays(40))
        state.edit(HcType.STEPS) { it.copy(watermarkMs = lastOk.toEpochMilli()) }
        source.changes["t0"] = ChangesPage(emptyList(), emptyList(), "t0", hasMore = false, tokenExpired = true)
        for (i in 1..10) source.records.getValue(HcType.STEPS) += steps(i, now.minus(Duration.ofDays(45L - 4 * i)))
        tick = Duration.ofMinutes(1)

        assertEquals(SyncOutcome.CONTINUE, engine(pageSize = 1).run())
        val mid = state.ts(HcType.STEPS)
        val windowFrom = lastOk.minus(Duration.ofDays(7))
        assertEquals(windowFrom.toEpochMilli(), mid.recoveryFromMs)
        assertNotNull(mid.recoveryCursorMs)
        assertEquals(lastOk.toEpochMilli(), mid.watermarkMs) // not moved mid-replay
        assertEquals("t0", mid.changesToken)
        assertEquals("tok-1", mid.pendingToken)
        // last success moved (a run did post), but the window did not follow it
        assertTrue(state.success!! > lastOk)
        val postedFirst = poster.accepted.flatMap { b -> b.records.map { it.recordId } }

        // Next run, much later: resumes at the cursor, same pending token, no new window.
        tick = Duration.ZERO
        clockNow = now.plus(Duration.ofHours(3))
        source.reads.clear()
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 1).run())
        assertEquals(Instant.ofEpochMilli(mid.recoveryCursorMs!!), source.reads.first().second)
        assertEquals(1, source.log.count { it.startsWith("token:Steps") })
        val end = state.ts(HcType.STEPS)
        assertEquals("tok-1", end.changesToken)
        assertNull(end.pendingToken)
        assertNull(end.recoveryFromMs)
        assertNull(end.recoveryCursorMs)
        assertEquals(mid.pendingTokenAtMs, end.watermarkMs)
        val all = (postedFirst + poster.accepted.flatMap { b -> b.records.map { it.recordId } }).toSet()
        assertEquals((1..10).map { "id-$it" }.toSet(), all)
    }

    @Test
    fun recoveryThatFailsKeepsTheOldWatermark() = runTest {
        steadySteps()
        val lastOk = now.minus(Duration.ofDays(20))
        state.edit(HcType.STEPS) { it.copy(watermarkMs = lastOk.toEpochMilli()) }
        source.changes["t0"] = ChangesPage(emptyList(), emptyList(), "t0", hasMore = false, tokenExpired = true)
        source.records.getValue(HcType.STEPS) += steps(1, now.minus(Duration.ofDays(10)))
        poster.respond = { PostResult.ServerError(503) }
        assertEquals(SyncOutcome.RETRY, engine().run())
        val ts = state.ts(HcType.STEPS)
        assertEquals(lastOk.toEpochMilli(), ts.watermarkMs)
        assertEquals(lastOk.minus(Duration.ofDays(7)).toEpochMilli(), ts.recoveryFromMs)
        assertEquals("t0", ts.changesToken)
    }

    // ---- finding 3: access level per backfill ----

    @Test
    fun historyGrantReopensALimitedBackfillFromTheEpoch() = runTest {
        source.granted = setOf("READ_STEPS")
        source.historyFloor = now.minus(Duration.ofDays(30))
        state.reconcile = now
        source.records.getValue(HcType.STEPS) += listOf(
            steps(1, now.minus(Duration.ofDays(200))),
            steps(2, now.minus(Duration.ofDays(2))),
        )
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(listOf("id-2"), poster.accepted.flatMap { b -> b.records.map { it.recordId } })
        assertEquals(false, state.ts(HcType.STEPS).backfillHistory)
        assertTrue(state.done(HcType.STEPS))

        // He grants history read later: the backfill reopens from the epoch.
        source.granted = setOf("READ_STEPS", HcContract.PERM_HISTORY)
        poster.accepted.clear()
        source.reads.clear()
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(Instant.EPOCH, source.reads.first().second)
        assertEquals(HcContract.KIND_BACKFILL, poster.accepted.first().kind)
        assertEquals(false, poster.accepted.first().status.backfillDone["Steps"])
        assertTrue(poster.accepted.flatMap { b -> b.records.map { it.recordId } }.contains("id-1"))
        assertEquals(true, state.ts(HcType.STEPS).backfillHistory)
        assertTrue(state.done(HcType.STEPS))
        // the live changes token was kept, not replaced
        assertEquals(1, source.log.count { it.startsWith("token:Steps") })
        assertEquals("tok-1", state.token(HcType.STEPS))

        // And it does not reopen again.
        source.reads.clear()
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertTrue(source.reads.none { it.second == Instant.EPOCH })
    }

    @Test
    fun historyLostMidBackfillMarksItLimited() = runTest {
        source.granted = setOf("READ_STEPS", HcContract.PERM_HISTORY)
        state.reconcile = now
        source.records.getValue(HcType.STEPS) += listOf(steps(1, now.minusSeconds(7200)), steps(2, now.minusSeconds(3600)))
        var calls = 0
        poster.respond = { if (++calls <= 1) PostResult.Ok("{}") else PostResult.ServerError(503) }
        assertEquals(SyncOutcome.RETRY, engine(pageSize = 1).run())
        assertEquals(true, state.ts(HcType.STEPS).backfillHistory)
        source.granted = setOf("READ_STEPS")
        poster.respond = { PostResult.Ok("{}") }
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 1).run())
        assertEquals(false, state.ts(HcType.STEPS).backfillHistory)
    }

    // ---- finding 4: background run without the background grant ----

    @Test
    fun backgroundRunWithoutTheGrantPostsStatusOnly() = runTest {
        steadySteps()
        state.reconcile = now.minus(Duration.ofDays(3)) // reconcile due, must not run
        source.changes["t0"] = changesPage()
        val before = state.ts(HcType.STEPS)
        assertEquals(SyncOutcome.SUCCESS, engine(background = true).run())
        val b = poster.sent.single()
        assertEquals(HcContract.KIND_HEARTBEAT, b.kind)
        assertFalse(b.status.backgroundRead)
        assertTrue(b.status.lastError!!.contains("background read not granted"))
        assertTrue(source.log.isEmpty())
        assertEquals(before, state.ts(HcType.STEPS))
        assertEquals(now.minus(Duration.ofDays(3)), state.reconcile)
        assertEquals(now.minusSeconds(3600), state.success)
        assertTrue(state.error!!.contains("background read not granted"))
    }

    @Test
    fun backgroundRunWithTheGrantReads() = runTest {
        steadySteps()
        source.granted = setOf("READ_STEPS", HcContract.PERM_BACKGROUND)
        source.changes["t0"] = changesPage()
        assertEquals(SyncOutcome.SUCCESS, engine(background = true).run())
        assertEquals("t1", state.token(HcType.STEPS))
    }

    @Test
    fun aRefusedReadIsReportedAndMovesNothing() = runTest {
        steadySteps()
        source.changes["t0"] = changesPage()
        source.refuse = SecurityException("Caller doesn't have READ_STEPS")
        assertEquals(SyncOutcome.FAILED, engine().run())
        val b = poster.sent.single()
        assertEquals(HcContract.KIND_HEARTBEAT, b.kind)
        assertTrue(b.status.lastError!!.contains("refused"))
        assertEquals("t0", state.token(HcType.STEPS))
        assertTrue(state.error!!.contains("refused"))
    }

    // ---- finding 5: deletions in an expiry gap are reported unresolved ----

    @Test
    fun expiredTokenReportsTheDeletionGap() = runTest {
        steadySteps()
        val lastOk = now.minus(Duration.ofDays(40))
        state.edit(HcType.STEPS) { it.copy(watermarkMs = lastOk.toEpochMilli()) }
        source.changes["t0"] = ChangesPage(emptyList(), emptyList(), "t0", hasMore = false, tokenExpired = true)
        source.records.getValue(HcType.STEPS) += steps(1, now.minus(Duration.ofDays(1)))
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        val gap = "${HcTime.format(lastOk)}/${HcTime.format(now)}"
        assertEquals(mapOf("Steps" to gap), poster.accepted.single().status.deletionsUnresolved)
        assertEquals(gap, state.ts(HcType.STEPS).deletionsUnresolved)

        // Still reported on later runs (nothing resolves it).
        poster.accepted.clear()
        clockNow = now.plus(Duration.ofHours(1))
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(mapOf("Steps" to gap), poster.accepted.single().status.deletionsUnresolved)
    }

    @Test
    fun noGapMeansTheStatusKeyIsAbsent() = runTest {
        steadySteps()
        val sent = mutableListOf<String>()
        val inner = poster
        val raw = IntakePoster { body -> sent += body.decodeToString(); inner.post(body) }
        HealthSyncEngine(
            source = source, poster = raw, state = state, device = DeviceInfo("m", 36, 2),
            clock = { now }, newBatchId = { "b" },
        ).run()
        assertFalse(sent.single().contains("deletions_unresolved"))
        assertFalse(sent.single().contains("upserts_unresolved"))
    }

    @Test
    fun gapsMergeToTheWidestSpan() {
        val a = Instant.parse("2026-10-01T00:00:00Z")
        val b = Instant.parse("2026-10-10T00:00:00Z")
        val c = Instant.parse("2026-11-01T00:00:00Z")
        val first = HealthSyncEngine.mergeGap(null, b, c)
        assertEquals("2026-10-10T00:00:00.000Z/2026-11-01T00:00:00.000Z", first)
        assertEquals("2026-10-01T00:00:00.000Z/2026-11-01T00:00:00.000Z", HealthSyncEngine.mergeGap(first, a, b))
    }

    // ---- finding 6: no checkpoint moves without a 200 ----

    @Test
    fun emptyChangesPageCommitsOnlyAfterItsHeartbeat() = runTest {
        steadySteps()
        source.changes["t0"] = ChangesPage(emptyList(), emptyList(), "t1", hasMore = false, tokenExpired = false)
        poster.respond = { PostResult.ServerError(503) }
        assertEquals(SyncOutcome.RETRY, engine().run())
        assertEquals(HcContract.KIND_HEARTBEAT, poster.sent.single().kind)
        assertEquals("t0", state.token(HcType.STEPS))

        poster.respond = { PostResult.Ok("{}") }
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals("t1", state.token(HcType.STEPS))
        assertEquals(listOf(HcContract.KIND_HEARTBEAT), poster.accepted.map { it.kind })
    }

    @Test
    fun emptyBackfillCompletesOnlyAfterAHeartbeat() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        poster.respond = { PostResult.ServerError(503) }
        assertEquals(SyncOutcome.RETRY, engine().run())
        assertFalse(state.done(HcType.STEPS))
        assertNull(state.token(HcType.STEPS))
        assertEquals("tok-1", state.pending(HcType.STEPS))

        poster.respond = { PostResult.Ok("{}") }
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertTrue(state.done(HcType.STEPS))
        assertEquals("tok-1", state.token(HcType.STEPS))
    }

    @Test
    fun aSingleton413IsAnErrorAndNothingAdvances() = runTest {
        steadySteps()
        source.changes["t0"] = ChangesPage(listOf(steps(7, now.minusSeconds(600))), emptyList(), "t1", false, false)
        poster.respond = { PostResult.TooLarge }
        assertEquals(SyncOutcome.FAILED, engine().run())
        assertEquals("t0", state.token(HcType.STEPS))
        assertTrue(state.error!!.contains("413"))
        assertTrue(state.error!!.contains("id-7"))
        assertTrue(poster.accepted.isEmpty())
    }

    private fun bigSteps(n: Int, start: Instant) = steps(n, start).copy(
        record = buildJsonObject {
            put("count", 1)
            put("pad", "x".repeat(5000))
            put("metadata", buildJsonObject { put("client_record_id", "c") })
        },
    )

    @Test
    fun anOverLimitSkipIsAcknowledgedBeforeTheTokenMoves() = runTest {
        steadySteps()
        source.changes["t0"] = ChangesPage(
            listOf(bigSteps(1, now.minusSeconds(1200)), steps(2, now.minusSeconds(600))),
            emptyList(), "t1", false, false,
        )
        assertEquals(SyncOutcome.SUCCESS, engine(maxBodyBytes = 3000).run())
        assertEquals(listOf(HcContract.KIND_HEARTBEAT, HcContract.KIND_CHANGES), poster.accepted.map { it.kind })
        assertTrue(poster.accepted.first().status.lastError!!.contains("skipped 1"))
        assertEquals(listOf("id-2"), poster.accepted[1].records.map { it.recordId })
        assertEquals("t1", state.token(HcType.STEPS))
        assertTrue(state.error!!.contains("skipped 1"))
    }

    @Test
    fun anOverLimitSkipWithoutAnAckMovesNothing() = runTest {
        steadySteps()
        source.changes["t0"] = ChangesPage(listOf(bigSteps(1, now.minusSeconds(1200))), emptyList(), "t1", false, false)
        poster.respond = { PostResult.ServerError(502) }
        assertEquals(SyncOutcome.RETRY, engine(maxBodyBytes = 3000).run())
        assertEquals(HcContract.KIND_HEARTBEAT, poster.sent.single().kind)
        assertEquals("t0", state.token(HcType.STEPS))
    }

    // ---- round 2 ----

    @Test
    fun historyRevokedAfterBackfillReopensOnRegrant() = runTest {
        steadySteps()
        // History read revoked: the changes run is recorded as limited.
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(false, state.ts(HcType.STEPS).backfillHistory)
        assertTrue(state.done(HcType.STEPS))

        // Granted again: the backfill reopens from the epoch and keeps the live token.
        source.granted = setOf("READ_STEPS", HcContract.PERM_HISTORY)
        source.records.getValue(HcType.STEPS) += steps(1, now.minus(Duration.ofDays(300)))
        poster.accepted.clear()
        source.reads.clear()
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(Instant.EPOCH, source.reads.first().second)
        assertEquals(HcContract.KIND_BACKFILL, poster.accepted.first().kind)
        assertEquals(listOf("id-1"), poster.accepted.first().records.map { it.recordId })
        assertEquals(true, state.ts(HcType.STEPS).backfillHistory)
        assertTrue(state.done(HcType.STEPS))
        assertEquals("t0", state.token(HcType.STEPS))
        assertTrue(source.log.none { it.startsWith("token:Steps") })
    }

    @Test
    fun expiredTokenAlsoReportsTheUpsertGap() = runTest {
        steadySteps()
        val lastOk = now.minus(Duration.ofDays(40))
        state.edit(HcType.STEPS) { it.copy(watermarkMs = lastOk.toEpochMilli()) }
        source.changes["t0"] = ChangesPage(emptyList(), emptyList(), "t0", hasMore = false, tokenExpired = true)
        // An import dated long before the gap: neither replayed nor in the fresh token.
        source.records.getValue(HcType.STEPS) += steps(1, now.minus(Duration.ofDays(400)))
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        // no full-history replay: only the fixed window is read
        assertEquals(lastOk.minus(Duration.ofDays(7)), source.reads.single().second)
        val gap = "${HcTime.format(lastOk)}/${HcTime.format(now)}"
        val status = poster.accepted.last().status
        assertEquals(mapOf("Steps" to gap), status.upsertsUnresolved)
        assertEquals(mapOf("Steps" to gap), status.deletionsUnresolved)
        assertEquals(gap, state.ts(HcType.STEPS).upsertsUnresolved)

        // Kept on later runs.
        poster.accepted.clear()
        clockNow = now.plus(Duration.ofHours(1))
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(mapOf("Steps" to gap), poster.accepted.single().status.upsertsUnresolved)
    }

    @Test
    fun emptyFinalPageWithTheSameTokenMovesNothingWithoutAnAck() = runTest {
        steadySteps()
        val before = state.ts(HcType.STEPS).watermarkMs
        poster.respond = { PostResult.ServerError(503) }
        assertEquals(SyncOutcome.RETRY, engine().run())
        assertEquals(HcContract.KIND_HEARTBEAT, poster.sent.single().kind)
        assertEquals("t0", state.token(HcType.STEPS))
        assertEquals(before, state.ts(HcType.STEPS).watermarkMs)

        poster.respond = { PostResult.Ok("{}") }
        clockNow = now.plusSeconds(60)
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(now.plusSeconds(60).toEpochMilli(), state.ts(HcType.STEPS).watermarkMs)
        assertEquals(listOf(HcContract.KIND_HEARTBEAT), poster.accepted.map { it.kind })
    }

    @Test
    fun reconcileCutShortContinuesWithTheSameCutoff() = runTest {
        steadySteps()
        state.reconcile = now.minus(Duration.ofDays(2))
        for (i in 0 until 10) source.records.getValue(HcType.STEPS) += steps(i, now.minus(Duration.ofHours(47L - 4 * i)))
        tick = Duration.ofMinutes(1)

        assertEquals(SyncOutcome.CONTINUE, engine(pageSize = 1).run())
        val mid = state.reconcileRun!!
        assertEquals(now.minus(Duration.ofDays(2)), state.reconcile) // not moved yet
        assertNotNull(mid.cursorMs)
        assertEquals("Steps", mid.cursorType)
        val postedFirst = poster.accepted.filter { it.kind == HcContract.KIND_RECONCILE }.flatMap { b -> b.records.map { it.recordId } }
        assertTrue(postedFirst.size in 1..9)

        // Next run, later: same window, from the cursor, then done.
        tick = Duration.ZERO
        clockNow = now.plus(Duration.ofHours(3))
        source.reads.clear()
        poster.accepted.clear()
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 1).run())
        val read = source.reads.first()
        assertEquals(Instant.ofEpochMilli(mid.cursorMs!!), read.second)
        assertEquals(Instant.ofEpochMilli(mid.toMs), read.third)
        assertNull(state.reconcileRun)
        assertEquals(Instant.ofEpochMilli(mid.toMs), state.reconcile)
        val postedSecond = poster.accepted.filter { it.kind == HcContract.KIND_RECONCILE }.flatMap { b -> b.records.map { it.recordId } }
        assertEquals((0 until 10).map { "id-$it" }.toSet(), (postedFirst + postedSecond).toSet())
    }

    @Test
    fun rateLimitDuringBackfillRetriesFromTheCheckpoint() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        val t1 = now.minusSeconds(3 * 3600)
        val t2 = now.minusSeconds(2 * 3600)
        source.records.getValue(HcType.STEPS) += listOf(steps(1, t1), steps(2, t2), steps(3, now.minusSeconds(3600)))
        // What the Jetpack client throws on Android 14+ for a quota hit, as mapped by the source.
        val platform = IllegalStateException(RuntimeException("API call quota exceeded, availableQuota: 0.5"))
        assertTrue(HealthConnectSource.isRateLimit(platform))
        assertFalse(HealthConnectSource.isRateLimit(IllegalStateException("record type not supported")))
        source.failReadAt = 2
        source.failWith = HealthSourceTransientException("Health Connect rate limit: ${platform.message}", platform)

        assertEquals(SyncOutcome.RETRY, engine(pageSize = 1).run())
        assertEquals(t1, state.cursor(HcType.STEPS))
        assertEquals("tok-1", state.pending(HcType.STEPS))
        assertFalse(state.done(HcType.STEPS))
        assertTrue(state.error!!.contains("rate limit"))

        source.reads.clear()
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 1).run())
        assertEquals(t1, source.reads.first().second)
        assertTrue(state.done(HcType.STEPS))
        assertEquals("tok-1", state.token(HcType.STEPS))
    }

    // ---- card fixes 2026-12-04 ----

    @Test
    fun aStalePermissionErrorIsDroppedOnceReadsAreGranted() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        state.error = "no Health Connect read permission granted"
        source.records.getValue(HcType.STEPS) += listOf(steps(1, now.minusSeconds(7200)), steps(2, now.minusSeconds(3600)))
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 1).run())
        assertTrue(poster.accepted.isNotEmpty())
        assertNull(poster.accepted.first().status.lastError)
        assertTrue(poster.accepted.all { it.status.lastError == null })
        assertNull(state.error)
    }

    @Test
    fun everyEnginePermissionErrorIsDroppedWithAllGranted() = runTest {
        for (old in listOf(
            "no Health Connect read permission granted",
            "background read not granted; scheduled sync read nothing",
            "Health Connect refused a read: Caller doesn't have READ_STEPS",
            "Health Connect is unavailable",
        )) {
            poster.accepted.clear()
            state.error = old
            steadySteps()
            source.granted = HcContract.ALL_PERMISSIONS.toSet()
            assertEquals(SyncOutcome.SUCCESS, engine(background = true).run())
            assertNull(old, poster.accepted.first().status.lastError)
            assertNull(old, state.error)
        }
    }

    @Test
    fun aStalePermissionErrorIsDroppedEvenIfThePassIsStopped() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        state.error = "no Health Connect read permission granted"
        source.records.getValue(HcType.STEPS) += listOf(steps(1, now.minusSeconds(7200)), steps(2, now.minusSeconds(3600)))
        source.failReadAt = 2
        source.failWith = CancellationException("stopped by the system")
        try {
            engine(pageSize = 1).run()
            throw AssertionError("expected the cancellation to propagate")
        } catch (e: CancellationException) {
            // expected
        }
        assertNull(poster.accepted.single().status.lastError)
        assertNull(state.error)
    }

    @Test
    fun otherPriorErrorsStillRideTheRun() = runTest {
        steadySteps()
        state.error = "intake server error (503)"
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals("intake server error (503)", poster.accepted.single().status.lastError)
        assertNull(state.error)
    }

    @Test
    fun aPermissionErrorStaysWhileReadsAreStillRefused() = runTest {
        steadySteps()
        state.error = "no Health Connect read permission granted"
        // Background run without the background grant: nothing is read, the note stands.
        assertEquals(SyncOutcome.SUCCESS, engine(background = true).run())
        val err = poster.sent.single().status.lastError!!
        assertTrue(err.contains("background read not granted"))
        assertTrue(err.contains("no Health Connect read permission granted"))
    }

    @Test
    fun recordsPostedThisPassAreCounted() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        state.passPosted = 99
        source.records.getValue(HcType.STEPS) += (1..3).map { steps(it, now.minusSeconds(3600L * it)) }
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 2).run())
        assertEquals(3, state.passPosted)

        // A quiet pass resets the count.
        assertEquals(SyncOutcome.SUCCESS, engine().run())
        assertEquals(0, state.passPosted)
    }

    @Test
    fun aBackfillStoppedByAndroidResumesFromItsCursor() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        val t1 = now.minusSeconds(3 * 3600)
        val t2 = now.minusSeconds(2 * 3600)
        val t3 = now.minusSeconds(3600)
        source.records.getValue(HcType.STEPS) += listOf(steps(1, t1), steps(2, t2), steps(3, t3))
        // WorkManager stops the job (onStopJob) after the first chunk was acknowledged.
        source.failReadAt = 2
        source.failWith = CancellationException("WorkerWrapper interrupted, reason: 11")

        var cancelled = false
        try {
            engine(pageSize = 1).run()
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(listOf("id-1"), poster.accepted.flatMap { b -> b.records.map { it.recordId } })
        assertEquals(t1, state.cursor(HcType.STEPS))
        assertEquals("tok-1", state.pending(HcType.STEPS))
        assertFalse(state.done(HcType.STEPS))
        assertEquals(1, state.passPosted)
        val postedFirst = poster.accepted.flatMap { b -> b.records.map { it.recordId } }

        // Next run: from the saved cursor, never from the epoch, same pending token.
        source.failReadAt = 0
        source.reads.clear()
        poster.accepted.clear()
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 1).run())
        assertEquals(t1, source.reads.first().second)
        assertTrue(source.reads.none { it.second == Instant.EPOCH })
        assertEquals(1, source.log.count { it.startsWith("token:Steps") })
        assertTrue(state.done(HcType.STEPS))
        assertEquals("tok-1", state.token(HcType.STEPS))
        val postedSecond = poster.accepted.flatMap { b -> b.records.map { it.recordId } }
        // The cursor is the start of the last acknowledged record and the re-read
        // is inclusive, so id-1 is read and posted again (intended overlap: records
        // sharing that start time are never skipped; the intake dedupes by id).
        assertEquals(listOf("id-1"), postedFirst)
        assertEquals(listOf("id-1", "id-2", "id-3"), postedSecond)
        assertEquals(
            listOf(
                "read:Steps:${HcTime.format(t1)}:-",
                "read:Steps:${HcTime.format(t1)}:1",
                "read:Steps:${HcTime.format(t1)}:2",
            ),
            source.log.filter { it.startsWith("read:") }.drop(2),
        )
    }

    @Test
    fun aStopRightAfterAnAckFindsTheCursorAlreadySaved() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        val t1 = now.minusSeconds(3 * 3600)
        val t2 = now.minusSeconds(2 * 3600)
        val t3 = now.minusSeconds(3600)
        source.records.getValue(HcType.STEPS) += listOf(steps(1, t1), steps(2, t2), steps(3, t3))
        // Android stops the job at the first state write after the first chunk
        // (id-1, id-2) is acknowledged: that write must come after the cursor save.
        state.stopOnPassPosted = CancellationException("WorkerWrapper interrupted, reason: 11")

        var cancelled = false
        try {
            engine(targetRecords = 2).run()
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(listOf("id-1", "id-2"), poster.accepted.flatMap { b -> b.records.map { it.recordId } })
        assertEquals(t2, state.cursorAtStop)
        assertEquals(t2, state.cursor(HcType.STEPS))
        assertFalse(state.done(HcType.STEPS))

        // Next run resumes at the cursor: id-1 is not posted again (id-2 is the boundary overlap).
        poster.accepted.clear()
        source.reads.clear()
        assertEquals(SyncOutcome.SUCCESS, engine(targetRecords = 2).run())
        assertEquals(t2, source.reads.single().second)
        assertEquals(listOf("id-2", "id-3"), poster.accepted.flatMap { b -> b.records.map { it.recordId } })
        assertTrue(state.done(HcType.STEPS))
        assertEquals(2, state.passPosted)
    }

    // ---- bad-record skip 2026-12-04 ----

    private val unreadableNote = "skipped 1 unreadable record window(s) (IllegalArgumentException: startTime must be before endTime.)"

    private fun postedIds() = poster.accepted.flatMap { b -> b.records.map { it.recordId } }.toSet()

    /** The skip heartbeat comes before any record past the bad instant, and nothing past it before. */
    private fun assertSkipAckedBeforePassing(bad: Instant, note: String = "unreadable record window") {
        val firstNote = poster.accepted.indexOfFirst { it.status.lastError?.contains(note) == true }
        assertTrue("no acknowledged batch carries the skip", firstNote >= 0)
        assertEquals(HcContract.KIND_HEARTBEAT, poster.accepted[firstNote].kind)
        val before = poster.accepted.take(firstNote).flatMap { it.records }
        assertTrue(before.none { HcTime.parse(it.start).isAfter(bad) })
    }

    @Test
    fun aBadRecordMidBackfillIsSkippedAndTheBackfillFinishes() = runTest {
        state.reconcile = now
        val base = now.minus(Duration.ofDays(180))
        for (i in 1..25) source.records.getValue(HcType.STEPS) += steps(i, base.plus(Duration.ofHours(i.toLong())))
        // Between id-12 and id-13, at an odd millisecond.
        val bad = base.plus(Duration.ofHours(12)).plusSeconds(420).plusMillis(123)
        source.badInstants[HcType.STEPS] = mutableListOf(bad)

        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 5).run())

        assertTrue(HcType.entries.all { state.done(it) })
        assertEquals((1..25).map { "id-$it" }.toSet(), postedIds())
        assertSkipAckedBeforePassing(bad)
        assertTrue(poster.accepted.any { it.status.lastError == unreadableNote })
        assertEquals(unreadableNote, state.error)
        // Narrowed to the 1 ms that holds the bad record; never an empty window.
        assertTrue(source.reads.any { it.first == HcType.STEPS && it.second == bad && it.third == bad.plusMillis(1) })
        assertEquals(0, source.invertedReads)
        // Other types read once each, no bisect.
        for (t in HcType.entries - HcType.STEPS) assertEquals(1, source.reads.count { it.first == t })
        assertEquals("tok-1", state.token(HcType.STEPS))
    }

    @Test
    fun aBadRecordFailingOnlyItsPageKeepsTheEarlierPages() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        source.badFailsPageOnly = true
        val base = now.minus(Duration.ofDays(30))
        for (i in 1..20) source.records.getValue(HcType.STEPS) += steps(i, base.plus(Duration.ofHours(i.toLong())))
        val bad = base.plus(Duration.ofHours(14)).plusSeconds(1)
        source.badInstants[HcType.STEPS] = mutableListOf(bad)

        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 3).run())
        assertTrue(state.done(HcType.STEPS))
        assertEquals((1..20).map { "id-$it" }.toSet(), postedIds())
        assertSkipAckedBeforePassing(bad)
        assertEquals(unreadableNote, state.error)
        // The bisect restarts at the last acknowledged record, not at the epoch.
        assertTrue(source.reads.drop(1).all { it.second >= base })
        assertEquals(0, source.invertedReads)
    }

    @Test
    fun twoBadRecordsInOneTypeAreBothSkipped() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        val base = now.minus(Duration.ofDays(90))
        for (i in 1..30) source.records.getValue(HcType.STEPS) += steps(i, base.plus(Duration.ofHours(i.toLong())))
        val bad1 = base.plus(Duration.ofHours(5)).plusMillis(1)
        val bad2 = base.plus(Duration.ofHours(22)).plusSeconds(30)
        source.badInstants[HcType.STEPS] = mutableListOf(bad1, bad2)

        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 4).run())
        assertTrue(state.done(HcType.STEPS))
        assertEquals((1..30).map { "id-$it" }.toSet(), postedIds())
        assertEquals(
            "skipped 2 unreadable record window(s) (IllegalArgumentException: startTime must be before endTime.)",
            state.error,
        )
        assertSkipAckedBeforePassing(bad1)
        assertEquals(0, source.invertedReads)
    }

    @Test
    fun aBadRecordAtARecordsOwnStartSkipsOnlyThatMillisecond() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        val base = now.minus(Duration.ofDays(10))
        for (i in 1..6) source.records.getValue(HcType.STEPS) += steps(i, base.plus(Duration.ofHours(i.toLong())))
        // Same instant as id-3: only that millisecond can be skipped.
        val bad = base.plus(Duration.ofHours(3))
        source.badInstants[HcType.STEPS] = mutableListOf(bad)
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 2).run())
        assertTrue(state.done(HcType.STEPS))
        assertEquals(setOf("id-1", "id-2", "id-4", "id-5", "id-6"), postedIds())
        assertEquals(unreadableNote, state.error)
        assertEquals(0, source.invertedReads)
    }

    @Test
    fun aSkipWithoutAnAckDoesNotMoveTheCursorPastIt() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        val base = now.minus(Duration.ofDays(10))
        for (i in 1..6) source.records.getValue(HcType.STEPS) += steps(i, base.plus(Duration.ofHours(i.toLong())))
        val bad = base.plus(Duration.ofHours(3)).plusSeconds(10)
        source.badInstants[HcType.STEPS] = mutableListOf(bad)
        poster.respond = { b ->
            if (b.status.lastError?.contains("unreadable") == true) PostResult.ServerError(503) else PostResult.Ok("{}")
        }
        assertEquals(SyncOutcome.RETRY, engine(pageSize = 2).run())
        assertFalse(state.done(HcType.STEPS))
        // At most at the bad record (a read from there still holds it), never past it.
        assertFalse(state.cursor(HcType.STEPS)!!.isAfter(bad))

        poster.respond = { PostResult.Ok("{}") }
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 2).run())
        assertTrue(state.done(HcType.STEPS))
        assertEquals((1..6).map { "id-$it" }.toSet(), postedIds())
    }

    @Test
    fun aTimeBoxMidBisectResumesFromTheSavedCursor() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        val base = now.minus(Duration.ofDays(180))
        for (i in 1..12) source.records.getValue(HcType.STEPS) += steps(i, base.plus(Duration.ofDays(i.toLong() * 10)))
        val bad = base.plus(Duration.ofDays(65)).plusMillis(7)
        source.badInstants[HcType.STEPS] = mutableListOf(bad)
        // About 100 clock reads per pass: less than the ~80-read gallop and halving
        // from the epoch plus the posts, so the bisect spans several passes.
        tick = Duration.ofSeconds(5)

        var runs = 0
        var outcome: SyncOutcome
        val cursors = mutableListOf<Instant?>()
        do {
            outcome = engine(pageSize = 2).run()
            cursors += state.cursor(HcType.STEPS)
            runs += 1
        } while (outcome == SyncOutcome.CONTINUE && runs < 200)
        assertEquals("runs=$runs cursors=$cursors", SyncOutcome.SUCCESS, outcome)
        assertTrue("runs=$runs", runs >= 2)
        assertTrue(state.done(HcType.STEPS))
        assertEquals((1..12).map { "id-$it" }.toSet(), postedIds())
        // The cursor never moved backward across the continuations.
        val seen = cursors.dropLast(1).filterNotNull()
        assertEquals(seen.sorted(), seen)
        assertTrue(poster.accepted.any { it.status.lastError?.contains("unreadable record window") == true })
        assertEquals(0, source.invertedReads)
    }

    @Test
    fun aBadRecordInARecoveryReplayIsSkipped() = runTest {
        steadySteps()
        val lastOk = now.minus(Duration.ofDays(20))
        state.edit(HcType.STEPS) { it.copy(watermarkMs = lastOk.toEpochMilli()) }
        source.changes["t0"] = ChangesPage(emptyList(), emptyList(), "t0", hasMore = false, tokenExpired = true)
        for (i in 1..10) source.records.getValue(HcType.STEPS) += steps(i, now.minus(Duration.ofDays(21L - 2 * i)))
        val bad = now.minus(Duration.ofDays(10)).plusMillis(500)
        source.badInstants[HcType.STEPS] = mutableListOf(bad)

        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 3).run())
        val ts = state.ts(HcType.STEPS)
        assertNull(ts.recoveryFromMs)
        assertNull(ts.recoveryCursorMs)
        assertEquals("tok-1", ts.changesToken)
        assertEquals((1..10).map { "id-$it" }.toSet(), postedIds())
        assertSkipAckedBeforePassing(bad)
        assertEquals(unreadableNote, state.error)
        assertEquals(0, source.invertedReads)
    }

    @Test
    fun aBadRecordInTheReconcileIsSkipped() = runTest {
        steadySteps()
        state.reconcile = now.minus(Duration.ofHours(25))
        for (i in 0 until 12) source.records.getValue(HcType.STEPS) += steps(i, now.minus(Duration.ofHours(46L - 3 * i)))
        val bad = now.minus(Duration.ofHours(20)).plusMillis(3)
        source.badInstants[HcType.STEPS] = mutableListOf(bad)

        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 4).run())
        assertNull(state.reconcileRun)
        assertTrue(state.reconcile!! >= now)
        assertEquals((0 until 12).map { "id-$it" }.toSet(), postedIds())
        assertSkipAckedBeforePassing(bad)
        assertEquals(unreadableNote, state.error)
        assertEquals(0, source.invertedReads)
    }

    @Test
    fun anErrorAfterProgressIsReportedAndContinues() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        val t1 = now.minusSeconds(3 * 3600)
        val t2 = now.minusSeconds(2 * 3600)
        source.records.getValue(HcType.STEPS) += listOf(steps(1, t1), steps(2, t2), steps(3, now.minusSeconds(3600)))
        source.failReadAt = 3
        source.failWith = IllegalStateException("provider went away")

        assertEquals(SyncOutcome.CONTINUE, engine(pageSize = 1).run())
        assertEquals(t2, state.cursor(HcType.STEPS))
        val last = poster.accepted.last()
        assertEquals(HcContract.KIND_HEARTBEAT, last.kind)
        assertEquals("IllegalStateException: provider went away", last.status.lastError)
        assertEquals("IllegalStateException: provider went away", state.error)

        // The continuation fails at the same spot: no progress, so no further continuation.
        source.failReadAt = 0
        source.refuse = IllegalStateException("provider went away")
        poster.accepted.clear()
        assertEquals(SyncOutcome.FAILED, engine(pageSize = 1).run())
        assertEquals(t2, state.cursor(HcType.STEPS))
        assertTrue(poster.accepted.single().status.lastError!!.contains("IllegalStateException: provider went away"))
    }

    @Test
    fun anErrorWithoutProgressIsReportedAndFails() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        source.records.getValue(HcType.STEPS) += steps(1, now.minusSeconds(3600))
        source.failReadAt = 1
        source.failWith = IllegalStateException("provider went away")
        assertEquals(SyncOutcome.FAILED, engine().run())
        val b = poster.sent.single()
        assertEquals(HcContract.KIND_HEARTBEAT, b.kind)
        assertEquals("IllegalStateException: provider went away", b.status.lastError)
        assertEquals("IllegalStateException: provider went away", state.error)
        assertFalse(state.done(HcType.STEPS))
    }

    @Test
    fun anUnreadableChangesFeedReopensTheBackfillAndOtherTypesGoOn() = runTest {
        steadySteps()
        source.granted = setOf("READ_STEPS", "READ_WEIGHT")
        state.edit(HcType.WEIGHT) { it.copy(backfillDone = true, backfillHistory = true, changesToken = "w0") }
        val w = steps(99, now.minusSeconds(600)).copy(recordId = "w-1", type = HcType.WEIGHT.wire)
        source.changes["w0"] = ChangesPage(listOf(w), emptyList(), "w1", hasMore = false, tokenExpired = false)
        val lastOk = now.minus(Duration.ofDays(20))
        // A stale backfill cursor must not survive the reopen: it starts at the epoch.
        state.edit(HcType.STEPS) { it.copy(watermarkMs = lastOk.toEpochMilli(), backfillCursorMs = 12345L) }
        // A changed Steps record the client cannot load: getChanges on t0 throws every time.
        source.badTokens += "t0"
        for (i in 1..10) source.records.getValue(HcType.STEPS) += steps(i, now.minus(Duration.ofDays(21L - 2 * i)))
        // A valid record dated a year before the watermark, written after t0 was taken:
        // the old feed would have shown it, a watermark replay would not reach it.
        val old = steps(500, lastOk.minus(Duration.ofDays(365))).copy(recordId = "old-1")
        source.records.getValue(HcType.STEPS) += old
        val bad = now.minus(Duration.ofDays(10)).plusMillis(500)
        source.badInstants[HcType.STEPS] = mutableListOf(bad)

        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 3).run())
        val ts = state.ts(HcType.STEPS)
        assertTrue(ts.backfillDone)
        assertNull(ts.backfillCursorMs)
        assertNull(ts.recoveryFromMs)
        assertNull(ts.recoveryCursorMs)
        assertNull(ts.pendingToken)
        // The fresh token, taken before any read, replaced the poisoned one.
        assertEquals("tok-1", ts.changesToken)
        assertEquals(now.toEpochMilli(), ts.watermarkMs)
        assertTrue(source.log.indexOf("token:Steps:tok-1") < source.log.indexOfFirst { it.startsWith("read:Steps") })
        // Read again from the epoch, so the year-old record is posted.
        assertEquals(Instant.EPOCH, source.reads.first { it.first == HcType.STEPS }.second)
        assertEquals((1..10).map { "id-$it" }.toSet() + "old-1" + "w-1", postedIds())
        // Deletions in the discarded feed are reported; upserts are all re-read.
        val gap = HealthSyncEngine.mergeGap(null, lastOk, now)
        assertEquals(gap, ts.deletionsUnresolved)
        assertNull(ts.upsertsUnresolved)
        assertTrue(poster.accepted.any { it.status.deletionsUnresolved["Steps"] == gap })
        assertTrue(poster.accepted.none { it.status.upsertsUnresolved.containsKey("Steps") })
        // The bad window was skipped once.
        assertSkipAckedBeforePassing(bad)
        // The other type ran in the same pass.
        assertEquals("w1", state.token(HcType.WEIGHT))
        val note = "changes feed unreadable for Steps; re-reading from the epoch"
        assertEquals("$note; $unreadableNote", state.error)
        assertTrue(poster.accepted.any { it.status.lastError?.contains(note) == true })
        assertEquals(0, source.invertedReads)

        // The next pass reads the new token and leaves the bad one alone.
        assertEquals(SyncOutcome.SUCCESS, engine(pageSize = 3).run())
        assertTrue(source.log.last { it.startsWith("changes:Steps") } == "changes:Steps:tok-1")
        assertEquals(1, source.log.count { it == "changes:Steps:t0" })
        assertNull(state.error)
    }

    @Test
    fun anUnreadableChangesFeedCutByTheTimeBoxContinuesTheBackfill() = runTest {
        steadySteps()
        source.badTokens += "t0"
        val base = now.minus(Duration.ofDays(400))
        for (i in 1..12) source.records.getValue(HcType.STEPS) += steps(i, base.plus(Duration.ofDays(i.toLong() * 30)))
        tick = Duration.ofSeconds(60)

        var runs = 0
        var outcome: SyncOutcome
        do {
            outcome = engine(pageSize = 2).run()
            runs += 1
        } while (outcome == SyncOutcome.CONTINUE && runs < 50)
        assertEquals(SyncOutcome.SUCCESS, outcome)
        assertTrue("runs=$runs", runs >= 2)
        assertTrue(state.done(HcType.STEPS))
        assertEquals("tok-1", state.token(HcType.STEPS))
        assertEquals((1..12).map { "id-$it" }.toSet(), postedIds())
        // The poisoned token was read once; later passes resumed the backfill.
        assertEquals(1, source.log.count { it == "changes:Steps:t0" })
    }

    @Test
    fun aQuietFlushDoesNotKeepAFailingReconcileContinuing() = runTest {
        steadySteps()
        // Every pass moves the quiet type's watermark (the clock ticks).
        tick = Duration.ofSeconds(1)
        state.reconcile = now.minus(Duration.ofHours(25))
        source.records.getValue(HcType.STEPS) += steps(1, now.minusSeconds(7200))
        source.failAllReads = IllegalStateException("provider went away")

        val outcomes = mutableListOf<SyncOutcome>()
        val watermarks = mutableListOf<Long?>()
        repeat(4) {
            outcomes += engine().run()
            watermarks += state.ts(HcType.STEPS).watermarkMs
        }
        // The flush moved the watermark every pass ...
        assertEquals(watermarks.distinct(), watermarks)
        // ... but only the pass that created the reconcile run counts as progress.
        assertEquals(
            listOf(SyncOutcome.CONTINUE, SyncOutcome.FAILED, SyncOutcome.FAILED, SyncOutcome.FAILED),
            outcomes,
        )
        assertNotNull(state.reconcileRun)
        assertEquals("IllegalStateException: provider went away", state.error)
    }

    @Test
    fun anErrorIsSavedBeforeTheHeartbeatThatCarriesIt() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        source.records.getValue(HcType.STEPS) += steps(1, now.minusSeconds(3600))
        source.failReadAt = 1
        source.failWith = IllegalStateException("provider went away")
        // Android stops the job during the status post.
        poster.respond = { throw CancellationException("job stopped") }
        var cancelled = false
        try {
            engine().run()
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals("IllegalStateException: provider went away", state.error)
    }

    @Test
    fun anErrorReportLostToA503Retries() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        source.records.getValue(HcType.STEPS) += steps(1, now.minusSeconds(3600))
        source.failReadAt = 1
        source.failWith = IllegalStateException("provider went away")
        poster.respond = { PostResult.ServerError(503) }
        assertEquals(SyncOutcome.RETRY, engine().run())
        val b = poster.sent.single()
        assertEquals(HcContract.KIND_HEARTBEAT, b.kind)
        assertTrue(poster.accepted.isEmpty())
        // Saved on the phone before the post.
        assertEquals("IllegalStateException: provider went away", state.error)
        assertFalse(state.done(HcType.STEPS))
    }

    @Test
    fun anAcknowledgedOrRefusedErrorReportFails() = runTest {
        source.granted = setOf("READ_STEPS")
        state.reconcile = now
        source.records.getValue(HcType.STEPS) += steps(1, now.minusSeconds(3600))
        source.failWith = IllegalStateException("provider went away")

        // Acknowledged: the server has the error, nothing to retry.
        source.failReadAt = 1
        assertEquals(SyncOutcome.FAILED, engine().run())
        assertEquals(1, poster.accepted.size)

        // Refused for good (401): a retry would only fail again.
        source.failReadAt = 0
        source.refuse = IllegalStateException("provider went away")
        poster.respond = { PostResult.Unauthorized }
        assertEquals(SyncOutcome.FAILED, engine().run())
        assertEquals("IllegalStateException: provider went away", state.error)
    }
}
