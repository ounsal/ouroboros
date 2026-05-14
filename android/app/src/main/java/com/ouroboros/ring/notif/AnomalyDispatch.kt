package com.ouroboros.ring.notif

import android.content.Context
import com.ouroboros.ring.audio.SpeechOut
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.readout.Anomaly
import com.ouroboros.ring.readout.StatsCache

/**
 * After every sync, look for anomalies on the fresh stats and fire one
 * notification per new (anomaly_at, anomaly_key) pair we haven't already
 * logged. Optionally speak them aloud via TTS.
 *
 * Shared by [SyncService] (continuous path) and the legacy manual button.
 * Dedup is by exact `anomaly_at` + `anomaly_key` -- a sync later in the
 * day with a fresh `MorningStats.asOf` produces a fresh notification, by
 * design, so persistent anomalies keep nudging.
 */
suspend fun fireFreshAnomalies(
    context: Context,
    db: RingDatabase,
    speakWarnings: Boolean,
) {
    val stats = StatsCache.get(db)
    val anomalyAt = stats.asOf.toEpochMilliseconds()
    val newOnes = mutableListOf<Anomaly>()
    for (a in stats.anomalies) {
        // Per [[product-brief]]: only surface notifications for things that
        // are clearly different. Mild p10/p90 wobbles are noise for our
        // non-active audience -- they still feed the LLM prompt as context,
        // but they don't nudge the user.
        if (a.severity == "mild") continue
        val already = db.contextEntryDao().exists(anomalyAt, a.metric)
        if (!already) {
            AnomalyNotifier.fire(context, a, anomalyAt)
            newOnes += a
        }
    }
    if (speakWarnings && newOnes.isNotEmpty()) {
        // Concatenate so multiple QUEUE_FLUSH speak calls don't trample.
        SpeechOut.speak(newOnes.joinToString(" Also, ") { AnomalyNotifier.humanReason(it) })
    }
}
