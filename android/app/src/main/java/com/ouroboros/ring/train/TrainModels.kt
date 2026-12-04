package com.ouroboros.ring.train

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
 * Every field has a default so a server that adds or omits a field never
 * breaks the cached copy. Nulls and defaults are always encoded, as the
 * reader's HcJson does, so the server sees every key.
 */
val TrainJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
    coerceInputValues = true
}

const val SET_SCHEMA = "training_set/1"
const val EVENT_SCHEMA = "training_event/1"
const val TODAY_SCHEMA = "training_today/1"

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

/**
 * One line of train_outbox.jsonl. Exactly one of set, parse, event is set.
 * id is the row's client UUID; a line leaves the outbox only after a 200.
 */
@Serializable
data class OutboxLine(
    val type: String,
    val id: String,
    val set: TrainSetRow? = null,
    val parse: TrainParseRow? = null,
    val event: TrainEventRow? = null,
    /** Set on lines moved to train_rejected.jsonl. */
    val problem: String? = null,
) {
    companion object {
        const val SET = "set"
        const val PARSE = "parse"
        const val EVENT = "event"
        fun of(row: TrainSetRow) = OutboxLine(SET, row.setId, set = row)
        fun of(row: TrainParseRow) = OutboxLine(PARSE, row.parseId, parse = row)
        fun of(row: TrainEventRow) = OutboxLine(EVENT, row.eventId, event = row)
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
