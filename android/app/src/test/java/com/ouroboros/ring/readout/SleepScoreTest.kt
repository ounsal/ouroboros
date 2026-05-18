package com.ouroboros.ring.readout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepScoreTest {

    private fun snap(
        totalH: Double,
        deepPct: Double,
        remPct: Double,
        wakeCount: Int = 1,
        wakeMin: Int = 8,
    ): SleepSnapshot {
        val totalSec = (totalH * 3600).toInt()
        val deepSec = (totalSec * deepPct).toInt()
        val remSec = (totalSec * remPct).toInt()
        val lightSec = totalSec - deepSec - remSec
        return SleepSnapshot(
            startEpochMs = 0L,
            endEpochMs = (totalSec + wakeMin * 60) * 1000L,
            deepSec = deepSec,
            lightSec = lightSec,
            remSec = remSec,
            wakeSec = wakeMin * 60,
            wakeCount = wakeCount,
        )
    }

    @Test
    fun `textbook night scores in the high 90s`() {
        val s = sleepScore(snap(totalH = 7.5, deepPct = 0.20, remPct = 0.22, wakeCount = 1, wakeMin = 8))!!
        assertTrue("expected >=95, was ${s.total}", s.total >= 95)
        assertEquals("Solid", s.label)
    }

    @Test
    fun `clearly bad night scores in the 20s or 30s`() {
        val s = sleepScore(snap(totalH = 5.0, deepPct = 0.08, remPct = 0.10, wakeCount = 4, wakeMin = 30))!!
        assertTrue("expected <40, was ${s.total}", s.total < 40)
        assertEquals("Rough", s.label)
    }

    @Test
    fun `7 hours decent ratios still scores well`() {
        val s = sleepScore(snap(totalH = 7.0, deepPct = 0.18, remPct = 0.20, wakeCount = 2, wakeMin = 12))!!
        assertTrue("expected >=85, was ${s.total}", s.total >= 85)
    }

    @Test
    fun `score returns null for under-an-hour wear`() {
        assertNull(sleepScore(snap(totalH = 0.5, deepPct = 0.20, remPct = 0.22)))
    }

    @Test
    fun `very long sleep penalizes duration`() {
        val s = sleepScore(snap(totalH = 11.0, deepPct = 0.20, remPct = 0.22, wakeCount = 1, wakeMin = 5))!!
        assertEquals(0, s.duration)
    }

    @Test
    fun `score pieces add up to total`() {
        val s = sleepScore(snap(totalH = 6.5, deepPct = 0.17, remPct = 0.21, wakeCount = 2, wakeMin = 10))!!
        // Allow 2-point rounding slack: each piece is int-truncated.
        val sum = s.duration + s.deep + s.rem + s.continuity
        assertTrue("piece sum $sum should be within 4 of total ${s.total}", kotlin.math.abs(sum - s.total) <= 4)
    }

    @Test
    fun `continuity falls to zero with many wakes`() {
        val s = sleepScore(snap(totalH = 7.5, deepPct = 0.20, remPct = 0.22, wakeCount = 10, wakeMin = 60))!!
        assertEquals(0, s.continuity)
    }

    @Test
    fun `borderline 6h gives a non-zero but reduced duration score`() {
        val s = sleepScore(snap(totalH = 6.0, deepPct = 0.20, remPct = 0.22, wakeCount = 1, wakeMin = 5))!!
        assertTrue(s.duration in 25..39)
        assertNotNull(s)
    }
}
