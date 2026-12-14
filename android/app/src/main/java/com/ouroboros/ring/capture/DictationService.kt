package com.ouroboros.ring.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.ouroboros.ring.MainActivity
import com.ouroboros.ring.R
import java.time.Instant

/**
 * Holds a dictation across screen lock (plan bigbrain-app, D9): a foreground
 * service of type microphone with a notification that shows the elapsed
 * time and a Stop action. The recording itself belongs to CaptureController
 * and its Recorder; this service only keeps the process in the foreground
 * while it runs. Stop ends the dictation through the controller, which
 * routes and files it like any other utterance.
 */
class DictationService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                CaptureController.peek()?.stop()
                stopSelfCompat()
            }
            else -> {
                val since = intent?.getLongExtra(EXTRA_SINCE, 0L)?.takeIf { it > 0 } ?: System.currentTimeMillis()
                ensureChannel()
                val ok = runCatching { startForegroundCompat(notification(since)) }.isSuccess
                if (!ok) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun stopSelfCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Dictation", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while BIG BRAIN records a dictation."
                setShowBadge(false)
            },
        )
    }

    private fun notification(since: Long): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, DictationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tab_capture)
            .setContentTitle("Dictation recording")
            .setContentText("Tap Stop when you are done.")
            .setWhen(since)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    companion object {
        const val CHANNEL_ID = "dictation"
        const val NOTIF_ID = 9101
        const val ACTION_START = "com.ouroboros.ring.DICTATION_START"
        const val ACTION_STOP = "com.ouroboros.ring.DICTATION_STOP"
        private const val EXTRA_SINCE = "since"

        fun start(context: Context, since: Instant) {
            val i = Intent(context, DictationService::class.java).setAction(ACTION_START).putExtra(EXTRA_SINCE, since.toEpochMilli())
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i) else context.startService(i)
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, DictationService::class.java)) }
        }

        /** The controller's hooks: start with the dictation, stop when it ends. */
        fun hooks(context: Context): DictationHooks {
            val app = context.applicationContext
            return object : DictationHooks {
                override fun started(at: Instant) = start(app, at)
                override fun ended() = stop(app)
            }
        }
    }
}
