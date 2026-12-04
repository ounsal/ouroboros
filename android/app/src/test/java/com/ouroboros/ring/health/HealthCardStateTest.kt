package com.ouroboros.ring.health

import androidx.work.WorkInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class HealthCardStateTest {

    private val all = HcContract.ALL_PERMISSIONS.toSet()

    @Test
    fun allTwelveGrantedHidesTheGrantButton() {
        val v = HealthCardState.grantView(all, backgroundAvailable = true, historyAvailable = true)
        assertFalse(v.showGrantButton)
        assertEquals("All 12 granted", v.line)
    }

    @Test
    fun anyMissingPermissionShowsTheGrantButton() {
        for (p in HcContract.ALL_PERMISSIONS) {
            val v = HealthCardState.grantView(all - p, backgroundAvailable = true, historyAvailable = true)
            assertTrue(p, v.showGrantButton)
            assertEquals("Permissions granted: 11 of 12", v.line)
        }
        val none = HealthCardState.grantView(emptySet(), backgroundAvailable = true, historyAvailable = true)
        assertTrue(none.showGrantButton)
        assertEquals("Permissions granted: 0 of 12", none.line)
    }

    @Test
    fun unavailableFeaturesDoNotCount() {
        val reads = HcType.entries.map { it.permission }.toSet()
        val v = HealthCardState.grantView(reads, backgroundAvailable = false, historyAvailable = false)
        assertFalse(v.showGrantButton)
        assertEquals("All 10 granted", v.line)
        val h = HealthCardState.grantView(reads, backgroundAvailable = false, historyAvailable = true)
        assertTrue(h.showGrantButton)
        assertEquals("Permissions granted: 10 of 11", h.line)
    }

    private fun w(state: WorkInfo.State, attempts: Int = 0) = HealthCardState.Work(state, attempts)

    @Test
    fun syncNowSkipsOnlyAFreshQueuedNowPass() {
        // Nothing waiting: enqueue.
        assertTrue(HealthCardState.shouldEnqueueNow(emptyList()))
        // Already queued to run now and never run: a second tap adds nothing.
        assertFalse(HealthCardState.shouldEnqueueNow(listOf(w(WorkInfo.State.ENQUEUED))))
        // Backed off after a failed attempt: left alone, a new pass is added.
        assertTrue(HealthCardState.shouldEnqueueNow(listOf(w(WorkInfo.State.ENQUEUED, attempts = 1))))
        // The queued pass started running (queued -> running): a tap adds one
        // pass that waits on the worker's run lock; nothing is cancelled.
        assertTrue(HealthCardState.shouldEnqueueNow(listOf(w(WorkInfo.State.RUNNING))))
        assertTrue(
            HealthCardState.shouldEnqueueNow(
                listOf(w(WorkInfo.State.SUCCEEDED), w(WorkInfo.State.CANCELLED), w(WorkInfo.State.FAILED, 3)),
            ),
        )
        assertFalse(
            HealthCardState.shouldEnqueueNow(listOf(w(WorkInfo.State.RUNNING), w(WorkInfo.State.ENQUEUED))),
        )
    }

    @Test
    fun runningOnlyWhileAPassRuns() {
        assertFalse(HealthCardState.anyRunning(emptyList()))
        assertFalse(
            HealthCardState.anyRunning(
                listOf(w(WorkInfo.State.ENQUEUED), w(WorkInfo.State.ENQUEUED, 2), w(WorkInfo.State.BLOCKED), w(WorkInfo.State.SUCCEEDED)),
            ),
        )
        assertTrue(HealthCardState.anyRunning(listOf(w(WorkInfo.State.ENQUEUED), w(WorkInfo.State.RUNNING))))
    }

    @Test
    fun progressLinesPerType() {
        val cursor = Instant.parse("2025-03-02T10:00:00Z").toEpochMilli()
        val types = mapOf(
            HcType.STEPS to TypeSync(backfillDone = true),
            HcType.HEART_RATE to TypeSync(backfillCursorMs = cursor),
        )
        val granted = setOf("READ_STEPS", "READ_HEART_RATE", "READ_SLEEP")
        val lines = HealthCardState.progressLines(types, granted, ZoneOffset.UTC)
        assertEquals(HcType.entries.size, lines.size)
        assertTrue("Steps: done" in lines)
        assertTrue("HeartRate: read from the start to 2025-03-02" in lines)
        assertTrue("SleepSession: waiting" in lines)
        assertTrue("Weight: not granted" in lines)
    }

    @Test
    fun postedLine() {
        assertNull(HealthCardState.postedLine(null, running = false))
        assertEquals("Posted this pass: 1500 records", HealthCardState.postedLine(1500, running = true))
        assertEquals("Last pass posted 0 records", HealthCardState.postedLine(0, running = false))
    }
}
