package com.ouroboros.ring.notif

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.ouroboros.ring.R
import com.ouroboros.ring.readout.Anomaly

/**
 * Fires "what caused this?" notifications when an anomaly is flagged.
 *
 * Each notification has a row of chip-style action buttons (food, stress,
 * alcohol, exercise, sick, other). Tapping one routes through
 * [ContextActionReceiver] which writes a [ContextEntryEntity] to Room.
 * Over weeks, those (anomaly, tag) pairs become the user's personal
 * causal map -- the morning readout cites them ("yesterday's HRV dip
 * lined up with the stress tag you logged").
 */
object AnomalyNotifier {

    const val CHANNEL_ID = "anomaly_context"
    const val ACTION_TAG = "com.ouroboros.ring.CONTEXT_TAG"
    const val EXTRA_KEY = "anomalyKey"
    const val EXTRA_VALUE = "anomalyValue"
    const val EXTRA_DIRECTION = "anomalyDirection"
    const val EXTRA_TAG = "contextTag"
    const val EXTRA_NOTIF_ID = "notifId"
    const val EXTRA_ANOMALY_AT = "anomalyAt"

    private val TAGS = listOf("food", "stress", "alcohol", "exercise", "sick", "other")

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Anomaly context",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "Asks for context when a metric deviates from your baseline."
                },
            )
        }
    }

    private fun canPost(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else true

    /**
     * Post a notification for one anomaly. [anomalyAt] is the timestamp
     * the anomaly was flagged (epoch ms); used as part of the dedup key in
     * the journal so the user can answer the same alert at most once.
     */
    fun fire(context: Context, anomaly: Anomaly, anomalyAt: Long) {
        ensureChannel(context)
        if (!canPost(context)) return

        val notifId = (anomaly.metric + anomalyAt).hashCode() and 0x7FFF_FFFF

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ouroboros)
            .setContentTitle("${anomaly.metric} is ${anomaly.direction} baseline")
            .setContentText(humanReason(anomaly))
            .setStyle(NotificationCompat.BigTextStyle().bigText(humanReason(anomaly) + "\n\nWhat was different? Tap to log."))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)

        TAGS.forEach { tag ->
            val intent = Intent(context, ContextActionReceiver::class.java).apply {
                action = ACTION_TAG
                putExtra(EXTRA_KEY, anomaly.metric)
                putExtra(EXTRA_VALUE, anomaly.value.toFloat())
                putExtra(EXTRA_DIRECTION, anomaly.direction)
                putExtra(EXTRA_TAG, tag)
                putExtra(EXTRA_NOTIF_ID, notifId)
                putExtra(EXTRA_ANOMALY_AT, anomalyAt)
            }
            val pi = PendingIntent.getBroadcast(
                context,
                "${anomaly.metric}_${anomalyAt}_$tag".hashCode(),
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, tag, pi)
        }

        runCatching { NotificationManagerCompat.from(context).notify(notifId, builder.build()) }
    }

    /**
     * Sentence form of an anomaly. Public so the TTS path can speak the
     * exact same wording the user sees in the notification body.
     */
    fun humanReason(a: Anomaly): String {
        val mag = when (a.severity) {
            "extreme" -> "well"
            "notable" -> "notably"
            else -> "slightly"
        }
        return "${a.metric} reading ${a.value.toInt()} is $mag ${a.direction} your weekly baseline (${a.baselineMedian.toInt()})."
    }
}
