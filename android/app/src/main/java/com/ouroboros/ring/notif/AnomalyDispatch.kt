package com.ouroboros.ring.notif

import android.content.Context
import com.ouroboros.ring.audio.SpeechOut
import com.ouroboros.ring.db.AnomalyFiredEntity
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.readout.Anomaly
import com.ouroboros.ring.readout.StatsCache
import java.util.Calendar

/**
 * After every sync, look for anomalies on the fresh stats and fire AT
 * MOST ONE notification per (local-day, metric) -- so a metric that stays
 * outside baseline all afternoon doesn't keep buzzing the user with
 * identical alerts as the 5-min sync loop keeps running.
 *
 * Dedup mechanism: a small `anomaly_fired` table records (day_bucket,
 * metric) for everything we've surfaced today. Old rows are pruned (only
 * the last few days kept) so the table stays tiny.
 *
 * Severity policy:
 *   - mild   -> never notify (still feeds the LLM prompt as context)
 *   - notable / extreme -> notify ONCE today
 *
 * Persistent failure states (ring unreachable, no sync for a long time)
 * are surfaced by SyncService's foreground notification, not this path.
 */
suspend fun fireFreshAnomalies(
    context: Context,
    db: RingDatabase,
    speakWarnings: Boolean,
) {
    val stats = StatsCache.get(db)
    val nowMs = System.currentTimeMillis()
    val dayBucket = localDayBucket(nowMs)

    val firedDao = db.anomalyFiredDao()
    // Trim anything older than 14 days so the table stays small forever.
    runCatching { firedDao.pruneOlderThan(nowMs - 14L * 24 * 3600 * 1000) }

    val newOnes = mutableListOf<Anomaly>()
    for (a in stats.anomalies) {
        if (a.severity == "mild") continue
        if (firedDao.firedOnDay(dayBucket, a.metric)) continue
        AnomalyNotifier.fire(context, a, dayBucket)
        firedDao.insert(AnomalyFiredEntity(dayBucket, a.metric, nowMs, a.severity))
        newOnes += a
    }
    if (speakWarnings && newOnes.isNotEmpty()) {
        // Concatenate so multiple QUEUE_FLUSH speak calls don't trample.
        SpeechOut.speak(newOnes.joinToString(" Also, ") { AnomalyNotifier.humanReason(it) })
    }
}

/**
 * Epoch ms of local midnight that contains [ms]. Local because users
 * think in local days; if the user is at 23:59 local time and a sync
 * happens, the next sync at 00:01 is a new day and we WANT a fresh
 * notification window.
 */
private fun localDayBucket(ms: Long): Long {
    val cal = Calendar.getInstance()
    cal.timeInMillis = ms
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}
