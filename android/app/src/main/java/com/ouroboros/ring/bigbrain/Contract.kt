@file:OptIn(ExperimentalSerializationApi::class)

package com.ouroboros.ring.bigbrain

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The shapes of phone-contract/1 (plan bigbrain-app, CONTRACT section), the
 * only interface shared with the GPU side. Keys are snake_case by
 * @SerialName. A reader ignores keys it does not know and refuses a record
 * that lacks a required key: required fields have no default here.
 *
 * Optional keys that a sender may leave out carry
 * EncodeDefault(NEVER), so a decoded fixture re-encodes to the same JSON.
 * Payloads whose shape depends on the destination stay JsonObject; the
 * router and filer (S6, S7) read them.
 */
val ContractJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

/** Strict decode for a fixture or a server answer; null when it does not fit. */
fun <T> KSerializer<T>.decodeContract(text: String): T? =
    runCatching { ContractJson.decodeFromString(this, text) }.getOrNull()

fun <T> KSerializer<T>.encodeContract(value: T): String = ContractJson.encodeToString(this, value)

// ---------------------------------------------------------------- enumerations

/** Section 1: the nine destinations. */
object Destination {
    const val HEALTH_SET = "health_set"
    const val HEALTH_DAY = "health_day"
    const val HEALTH_NOTE = "health_note"
    const val HEALTH_SESSION_REPEAT = "health_session_repeat"
    const val TASK = "task"
    const val PROJECT_NOTE = "project_note"
    const val PROJECT_DICTATION = "project_dictation"
    const val FLOOR_ACTION = "floor_action"
    const val UNCLEAR = "unclear"
    val ALL = listOf(
        HEALTH_SET, HEALTH_DAY, HEALTH_NOTE, HEALTH_SESSION_REPEAT,
        TASK, PROJECT_NOTE, PROJECT_DICTATION, FLOOR_ACTION, UNCLEAR,
    )
    /** The destinations a config serves a mode for (everything but unclear). */
    val ROUTED = ALL - UNCLEAR
}

object UtteranceKind { const val SHORT = "short"; const val DICTATION = "dictation" }

object ScreenTab {
    const val CAPTURE = "capture"; const val FLOOR = "floor"; const val HEALTH = "health"; const val SETTINGS = "settings"
}

object ScreenDetail {
    const val TODAY = "today"; const val TRAIN = "train"; const val PATTERNS = "patterns"; const val RING = "ring"
}

object TranscriptSource { const val DEVICE = "device"; const val NONE = "none" }

object RouterName {
    const val SCREEN = "screen"; const val GRAMMAR = "grammar"; const val RULES = "rules"
    const val GEMMA = "gemma"; const val NONE = "none"
}

object RouteMode { const val AUTO = "auto"; const val TAP = "tap"; const val ASK = "ask" }

object CorrectionKind {
    const val NONE = "none"; const val UNDO = "undo"; const val REROUTE = "reroute"
    const val EDIT = "edit"; const val ANSWER = "answer"
}

object FiledState {
    const val PENDING = "pending"; const val SENT = "sent"; const val LANDED = "landed"; const val FAILED = "failed"
    const val UNDONE = "undone"; const val WAITING = "waiting"; const val UNCONFIRMED = "unconfirmed"
}

object FiledVia { const val TRAINING = "training"; const val DOOR = "door"; const val PHONE = "phone"; const val NONE = "none" }

object AudioReason { const val RECOGNIZER_ONLY = "recognizer_only"; const val PERMISSION = "permission"; const val ERROR = "error" }

object DictationState {
    const val RECEIVED = "received"; const val QUEUED = "queued"; const val TRANSCRIBING = "transcribing"
    const val FILED = "filed"; const val FAILED = "failed"
}

object RequestsState {
    const val NONE = "none"; const val PENDING = "pending"; const val DEFERRED = "deferred"
    const val DONE = "done"; const val FAILED = "failed"
}

object AudioUploadState { const val OPEN = "open"; const val COMPLETE = "complete" }

const val SCHEMA_ROUTE = "phone-route/1"
const val SCHEMA_UTTERANCE = "phone-utterance/1"
const val SCHEMA_UTTERANCES = "phone-utterances/1"
const val SCHEMA_UTTERANCE_STATUS = "phone-utterance-status/1"
const val SCHEMA_CONFIG = "phone-config/1"
const val SCHEMA_AUDIO_OPEN = "phone-audio-open/1"
const val SCHEMA_DICTATION = "phone-dictation/1"
const val AUDIO_MIME = "audio/wav"

// ---------------------------------------------------------------- 2. router output

@Serializable
data class RouteOutput(
    val schema: String = SCHEMA_ROUTE,
    val destination: String,
    @SerialName("project_id") val projectId: String?,
    val payload: JsonObject,
    val confidence: Double,
    val ask: String?,
)

// ---------------------------------------------------------------- 3. utterance record

@Serializable
data class AppInfo(@SerialName("version_code") val versionCode: Int)

@Serializable
data class Screen(val tab: String, val detail: String?)

@Serializable
data class AudioRef(
    @SerialName("audio_id") val audioId: String,
    val sha256: String,
    val bytes: Long,
    @SerialName("duration_ms") val durationMs: Long,
    val mime: String = AUDIO_MIME,
)

@Serializable
data class Transcript(
    val text: String,
    val source: String,
    val recognizer: String?,
    val language: String?,
)

@Serializable
data class RouteInfo(
    val router: String,
    val model: String?,
    @SerialName("prompt_sha") val promptSha: String?,
    val output: RouteOutput?,
    val raw: String?,
    @SerialName("latency_ms") val latencyMs: Long,
    val mode: String,
)

/** One phone-side model call (calls[] of a record). input and output are kept as given. */
@Serializable
data class ModelCall(
    @SerialName("call_id") val callId: String,
    val task: String,
    val model: String?,
    @SerialName("prompt_sha") val promptSha: String?,
    val input: JsonElement,
    val output: JsonElement,
    @SerialName("latency_ms") val latencyMs: Long,
)

@Serializable
data class FinalRoute(
    val destination: String,
    @SerialName("project_id") val projectId: String?,
    val payload: JsonObject,
)

@Serializable
data class CorrectionFrom(
    val destination: String,
    @SerialName("project_id") val projectId: String?,
)

@Serializable
data class Correction(
    val kind: String,
    val at: String?,
    val from: CorrectionFrom?,
) {
    companion object { val NONE = Correction(CorrectionKind.NONE, null, null) }
}

@Serializable
data class Filed(
    val state: String,
    val via: String,
    val ref: String?,
    @SerialName("door_call_id") val doorCallId: String?,
    val error: String?,
    val at: String?,
) {
    companion object { val PENDING_NONE = Filed(FiledState.PENDING, FiledVia.NONE, null, null, null, null) }
}

/** phone-utterance/1: one record per mic press; a new rev at every change. */
@Serializable
data class Utterance(
    val schema: String = SCHEMA_UTTERANCE,
    @SerialName("utterance_id") val utteranceId: String,
    val rev: Int,
    val at: String,
    @SerialName("local_date") val localDate: String,
    val test: Boolean,
    val app: AppInfo,
    val screen: Screen,
    val kind: String,
    val audio: AudioRef?,
    @SerialName("audio_reason") val audioReason: String?,
    val transcript: Transcript,
    val route: RouteInfo,
    val calls: List<ModelCall>,
    val final: FinalRoute?,
    val correction: Correction,
    val filed: Filed,
    val shown: Boolean,
)

// ---------------------------------------------------------------- 4. /phone routes

@Serializable
data class ErrorResponse(
    val error: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val detail: String? = null,
    /** A 409 on a chunk or a dictation carries the server's received count. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val received: Long? = null,
)

@Serializable
data class Thresholds(val auto: Double, val tap: Double)

@Serializable
data class DestinationMode(val mode: String)

@Serializable
data class ProjectEntry(
    @SerialName("project_id") val projectId: String,
    val name: String,
    val aliases: List<String> = emptyList(),
)

/** phone-config/1. With no cache the phone uses [DEFAULT]: the contract's numbers and no projects. */
@Serializable
data class PhoneConfig(
    val schema: String = SCHEMA_CONFIG,
    @SerialName("generated_at") val generatedAt: String?,
    val thresholds: Thresholds,
    @SerialName("undo_window_s") val undoWindowS: Int,
    @SerialName("dictation_min_s") val dictationMinS: Int,
    @SerialName("chunk_bytes") val chunkBytes: Long,
    @SerialName("max_audio_bytes") val maxAudioBytes: Long,
    val destinations: Map<String, DestinationMode>,
    @SerialName("projects_rev") val projectsRev: String?,
    val projects: List<ProjectEntry>,
) {
    /** auto or tap for [destination]; health_note is always tap; unknown is tap. */
    fun modeOf(destination: String): String =
        if (destination == Destination.HEALTH_NOTE) RouteMode.TAP
        else destinations[destination]?.mode ?: RouteMode.TAP

    companion object {
        val DEFAULT = PhoneConfig(
            generatedAt = null,
            thresholds = Thresholds(auto = 0.8, tap = 0.5),
            undoWindowS = 10,
            dictationMinS = 20,
            chunkBytes = 1_048_576,
            maxAudioBytes = 1_073_741_824,
            destinations = Destination.ROUTED.associateWith {
                DestinationMode(if (it == Destination.HEALTH_NOTE) RouteMode.TAP else RouteMode.AUTO)
            },
            projectsRev = null,
            projects = emptyList(),
        )
    }
}

@Serializable
data class UtterancesPost(
    val schema: String = SCHEMA_UTTERANCES,
    val records: List<JsonObject>,
)

@Serializable
data class RejectedRecord(
    @SerialName("utterance_id") val utteranceId: String? = null,
    val rev: Int? = null,
    val error: String = "",
)

@Serializable
data class UtterancesPostResponse(
    val stored: Int,
    val duplicate: Int,
    val stale: Int,
    val rejected: List<RejectedRecord>,
)

@Serializable
data class DictationStatus(
    val state: String,
    val kind: String,
    @SerialName("project_id") val projectId: String,
    @SerialName("message_id") val messageId: String?,
    @SerialName("duration_s") val durationS: Double?,
    @SerialName("transcript_chars") val transcriptChars: Long?,
    @SerialName("requests_state") val requestsState: String,
    @SerialName("request_ids") val requestIds: List<String>,
    val error: String?,
) {
    /** Polling stops when the server is done with it (CONTRACT section 4). */
    val finished: Boolean
        get() = (state == DictationState.FILED || state == DictationState.FAILED) &&
            requestsState in setOf(RequestsState.NONE, RequestsState.DONE, RequestsState.FAILED)
}

@Serializable
data class UtteranceStatus(
    val schema: String = SCHEMA_UTTERANCE_STATUS,
    @SerialName("utterance_id") val utteranceId: String,
    val rev: Int,
    val dictation: DictationStatus?,
)

@Serializable
data class AudioOpen(
    val schema: String = SCHEMA_AUDIO_OPEN,
    @SerialName("audio_id") val audioId: String,
    @SerialName("utterance_id") val utteranceId: String,
    val sha256: String,
    val bytes: Long,
    val mime: String = AUDIO_MIME,
    @SerialName("duration_ms") val durationMs: Long,
)

@Serializable
data class AudioState(
    @SerialName("audio_id") val audioId: String,
    val state: String,
    val received: Long,
    val bytes: Long,
    val sha256: String,
    @SerialName("chunk_bytes") val chunkBytes: Long,
)

@Serializable
data class DictationRequest(
    val schema: String = SCHEMA_DICTATION,
    @SerialName("utterance_id") val utteranceId: String,
    @SerialName("project_id") val projectId: String,
    val kind: String,
    @SerialName("said_at") val saidAt: String,
    @SerialName("audio_id") val audioId: String?,
    val text: String?,
    val language: String?,
    @SerialName("wants_requests") val wantsRequests: Boolean?,
    val test: Boolean,
)

@Serializable
data class DictationResponse(
    @SerialName("utterance_id") val utteranceId: String,
    val state: String,
    val duplicate: Boolean,
)

// ---------------------------------------------------------------- 5. door calls

@Serializable
data class McpParams(val name: String, val arguments: JsonObject)

@Serializable
data class McpRequest(
    val jsonrpc: String = "2.0",
    val id: Long,
    val method: String = "tools/call",
    val params: McpParams,
)

@Serializable
data class McpContent(val type: String, val text: String? = null)

@Serializable
data class McpResult(
    val content: List<McpContent> = emptyList(),
    @SerialName("structuredContent") val structuredContent: JsonObject? = null,
    @SerialName("isError") val isError: Boolean = false,
)

@Serializable
data class McpError(val code: Int = 0, val message: String = "")

@Serializable
data class McpResponse(
    val jsonrpc: String = "2.0",
    val id: JsonElement? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val result: McpResult? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val error: McpError? = null,
)

@Serializable
data class FloorAction(
    val action: String,
    val label: String,
    val target: String,
    @SerialName("note_required") val noteRequired: Boolean = false,
    val job: JsonElement? = null,
    @SerialName("needs_approval") val needsApproval: Boolean = false,
)

@Serializable
data class FloorItem(
    val key: String,
    val title: String,
    val stage: String? = null,
    val label: String? = null,
    val whose: String? = null,
    val next: String? = null,
    val band: String? = null,
    val actions: List<FloorAction> = emptyList(),
)

/** The structuredContent of floor_list. */
@Serializable
data class FloorList(val ok: Boolean, val items: List<FloorItem>)

/** The four tools of the phone's door scope (D5). */
object DoorTool {
    const val WHOAMI = "door_whoami"
    const val FLOOR_LIST = "floor_list"
    const val FLOOR_ACT = "floor_act"
    const val TASK_CREATE = "task_create"
}
