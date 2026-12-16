package com.ouroboros.ring.train

import android.content.Context
import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.time.LocalDate

@Serializable
data class IntakeChatMessage(
    val role: String,
    val text: String,
)

@Serializable
data class TapEditsState(
    @SerialName("schedule_mode") val scheduleMode: String = "weekdays",
    val weekdays: List<String> = listOf("monday", "wednesday", "friday"),
    @SerialName("every_n_days") val everyNDays: Int = 2,
    val equipment: List<String> = emptyList(),
    @SerialName("walks_enabled") val walksEnabled: Boolean = true,
    @SerialName("walks_target") val walksTarget: Int = 3,
    @SerialName("walk_min_minutes") val walkMinMinutes: Int = 10,
    @SerialName("steps_target") val stepsTarget: Int = 8000,
    @SerialName("pt_warmup_enabled") val ptWarmupEnabled: Boolean = false,
    val substitutions: List<ProfileSubstitution> = emptyList(),
    @SerialName("drop_exercises") val dropExercises: List<String> = emptyList(),
) {
    fun toPreviewEdits(): ProfilePreviewEdits = ProfilePreviewEdits(
        schedule = if (scheduleMode == "every_n_days") {
            ProfileScheduleEdit(
                mode = "every_n_days",
                weekdays = ALL_WEEKDAYS,
                everyNDays = everyNDays,
            )
        } else {
            ProfileScheduleEdit(
                mode = "weekdays",
                weekdays = weekdays,
                everyNDays = null,
            )
        },
        equipment = equipment,
        postMealWalks = ProfilePostMealWalks(
            enabled = walksEnabled,
            walksTarget = walksTarget,
            walkMinMinutes = walkMinMinutes,
        ),
        stepsTarget = stepsTarget,
        ptWarmupEnabled = ptWarmupEnabled,
        substitutions = substitutions,
        dropExercises = dropExercises,
    )

    companion object {
        val ALL_WEEKDAYS = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")

        fun fromProfileView(view: TrainingProfileView): TapEditsState {
            val p = view.profile
            val every = p.schedule.everyNDays
            return TapEditsState(
                scheduleMode = if (every != null && every > 1) "every_n_days" else "weekdays",
                weekdays = p.schedule.weekdays.ifEmpty { listOf("monday", "wednesday", "friday") },
                everyNDays = every ?: 2,
                equipment = p.equipment,
                walksEnabled = p.daily.postMealWalks.enabled,
                walksTarget = p.daily.postMealWalks.walksTarget.coerceAtLeast(1),
                walkMinMinutes = p.daily.postMealWalks.walkMinMinutes.coerceAtLeast(5),
                stepsTarget = p.daily.stepsTarget,
                ptWarmupEnabled = p.ptWarmup.enabled,
                substitutions = p.substitutions.map { ProfileSubstitution(fromId = it.fromId, toId = it.toId, reason = it.reason) },
                dropExercises = p.dropExercises,
            )
        }
    }
}

@Serializable
internal data class PersistedIntakeDraft(
    @SerialName("is_open") val isOpen: Boolean = false,
    @SerialName("intent_hint") val intentHint: String = "edit",
    @SerialName("session_id") val sessionId: String = "",
    @SerialName("typed_text") val typedText: String = "",
    val messages: List<IntakeChatMessage> = emptyList(),
    val question: String? = null,
    val suggestions: List<IntakeSuggestion> = emptyList(),
    @SerialName("model_unavailable") val modelUnavailable: Boolean = false,
    @SerialName("retry_utterance") val retryUtterance: String? = null,
    @SerialName("retry_mode") val retryMode: String? = null,
    @SerialName("show_quick_adjustments") val showQuickAdjustments: Boolean = false,
    val proposal: IntakeProposal? = null,
    @SerialName("tap_edits") val tapEdits: TapEditsState? = null,
    /** He changed a tap control and has not activated or discarded it: a fresh profile never resets his choices. */
    @SerialName("tap_edits_dirty") val tapEditsDirty: Boolean = false,
    /** A message left and its answer is not here: found on the next start, it comes back with Retry. */
    val sending: Boolean = false,
    /** The preview whose Activate got no answer: the change may be active. */
    @SerialName("unsure_proposal_id") val unsureProposalId: String? = null,
    @SerialName("status_message") val statusMessage: String? = null,
    @SerialName("error_message") val errorMessage: String? = null,
)

enum class IntakeInFlight {
    LOADING_PROFILE,
    SENDING_TURN,
    PREVIEWING_TAP,
    ACTIVATING,
    DISCARDING,
}

data class IntakeUiState(
    val isOpen: Boolean = false,
    val intentHint: String = "edit",
    val sessionId: String,
    val profileView: TrainingProfileView? = null,
    val typedText: String = "",
    /** Goes up only when the app changes [typedText] itself (sent, restored), never on his typing. */
    val typedRev: Int = 0,
    val messages: List<IntakeChatMessage> = emptyList(),
    val question: String? = null,
    val suggestions: List<IntakeSuggestion> = emptyList(),
    val modelUnavailable: Boolean = false,
    val retryUtterance: String? = null,
    val retryMode: String? = null,
    val showQuickAdjustments: Boolean = false,
    val proposal: IntakeProposal? = null,
    val tapEdits: TapEditsState = TapEditsState(),
    val tapEditsDirty: Boolean = false,
    val inFlight: IntakeInFlight? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    /** Why the latest settings could not be loaded; null once they are. */
    val profileError: String? = null,
    /** The preview whose Activate got no answer: the change may be active. */
    val unsureProposalId: String? = null,
) {
    /** The open diff card may already be active: its Activate left and no answer came. */
    val mayBeActive: Boolean get() = proposal != null && proposal.proposalId == unsureProposalId
    val busy: Boolean get() = inFlight != null && inFlight != IntakeInFlight.LOADING_PROFILE
    val sendingTurn: Boolean get() = inFlight == IntakeInFlight.SENDING_TURN
    val previewingTap: Boolean get() = inFlight == IntakeInFlight.PREVIEWING_TAP
    val activating: Boolean get() = inFlight == IntakeInFlight.ACTIVATING
    val discarding: Boolean get() = inFlight == IntakeInFlight.DISCARDING
}

/**
 * The controller of the "Adjust program" sheet (plan S4, J3), plain Kotlin
 * apart from [get].
 *
 * Drives conversational turns (/training/intake/turn), clarifying suggestion
 * chips, busy-model fallback (model_unavailable -> quick adjustments),
 * zero-model tap previews (/training/profile/preview), the diff card with
 * activation date, Activate (/training/profile/confirm), Discard
 * (/training/profile/discard), and automatic reload when the server refused
 * a card. What each answer means is read in [ServerAnswer]; every message
 * says what happened and what he can do next.
 *
 * The diff card belongs to the message or the tap controls it was made from:
 * sending another message, asking for a preview or changing a tap control
 * removes it, on screen and on disk, so an outdated one can never be
 * activated, also not after a restart (review round 1, finding 6).
 *
 * The state is kept in [dir] so rotation, leaving the app, or process
 * recreation never drops his draft. Files are touched on [io] only: nothing
 * is read before [load], typing is written [saveDelayMs] after the last
 * change, and [flush] (the sheet's stop) writes at once. Actions run in an
 * app-level scope ([act]), so closing the screen never cancels one; a message
 * the process lost comes back with Retry. Every action guards concurrent taps
 * synchronously so double-tapping never sends two commits.
 */
class IntakeController(
    private val dir: File,
    private val repo: TrainRepo,
    private val todayProvider: () -> LocalDate = { LocalDate.now() },
    private val newId: () -> String = { TrainRepo.newId() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val saveDelayMs: Long = SAVE_DELAY_MS,
) {
    private val api: TrainApi get() = repo.api
    private val draftFile get() = File(dir, DRAFT_FILE)
    private val profileCacheFile get() = File(dir, PROFILE_CACHE_FILE)
    private val lock = Any()
    private val writeLock = Any()
    @Volatile private var loaded = false
    private var saveJob: Job? = null

    private val _state: MutableStateFlow<IntakeUiState> = MutableStateFlow(IntakeUiState(sessionId = newId()))
    val state: StateFlow<IntakeUiState> = _state

    private val _activations = MutableStateFlow(0)
    /** Grows with every activated change, so the Train tab shows the new plan. */
    val activations: StateFlow<Int> = _activations

    /** Run an action of the sheet in the app's scope: it ends even when the sheet is gone. */
    fun act(block: suspend IntakeController.() -> Unit): Job = scope.launch { block() }

    /** Read the kept draft, once. Every action waits for it. */
    suspend fun load() {
        if (loaded) return
        val read = withContext(io) { readState() }
        synchronized(lock) {
            if (loaded) return
            _state.value = read
            loaded = true
        }
    }

    suspend fun open(intentHint: String = "edit") {
        load()
        change { it.copy(isOpen = true, intentHint = intentHint, statusMessage = null, errorMessage = null) }
        saveNow()
        refreshProfile()
    }

    fun close() {
        change { it.copy(isOpen = false, errorMessage = null) }
        flush()
    }

    fun setTypedText(text: String) {
        change { it.copy(typedText = text) }
        saveSoon()
    }

    fun toggleQuickAdjustments(expanded: Boolean? = null) {
        change { it.copy(showQuickAdjustments = expanded ?: !it.showQuickAdjustments) }
        saveSoon()
    }

    /** He changed a tap control: a diff card made before it is outdated and goes. Nothing changes while an action runs. */
    fun updateTapEdits(transform: (TapEditsState) -> TapEditsState) {
        var outdated = false
        synchronized(lock) {
            val cur = _state.value
            val next = transform(cur.tapEdits)
            if (cur.busy || next == cur.tapEdits) return
            outdated = cur.proposal != null
            _state.value = cur.copy(
                tapEdits = next,
                tapEditsDirty = true,
                proposal = null,
                statusMessage = if (outdated) PREVIEW_OUTDATED else cur.statusMessage,
            )
        }
        if (outdated) flush() else saveSoon()
    }

    fun clearMessages() {
        synchronized(lock) {
            val cur = _state.value
            if (cur.busy) return
            _state.value = cur.copy(
                sessionId = newId(),
                messages = emptyList(),
                question = null,
                suggestions = emptyList(),
                modelUnavailable = false,
                retryUtterance = null,
                retryMode = null,
                proposal = null,
                tapEdits = fromProfile(cur),
                tapEditsDirty = false,
                statusMessage = null,
                errorMessage = null,
            )
        }
        flush()
    }

    /** GET /training/profile; populates tap controls and caches on disk. A failure says why ([IntakeUiState.profileError]). */
    suspend fun refreshProfile(): TrainingProfileView? {
        load()
        val started = synchronized(lock) {
            if (_state.value.inFlight != null) false else {
                _state.value = _state.value.copy(inFlight = IntakeInFlight.LOADING_PROFILE)
                true
            }
        }
        try {
            val res = api.profile()
            val parsed = (res as? PostResult.Ok)?.let { TrainingProfileView.serializer().decodeTrainingContract(it.body) }
            if (parsed == null) {
                change { it.copy(profileError = ServerAnswer.why(res)) }
                return null
            }
            withContext(io) {
                synchronized(writeLock) {
                    writeAtomic(profileCacheFile, TrainingProfileView.serializer().encodeTrainingContract(parsed))
                }
            }
            change { cur ->
                val his = cur.tapEditsDirty || cur.proposal != null
                cur.copy(profileView = parsed, profileError = null, tapEdits = if (his) cur.tapEdits else TapEditsState.fromProfileView(parsed))
            }
            saveNow()
            return parsed
        } finally {
            if (started) clearInFlight(IntakeInFlight.LOADING_PROFILE)
        }
    }

    /** Send a conversational turn (typed or voice). False when empty or another action is in flight. */
    suspend fun sendTurn(
        utterance: String = _state.value.typedText,
        mode: String = "text",
    ): Boolean = send(utterance, mode, again = false)

    /**
     * One turn. Before the request the message is on disk with its Retry and
     * the old diff card is gone; the answer (or a refusal) clears the Retry.
     */
    private suspend fun send(utterance: String, mode: String, again: Boolean): Boolean {
        load()
        val trimmed = utterance.trim()
        if (trimmed.isEmpty()) return false
        val sessionId: String
        val hint: String
        synchronized(lock) {
            val cur = _state.value
            if (cur.busy) return false
            sessionId = cur.sessionId
            hint = cur.intentHint
            _state.value = cur.copy(
                inFlight = IntakeInFlight.SENDING_TURN,
                typedText = if (!again && utterance == cur.typedText) "" else cur.typedText,
                typedRev = if (!again && utterance == cur.typedText) cur.typedRev + 1 else cur.typedRev,
                messages = if (again) cur.messages else cur.messages + IntakeChatMessage("user", trimmed),
                retryUtterance = trimmed,
                retryMode = mode,
                proposal = null,
                statusMessage = null,
                errorMessage = null,
            )
        }
        try {
            saveNow()
            val res = api.intakeTurn(
                IntakeTurnRequest(sessionId = sessionId, utterance = trimmed, mode = mode, intentHint = hint),
            )
            val reply = (res as? PostResult.Ok)?.let { IntakeReply.serializer().decodeTrainingContract(it.body) }
            change { cur ->
                when {
                    reply != null -> withReply(cur, reply, lastUtterance = trimmed, lastMode = mode)
                    ServerAnswer.refusal(res)?.code == ServerAnswer.NO_PROFILE -> cur.copy(errorMessage = ServerAnswer.why(res))
                    // The same message is refused again: no Try again for it.
                    ServerAnswer.refusedForGood(res) -> cur.copy(
                        errorMessage = ServerAnswer.why(res) +
                            if (res is PostResult.TooLarge) " Say it in fewer words." else " Say it another way, or use quick adjustments below.",
                        retryUtterance = null,
                        retryMode = null,
                        showQuickAdjustments = true,
                    )
                    // Quick adjustments need the same server: they help only when it can be reached as it is.
                    ServerAnswer.notThrough(res) ->
                        cur.copy(errorMessage = ServerAnswer.why(res) + " Your message is kept: tap Try again after that.")
                    else -> cur.copy(
                        errorMessage = ServerAnswer.why(res) + " Your message is kept: tap Try again, or use quick adjustments below.",
                        showQuickAdjustments = true,
                    )
                }.copy(inFlight = null)
            }
            saveNow()
            return reply != null
        } catch (e: CancellationException) {
            change { if (it.sendingTurn) it.copy(inFlight = null, errorMessage = INTERRUPTED) else it }
            saveNow()
            throw e
        } finally {
            clearInFlight(IntakeInFlight.SENDING_TURN)
        }
    }

    /** Tap a clarifying chip returned by needs_clarification or question. */
    suspend fun pickSuggestion(suggestion: IntakeSuggestion): Boolean =
        sendTurn(utterance = suggestion.replyText, mode = "text")

    /** Retry the last message after model_unavailable, a transient error or an interruption. It is not shown twice. */
    suspend fun retryLastTurn(): Boolean {
        val cur = _state.value
        val text = cur.retryUtterance ?: return false
        return send(text, cur.retryMode ?: "text", again = true)
    }

    /** Zero-model deterministic preview (/training/profile/preview). */
    suspend fun previewTapEdits(explicitEdits: ProfilePreviewEdits? = null): Boolean {
        load()
        val sessionId: String
        val edits: ProfilePreviewEdits
        synchronized(lock) {
            val cur = _state.value
            if (cur.busy) return false
            sessionId = cur.sessionId
            edits = explicitEdits ?: cur.tapEdits.toPreviewEdits()
            _state.value = cur.copy(
                inFlight = IntakeInFlight.PREVIEWING_TAP,
                proposal = null,
                statusMessage = null,
                errorMessage = null,
            )
        }
        try {
            saveNow()
            val res = api.previewProfile(ProfilePreviewRequest(sessionId = sessionId, edits = edits))
            val reply = (res as? PostResult.Ok)?.let { IntakeReply.serializer().decodeTrainingContract(it.body) }
            change { cur ->
                when {
                    reply != null -> withReply(cur, reply, lastUtterance = null, lastMode = null)
                    ServerAnswer.refusal(res)?.code == ServerAnswer.NO_PROFILE -> cur.copy(errorMessage = ServerAnswer.why(res))
                    ServerAnswer.refusedForGood(res) ->
                        cur.copy(errorMessage = ServerAnswer.why(res) + " Change your choices below and preview again.")
                    else -> cur.copy(errorMessage = ServerAnswer.why(res) + " Your choices are kept: tap Preview changes again after that.")
                }.copy(inFlight = null)
            }
            saveNow()
            return reply != null
        } finally {
            clearInFlight(IntakeInFlight.PREVIEWING_TAP)
        }
    }

    /**
     * Activate the open diff card (/training/profile/confirm).
     *  - Double taps are blocked synchronously.
     *  - On 200: clears the diff card, reloads profile and refreshes today's plan.
     *  - No answer, or one that says nothing about the change (a lost reply, a
     *    5xx): it may be active by now. The card stays and says so, also after
     *    a restart; Activate again is safe (the server answers already_confirmed).
     *  - Turned away before the server read it (no network, 401, 404 without a
     *    body, 411): nothing changed, the card stays.
     *  - Refused (409, 404, 422...): nothing changed, the card goes, the reason
     *    shows and the latest profile loads. Tap choices made on an older
     *    program start over from the latest one.
     */
    suspend fun activateProposal(): Boolean {
        load()
        val proposal: IntakeProposal
        val unsureBefore: String?
        synchronized(lock) {
            val cur = _state.value
            if (cur.busy) return false
            proposal = cur.proposal ?: return false
            unsureBefore = cur.unsureProposalId
            _state.value = cur.copy(
                inFlight = IntakeInFlight.ACTIVATING,
                unsureProposalId = proposal.proposalId,
                statusMessage = null,
                errorMessage = null,
            )
        }
        var reload = false
        var activated = false
        try {
            saveNow() // a process killed from here on comes back with "may already be active"
            val res = api.confirmProfile(ProfileConfirmRequest(proposalId = proposal.proposalId))
            val confirmed = (res as? PostResult.Ok)?.let { ProfileConfirmResponse.serializer().decodeTrainingContract(it.body) }
            val code = ServerAnswer.refusal(res)?.code
            when {
                confirmed != null -> {
                    activated = true
                    reload = true
                    change {
                        activeNow(it, if (confirmed.alreadyConfirmed) "These changes were already saved. Active from ${confirmed.effectiveFrom}."
                            else "Changes saved. Active starting ${confirmed.effectiveFrom}.")
                    }
                }
                ServerAnswer.refusedForGood(res) -> {
                    // A preview only its date or its place in the conversation outdated keeps his tap choices;
                    // any other 409 was made on older settings.
                    val older = res is PostResult.Invalid && res.code == 409 && code !in KEEPS_CHOICES
                    reload = code != ServerAnswer.NO_PROFILE
                    change { cur ->
                        cur.copy(
                            proposal = null,
                            unsureProposalId = null,
                            tapEditsDirty = cur.tapEditsDirty && !older,
                            errorMessage = confirmRefused(res, unsure = unsureBefore == proposal.proposalId),
                        )
                    }
                }
                TrainRepo.neverLeft(res) || ServerAnswer.notThrough(res) -> change { cur ->
                    cur.copy(
                        unsureProposalId = unsureBefore,
                        errorMessage = ServerAnswer.why(res) + " " +
                            (if (unsureBefore == proposal.proposalId) MAY_BE_ACTIVE else "Nothing was changed. The preview stays here: tap Activate again after that."),
                    )
                }
                else -> change { cur -> cur.copy(errorMessage = ServerAnswer.why(res) + " " + MAY_BE_ACTIVE) }
            }
            saveNow()
        } finally {
            clearInFlight(IntakeInFlight.ACTIVATING)
        }
        if (activated) showActiveProgram() else if (reload) refreshProfile()
        return activated
    }

    /**
     * Discard the open diff card (/training/profile/discard). True only when
     * the server discarded it, or has no such preview (then nothing of it is
     * active). A 409 proposal_confirmed means the opposite of discarded: the
     * change is active, so the card goes, the message says so and from when,
     * and the profile and today's plan load again.
     */
    suspend fun discardProposal(): Boolean {
        load()
        val proposal: IntakeProposal
        val unsure: Boolean
        synchronized(lock) {
            val cur = _state.value
            if (cur.busy) return false
            proposal = cur.proposal ?: return false
            unsure = cur.mayBeActive
            _state.value = cur.copy(
                inFlight = IntakeInFlight.DISCARDING,
                statusMessage = null,
                errorMessage = null,
            )
        }
        var gone = false
        var active = false
        var reload = false
        try {
            val res = api.discardProfile(ProfileDiscardRequest(proposalId = proposal.proposalId))
            val discarded = (res as? PostResult.Ok)
                ?.let { ProfileDiscardResponse.serializer().decodeTrainingContract(it.body) }?.discarded == true
            val code = ServerAnswer.refusal(res)?.code
            when {
                discarded || code == ServerAnswer.UNKNOWN_PROPOSAL -> {
                    gone = true
                    change { cur ->
                        cur.copy(
                            proposal = null,
                            unsureProposalId = null,
                            tapEdits = fromProfile(cur),
                            tapEditsDirty = false,
                            statusMessage = if (discarded) "Changes discarded."
                                else "The server does not have this preview any more, so there was nothing to discard. Your program did not change.",
                        )
                    }
                }
                code == ServerAnswer.PROPOSAL_CONFIRMED -> {
                    active = true
                    change {
                        activeNow(it, "This change was already activated, so it was not discarded. It is active from ${proposal.effectiveFrom}.")
                    }
                }
                ServerAnswer.refusedForGood(res) -> {
                    reload = code != ServerAnswer.NO_PROFILE
                    change { cur ->
                        cur.copy(
                            proposal = null,
                            unsureProposalId = null,
                            errorMessage = ServerAnswer.why(res) + " The preview is closed on this phone, but the server did not discard it." +
                                if (unsure) " The change may already be active; check your settings below." else "",
                        )
                    }
                }
                else -> change { cur ->
                    cur.copy(errorMessage = ServerAnswer.why(res) + " The preview stays here: tap Discard again after that." +
                        if (unsure) " $MAY_BE_ACTIVE" else "")
                }
            }
            saveNow()
        } finally {
            clearInFlight(IntakeInFlight.DISCARDING)
        }
        if (active) showActiveProgram() else if (reload) refreshProfile()
        return gone
    }

    /** [cur] once the change of its card is active on the server: the card and its conversation are done. */
    private fun activeNow(cur: IntakeUiState, message: String): IntakeUiState = cur.copy(
        sessionId = newId(),
        proposal = null,
        unsureProposalId = null,
        tapEditsDirty = false,
        question = null,
        suggestions = emptyList(),
        modelUnavailable = false,
        retryUtterance = null,
        retryMode = null,
        statusMessage = message,
        errorMessage = null,
    )

    /** A change is active: the profile and today's plan load again, and the Train tab shows them. */
    private suspend fun showActiveProgram() {
        refreshProfile()
        repo.refreshToday(todayProvider())
        _activations.value += 1
    }

    /**
     * Why Activate was refused and what to do next; the card is gone. The
     * server looks for an earlier activation before any 409, so those prove
     * nothing was changed. A malformed or too large request proves nothing
     * about an earlier Activate that got no answer ([unsure]).
     */
    private fun confirmRefused(res: PostResult, unsure: Boolean): String {
        val said = ServerAnswer.refusal(res)
        return when (said?.code) {
            ServerAnswer.STALE_BASE -> "Your program changed since this preview, so it was not activated. Preview your changes again."
            ServerAnswer.PROPOSAL_DISCARDED -> "That preview was already discarded. Preview your changes again."
            ServerAnswer.PROPOSAL_SUPERSEDED -> "A later message replaced that preview, so it was not activated. Preview your changes again."
            ServerAnswer.UNKNOWN_PROPOSAL -> "The server does not have that preview any more. Preview your changes again."
            // Today was trained on, or the preview only expired overnight: the server's sentence says which.
            ServerAnswer.TODAY_STARTED -> ServerAnswer.why(res) +
                (said.suggestedEffectiveFrom?.let { " The change can start on $it." } ?: "")
            ServerAnswer.NO_PROFILE -> ServerAnswer.why(res)
            ServerAnswer.PROPOSAL_INVALID -> ServerAnswer.why(res)
            else -> ServerAnswer.why(res) +
                if (unsure) " Your earlier tap may have activated the change; check your settings below before you preview again."
                else " Nothing was changed. Preview your changes again."
        }
    }

    /** [cur] with the server's answer. The diff card is the one of this answer, or none: an older one never stays. */
    private fun withReply(cur: IntakeUiState, reply: IntakeReply, lastUtterance: String?, lastMode: String?): IntakeUiState {
        val unavailable = reply.state == "model_unavailable" || !reply.modelAvailable
        val again = unavailable && reply.retryable
        return cur.copy(
            sessionId = cur.sessionId.ifBlank { reply.sessionId },
            messages = if (reply.assistantMessage.isBlank()) cur.messages
                else cur.messages + IntakeChatMessage("assistant", reply.assistantMessage),
            question = reply.question,
            suggestions = reply.suggestions,
            modelUnavailable = unavailable,
            retryUtterance = if (again) lastUtterance else null,
            retryMode = if (again) lastMode else null,
            showQuickAdjustments = unavailable || cur.showQuickAdjustments,
            proposal = reply.proposal,
            errorMessage = null,
        )
    }

    private fun fromProfile(s: IntakeUiState): TapEditsState =
        s.profileView?.let { TapEditsState.fromProfileView(it) } ?: s.tapEdits

    private fun clearInFlight(expected: IntakeInFlight) {
        synchronized(lock) {
            if (_state.value.inFlight == expected) {
                _state.value = _state.value.copy(inFlight = null)
            }
        }
    }

    private fun change(transform: (IntakeUiState) -> IntakeUiState) {
        synchronized(lock) { _state.value = transform(_state.value) }
    }

    /** Write the state once he stopped typing for [saveDelayMs]. */
    private fun saveSoon() = schedule(saveDelayMs)

    /** Write the state now, off the main thread (the sheet closed, or the app went to the background). */
    fun flush(): Job = schedule(0)

    private fun schedule(delayMs: Long): Job = synchronized(lock) {
        saveJob?.cancel()
        scope.launch {
            if (delayMs > 0) delay(delayMs)
            withContext(NonCancellable + io) { write() }
        }.also { saveJob = it }
    }

    private suspend fun saveNow() {
        synchronized(lock) { saveJob?.cancel() }
        withContext(NonCancellable + io) { write() }
    }

    /** Always the newest state: two writes never leave the older one on disk. Nothing before [load] read the file. */
    private fun write() = synchronized(writeLock) {
        if (!loaded) return@synchronized
        val s = _state.value
        val draft = PersistedIntakeDraft(
            isOpen = s.isOpen,
            intentHint = s.intentHint,
            sessionId = s.sessionId,
            typedText = s.typedText,
            messages = s.messages,
            question = s.question,
            suggestions = s.suggestions,
            modelUnavailable = s.modelUnavailable,
            retryUtterance = s.retryUtterance,
            retryMode = s.retryMode,
            showQuickAdjustments = s.showQuickAdjustments,
            proposal = s.proposal,
            tapEdits = s.tapEdits,
            tapEditsDirty = s.tapEditsDirty,
            sending = s.sendingTurn,
            unsureProposalId = s.unsureProposalId,
            statusMessage = s.statusMessage,
            errorMessage = s.errorMessage,
        )
        writeAtomic(draftFile, TrainJson.encodeToString(PersistedIntakeDraft.serializer(), draft))
    }

    private fun readState(): IntakeUiState {
        val cachedProfile = if (profileCacheFile.exists()) {
            TrainingProfileView.serializer().decodeTrainingContract(profileCacheFile.readText())
        } else {
            null
        }
        val persisted = if (draftFile.exists()) {
            PersistedIntakeDraft.serializer().decodeOrNull(draftFile.readText())
        } else {
            null
        }
        val defaultEdits = cachedProfile?.let { TapEditsState.fromProfileView(it) } ?: TapEditsState()
        if (persisted == null) {
            return IntakeUiState(
                sessionId = newId(),
                profileView = cachedProfile,
                tapEdits = defaultEdits,
            )
        }
        val lost = persisted.sending && persisted.retryUtterance != null
        return IntakeUiState(
            isOpen = persisted.isOpen,
            intentHint = persisted.intentHint,
            sessionId = persisted.sessionId.ifBlank { newId() },
            profileView = cachedProfile,
            typedText = persisted.typedText,
            typedRev = 1,
            messages = persisted.messages,
            question = persisted.question,
            suggestions = persisted.suggestions,
            modelUnavailable = persisted.modelUnavailable,
            retryUtterance = persisted.retryUtterance,
            retryMode = persisted.retryMode,
            showQuickAdjustments = persisted.showQuickAdjustments,
            proposal = persisted.proposal,
            tapEdits = persisted.tapEdits ?: defaultEdits,
            tapEditsDirty = persisted.tapEditsDirty,
            unsureProposalId = persisted.unsureProposalId,
            statusMessage = persisted.statusMessage,
            errorMessage = if (lost) INTERRUPTED else persisted.errorMessage,
        )
    }

    private fun writeAtomic(f: File, text: String) {
        dir.mkdirs()
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    companion object {
        const val DRAFT_FILE = "train_intake_draft.json"
        const val PROFILE_CACHE_FILE = "train_profile_cache.json"
        private const val SAVE_DELAY_MS = 400L
        const val INTERRUPTED = "Your last message was interrupted before an answer came. Tap Try again to send it again."
        const val MAY_BE_ACTIVE = "This change may already be active. Tapping Activate again is safe: it is never applied twice."

        /** The 409s that refuse a preview for its date or its place in the conversation, not for his choices. */
        private val KEEPS_CHOICES = setOf(ServerAnswer.TODAY_STARTED, ServerAnswer.PROPOSAL_DISCARDED, ServerAnswer.PROPOSAL_SUPERSEDED)
        const val PREVIEW_OUTDATED = "You changed a setting, so the earlier preview is gone. Tap Preview changes to see the new one."

        @Volatile private var instance: IntakeController? = null

        /** The app's one controller: it outlives the Train tab, so an action in flight does too. */
        fun get(context: Context): IntakeController = instance ?: synchronized(this) {
            instance ?: TrainSyncWorker.repo(context.applicationContext).let { repo ->
                IntakeController(repo.dir, repo, scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
            }.also { instance = it }
        }

        /** Plain-words label for a diff item's field key (no schema or version jargon). */
        fun plainFieldName(field: String): String = when (field) {
            "daily.post_meal_walks", "post_meal_walks" -> "Walks after meals"
            "daily.steps_target", "steps_target" -> "Daily steps goal"
            "schedule", "schedule.weekdays", "schedule.every_n_days" -> "Training days"
            "equipment" -> "Available equipment"
            "pt_warmup", "pt_warmup.enabled", "pt_warmup_enabled" -> "Physical therapy warm-up"
            "substitutions" -> "Exercise swaps"
            "drop_exercises" -> "Skipped exercises"
            "injuries" -> "Injuries and limits"
            "caution" -> "Safety note"
            else -> field.substringAfterLast('.').replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
        }

        /** One plain-words line describing a single diff item. */
        fun plainDiffLine(item: ProfileDiffItem): String {
            // A swapped exercise is named by its two sides, not by the id of its slot.
            val swap = item.field.contains('.') && !item.field.startsWith("daily.") && !item.field.startsWith("drop_exercises.")
            val label = if (swap) "Swap" else plainFieldName(item.field)
            return when {
                item.before != null && item.after != null -> "$label: ${item.before} -> ${item.after}"
                item.after != null -> "$label: ${item.after}"
                item.before != null -> "$label: removed ${item.before}"
                else -> label
            }
        }
    }
}
