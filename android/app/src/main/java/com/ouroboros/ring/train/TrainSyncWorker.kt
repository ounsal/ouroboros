package com.ouroboros.ring.train

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ouroboros.ring.health.HealthSyncPrefs
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Posts the Train outbox, then refreshes today's plan. Unique one-time work
 * with a network constraint, enqueued after every outbox append and when
 * the tab opens. A network or server error on either step retries with
 * backoff; the outbox keeps every row until its 200.
 */
class TrainSyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repo = repo(applicationContext)
        // A failed refresh retries too: until a refresh shows them, acknowledged sets count from the logged file.
        val res = repo.syncAndRefresh(LocalDate.now())
        if (res.retry) return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
        return Result.success()
    }

    companion object {
        const val UNIQUE = "train-sync"
        private const val MAX_RETRIES = 8
        private const val BACKOFF_SECONDS = 30L

        fun api(context: Context): TrainApi {
            val prefs = HealthSyncPrefs(context.applicationContext)
            return TrainHttpApi(baseUrl = { prefs.effectiveUrl() }, token = { prefs.effectiveToken() })
        }

        fun repo(context: Context): TrainRepo = TrainRepo(context.applicationContext.filesDir, api(context))

        fun enqueue(context: Context) {
            val req = OneTimeWorkRequestBuilder<TrainSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .build()
            // APPEND_OR_REPLACE: a row appended during a running pass still gets its own pass.
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }

        fun state(context: Context): Flow<List<WorkInfo>> =
            WorkManager.getInstance(context.applicationContext).getWorkInfosForUniqueWorkFlow(UNIQUE)
    }
}
