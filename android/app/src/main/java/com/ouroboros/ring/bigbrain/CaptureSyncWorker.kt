package com.ouroboros.ring.bigbrain

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ouroboros.ring.BuildConfig
import com.ouroboros.ring.capture.RecordingRecovery
import com.ouroboros.ring.health.HealthSyncPrefs
import kotlinx.coroutines.flow.Flow
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Runs one CaptureSync pass. Unique one-time work `capture-sync` with a
 * network constraint and exponential backoff from 30 seconds (8 retries),
 * enqueued on every outbox append and at app start, plus a 15-minute
 * periodic pass (the TrainSyncWorker pattern). When a pass leaves an op
 * inside its undo window, it appends a delayed pass for the moment the
 * window closes.
 */
class CaptureSyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // A recording a killed process left is filed before the pass, so its audio goes in it (blocker 1).
        runCatching {
            RecordingRecovery(CaptureStore(CaptureStore.dirIn(applicationContext.filesDir)), versionCode = BuildConfig.VERSION_CODE)
                .recover()
        }
        val res = sync(applicationContext).pass()
        res.nextDueAt?.let { scheduleAt(applicationContext, it) }
        if (res.retry) return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
        return Result.success()
    }

    companion object {
        const val UNIQUE = "capture-sync"
        const val PERIODIC = "capture-sync-periodic"
        private const val MAX_RETRIES = 8
        private const val BACKOFF_SECONDS = 30L

        private val constraints: Constraints
            get() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** The one store of the app, under filesDir/capture; every append enqueues a pass. */
        fun store(context: Context): CaptureStore {
            val app = context.applicationContext
            return CaptureStore(CaptureStore.dirIn(app.filesDir), onAppend = { enqueue(app) })
        }

        fun phoneApi(context: Context): PhoneApi {
            val prefs = HealthSyncPrefs(context.applicationContext)
            return PhoneHttpApi(baseUrl = { prefs.effectiveUrl() }, token = { prefs.effectiveToken() })
        }

        /** The door with the URL and token built into this APK (Gradle properties doorUrl and doorToken). */
        fun door(): McpClient = McpClient(url = { BuildConfig.DOOR_URL }, token = { BuildConfig.DOOR_TOKEN })

        /**
         * The pass's own store enqueues nothing: the record revs a pass
         * writes are sent by its last step, and a failure there sets retry.
         */
        fun sync(context: Context): CaptureSync =
            CaptureSync(CaptureStore(CaptureStore.dirIn(context.applicationContext.filesDir)), phoneApi(context), door())

        fun enqueue(context: Context, delay: Duration = Duration.ZERO) {
            val b = OneTimeWorkRequestBuilder<CaptureSyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            if (!delay.isZero && !delay.isNegative) b.setInitialDelay(delay.toMillis(), TimeUnit.MILLISECONDS)
            // APPEND_OR_REPLACE: an op appended during a running pass still gets its own pass.
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.APPEND_OR_REPLACE, b.build())
        }

        private fun scheduleAt(context: Context, at: Instant) {
            val wait = Duration.between(Instant.now(), at).plusSeconds(1)
            enqueue(context, if (wait.isNegative) Duration.ZERO else wait)
        }

        /** App start: one pass now and the 15-minute backstop (KEEP leaves an existing schedule alone). */
        fun ensureScheduled(context: Context) {
            enqueue(context)
            val req = PeriodicWorkRequestBuilder<CaptureSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun state(context: Context): Flow<List<WorkInfo>> =
            WorkManager.getInstance(context.applicationContext).getWorkInfosForUniqueWorkFlow(UNIQUE)
    }
}
