package com.ouroboros.ring.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide observable state for the continuous sync loop. The
 * [SyncService] writes; the Home screen reads via [state] to render the
 * passive "Last sync 4m ago" indicator.
 *
 * Distinct from [SyncCounts]: this is the persistent UI-facing summary,
 * not the per-cycle DB inserts.
 */
sealed interface Phase {
    object Idle : Phase                       // never run
    object Syncing : Phase                    // in flight
    data class Ok(val newRows: Int) : Phase   // last cycle succeeded
    data class Failed(val message: String) : Phase
}

data class SyncSnapshot(
    val phase: Phase = Phase.Idle,
    val lastSuccessMs: Long? = null,         // null until first successful sync
    val lastAttemptMs: Long? = null,
    val consecutiveFailures: Int = 0,
)

object SyncStatus {
    private val _state = MutableStateFlow(SyncSnapshot())
    val state: StateFlow<SyncSnapshot> = _state.asStateFlow()

    fun beganSync() {
        _state.value = _state.value.copy(
            phase = Phase.Syncing,
            lastAttemptMs = System.currentTimeMillis(),
        )
    }

    fun synced(newRows: Int) {
        val now = System.currentTimeMillis()
        _state.value = _state.value.copy(
            phase = Phase.Ok(newRows),
            lastSuccessMs = now,
            lastAttemptMs = now,
            consecutiveFailures = 0,
        )
    }

    fun failed(message: String) {
        _state.value = _state.value.copy(
            phase = Phase.Failed(message),
            lastAttemptMs = System.currentTimeMillis(),
            consecutiveFailures = _state.value.consecutiveFailures + 1,
        )
    }
}
