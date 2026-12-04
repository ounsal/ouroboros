package com.ouroboros.ring.train

import android.content.Context
import com.ouroboros.ring.journal.JournalParser
import com.ouroboros.ring.readout.GemmaInference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The on-phone model, behind an interface so the parser tests on the JVM. */
interface SetLlm {
    val model: String
    suspend fun generate(prompt: String): String
}

/** Gemma 4 E4B through the app's GemmaInference. Null when the model is not on disk. */
class GemmaSetLlm private constructor(private val context: Context) : SetLlm {
    override val model: String = GemmaInference.MODEL_E4B_NAME.removeSuffix(".litertlm")
    override suspend fun generate(prompt: String): String = GemmaInference.get(context).generate(prompt)

    companion object {
        fun orNull(context: Context): SetLlm? =
            if (GemmaInference.isExtractionCapable(context)) GemmaSetLlm(context.applicationContext) else null
    }
}

/**
 * One parse attempt: what he said, which parser read it, and what it read.
 * Every attempt becomes a parse row; the outcome is decided by the card
 * (accepted, corrected, discarded) or here (note).
 */
data class ParseAttempt(
    val parseId: String,
    val at: String,
    val transcript: String,
    /** regex or gemma. */
    val parser: String,
    val model: String?,
    val promptSha: String?,
    val output: JsonObject?,
    val result: SetGrammar.Result,
) {
    val isNote: Boolean get() = result is SetGrammar.Result.NoMatch

    fun row(outcome: String, setId: String? = null) = TrainParseRow(
        parseId = parseId, at = at, transcript = transcript, parser = parser, model = model,
        promptSha = promptSha, output = output, outcome = outcome, setId = setId,
    )
}

/**
 * Voice to set (plan T11): the regex grammar first; on no match and a
 * model on the phone, one fixed few-shot prompt. Invalid JSON or no model
 * leaves a note (the transcript is kept, never discarded) and the tab
 * offers "Log by tap".
 */
class SetParser(
    private val llm: SetLlm?,
    private val clock: () -> Instant = { Instant.now() },
) {

    /** [id] and [at] are fixed by the caller when the transcript was held before parsing (VoiceIntake). */
    suspend fun parse(
        transcript: String,
        ctx: SetGrammar.Context,
        id: String = UUID.randomUUID().toString(),
        at: String = now(),
    ): ParseAttempt {
        val grammar = SetGrammar.parse(transcript, ctx)
        val llm = this.llm
        if (grammar !is SetGrammar.Result.NoMatch || llm == null || transcript.isBlank()) {
            return ParseAttempt(id, at, transcript, "regex", null, null, outputOf(grammar, transcript), grammar)
        }
        val response = runCatching { llm.generate(prompt(transcript, ctx)) }.getOrNull()
        val obj = response?.let { JournalParser.extractFirstJson(it) }
            ?.let { runCatching { LENIENT.parseToJsonElement(it).jsonObject }.getOrNull() }
        val result = obj?.let { fromModel(it, ctx) } ?: SetGrammar.Result.NoMatch
        val output = obj ?: buildJsonObject {
            put("kind", "note")
            put("raw", response?.take(2000))
        }
        return ParseAttempt(id, at, transcript, "gemma", llm.model, PROMPT_SHA, output, result)
    }

    fun now(): String = clock().truncatedTo(ChronoUnit.SECONDS).toString()

    /** Map the model's JSON onto the grammar's result, with the same defaults. */
    fun fromModel(o: JsonObject, ctx: SetGrammar.Context): SetGrammar.Result? {
        return when (o.str("kind")?.lowercase()) {
            "set" -> {
                val exId = o.str("exercise")?.let { SetGrammar.matchExercise(it, ctx)?.id }
                val unit = when (o.str("unit")?.lowercase()?.trim()) {
                    null, "" -> null
                    "kg", "kgs", "kilo", "kilos", "kilogram", "kilograms" -> "kg"
                    "lb", "lbs", "pound", "pounds" -> "lb"
                    else -> null
                }
                val raw = SetGrammar.Raw(
                    exerciseId = exId,
                    load = o.num("load"),
                    unit = unit,
                    reps = o.num("reps")?.toInt(),
                    distanceM = o.num("distance_m"),
                    rir = o.num("rir")?.toInt(),
                )
                if (!raw.hasMeasure) null else SetGrammar.Result.SetEntry(SetGrammar.resolve(raw, ctx))
            }
            "done", "missed" -> {
                val itemText = o.str("item") ?: return null
                val item = itemText.takeIf { it in ITEMS } ?: SetGrammar.itemOf(itemText) ?: return null
                SetGrammar.Result.DayItem(
                    kind = o.str("kind")!!.lowercase(), item = item,
                    text = o.str("reason") ?: o.str("text"),
                )
            }
            else -> null
        }
    }

    private fun outputOf(r: SetGrammar.Result, transcript: String): JsonObject = when (r) {
        is SetGrammar.Result.SetEntry -> buildJsonObject {
            put("kind", "set")
            val v = TrainJson.encodeToJsonElement(SetValues.serializer(), r.values).jsonObject
            v.forEach { (k, e) -> put(k, e) }
            put("same_again", r.sameAgain)
        }
        is SetGrammar.Result.DayItem -> buildJsonObject {
            put("kind", r.kind); put("item", r.item); put("text", r.text); put("exercise_id", r.exerciseId)
        }
        SetGrammar.Result.NoMatch -> buildJsonObject { put("kind", "note"); put("text", transcript) }
    }

    private fun prompt(transcript: String, ctx: SetGrammar.Context): String = buildString {
        append(PROMPT_TEMPLATE)
        appendLine()
        append("EXERCISES TODAY: ")
        appendLine(ctx.exercises.joinToString("; ") { it.name })
        append("INPUT: \"")
        append(transcript.replace("\"", "'"))
        appendLine("\"")
        append("OUTPUT:")
    }

    private fun JsonObject.str(k: String): String? =
        (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim()?.ifBlank { null }

    private fun JsonObject.num(k: String): Double? {
        val p = this[k] as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.doubleOrNull ?: p.contentOrNull?.let { SetGrammar.numberize(SetGrammar.normalize(it)).toDoubleOrNull() }
    }

    companion object {
        private val LENIENT = Json { isLenient = true; ignoreUnknownKeys = true }
        private val ITEMS = setOf("strength", "warmup", "steps", "walk", "stretch")

        /** Fixed few-shot prompt. Its sha256 goes on every gemma parse row. */
        val PROMPT_TEMPLATE: String = """
            You read one short voice note from a man in the gym and return ONE JSON object, nothing else.
            Schema: {"kind": "set"|"done"|"missed"|"note", "exercise": string|null, "load": number|null,
            "unit": "kg"|"lb"|null, "reps": int|null, "distance_m": number|null, "rir": int|null,
            "item": "warmup"|"stretch"|"walk"|"steps"|"strength"|null, "reason": string|null, "text": string|null}
            kind set: a logged set. rir is reps left in reserve. A carry is logged in meters as distance_m.
            kind done or missed: a daily item; reason is why it was missed.
            kind note: anything else; copy the words into text.
            Use null for anything not said. Never guess a number.
            EXAMPLE INPUT: "did the trap bar at a hundred and five, seven of them, could have done two more"
            EXAMPLE OUTPUT: {"kind":"set","exercise":"trap bar","load":105,"unit":null,"reps":7,"distance_m":null,"rir":2,"item":null,"reason":null,"text":null}
            EXAMPLE INPUT: "farmer carry with the twenties, forty meters, maybe one left"
            EXAMPLE OUTPUT: {"kind":"set","exercise":"farmer carry","load":20,"unit":null,"reps":null,"distance_m":40,"rir":1,"item":null,"reason":null,"text":null}
            EXAMPLE INPUT: "no stretching today, ran out of time"
            EXAMPLE OUTPUT: {"kind":"missed","exercise":null,"load":null,"unit":null,"reps":null,"distance_m":null,"rir":null,"item":"stretch","reason":"ran out of time","text":null}
            EXAMPLE INPUT: "left knee a bit sore on the way down"
            EXAMPLE OUTPUT: {"kind":"note","exercise":null,"load":null,"unit":null,"reps":null,"distance_m":null,"rir":null,"item":null,"reason":null,"text":"left knee a bit sore on the way down"}
        """.trimIndent()

        val PROMPT_SHA: String = MessageDigest.getInstance("SHA-256")
            .digest(PROMPT_TEMPLATE.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }

        /** Grammar context from today's plan and the sets already logged (server and outbox). */
        fun context(
            exercises: List<TrainExercise>,
            openExerciseId: String?,
            logged: (String) -> List<SetValues>,
        ): SetGrammar.Context = SetGrammar.Context(
            exercises = exercises.map {
                SetGrammar.Exercise(it.id, it.name, it.aliases, it.isDistance, it.perSide, it.isBodyweight)
            },
            openExerciseId = openExerciseId,
            lastSet = { id ->
                logged(id).maxByOrNull { it.setIndex ?: 0 }
                    ?: exercises.firstOrNull { it.id == id }?.last?.maxByOrNull { it.setIndex }?.let {
                        SetValues(id, it.setIndex, it.loadValue, it.unit, it.reps, it.distanceM, it.rir)
                    }
            },
            nextSetIndex = { id -> (logged(id).mapNotNull { it.setIndex }.maxOrNull() ?: 0) + 1 },
        )
    }
}
