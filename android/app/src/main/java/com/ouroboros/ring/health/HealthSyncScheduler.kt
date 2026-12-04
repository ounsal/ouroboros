package com.ouroboros.ring.health

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.concurrent.TimeUnit

/** WorkManager wiring for the Health Connect reader. */
object HealthSyncScheduler {
    const val PERIODIC = "health-connect-sync"
    const val NOW = "health-connect-sync-now"
    const val CONTINUATION = "health-connect-sync-continue"
    private const val TAG = "health-connect"

    private val constraints: Constraints
        get() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Called at app start. KEEP leaves an existing schedule alone. */
    fun ensureScheduled(context: Context) {
        val req = PeriodicWorkRequestBuilder<HealthSyncWorker>(1, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** The Sync now button. */
    fun syncNow(context: Context) {
        val req = OneTimeWorkRequestBuilder<HealthSyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, req)
    }

    /** A backfill hit the time box: run again right after this pass. */
    fun enqueueContinuation(context: Context) {
        val req = OneTimeWorkRequestBuilder<HealthSyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(CONTINUATION, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /** True while any reader pass is running, for the Settings screen. */
    fun running(context: Context): Flow<Boolean> =
        WorkManager.getInstance(context).getWorkInfosByTagFlow(TAG)
            .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING } }

    private const val BACKOFF_MINUTES = 5L
}
