package com.ouroboros.ring.notif

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.ouroboros.ring.db.ContextEntryEntity
import com.ouroboros.ring.db.RingDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives chip-tap intents from the anomaly notification, writes a
 * [ContextEntryEntity] to Room, and dismisses the source notification.
 *
 * Uses `goAsync()` to keep the receiver alive across the suspending Room
 * insert. The OS gives us up to 10s here -- plenty for a single insert.
 */
class ContextActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AnomalyNotifier.ACTION_TAG) return

        val key = intent.getStringExtra(AnomalyNotifier.EXTRA_KEY) ?: return
        val tag = intent.getStringExtra(AnomalyNotifier.EXTRA_TAG) ?: return
        val direction = intent.getStringExtra(AnomalyNotifier.EXTRA_DIRECTION) ?: "above"
        val value = intent.getFloatExtra(AnomalyNotifier.EXTRA_VALUE, 0f)
        val notifId = intent.getIntExtra(AnomalyNotifier.EXTRA_NOTIF_ID, 0)
        val anomalyAt = intent.getLongExtra(AnomalyNotifier.EXTRA_ANOMALY_AT, System.currentTimeMillis())

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                RingDatabase.get(context).contextEntryDao().upsert(
                    ContextEntryEntity(
                        anomaly_at = anomalyAt,
                        anomaly_key = key,
                        anomaly_value = value,
                        anomaly_direction = direction,
                        context_tag = tag,
                    ),
                )
                NotificationManagerCompat.from(context).cancel(notifId)
            } finally {
                pending.finish()
            }
        }
    }
}
