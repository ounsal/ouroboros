@file:OptIn(ExperimentalSerializationApi::class)

package com.ouroboros.ring.train

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * Wire shapes of the training routes (plan "Records and wire shapes").
 * Every field on v1-v3 cached shapes has a default so a server that adds or
 * omits a field never breaks the cached copy. Nulls and defaults are always
 * encoded, as the reader's HcJson does, so the server sees every key.
 */
val TrainJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
    coerceInputValues = true
}

/**
 * Strict contract JSON for training-v4-contract/1: ignores unknown keys and
 * refuses missing required keys (required properties have no default).
 */
val TrainContractJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

fun <T> KSerializer<T>.decodeTrainingContract(text: String): T? =
    runCatching { TrainContractJson.decodeFromString(this, text) }.getOrNull()

fun <T> KSerializer<T>.encodeTrainingContract(value: T): String =
    TrainContractJson.encodeToString(this, value)

const val SET_SCHEMA = "training_set/1"
const val EVENT_SCHEMA = "training_event/1"
const val TODAY_SCHEMA = "training_today/1"

const val REPEAT_PREVIEW_REQ_SCHEMA = "training_repeat_preview_request/1"
const val REPEAT_PREVIEW_SCHEMA = "training_repeat_preview/1"
const val REPEAT_REQ_SCHEMA = "training_repeat_request/1"
const val REPEAT_RESP_SCHEMA = "training_repeat_response/1"
const val REPEAT_UNDO_REQ_SCHEMA = "training_repeat_undo_request/1"
const val REPEAT_UNDO_RESP_SCHEMA = "training_repeat_undo_response/1"
const val PROFILE_VIEW_SCHEMA = "training_profile_view/1"
const val PROFILE_SCHEMA = "training_profile/1"
const val INTAKE_TURN_REQ_SCHEMA = "training_intake_turn_request/1"
const val INTAKE_REPLY_SCHEMA = "training_intake_reply/1"
const val PROFILE_PREVIEW_REQ_SCHEMA = "training_profile_preview_request/1"
const val PROFILE_CONFIRM_REQ_SCHEMA = "training_profile_confirm_request/1"
const val PROFILE_CONFIRM_RESP_SCHEMA = "training_profile_confirm_response/1"
const val PROFILE_DISCARD_REQ_SCHEMA = "training_profile_discard_request/1"
const val PROFILE_DISCARD_RESP_SCHEMA = "training_profile_discard_response/1"

@Serializable
data class LoadStep(
    val kind: String = "fixed",
    val unit: String = "kg",
    val step: Double? = null,
    val values: List<Double> = emptyList(),
)

@Serializable
data class TrainVideo(
    val url: String? = null,
    @SerialName("youtube_id") val youtubeId: String? = null,
    val channel: String? = null,
    val reason: String? = null,
    /** verified, waiting (rejected and not yet replaced), or absent. */
    val state: String? = null,
)

@Serializable
data class TrainTarget(
    @SerialName("load_kg") val loadKg: Double? = null,
    @SerialName("display_load") val displayLoad: Double? = null,
    @SerialName("display_unit") val displayUnit: String? = null,
    val reason: String? = null,
    // The progression rule's other outputs, when the server sends them.
    val sets: Int? = null,
    @SerialName("rep_min") val repMin: Int? = null,
    @SerialName("rep_max") val repMax: Int? = null,
    @SerialName("distance_m") val distanceM: Double? = null,
    @SerialName("rir_min") val rirMin: Int? = null,
    @SerialName("rir_max") val rirMax: Int? = null,
    val deload: Boolean? = null,
)

/** A stored set as the server returns it in last[] and logged[]. */
@Serializable
data class LoggedSet(
    @SerialName("set_id") val setId: String? = null,
    @SerialName("local_date") val localDate: String? = null,
    @SerialName("set_index") val setIndex: Int = 0,
    @SerialName("load_value") val loadValue: Double? = null,
    val unit: String = "kg",
    @SerialName("load_kg") val loadKg: Double? = null,
    val reps: Int? = null,
    @SerialName("distance_m") val distanceM: Double? = null,
    val rir: Int? = null,
)

@Serializable
data class TrainExercise(
    val id: String = "",
    val name: String = "",
    val aliases: List<String> = emptyList(),
    val equipment: String? = null,
    @SerialName("load_step") val loadStep: LoadStep? = null,
    val sets: Int = 0,
    /** reps or distance_m. */
    val measure: String = "reps",
    @SerialName("rep_min") val repMin: Int? = null,
    @SerialName("rep_max") val repMax: Int? = null,
    @SerialName("distance_m") val distanceM: Double? = null,
    @SerialName("rest_s") val restS: Int = 90,
    @SerialName("per_side") val perSide: Boolean = false,
    val figure: String? = null,
    @SerialName("ramp_up_sets") val rampUpSets: Int? = null,
    val video: TrainVideo? = null,
    val cues: List<String> = emptyList(),
    val guide: String? = null,
    val target: TrainTarget? = null,
    val last: List<LoggedSet> = emptyList(),
    val logged: List<LoggedSet> = emptyList(),
) {
    val isDistance: Boolean get() = measure == "distance_m"
    val isBodyweight: Boolean get() = loadStep?.kind == "none" || equipment == "bodyweight"

    /** Sets to do today: the server's target first, else the program's count. */
    val targetSets: Int get() = target?.sets ?: sets
}

@Serializable
data class DailyItem(
    /** steps, walk, stretch (warmup and strength may appear too). */
    val item: String = "",
    /** Usually a number (8000 steps, 3 walks); kept as JSON so another shape never breaks the cache. */
    val target: JsonElement? = null,
    val value: JsonElement? = null,
    /** done, partial, missed, pending. */
    val status: String = "pending",
    val name: String? = null,
    val video: TrainVideo? = null,
) {
    val targetNumber: Double? get() = (target as? JsonPrimitive)?.doubleOrNull
    val valueNumber: Double? get() = (value as? JsonPrimitive)?.doubleOrNull
}

/** The program's daily stretch (top-level `stretch` of training_today/1, kept for older servers). */
@Serializable
data class StretchBlock(
    val name: String? = null,
    val video: TrainVideo? = null,
)

@Serializable
data class NextSession(
    val date: String? = null,
    val kind: String? = null,
    @SerialName("program_version") val programVersion: Int? = null,
    @SerialName("week_index") val weekIndex: Int? = null,
    val deload: Boolean = false,
    val exercises: List<TrainExercise> = emptyList(),
)

/**
 * next_session is "the same exercise shape for the next letter". Accept
 * either an object with exercises[] or a bare list of exercises.
 */
object NextSessionSerializer : JsonTransformingSerializer<NextSession>(NextSession.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement =
        if (element is JsonArray) buildJsonObject { put("exercises", element) } else element
}

@Serializable
data class TrainToday(
    val schema: String = TODAY_SCHEMA,
    val date: String = "",
    @SerialName("program_version") val programVersion: Int? = null,
    /** A, B or rest. */
    val kind: String = "rest",
    @SerialName("week_index") val weekIndex: Int? = null,
    val deload: Boolean = false,
    val caution: String? = null,
    val warmup: List<TrainExercise> = emptyList(),
    val exercises: List<TrainExercise> = emptyList(),
    val daily: List<DailyItem> = emptyList(),
    @SerialName("next_session")
    @Serializable(with = NextSessionSerializer::class)
    val nextSession: NextSession? = null,
    /** Optional: the program's session weekdays (monday...). */
    val weekdays: List<String> = emptyList(),
    val stretch: StretchBlock? = null,
) {
    val isSession: Boolean get() = kind == "A" || kind == "B"

    private val stretchItem: DailyItem? get() = daily.firstOrNull { it.item == "stretch" }

    /** The stretch video: daily[item=stretch].video, else top-level stretch.video. */
    fun stretchVideo(): TrainVideo? = stretchItem?.video?.takeIf { it.youtubeId != null } ?: stretch?.video

    fun stretchName(): String = stretchItem?.name ?: stretch?.name ?: "Daily stretch"
}

/** The parser's output, the fields decision 6 compares. */
@Serializable
data class SetValues(
    @SerialName("exercise_id") val exerciseId: String? = null,
    @SerialName("set_index") val setIndex: Int? = null,
    @SerialName("load_value") val loadValue: Double? = null,
    val unit: String? = null,
    val reps: Int? = null,
    @SerialName("distance_m") val distanceM: Double? = null,
    val rir: Int? = null,
)

/** training_set/1 as the phone posts it. confirm and filled are derived on the server. */
@Serializable
data class TrainSetRow(
    val schema: String = SET_SCHEMA,
    @SerialName("set_id") val setId: String,
    @SerialName("local_date") val localDate: String,
    @SerialName("session_letter") val sessionLetter: String? = null,
    @SerialName("program_version") val programVersion: Int? = null,
    @SerialName("exercise_id") val exerciseId: String,
    @SerialName("set_index") val setIndex: Int,
    @SerialName("load_value") val loadValue: Double? = null,
    val unit: String,
    val reps: Int? = null,
    @SerialName("distance_m") val distanceM: Double? = null,
    val rir: Int? = null,
    /** voice or tap (the v1 card has no keyboard). */
    val entry: String,
    @SerialName("logged_at") val loggedAt: String? = null,
    val original: SetValues? = null,
    @SerialName("parse_id") val parseId: String? = null,
)

@Serializable
data class TrainParseRow(
    @SerialName("parse_id") val parseId: String,
    val at: String? = null,
    val transcript: String,
    /** regex or gemma. */
    val parser: String,
    val model: String? = null,
    @SerialName("prompt_sha") val promptSha: String? = null,
    val output: JsonObject? = null,
    /** accepted, corrected, discarded, note. */
    val outcome: String,
    @SerialName("set_id") val setId: String? = null,
)

@Serializable
data class TrainEventRow(
    val schema: String = EVENT_SCHEMA,
    @SerialName("event_id") val eventId: String,
    @SerialName("local_date") val localDate: String,
    /** done, missed, note, video_rejected. */
    val kind: String,
    /** strength, warmup, steps, walk, stretch, or null. */
    val item: String? = null,
    @SerialName("exercise_id") val exerciseId: String? = null,
    val text: String? = null,
    /** voice, tap. */
    val source: String,
    val at: String? = null,
)

@Serializable
data class SetsBody(
    val sets: List<TrainSetRow> = emptyList(),
    val parses: List<TrainParseRow> = emptyList(),
)

@Serializable
data class SetsResponse(
    val stored: Int = 0,
    val duplicate: Int = 0,
    val rejected: List<JsonElement> = emptyList(),
)

@Serializable
data class ComplianceBody(val events: List<TrainEventRow> = emptyList())

@Serializable
data class ComplianceResponse(
    val stored: Int = 0,
    val duplicate: Int = 0,
    val rejected: List<JsonElement> = emptyList(),
)

// ---------------------------------------------------------------- training-v4-contract/1

@Serializable
data class RepeatPreviewRequest(
    val schema: String = REPEAT_PREVIEW_REQ_SCHEMA,
    @SerialName("local_date") val localDate: String,
    @SerialName("session_letter") val sessionLetter: String,
)

@Serializable
data class RepeatPreviewSet(
    @SerialName("set_index") val setIndex: Int,
    @SerialName("load_value") val loadValue: Double?,
    val unit: String,
    val reps: Int?,
    @SerialName("distance_m") val distanceM: Double?,
    val rir: Int?,
)

@Serializable
data class RepeatPreviewExercise(
    @SerialName("exercise_id") val exerciseId: String,
    @SerialName("exercise_name") val exerciseName: String,
    val measure: String,
    @SerialName("per_side") val perSide: Boolean,
    val source: String,
    val sets: List<RepeatPreviewSet>,
)

@Serializable
data class RepeatConflict(
    val letter: String,
    @SerialName("sets_logged") val setsLogged: Int,
    @SerialName("full_session") val fullSession: Boolean,
    val message: String,
)

@Serializable
data class RepeatNextSessionAfter(
    val date: String,
    val kind: String,
)

@Serializable
data class RepeatPreview(
    val schema: String = REPEAT_PREVIEW_SCHEMA,
    @SerialName("local_date") val localDate: String,
    @SerialName("session_letter") val sessionLetter: String,
    @SerialName("program_version") val programVersion: Int,
    @SerialName("source_date") val sourceDate: String?,
    @SerialName("source_kind") val sourceKind: String,
    @SerialName("source_complete") val sourceComplete: Boolean,
    @SerialName("already_logged_count") val alreadyLoggedCount: Int,
    @SerialName("already_complete") val alreadyComplete: Boolean,
    @SerialName("sets_to_log") val setsToLog: List<RepeatPreviewExercise>,
    @SerialName("total_sets_to_log") val totalSetsToLog: Int,
    @SerialName("skipped_exercises") val skippedExercises: List<String>,
    @SerialName("needs_load") val needsLoad: List<String>,
    val conflict: RepeatConflict?,
    @SerialName("next_session_after") val nextSessionAfter: RepeatNextSessionAfter?,
) {
    /** Plain words describing where the repeated sets come from. */
    fun plainSummaryLine(): String = when {
        alreadyComplete -> "Session $sessionLetter is already logged for $localDate."
        sourceKind == "prior_session" && sourceDate != null ->
            "Copies $totalSetsToLog sets from Session $sessionLetter on $sourceDate."
        else -> "Logs $totalSetsToLog planned sets for Session $sessionLetter."
    }

    /** Plain words naming any exercises that have no past weight yet (needs_load). */
    fun plainNeedsLoadLine(): String? {
        if (needsLoad.isEmpty()) return null
        val names = needsLoad.map { id ->
            setsToLog.firstOrNull { it.exerciseId == id }?.exerciseName
                ?: id.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
        }
        return if (names.size == 1) {
            "${names[0]} has no past weight yet and will log without a weight."
        } else {
            "${names.joinToString(", ")} have no past weights yet and will log without weights."
        }
    }
}

@Serializable
data class RepeatRequest(
    val schema: String = REPEAT_REQ_SCHEMA,
    @SerialName("repeat_id") val repeatId: String,
    @SerialName("local_date") val localDate: String,
    @SerialName("session_letter") val sessionLetter: String,
    val entry: String,
    @SerialName("confirm_overwrite") val confirmOverwrite: Boolean = false,
    @SerialName("utterance_id") val utteranceId: String? = null,
)

@Serializable
data class RepeatNextSession(
    val date: String,
    val kind: String,
    @SerialName("program_version") val programVersion: Int,
    @SerialName("week_index") val weekIndex: Int,
    val deload: Boolean,
)

@Serializable
data class RepeatResponse(
    val schema: String = REPEAT_RESP_SCHEMA,
    @SerialName("repeat_id") val repeatId: String,
    @SerialName("local_date") val localDate: String,
    @SerialName("session_letter") val sessionLetter: String,
    @SerialName("program_version") val programVersion: Int,
    @SerialName("source_date") val sourceDate: String?,
    @SerialName("source_kind") val sourceKind: String,
    val stored: Int,
    val duplicate: Boolean,
    @SerialName("already_complete") val alreadyComplete: Boolean,
    @SerialName("set_ids") val setIds: List<String>,
    @SerialName("rederived_days") val rederivedDays: List<String>,
    @SerialName("next_session") val nextSession: RepeatNextSession?,
    /** On a duplicate only: that repeat was undone before this retry arrived, so nothing of it stands. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val undone: Boolean = false,
) {
    /** Sets this repeat stored; a duplicate stores none again, its ids are the ones stored the first time. */
    val setCount: Int get() = if (duplicate) setIds.size else stored
}

@Serializable
data class RepeatUndoRequest(
    val schema: String = REPEAT_UNDO_REQ_SCHEMA,
    @SerialName("repeat_id") val repeatId: String,
    val reason: String? = null,
)

@Serializable
data class RepeatUndoResponse(
    val schema: String = REPEAT_UNDO_RESP_SCHEMA,
    @SerialName("repeat_id") val repeatId: String,
    @SerialName("local_date") val localDate: String,
    val voided: Int,
    @SerialName("already_undone") val alreadyUndone: Boolean,
    @SerialName("rederived_days") val rederivedDays: List<String>,
    @SerialName("next_session") val nextSession: RepeatNextSession?,
)

@Serializable
data class TrainingErrorResponse(
    val error: String,
    val detail: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val conflict: RepeatConflict? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("current_profile_version") val currentProfileVersion: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("suggested_effective_from") val suggestedEffectiveFrom: String? = null,
)

@Serializable
data class ProfileSchedule(
    @SerialName("start_date") val startDate: String,
    val weekdays: List<String>,
    val pattern: List<String>,
    @SerialName("every_n_days") val everyNDays: Int? = null,
)

@Serializable
data class ProfileSubstitution(
    @SerialName("from_id") val fromId: String,
    @SerialName("to_id") val toId: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val reason: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("guide_override") val guideOverride: String? = null,
)

@Serializable
data class ProfilePtWarmup(
    val enabled: Boolean,
    val mode: String,
    @SerialName("item_ids") val itemIds: List<String>,
)

@Serializable
data class ProfilePostMealWalks(
    val enabled: Boolean,
    @SerialName("walks_target") val walksTarget: Int,
    @SerialName("walk_min_minutes") val walkMinMinutes: Int,
)

@Serializable
data class ProfileDaily(
    @SerialName("steps_target") val stepsTarget: Int,
    @SerialName("post_meal_walks") val postMealWalks: ProfilePostMealWalks,
)

@Serializable
data class TrainingProfile(
    val schema: String = PROFILE_SCHEMA,
    val person: String,
    val version: Int,
    @SerialName("prior_version") val priorVersion: Int?,
    @SerialName("base_version") val baseVersion: Int,
    val created: String,
    @SerialName("effective_from") val effectiveFrom: String,
    val caution: String?,
    val schedule: ProfileSchedule,
    val equipment: List<String>,
    val substitutions: List<ProfileSubstitution>,
    @SerialName("drop_exercises") val dropExercises: List<String>,
    val injuries: List<JsonElement>,
    @SerialName("pt_warmup") val ptWarmup: ProfilePtWarmup,
    val daily: ProfileDaily,
)

@Serializable
data class ActiveExerciseSummary(
    val id: String,
    val name: String,
    val equipment: String,
    @SerialName("base_id") val baseId: String,
)

@Serializable
data class CatalogExercise(
    val id: String,
    val name: String,
    val equipment: String,
    @SerialName("slot_tags") val slotTags: List<String>,
)

@Serializable
data class TrainingProfileView(
    val schema: String = PROFILE_VIEW_SCHEMA,
    val person: String,
    @SerialName("profile_version") val profileVersion: Int,
    @SerialName("program_version") val programVersion: Int,
    @SerialName("next_effective_from") val nextEffectiveFrom: String,
    @SerialName("next_effective_label") val nextEffectiveLabel: String,
    val profile: TrainingProfile,
    @SerialName("active_exercises") val activeExercises: Map<String, List<ActiveExerciseSummary>>,
    val catalog: List<CatalogExercise>,
    @SerialName("equipment_options") val equipmentOptions: List<String>,
)

@Serializable
data class IntakeTurnRequest(
    val schema: String = INTAKE_TURN_REQ_SCHEMA,
    @SerialName("session_id") val sessionId: String,
    val utterance: String,
    val mode: String,
    @SerialName("intent_hint") val intentHint: String = "edit",
)

@Serializable
data class IntakeSuggestion(
    val label: String,
    @SerialName("reply_text") val replyText: String,
)

@Serializable
data class ProfileDiffItem(
    val field: String,
    val kind: String,
    val before: String?,
    val after: String?,
)

@Serializable
data class IntakeProposal(
    @SerialName("proposal_id") val proposalId: String,
    @SerialName("base_profile_version") val baseProfileVersion: Int,
    @SerialName("next_program_version") val nextProgramVersion: Int,
    @SerialName("effective_from") val effectiveFrom: String,
    @SerialName("effective_label") val effectiveLabel: String,
    val summary: String,
    val diff: List<ProfileDiffItem>,
) {
    /** Plain words saying when the change takes effect. */
    fun plainEffectiveLine(): String = when (effectiveLabel) {
        "today" -> "Takes effect today ($effectiveFrom)."
        "tomorrow" -> "Takes effect tomorrow ($effectiveFrom)."
        else -> "Takes effect on $effectiveFrom."
    }
}

@Serializable
data class IntakeReply(
    val schema: String = INTAKE_REPLY_SCHEMA,
    @SerialName("session_id") val sessionId: String,
    @SerialName("turn_id") val turnId: String?,
    val state: String,
    @SerialName("model_available") val modelAvailable: Boolean,
    val retryable: Boolean,
    @SerialName("assistant_message") val assistantMessage: String,
    val question: String?,
    val suggestions: List<IntakeSuggestion>,
    val proposal: IntakeProposal?,
)

@Serializable
data class ProfileScheduleEdit(
    val mode: String,
    val weekdays: List<String> = emptyList(),
    @SerialName("every_n_days") val everyNDays: Int? = null,
)

@Serializable
data class ProfilePreviewEdits(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val schedule: ProfileScheduleEdit? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val equipment: List<String>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("post_meal_walks") val postMealWalks: ProfilePostMealWalks? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("steps_target") val stepsTarget: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("pt_warmup_enabled") val ptWarmupEnabled: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val substitutions: List<ProfileSubstitution>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("drop_exercises") val dropExercises: List<String>? = null,
)

@Serializable
data class ProfilePreviewRequest(
    val schema: String = PROFILE_PREVIEW_REQ_SCHEMA,
    @SerialName("session_id") val sessionId: String,
    val edits: ProfilePreviewEdits,
)

@Serializable
data class ProfileConfirmRequest(
    val schema: String = PROFILE_CONFIRM_REQ_SCHEMA,
    @SerialName("proposal_id") val proposalId: String,
)

@Serializable
data class ProfileConfirmResponse(
    val schema: String = PROFILE_CONFIRM_RESP_SCHEMA,
    @SerialName("proposal_id") val proposalId: String,
    val person: String,
    @SerialName("profile_version") val profileVersion: Int,
    @SerialName("program_version") val programVersion: Int,
    @SerialName("effective_from") val effectiveFrom: String,
    @SerialName("already_confirmed") val alreadyConfirmed: Boolean,
)

@Serializable
data class ProfileDiscardRequest(
    val schema: String = PROFILE_DISCARD_REQ_SCHEMA,
    @SerialName("proposal_id") val proposalId: String,
)

@Serializable
data class ProfileDiscardResponse(
    val schema: String = PROFILE_DISCARD_RESP_SCHEMA,
    @SerialName("proposal_id") val proposalId: String,
    val discarded: Boolean,
)

// ---------------------------------------------------------------- local persistence

/** An offline-queued whole-session repeat that came back HTTP 409 session_conflict on sync. */
@Serializable
data class PendingRepeatConflict(
    val request: RepeatRequest,
    val detail: String,
    val conflict: RepeatConflict? = null,
    val at: String? = null,
) {
    val plainMessage: String
        get() = conflict?.message?.takeIf { it.isNotBlank() } ?: detail
}

@Serializable
data class RepeatConflictsFile(
    val conflicts: List<PendingRepeatConflict> = emptyList(),
)

/** Open "Log a whole session" sheet state, persisted so repeat_id and choices survive rotation and leaving the app. */
@Serializable
data class RepeatSheetDraft(
    @SerialName("repeat_id") val repeatId: String,
    @SerialName("local_date") val localDate: String,
    @SerialName("session_letter") val sessionLetter: String,
)

/** Recently committed whole-session repeat shown on TrainTab with one-tap Undo. */
@Serializable
data class CommittedRepeatBanner(
    @SerialName("repeat_id") val repeatId: String,
    @SerialName("local_date") val localDate: String,
    @SerialName("session_letter") val sessionLetter: String,
    val stored: Int,
)

@Serializable
data class CommittedRepeatsFile(
    val repeats: List<CommittedRepeatBanner> = emptyList(),
)

/** How an undo of a whole-session repeat ended, or that it still waits for the server. */
enum class RepeatUndo {
    /** The log never left the phone. */
    NOT_SENT,
    /** The log was sent and the server refused it, so nothing was logged. */
    NOT_LOGGED,
    /** The server logged it and then took it back. */
    TAKEN_BACK,
    /** The undo is queued on the phone and the server has not confirmed it yet. */
    UNDOING,
}

/** The undo of one repeat and how it ended. The day and letter are kept so its banner can still say so. */
@Serializable
data class SettledUndo(
    @SerialName("repeat_id") val repeatId: String,
    val how: RepeatUndo,
    @SerialName("local_date") val localDate: String? = null,
    @SerialName("session_letter") val sessionLetter: String? = null,
    /** The banner said it once; it does not come back. */
    val shown: Boolean = false,
)

@Serializable
data class SettledUndosFile(val undos: List<SettledUndo> = emptyList())

/** One whole-session log on the Train tab: waiting to send, logged, being undone, or just undone. */
data class RepeatStatus(
    val repeatId: String,
    val localDate: String,
    val sessionLetter: String,
    val state: State,
    val stored: Int = 0,
    /** Why the last try did not settle it; null before the first try. */
    val waiting: String? = null,
    /** It does not go through until something is put right (the token, the server's version). */
    val blocked: Boolean = false,
    /** How the undo ended, on an UNDONE one. */
    val how: RepeatUndo? = null,
) {
    enum class State { WAITING, LOGGED, UNDOING, UNDONE }

    val line: String get() = when (state) {
        State.WAITING -> when {
            waiting == null -> "Session $sessionLetter for $localDate is on its way to the server."
            blocked -> "Session $sessionLetter for $localDate is kept on this phone but is not going through. $waiting"
            else -> "Session $sessionLetter for $localDate is kept on this phone and is sent again later. $waiting"
        }
        State.LOGGED -> "Logged Session $sessionLetter for $localDate" + (if (stored > 0) " ($stored sets)." else ".")
        State.UNDOING -> "Undoing Session $sessionLetter for $localDate. The server has not confirmed it yet." + when {
            waiting == null -> ""
            blocked -> " The undo is not going through. $waiting"
            else -> " It is sent again later. $waiting"
        }
        State.UNDONE -> "Undone: Session $sessionLetter for $localDate. " + when (how) {
            RepeatUndo.TAKEN_BACK -> "It was taken back on the server."
            RepeatUndo.NOT_SENT -> "Nothing was sent."
            else -> "Nothing was logged."
        }
    }
}

/** A whole-session log (or its undo) the server refused, in plain words, until he sends it again or drops it. */
data class RefusedRepeat(
    val lineType: String,
    val repeatId: String,
    val line: String,
    val utteranceId: String? = null,
    /** False when the line holds no session to send. */
    val canSend: Boolean = true,
)

/**
 * One line of train_outbox.jsonl. Exactly one of set, parse, event, repeat, undo is set.
 * id is the row's client UUID (a repeat and its undo share the repeat_id); a line leaves
 * the outbox only after a 200 (or 409 conflict card).
 */
@Serializable
data class OutboxLine(
    val type: String,
    val id: String,
    val set: TrainSetRow? = null,
    val parse: TrainParseRow? = null,
    val event: TrainEventRow? = null,
    val repeat: RepeatRequest? = null,
    val undo: RepeatUndoRequest? = null,
    /** A repeat whose request may have reached the server: from then on only a server undo takes it back. */
    val tried: Boolean = false,
    /** On a queued repeat or undo: why the last try did not settle it. */
    val waiting: String? = null,
    /** With [waiting]: it does not go through until something is put right. */
    val blocked: Boolean = false,
    /** Set on lines moved to train_rejected.jsonl. */
    val problem: String? = null,
    /** With [problem]: the server's error code. */
    val code: String? = null,
    /** He dropped this refused line; the line itself is kept. */
    val seen: Boolean = false,
) {
    companion object {
        const val SET = "set"
        const val PARSE = "parse"
        const val EVENT = "event"
        const val REPEAT = "repeat"
        const val REPEAT_UNDO = "repeat_undo"
        fun of(row: TrainSetRow) = OutboxLine(SET, row.setId, set = row)
        fun of(row: TrainParseRow) = OutboxLine(PARSE, row.parseId, parse = row)
        fun of(row: TrainEventRow) = OutboxLine(EVENT, row.eventId, event = row)
        fun of(row: RepeatRequest) = OutboxLine(REPEAT, row.repeatId, repeat = row)
        fun of(row: RepeatUndoRequest) = OutboxLine(REPEAT_UNDO, row.repeatId, undo = row)
    }
}

/** Decision 6 on the phone, for the parse row's outcome. Mirrors records.confirm_outcome. */
fun confirmOutcome(original: SetValues?, final: SetValues): String? {
    if (original == null) return null
    val pairs: List<Pair<Any?, Any?>> = listOf(
        original.exerciseId to final.exerciseId,
        original.setIndex to final.setIndex,
        original.loadValue to final.loadValue,
        original.unit to final.unit,
        original.reps to final.reps,
        original.distanceM to final.distanceM,
        original.rir to final.rir,
    )
    return if (pairs.any { (o, f) -> o != null && o != f }) "corrected" else "accepted"
}

/**
 * Pull an id out of one rejected[] entry: a bare id, or an object naming it
 * (set_id, parse_id, event_id or id; the server sends {<id key>: ..., errors: [...]}),
 * else its index into [sentIds]. The problem text is the server's.
 */
internal fun rejectedId(e: JsonElement, sentIds: List<String>): Pair<String?, String> {
    if (e is JsonPrimitive) return e.content to "rejected"
    if (e !is JsonObject) return null to e.toString()
    val problem = (e["errors"] ?: e["problems"] ?: e["problem"] ?: e["error"] ?: e["reason"])?.let {
        if (it is JsonPrimitive) it.content else it.toString()
    } ?: e.toString()
    for (k in listOf("set_id", "parse_id", "event_id", "id")) {
        val v = e[k]
        if (v is JsonPrimitive && v.content.isNotBlank() && v.content != "null") return v.content to problem
    }
    val idx = (e["index"] as? JsonPrimitive)?.doubleOrNull?.toInt()
    if (idx != null && idx in sentIds.indices) return sentIds[idx] to problem
    return null to problem
}

/**
 * The server's set rules (bigbrain/health/training/records.py validate_set and
 * measure_problem) on the phone, so the confirm card never accepts a set the
 * server would refuse. Empty means Accept may be enabled.
 */
object SetRules {
    val UNITS = setOf("kg", "lb")

    fun problems(v: SetValues, isDistance: Boolean): List<String> {
        val out = ArrayList<String>()
        if (v.exerciseId.isNullOrBlank()) out.add("missing exercise_id")
        val idx = v.setIndex
        if (idx == null || idx < 1) out.add("set_index must be an integer >= 1")
        if (v.unit !in UNITS) out.add("missing unit (kg or lb)")
        v.loadValue?.let { if (it < 0 || it.isNaN()) out.add("load_value must be a number >= 0 or null") }
        v.reps?.let { if (it < 0) out.add("reps must be an integer >= 0 or null") }
        val rir = v.rir
        if (rir == null) out.add("rir is required") else if (rir < 0) out.add("rir must be an integer >= 0")
        v.distanceM?.let { if (it < 0 || it.isNaN()) out.add("distance_m must be a number >= 0 or null") }
        if (isDistance && v.distanceM == null) out.add("measured in meters: distance_m is required")
        if (!isDistance && v.reps == null) out.add("measured in reps: reps is required")
        return out
    }
}

/**
 * Walks shown on the Train tab: the server's count plus walk taps still in
 * the outbox, capped at the target for display only (the server decides
 * whether a tap near a detected bout counts).
 */
fun walksShown(server: Double?, pendingTaps: Int, target: Double?): Double? {
    val v = (server ?: 0.0) + pendingTaps
    return if (target != null && target > 0) minOf(v, target) else v
}

internal inline fun <reified T> KSerializer<T>.decodeOrNull(text: String): T? =
    runCatching { TrainJson.decodeFromString(this, text) }.getOrNull()
