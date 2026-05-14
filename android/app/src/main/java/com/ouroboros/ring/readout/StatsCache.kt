package com.ouroboros.ring.readout

import com.ouroboros.ring.db.RingDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Cheap TTL cache around [buildMorningStats]. Computing stats touches
 * every row in `heart_rate`, `combined_health`, and `sleep_summary` for
 * the last 7 days, which is fast (~30ms for 1500 rows) but pointless to
 * redo on every tap. Default TTL is 5 minutes -- a sync invalidates it
 * explicitly via [invalidate], so the only time the cache hides fresh
 * data is when the user re-taps Generate readout faster than the TTL.
 */
object StatsCache {
    private const val TTL_MS = 5 * 60 * 1000L

    private val lock = Mutex()
    private var lastAt = 0L
    private var cached: MorningStats? = null

    suspend fun get(db: RingDatabase): MorningStats = lock.withLock {
        val now = System.currentTimeMillis()
        cached?.let { if (now - lastAt < TTL_MS) return@withLock it }
        val fresh = buildMorningStats(db)
        cached = fresh
        lastAt = now
        fresh
    }

    suspend fun invalidate() = lock.withLock {
        cached = null
        lastAt = 0L
    }
}
