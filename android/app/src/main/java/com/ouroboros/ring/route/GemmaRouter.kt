package com.ouroboros.ring.route

import android.content.Context
import com.ouroboros.ring.bigbrain.CaptureStore
import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.ModelCall
import com.ouroboros.ring.bigbrain.ProjectEntry
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.journal.JournalParser
import com.ouroboros.ring.readout.GemmaInference
import com.ouroboros.ring.train.SessionRepeatGrammar
import com.ouroboros.ring.train.SetGrammar
import com.ouroboros.ring.train.SetLlm
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/** Gemma 4 E4B for routing; the model name the records carry is the file name. Null without E4B on disk. */
class GemmaRouteLlm private constructor(private val context: Context) : SetLlm {
    override val model: String = GemmaInference.MODEL_E4B_NAME
    override suspend fun generate(prompt: String): String = GemmaInference.get(context).generate(prompt)

    companion object {
        fun orNull(context: Context): SetLlm? =
            if (GemmaInference.isExtractionCapable(context)) GemmaRouteLlm(context.applicationContext) else null
    }
}

/**
 * The model step of the router (plan bigbrain-app, D11): one fixed few-shot
 * prompt with the day, the screen in view and at most eight projects, one
 * call, one phone-route/1 object back. Invalid JSON, an unknown destination
 * or a project outside the served list end in unclear with an ask line; a
 * health_set payload is read through SetParser.fromModel (SetRoute.values),
 * so a free-form set needs this one call. Every call is kept in calls[] with
 * the template's sha256.
 */
class GemmaRouter(
    private val llm: SetLlm,
    private val clock: () -> Instant = { Instant.now() },
) {
    suspend fun route(input: RouteInput, shortlist: List<ProjectEntry>, ctx: SetGrammar.Context): RouteDecision {
        val prompt = prompt(input, shortlist)
        val t0 = clock()
        val raw = runCatching { llm.generate(prompt) }.getOrNull()
        val latency = Duration.between(t0, clock()).toMillis().coerceAtLeast(0)
        val call = ModelCall(
            callId = CaptureStore.newId(),
            task = "route",
            model = llm.model,
            promptSha = PROMPT_SHA,
            input = buildJsonObject {
                put("screen", buildJsonObject { put("tab", input.screen.tab); put("detail", input.screen.detail) })
                put("projects", buildJsonArray { shortlist.forEach { add(JsonPrimitive(it.projectId)) } })
                put("transcript", input.transcript)
            },
            output = raw?.let { JsonPrimitive(it.take(RAW_MAX)) } ?: JsonNull,
            latencyMs = latency,
        )
        val parsed = raw?.let { parse(it, input, ctx) } ?: RulesRouter.ask(RouterName.GEMMA, RulesRouter.ASK_UNCLEAR)
        return parsed.copy(router = RouterName.GEMMA, model = llm.model, promptSha = PROMPT_SHA,
            raw = raw?.take(RAW_MAX), calls = listOf(call))
    }

    /** The model's answer as a decision; unclear with an ask when it is not a valid phone-route/1. */
    fun parse(raw: String, input: RouteInput, ctx: SetGrammar.Context): RouteDecision {
        val invalid = RulesRouter.ask(RouterName.GEMMA, RulesRouter.ASK_UNCLEAR)
        val obj = JournalParser.extractFirstJson(raw)
            ?.let { runCatching { LENIENT.parseToJsonElement(it).jsonObject }.getOrNull() } ?: return invalid
        val dest = obj.s("destination")?.lowercase() ?: return invalid
        if (dest !in Destination.ALL) return invalid
        val conf = obj.d("confidence")?.takeIf { !it.isNaN() } ?: return invalid
        val ask = obj.s("ask")
        val payload = (obj["payload"] as? JsonObject) ?: JsonObject(emptyMap())
        val projects = input.config.projects
        val projectId = obj.s("project_id")

        fun out(d: String, p: JsonObject, complete: Boolean, project: String? = null) =
            RouteDecision(RouterName.GEMMA, Router.output(d, project, p, conf, null), complete)

        return when (dest) {
            Destination.UNCLEAR -> RouteDecision(RouterName.GEMMA,
                Router.output(Destination.UNCLEAR, null, JsonObject(emptyMap()), conf, ask ?: RulesRouter.ASK_UNCLEAR), false)
            Destination.PROJECT_NOTE, Destination.PROJECT_DICTATION -> {
                if (!Router.served(projectId, projects)) {
                    return RouteDecision(RouterName.GEMMA,
                        Router.output(Destination.UNCLEAR, null, JsonObject(emptyMap()), conf, RulesRouter.ASK_WHICH_PROJECT), false)
                }
                if (dest == Destination.PROJECT_NOTE) {
                    val text = payload.s("text") ?: input.transcript.trim()
                    out(dest, buildJsonObject { put("text", text) }, text.isNotBlank(), projectId)
                } else {
                    out(dest, buildJsonObject { putBool("wants_requests", payload.b("wants_requests")) },
                        input.kind == com.ouroboros.ring.bigbrain.UtteranceKind.DICTATION, projectId)
                }
            }
            Destination.HEALTH_SET -> {
                val v = SetRoute.values(payload, ctx)
                if (v == null) out(dest, payload, false)
                else out(dest, SetRoute.payload(v, payload.d("sets")?.toInt()?.takeIf { it in 1..SetRoute.MAX_SETS },
                    payload.s("exercise"), ctx), SetRoute.complete(v, ctx))
            }
            Destination.HEALTH_DAY -> {
                val kind = payload.s("kind")?.lowercase()?.takeIf { it == "done" || it == "missed" }
                val item = payload.s("item")?.let { it.lowercase().takeIf { i -> i in ITEMS } ?: SetGrammar.itemOf(it) }
                out(dest, buildJsonObject {
                    put("kind", kind ?: "done")
                    put("item", item)
                    put("text", payload.s("text") ?: input.transcript.trim())
                }, kind != null && item != null)
            }
            Destination.HEALTH_NOTE -> {
                val text = payload.s("text") ?: input.transcript.trim()
                out(dest, buildJsonObject { put("text", text) }, text.isNotBlank())
            }
            Destination.HEALTH_SESSION_REPEAT -> {
                // The model only proposes. Its letter and day must be the ones in his words, else the card asks;
                // and it never files by itself (complete is false), so the card waits for his tap.
                val said = SessionRepeatGrammar.spoken(input.transcript, input.today)
                val letter = payload.s("session_letter")?.uppercase()
                val date = payload.s("local_date")
                val problem = said.ask ?: when {
                    date != null && date != said.date.toString() -> SessionRepeatGrammar.ASK_WHICH_DAY
                    letter != null && letter != said.letter -> SessionRepeatGrammar.ASK_WHICH_SESSION
                    else -> null
                }
                if (problem != null) {
                    RouteDecision(
                        RouterName.GEMMA,
                        Router.output(Destination.UNCLEAR, null, JsonObject(emptyMap()), conf, problem),
                        false,
                    )
                } else {
                    out(
                        dest,
                        buildJsonObject {
                            put("session_letter", said.letter)
                            put("local_date", said.date.toString())
                        },
                        false,
                    )
                }
            }
            Destination.TASK -> {
                val title = payload.s("title")?.let { RulesRouter.sentence(it) }
                val due = payload.s("due")?.takeIf { DATE.matches(it) && runCatching { LocalDate.parse(it) }.isSuccess }
                out(dest, buildJsonObject {
                    put("title", title)
                    put("due", due)
                    put("notes", payload.s("notes"))
                }, !title.isNullOrBlank())
            }
            Destination.FLOOR_ACTION -> {
                val action = payload.s("action")?.lowercase()
                // Words naming a card are its target; the selected card applies only when none were said (round 3, finding 1).
                val named = payload.s("item_words")?.takeIf { FloorWords.significant(it).isNotEmpty() }
                val selection = named == null && (input.selectedFloorItem != null || input.selectedFloorKey != null)
                out(dest, buildJsonObject {
                    put("action", action)
                    put("item_words", named ?: if (selection) input.selectedFloorItem else null)
                    if (selection) input.selectedFloorKey?.let { put("item_key", it) }
                    put("note", payload.s("note"))
                }, !action.isNullOrBlank())
            }
            else -> invalid
        }
    }

    companion object {
        private val LENIENT = Json { isLenient = true; ignoreUnknownKeys = true }
        private val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")
        private val ITEMS = setOf("strength", "warmup", "steps", "walk", "stretch")
        private const val RAW_MAX = 4000
        private const val TRANSCRIPT_MAX = 600

        /** Fixed few-shot template. Its sha256 goes on every gemma record and call. */
        val PROMPT_TEMPLATE: String = """
            You route one short voice note from the owner to ONE place and return ONE JSON object, nothing else.
            Schema: {"destination": string, "project_id": string|null, "payload": object, "confidence": number 0..1, "ask": string|null}
            destination is one of:
            health_set: a gym set he did. payload {"exercise","sets","reps","load_value","unit":"kg"|"lb","rir","distance_m"}; rir is reps left in reserve.
            health_day: a daily health item done or missed. payload {"kind":"done"|"missed","item":"warmup"|"stretch"|"walk"|"steps"|"strength","text"}
            health_note: a note about his body or training. payload {"text"}
            health_session_repeat: a whole gym session he already did, same as last time; never one he did not do or plans to do. payload {"session_letter":"A"|"B","local_date":"YYYY-MM-DD"}
            task: something to do. payload {"title","due":"YYYY-MM-DD"|null,"notes":null}
            project_note: a short note for one project. payload {"text"}
            project_dictation: he wants to dictate at length for one project. payload {"wants_requests":true|false|null}
            floor_action: approve, reject, hold, resume or start a Floor item. payload {"action","item_words","note"}
            unclear: you cannot tell. payload {} and ask: one short question.
            project_id only from PROJECTS, only for project_note and project_dictation. Use null for anything not said. Never guess a number.
            confidence: how sure you are of the destination.
            EXAMPLE INPUT: "bench press 60 kilos 8 reps two left"
            EXAMPLE OUTPUT: {"destination":"health_set","project_id":null,"payload":{"exercise":"bench press","sets":null,"reps":8,"load_value":60,"unit":"kg","rir":2},"confidence":0.95,"ask":null}
            EXAMPLE INPUT: "call the accountant on friday about the filing"
            EXAMPLE OUTPUT: {"destination":"task","project_id":null,"payload":{"title":"Call the accountant about the filing","due":"<the date of friday>","notes":null},"confidence":0.9,"ask":null}
            EXAMPLE INPUT: "for pusula ask the pilot school for the october numbers"
            EXAMPLE OUTPUT: {"destination":"project_note","project_id":"pusula","payload":{"text":"Ask the pilot school for the October numbers."},"confidence":0.85,"ask":null}
            EXAMPLE INPUT: "slept badly and the warm up felt slow"
            EXAMPLE OUTPUT: {"destination":"health_note","project_id":null,"payload":{"text":"slept badly and the warm up felt slow"},"confidence":0.8,"ask":null}
            EXAMPLE INPUT: "the thing from yesterday"
            EXAMPLE OUTPUT: {"destination":"unclear","project_id":null,"payload":{},"confidence":0.2,"ask":"Is that a task, a note for a project, or health?"}
        """.trimIndent()

        val PROMPT_SHA: String = MessageDigest.getInstance("SHA-256")
            .digest(PROMPT_TEMPLATE.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }

        fun prompt(input: RouteInput, shortlist: List<ProjectEntry>): String = buildString {
            append(PROMPT_TEMPLATE)
            appendLine()
            append("TODAY: ").append(input.today).append(" (")
            append(input.today.dayOfWeek.name.lowercase()).appendLine(")")
            append("SCREEN: ").append(input.screen.tab)
            input.screen.detail?.let { append("/").append(it) }
            appendLine()
            append("PROJECTS: ")
            appendLine(
                if (shortlist.isEmpty()) "none"
                else shortlist.joinToString("; ") { p ->
                    val spoken = (listOf(p.name) + p.aliases).map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(3)
                    p.projectId + " (" + spoken.joinToString(", ") + ")"
                },
            )
            input.selectedFloorItem?.let { append("FLOOR CARD SELECTED: ").appendLine(it.replace("\"", "'").take(80)) }
            append("INPUT: \"")
            append(input.transcript.replace("\"", "'").replace('\n', ' ').take(TRANSCRIPT_MAX))
            appendLine("\"")
            append("OUTPUT:")
        }
    }
}
