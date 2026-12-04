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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.concurrent.TimeUnit

/** WorkManager wiring for the Health Connect reader. */
object HealthSyncScheduler {
    const val PERIODIC = "health-connect-sync"
    /** Tag of Sync now passes (plain, non-unique work). */
    const val NOW_TAG = "health-connect-now"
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

    /**
     * The Sync now button. Never cancels or replaces anything, so it cannot
     * stop a running pass: it enqueues a plain (non-unique) one-time pass
     * tagged [TAG] and [NOW_TAG]. A tap while a NOW pass is already queued to
     * run (ENQUEUED, never attempted) adds nothing; a race on that check only
     * costs one extra pass or one skipped duplicate. Passes are serialized by
     * the worker's RUN_LOCK. A backed-off NOW or periodic pass is left alone
     * and later runs as an ordinary pass. Returns whether a pass was added.
     */
    suspend fun syncNow(context: Context): Boolean {
        val wm = WorkManager.getInstance(context)
        val nowWork = wm.getWorkInfosByTagFlow(NOW_TAG).first().map { it.toWork() }
        if (!HealthCardState.shouldEnqueueNow(nowWork)) return false
        val req = OneTimeWorkRequestBuilder<HealthSyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .addTag(TAG)
            .addTag(NOW_TAG)
            .build()
        wm.enqueue(req)
        return true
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
            .map { infos -> HealthCardState.anyRunning(infos.map { it.toWork() }) }

    private fun WorkInfo.toWork() = HealthCardState.Work(state, runAttemptCount)

    private const val BACKOFF_MINUTES = 5L
}
