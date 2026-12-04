package com.ouroboros.ring.health

import androidx.work.WorkInfo
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Pure decisions behind the Health Connect settings card (JVM-testable). */
object HealthCardState {

    /**
     * The permissions that apply on this phone: the background and history
     * grants only count when the feature is available.
     */
    fun applicablePermissions(backgroundAvailable: Boolean, historyAvailable: Boolean): List<String> =
        HcContract.ALL_PERMISSIONS.filter { p ->
            !(p == HcContract.PERM_BACKGROUND && !backgroundAvailable) &&
                !(p == HcContract.PERM_HISTORY && !historyAvailable)
        }

    /** What the card shows in place of, or as, the Grant button. */
    data class GrantView(
        val showGrantButton: Boolean,
        /** "All 12 granted" when nothing is missing, else "Permissions granted: 7 of 12". */
        val line: String,
    )

    fun grantView(granted: Set<String>, backgroundAvailable: Boolean, historyAvailable: Boolean): GrantView {
        val applicable = applicablePermissions(backgroundAvailable, historyAvailable)
        val have = applicable.count { it in granted }
        val all = have == applicable.size
        return GrantView(
            showGrantButton = !all,
            line = if (all) "All ${applicable.size} granted" else "Permissions granted: $have of ${applicable.size}",
        )
    }

    /** The bits of a WorkInfo the card decisions use. */
    data class Work(val state: WorkInfo.State, val runAttemptCount: Int)

    /** True while any reader pass is RUNNING (the button shows "Syncing..." and is disabled). */
    fun anyRunning(work: Collection<Work>): Boolean =
        work.any { it.state == WorkInfo.State.RUNNING }

    /**
     * Sync now never cancels or replaces work; it only adds a plain pass.
     * It skips that when a NOW pass (the [work] passed here is the work
     * tagged NOW) is already ENQUEUED and has never run, i.e. it is waiting
     * to run now and is not backed off. A NOW pass in backoff or a running
     * one does not count: the new pass runs anyway, after it.
     */
    fun shouldEnqueueNow(nowWork: Collection<Work>): Boolean =
        nowWork.none { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 0 }

    private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    /**
     * One line per record type: "done", the span read so far in the
     * backfill (from the saved cursor), "waiting" before the first batch,
     * or "not granted".
     */
    fun progressLines(
        types: Map<HcType, TypeSync>,
        granted: Set<String>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<String> = HcType.entries.map { t ->
        val ts = types[t] ?: TypeSync()
        val what = when {
            t.permission !in granted -> "not granted"
            ts.backfillDone -> "done"
            ts.backfillCursorMs != null ->
                "read from the start to " + DAY.format(Instant.ofEpochMilli(ts.backfillCursorMs).atZone(zone))
            else -> "waiting"
        }
        "${t.wire}: $what"
    }

    /** The record count line; [running] says whether the pass is still going. */
    fun postedLine(lastPassPosted: Int?, running: Boolean): String? = when {
        lastPassPosted == null -> null
        running -> "Posted this pass: $lastPassPosted records"
        else -> "Last pass posted $lastPassPosted records"
    }
}
