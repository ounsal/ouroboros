package com.ouroboros.ring.health

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.ouroboros.ring.BuildConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runs one Health Connect sync pass. Periodic, Sync now and continuations share it. */
class HealthSyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = HealthSyncPrefs(ctx)
        val engine = HealthSyncEngine(
            source = HealthConnectSource(ctx),
            poster = IntakeClient(baseUrl = { prefs.effectiveUrl() }, token = { prefs.effectiveToken() }),
            state = prefs,
            background = !appInForeground(),
            device = DeviceInfo(
                model = Build.MODEL ?: "unknown",
                sdkInt = Build.VERSION.SDK_INT,
                appVersionCode = BuildConfig.VERSION_CODE,
            ),
        )
        // One pass at a time in this process, so two triggers never race on a token.
        val outcome = RUN_LOCK.withLock { engine.run() }
        return when (outcome) {
            SyncOutcome.SUCCESS, SyncOutcome.FAILED -> Result.success()
            SyncOutcome.RETRY -> if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
            SyncOutcome.CONTINUE -> {
                HealthSyncScheduler.enqueueContinuation(ctx)
                Result.success()
            }
        }
    }

    companion object {
        private val RUN_LOCK = Mutex()

        /**
         * Health Connect lets an app read in the foreground without the
         * background grant; anything else (a scheduled run, or Sync now after
         * he left the app) needs READ_HEALTH_DATA_IN_BACKGROUND.
         */
        private fun appInForeground(): Boolean {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }

        // Past this the next hourly period takes over; tokens have not advanced.
        private const val MAX_RETRIES = 6
    }
}
