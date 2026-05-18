package com.ouroboros.ring.sync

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
import com.ouroboros.ring.db.RingDatabase
import com.ouroboros.ring.notif.fireFreshAnomalies
import com.ouroboros.ring.prefs.RingPreferences
import com.ouroboros.ring.readout.StatsCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Continuous-sync foreground service. Runs a loop that connects to the
 * paired ring on a 5-min baseline cadence, with exponential backoff on
 * connect failure. Surfaces state through [SyncStatus] (UI observable)
 * and a persistent notification (so Android doesn't kill us).
 *
 * Lifecycle:
 *   - Start: [start] from MainActivity on Home composition (idempotent).
 *   - Stop:  [stop] from MainActivity (or future Settings toggle).
 *   - Restart-after-kill: STICKY -- the OS re-delivers a null intent.
 *
 * The service intentionally has zero UI-thread work. All sync runs on
 * Dispatchers.Default through [runSync], which already has the 3-min
 * outer timeout and per-step robustness.
 */
class SyncService : Service() {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var loop: Job? = null
    private var disabled = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        // On Android 16 the connectedDevice FGS type requires BLUETOOTH_CONNECT
        // (or one of the other listed perms) to be runtime-granted. If the user
        // hasn't gone through the pairing screen's BLE permission flow yet --
        // including the demo path -- this throws. Catch it and bail safely so
        // we don't crash the host app and don't get stuck in a STICKY restart
        // loop. The service will start cleanly once perms are granted later.
        try {
            startForegroundCompat(buildNotification(IDLE_TEXT_DEFAULT))
        } catch (e: SecurityException) {
            disabled = true
            stopSelf()
        } catch (e: IllegalStateException) {
            disabled = true
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (disabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TICK -> {
                scope.launch { runOneSync() }
            }
            else -> {
                if (loop?.isActive != true) loop = scope.launch { syncLoop() }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun syncLoop() {
        while (scope.isActive) {
            val ok = runOneSync()
            val state = SyncStatus.state.value
            val wait = if (ok) BASELINE_INTERVAL_MS
                else BACKOFF_MS[state.consecutiveFailures.coerceIn(0, BACKOFF_MS.lastIndex)]
            delay(wait)
        }
    }

    private suspend fun runOneSync(): Boolean {
        val prefs = RingPreferences(this)
        val mac = prefs.pairedMac.first()
        if (mac == null) {
            updateNotification(IDLE_TEXT_NO_RING)
            SyncStatus.failed("no paired ring")
            return false
        }
        val wasErrorState = SyncStatus.state.value.consecutiveFailures > 0
        SyncStatus.beganSync()
        // Deliberately no per-sync "Catching up..." update -- the foreground
        // notification is required by Android but the user gets no value
        // from watching it churn every 5 minutes.
        val result = runSync(this, mac)
        return if (result.isSuccess) {
            val counts = result.getOrThrow()
            StatsCache.invalidate()
            SyncStatus.synced(counts.totalNew)
            // Only touch the notification text if we're recovering from a
            // visible error state -- silent success leaves the static
            // "watching quietly" line alone.
            if (wasErrorState) updateNotification(IDLE_TEXT_DEFAULT)
            // Fire any new anomalies so the user gets contextual nudges.
            // Continues the Slice 5a chip-context loop on the continuous path.
            runCatching {
                val speak = prefs.speakWarnings.first()
                fireFreshAnomalies(this, RingDatabase.get(this), speak)
            }
            true
        } else {
            val msg = result.exceptionOrNull()?.message?.take(60) ?: "unknown"
            SyncStatus.failed(msg)
            // Only escalate the notification text once persistent failure
            // is real -- a single missed sync stays silent.
            if (SyncStatus.state.value.consecutiveFailures >= 3) {
                updateNotification(failureLine(SyncStatus.state.value))
            }
            false
        }
    }

    /**
     * Escalating, persistent error text. The foreground notification stays
     * pinned so a long-running disconnect stays visible -- transient blips
     * read gentle ("...keep trying"), but if the ring is unreachable for
     * 30min+ the user should see that something needs attention.
     */
    private fun failureLine(s: SyncSnapshot): String {
        val sinceOk = s.lastSuccessMs?.let { System.currentTimeMillis() - it }
        val agoWord = sinceOk?.let { agoPhrase(it) }
        return when {
            s.consecutiveFailures <= 2 -> "Couldn't reach the ring -- I'll keep trying."
            s.consecutiveFailures <= 5 -> "Still trying to reach the ring. Is it nearby?"
            agoWord != null -> "Ring unreachable for $agoWord -- check Bluetooth and that it's worn."
            else -> "Ring unreachable for a while -- check Bluetooth and that it's worn."
        }
    }

    private fun agoPhrase(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 3600 -> "${s / 60}m"
            s < 86400 -> "${s / 3600}h"
            else -> "${s / 86400}d"
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Ring sync",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Continuous background sync from your ring."
                    setShowBadge(false)
                },
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val tap = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ouroboros)
            .setContentTitle("Ouroboros")
            .setContentText(text)
            .setContentIntent(tap)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun startForegroundCompat(notif: Notification) {
        // API 34+ requires the foregroundServiceType in the call (and
        // a matching declaration in the manifest). connectedDevice covers
        // BLE peripheral access.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        const val CHANNEL_ID = "sync_status"
        const val NOTIF_ID = 9001
        const val ACTION_STOP = "com.ouroboros.ring.SYNC_STOP"
        const val ACTION_TICK = "com.ouroboros.ring.SYNC_TICK"

        const val BASELINE_INTERVAL_MS = 5L * 60_000     // 5 min

        // Notification text constants. These are the only two strings the
        // user normally sees in the persistent foreground notification --
        // everything else (catching up, last-check, single-failure) was
        // pulled out as user-facing churn with no value.
        const val IDLE_TEXT_DEFAULT = "Watching your ring quietly"
        const val IDLE_TEXT_NO_RING = "Pair your ring to start."
        // Backoff ladder when consecutive sync attempts fail.
        val BACKOFF_MS = longArrayOf(60_000, 120_000, 300_000, 900_000)  // 1m, 2m, 5m, 15m

        /** Idempotent start. Safe to call from any composition. */
        fun start(context: Context) {
            val intent = Intent(context, SyncService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Manual nudge -- runs one sync immediately on the existing loop's schedule. */
        fun tick(context: Context) {
            val intent = Intent(context, SyncService::class.java).apply { action = ACTION_TICK }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, SyncService::class.java).apply { action = ACTION_STOP })
        }
    }
}
