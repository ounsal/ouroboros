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
            if (++readCalls == failReadAt) throw failWith!!
            if (pageToken == null) reads += Triple(type, start, end)
            val floor = historyFloor?.takeIf { HcContract.PERM_HISTORY !in granted }
            val all = records.getValue(type)
                .filter { val s = HcTime.parse(it.start); !s.isBefore(start) && !s.isAfter(end) }
                .filter { floor == null || !HcTime.parse(it.start).isBefore(floor) }
                .sortedBy { it.start }
            val from = pageToken?.toInt() ?: 0
            val page = all.drop(from).take(pageSize)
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
}
