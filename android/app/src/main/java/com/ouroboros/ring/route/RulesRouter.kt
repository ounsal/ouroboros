package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.ProjectEntry
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.train.SessionRepeatGrammar
import com.ouroboros.ring.train.SetGrammar
import com.ouroboros.ring.train.SetParser
import com.ouroboros.ring.train.SetRules
import com.ouroboros.ring.train.SetValues
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * The deterministic router steps (plan bigbrain-app, D11): exact-phrase
 * rules, and the set grammar that runs on every screen. Plain Kotlin.
 *
 * Rules, matched at the start of what he said:
 *  - `dictation for <project>` (also `start a dictation for`, `dictate for`):
 *    project_dictation; a feature request said in it sets wants_requests.
 *  - `note for <project> <text>`: project_note.
 *  - `task <title>`, `add a task <title>`, `new task <title>`, `remind me to <title>`:
 *    task, with a due date read from today, tomorrow, a weekday or `in N days`.
 *  - with a Floor card selected, `approve`, `reject`, `hold`, `resume` or
 *    `start` and an optional note: floor_action on that card.
 * A rule that names no served project asks for it in one line.
 */
class RulesRouter(
    private val dueLetter: (LocalDate) -> String? = { null },
) {

    fun route(input: RouteInput): RouteDecision? {
        val t = input.transcript.trim()
        val projects = input.config.projects

        DICTATION.find(t)?.let { m ->
            val rest = m.groupValues[1]
            val p = ProjectShortlist.prefix(rest, projects)?.first ?: ProjectShortlist.match(rest, projects)
                ?: return projectAsk(ASK_WHICH_DICTATION)
            return decision(Destination.PROJECT_DICTATION, p.projectId,
                buildJsonObject { putBool("wants_requests", wantsRequests(rest)) }, 0.99)
        }
        NOTE_FOR.find(t)?.let { m ->
            val rest = m.groupValues[1]
            val (p, text) = ProjectShortlist.prefix(rest, projects) ?: return projectAsk(ASK_WHICH_NOTE)
            if (text.isBlank()) return projectAsk(ASK_NOTE_TEXT)
            return decision(Destination.PROJECT_NOTE, p.projectId, buildJsonObject { put("text", sentence(text)) }, 0.95)
        }
        TASK.find(t)?.let { m ->
            val body = m.groupValues[1].trim()
            if (body.isBlank()) return null
            return decision(Destination.TASK, null, taskPayload(body, input.today), 0.95)
        }
        if (input.selectedFloorItem != null || input.selectedFloorKey != null) FLOOR_VERB.find(t)?.let { m ->
            // Words naming a card are its target; the selection applies only when he named none (round 3, finding 1).
            return decision(Destination.FLOOR_ACTION, null,
                FloorWords.payload(m.groupValues[1], m.groupValues[2], input.selectedFloorItem, input.selectedFloorKey), 0.95)
        }
        return null
    }

    /** The dictation branch: `dictation for <project>`, else a project named anywhere, else one line asking. */
    fun dictation(input: RouteInput): RouteDecision {
        DICTATION.find(input.transcript.trim())?.let { m ->
            val rest = m.groupValues[1]
            val p = ProjectShortlist.prefix(rest, input.config.projects)?.first ?: ProjectShortlist.match(rest, input.config.projects)
            if (p != null) {
                return decision(Destination.PROJECT_DICTATION, p.projectId,
                    buildJsonObject { putBool("wants_requests", wantsRequests(rest)) }, 0.99)
            }
        }
        return dictationFallback(input)
    }

    /** A dictation the rules did not place: its project from any spoken name, else one line asking. */
    fun dictationFallback(input: RouteInput): RouteDecision {
        val p = ProjectShortlist.match(input.transcript, input.config.projects) ?: return dictationProjectAsk(input)
        return decision(Destination.PROJECT_DICTATION, p.projectId,
            buildJsonObject { putBool("wants_requests", wantsRequests(input.transcript)) }, 0.85)
    }

    fun dictationProjectAsk(input: RouteInput): RouteDecision = projectAsk(ASK_WHICH_DICTATION)

    /**
     * The repeat and set grammar on any screen (router `grammar`). Strict off
     * the Train tab: a set needs at least two measures (`at 5` alone is no set),
     * so a task with a time in it never reads as a set. Whole-session repeat
     * phrases and day phrases are specific enough to take on any screen.
     */
    fun grammar(input: RouteInput, ctx: SetGrammar.Context): RouteDecision? {
        SessionRepeatGrammar.parse(input.transcript, input.today, ctx, dueLetter)?.let { m ->
            return when (m) {
                is SessionRepeatGrammar.Match.Repeat -> RouteDecision(
                    router = RouterName.GRAMMAR,
                    output = Router.output(
                        Destination.HEALTH_SESSION_REPEAT,
                        null,
                        buildJsonObject {
                            put("session_letter", m.sessionLetter)
                            put("local_date", m.localDate.toString())
                        },
                        SessionRepeatGrammar.CONFIDENCE,
                        null,
                    ),
                    complete = m.complete,
                )
                is SessionRepeatGrammar.Match.Ask -> ask(RouterName.GRAMMAR, m.line, 0.3)
            }
        }
        val read = SetRoute.read(input.transcript, ctx, strict = true) ?: return null
        return SetRoute.decision(RouterName.GRAMMAR, read, input.transcript, ctx)
    }

    /**
     * The payload for a destination he chose by tap (re-route or an answer),
     * built from his words, and whether it is complete.
     */
    fun payloadFor(
        destination: String,
        transcript: String,
        projectId: String?,
        input: RouteInput,
        ctx: SetGrammar.Context,
        hasAudio: Boolean,
    ): Pair<JsonObject, Boolean> {
        val projects = input.config.projects
        return when (destination) {
            Destination.TASK -> {
                // His words without a task or note-for phrase in front.
                val t = transcript.trim()
                val body = TASK.find(t)?.groupValues?.get(1)
                    ?: NOTE_FOR.find(t)?.groupValues?.get(1)?.let { ProjectShortlist.prefix(it, projects)?.second ?: it }
                    ?: t
                val p = taskPayload(body, input.today)
                p to !p.s("title").isNullOrBlank()
            }
            Destination.PROJECT_NOTE -> {
                val body = NOTE_FOR.find(transcript.trim())?.groupValues?.get(1)
                    ?.let { ProjectShortlist.prefix(it, projects)?.second ?: it } ?: transcript
                buildJsonObject { put("text", sentence(body)) } to (body.isNotBlank() && Router.served(projectId, projects))
            }
            Destination.PROJECT_DICTATION ->
                buildJsonObject { putBool("wants_requests", wantsRequests(transcript)) } to
                    (Router.served(projectId, projects) && hasAudio)
            Destination.HEALTH_NOTE -> buildJsonObject { put("text", transcript.trim()) } to transcript.isNotBlank()
            Destination.HEALTH_SET -> {
                val read = SetRoute.read(transcript, ctx, strict = false)
                val set = read?.result as? SetGrammar.Result.SetEntry
                if (set == null) JsonObject(emptyMap()) to false
                else SetRoute.payload(set.values, read.sets, read.exerciseWords, ctx) to SetRoute.complete(set.values, ctx)
            }
            Destination.HEALTH_DAY -> {
                val day = SetGrammar.parse(transcript, ctx) as? SetGrammar.Result.DayItem
                val item = day?.item ?: SetGrammar.itemOf(transcript)
                buildJsonObject {
                    put("kind", day?.kind ?: "done")
                    put("item", item)
                    put("text", day?.text ?: transcript.trim())
                } to (item != null)
            }
            Destination.HEALTH_SESSION_REPEAT -> {
                val m = SessionRepeatGrammar.parse(transcript, input.today, ctx, dueLetter)
                if (m is SessionRepeatGrammar.Match.Repeat) {
                    buildJsonObject {
                        put("session_letter", m.sessionLetter)
                        put("local_date", m.localDate.toString())
                    } to m.complete
                } else {
                    // Only the day and letter in his words: a day he did not say, or one ahead of him, is never
                    // today, and a sentence that says it was not done names no session. The card asks instead.
                    val said = SessionRepeatGrammar.spoken(transcript, input.today)
                    val letter = said.letter ?: said.date?.let { dueLetter(it) }
                    buildJsonObject {
                        put("session_letter", letter)
                        put("local_date", said.date?.toString())
                    } to (letter != null && said.date != null)
                }
            }
            Destination.FLOOR_ACTION -> {
                // His ORIGINAL words re-read: the target he named, never the whole transcript and never a
                // selection standing in for a named target (round 3, finding 1). [input]'s selection is the
                // one his utterance carried (the caller passes it), never the card selected now.
                val m = FloorWords.VERB.find(transcript.trim())
                val p = if (m != null) FloorWords.payload(m.groupValues[1], m.groupValues[2], input.selectedFloorItem, input.selectedFloorKey)
                    else buildJsonObject {
                        put("action", null as String?)
                        put("item_words", null as String?)
                        put("note", null as String?)
                    }
                p to false
            }
            else -> JsonObject(emptyMap()) to false
        }
    }

    companion object {
        const val ASK_MAX = 120
        const val ASK_NO_MODEL = "Where does this go: a task, a project note, or health?"
        const val ASK_UNCLEAR = "Is that a task, a note for a project, or health?"
        const val ASK_NOTHING_HEARD = "Nothing heard. Say it again?"
        /** A short clip with sound but no words: the card offers Send to GPU and Drop. */
        const val ASK_NO_WORDS = "Could not make out words"
        const val ASK_WHICH_DICTATION = "Which project is this dictation for?"
        const val ASK_WHICH_NOTE = "Which project is this note for?"
        const val ASK_WHICH_PROJECT = "Which project is this for?"
        const val ASK_NOTE_TEXT = "What is the note?"
        /** A short clip that opened a dictation but ended with the short session: only the opening is in it. */
        const val ASK_DICTATION_CUT = "Only the opening was recorded. Hold the mic to dictate, or pick where it goes."

        private val DICTATION = Regex("^(?:start (?:a |the )?|begin (?:a )?|new )?(?:dictation|dictate) (?:for|on|about|to) (.+)$", RegexOption.IGNORE_CASE)
        private val DICTATION_OPENING = Regex("^\\s*(?:start (?:a |the )?|begin (?:a )?|new )?(?:dictation|dictate) (?:for|on|about|to)\\b", RegexOption.IGNORE_CASE)
        private val NOTE_FOR = Regex("^(?:a |add a |new )?note (?:for|to|on) (.+)$", RegexOption.IGNORE_CASE)
        private val TASK = Regex("^(?:(?:add|create|make|new) (?:a |new )?task|task|to ?do|remind me to)\\b[\\s,:.-]*(.*)$", RegexOption.IGNORE_CASE)
        private val FLOOR_VERB = Regex("^(approve|reject|hold|resume|start)\\b(.*)$", RegexOption.IGNORE_CASE)
        private val NOT_REQUEST = Regex("\\b(?:not|no|isn ?t|is not) (?:a )?feature requests?\\b", RegexOption.IGNORE_CASE)
        private val REQUEST = Regex("\\bfeature requests?\\b", RegexOption.IGNORE_CASE)

        /** True when the opening words of a short utterance turn it into a dictation. */
        fun isDictationOpening(text: String): Boolean = DICTATION_OPENING.containsMatchIn(text)

        /** true when he says it is a feature request, false when he says it is not, else null. */
        fun wantsRequests(text: String): Boolean? = when {
            NOT_REQUEST.containsMatchIn(text) -> false
            REQUEST.containsMatchIn(text) -> true
            else -> null
        }

        fun ask(router: String, line: String, confidence: Double = 0.0) = RouteDecision(
            router = router,
            output = Router.output(Destination.UNCLEAR, null, JsonObject(emptyMap()), confidence, line),
            complete = false,
        )

        private fun projectAsk(line: String) = ask(RouterName.RULES, line, 0.3)

        private fun decision(dest: String, projectId: String?, payload: JsonObject, confidence: Double) =
            RouteDecision(RouterName.RULES, Router.output(dest, projectId, payload, confidence, null), complete = true)

        /** {title, due, notes} from the words after the task phrase; the date words leave the title. */
        fun taskPayload(body: String, today: LocalDate): JsonObject {
            val (title, due) = Due.read(body, today)
            return buildJsonObject {
                put("title", sentence(title))
                put("due", due?.toString())
                put("notes", null as String?)
            }
        }

        /** Trim, drop a trailing period run, capitalize the first letter. */
        fun sentence(s: String): String {
            val t = s.trim().trim(',', ';', ':', '-', ' ').replace(Regex("\\s+"), " ")
            return t.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
    }
}

/**
 * The words of a spoken Floor action (round 3, finding 1), shared by the
 * Floor screen handler, the rules, the model's payload and the Floor action
 * chip, so all of them read one phrase the same way:
 *
 *  - The words after the verb, up to the first note break (a comma, colon,
 *    semicolon, ` - `, `because` or `note`), are the target he named when
 *    any of them is significant (not a stop word: `approve it` and
 *    `approve this one` name none). Then the payload carries those words
 *    and no `item_key`: a named target is matched by its words alone, and
 *    the selected card never stands in for it.
 *  - Only an utterance that names no target (`approve`, `hold, waiting on
 *    the lawyer`) acts on the selected card: its key travels as `item_key`.
 *    So without a break the words after the verb are always the target:
 *    `hold waiting on the lawyer` asks (no card is called that) instead of
 *    guessing that they were the note.
 */
object FloorWords {
    /** Every Floor verb he may say at the start (the screen handler's list; the chip re-reads with it too). */
    val VERB = Regex(
        "^(approve|reject|hold|resume|start|switch\\s+on|turn\\s+on|pause|decline|clear)\\b(.*)$",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val NOTE_SPLIT = Regex(",|;|:| because | - | note ", RegexOption.IGNORE_CASE)

    /** Words that never name a card. */
    val STOP = setOf(
        "the", "a", "an", "to", "for", "of", "on", "in", "it", "this", "that", "card", "item", "please",
        "one", "spec", "plan", "job", "and",
    )

    /** Lowercase letters and digits, every other run a single space. */
    fun norm(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    fun tokens(s: String): List<String> = norm(s).split(' ').filter { it.isNotEmpty() }

    /** His words for a target without the stop words. */
    fun significant(words: String): List<String> = tokens(words).filter { it !in STOP }

    /** (card words, note) from the words after the verb: the note follows the first break. */
    fun split(rest: String): Pair<String, String?> {
        val m = NOTE_SPLIT.find(rest) ?: return rest.trim() to null
        val head = rest.substring(0, m.range.first).trim()
        val tail = rest.substring(m.range.last + 1).trim().ifEmpty { null }
        return head to tail
    }

    /** The target words he named after the verb ([after] is everything after it), else null. */
    fun target(after: String): String? {
        val lead = after.trimStart()
        if (lead.isEmpty() || lead[0] in BREAKS) return null
        val head = split(lead.trim('.', '!', '?', ' ')).first.trim().trimEnd('.', '!', '?')
        return head.takeIf { significant(it).isNotEmpty() }
    }

    /** The note: the words after the first break, or after the verb when he named no target and no break came. */
    fun note(after: String): String? {
        val rest = after.trim().trimStart(',', ':', ';', '-', '.', ' ').trim()
        if (rest.isEmpty()) return null
        val lead = after.trimStart()
        val n = if (lead.isNotEmpty() && lead[0] in BREAKS) rest else split(rest).second ?: if (target(after) == null) rest else null
        return n?.trim()?.trimEnd('.')?.trim()?.ifEmpty { null }
    }

    /** `{action, item_words, item_key?, note}` for a spoken [verb] and the words [after] it. */
    fun payload(verb: String, after: String, selectedTitle: String?, selectedKey: String?): JsonObject {
        val named = target(after)
        val selection = named == null && (selectedTitle != null || selectedKey != null)
        // `approve it`: stop words alone are neither a target nor a note.
        val keptNote = note(after)?.takeIf { significant(it).isNotEmpty() }
        return buildJsonObject {
            put("action", verb.lowercase().replace(Regex("\\s+"), " "))
            put("item_words", named ?: if (selection) selectedTitle else null)
            if (selection && selectedKey != null) put("item_key", selectedKey)
            put("note", keptNote)
        }
    }

    private val BREAKS = setOf(',', ':', ';', '-', '.')
}

/** Due dates said in a task: today, tonight, tomorrow, the day after tomorrow, a weekday, in N days, next week. */
object Due {
    private val DAYS = DayOfWeek.entries.associateBy { it.name.lowercase() }
    private val NUM = mapOf("one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "a" to 1, "ten" to 10, "fourteen" to 14)

    /** The title without the date words, and the date (null when none was said). */
    fun read(text: String, today: LocalDate): Pair<String, LocalDate?> {
        val patterns: List<Pair<Regex, (MatchResult) -> LocalDate?>> = listOf(
            Regex("\\b(?:by |on |for )?the day after tomorrow\\b", RegexOption.IGNORE_CASE) to { _ -> today.plusDays(2) },
            Regex("\\b(?:by |for )?(?:tomorrow|tmrw)(?: morning| afternoon| evening| night)?\\b", RegexOption.IGNORE_CASE) to { _ -> today.plusDays(1) },
            Regex("\\b(?:by |for )?(?:today|tonight|this (?:morning|afternoon|evening))\\b", RegexOption.IGNORE_CASE) to { _ -> today },
            Regex("\\bin (\\d+|one|two|three|four|five|six|seven|ten|fourteen|a) (day|days|week|weeks)\\b", RegexOption.IGNORE_CASE) to { m ->
                val n = m.groupValues[1].lowercase().let { it.toIntOrNull() ?: NUM[it] } ?: 1
                if (m.groupValues[2].lowercase().startsWith("week")) today.plusWeeks(n.toLong()) else today.plusDays(n.toLong())
            },
            Regex("\\b(?:by |on |for )?next week\\b", RegexOption.IGNORE_CASE) to { _ -> today.plusWeeks(1) },
            Regex("\\b(?:by |on |for |this |next )?(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b", RegexOption.IGNORE_CASE) to { m ->
                val d = DAYS[m.groupValues[1].lowercase()]!!
                var x = today.plusDays(1)
                while (x.dayOfWeek != d) x = x.plusDays(1)
                x
            },
        )
        for ((re, f) in patterns) {
            val m = re.find(text) ?: continue
            val date = f(m) ?: continue
            val title = text.removeRange(m.range).replace(Regex("\\s+"), " ").replace(Regex("\\s+([,.;:])"), "$1").trim()
            return title to date
        }
        return text.trim() to null
    }
}

/**
 * Sets and day phrases as router decisions (health_set and health_day). The
 * payload of health_set is the CONTRACT's shape (`exercise`, `sets`, `reps`,
 * `load_value`, `unit`, `rir`, plus `exercise_id`, `set_index` and
 * `distance_m` when known); [values] reads it back through
 * SetParser.fromModel, the one place a model's set becomes SetValues.
 */
object SetRoute {
    data class Read(val result: SetGrammar.Result, val sets: Int?, val exerciseWords: String?)

    private val SETS_PREFIX = Regex("^(\\d{1,2}) (?:x|by|times|sets? of) (?=\\d+(?:\\.\\d+)? ?(?:kg|kgs|kilo|kilos|kilograms?|lb|lbs|pounds?)\\b)")
    private val NOISE = setOf(
        "kg", "kgs", "k", "kilo", "kilos", "kilogram", "kilograms", "lb", "lbs", "pound", "pounds", "m", "meter", "meters",
        "metre", "metres", "rep", "reps", "repetition", "repetitions", "left", "in", "the", "tank", "reserve", "rir", "for",
        "by", "x", "times", "set", "sets", "of", "at", "and", "a", "with", "each", "side", "per", "hand", "same", "again",
        "did", "i", "to", "too", "my", "then", "just", "did", "here", "is", "what", "today", "first", "second", "third",
        "none", "nothing", "zero", "no", "one", "more", "could", "have", "done", "maybe", "about", "around", "s",
    )

    /** Read a set or a day phrase; [strict] wants two measures for a set (any screen but Train). */
    fun read(transcript: String, ctx: SetGrammar.Context, strict: Boolean): Read? {
        val s = SetGrammar.numberize(SetGrammar.normalize(transcript))
        if (s.isBlank()) return null
        var sets: Int? = null
        var rest = s
        SETS_PREFIX.find(s)?.let { m ->
            sets = m.groupValues[1].toInt().takeIf { it in 1..MAX_SETS }
            if (sets != null) rest = s.removeRange(m.range)
        }
        val result = SetGrammar.parse(rest, ctx)
        when (result) {
            SetGrammar.Result.NoMatch -> return null
            is SetGrammar.Result.DayItem -> return Read(result, null, null)
            is SetGrammar.Result.SetEntry -> {
                if (strict) {
                    val raw = SetGrammar.extract(rest, ctx) ?: return null
                    val measures = listOfNotNull(raw.load, raw.reps, raw.distanceM, raw.rir).size
                    if (measures < 2) return null
                }
                return Read(result, sets, exerciseWords(rest))
            }
        }
    }

    /** The words of [s] that are not numbers or set vocabulary: the exercise as said. */
    fun exerciseWords(s: String): String? =
        s.split(' ').filter { it.isNotBlank() && !it.first().isDigit() && it !in NOISE }.joinToString(" ").ifBlank { null }

    fun decision(router: String, read: Read, transcript: String, ctx: SetGrammar.Context): RouteDecision =
        when (val r = read.result) {
            is SetGrammar.Result.SetEntry -> RouteDecision(
                router,
                Router.output(Destination.HEALTH_SET, null, payload(r.values, read.sets, read.exerciseWords, ctx), 0.97, null),
                complete = complete(r.values, ctx),
            )
            is SetGrammar.Result.DayItem -> RouteDecision(
                router,
                Router.output(Destination.HEALTH_DAY, null, dayPayload(r, transcript), 0.95, null),
                complete = true,
            )
            SetGrammar.Result.NoMatch -> RulesRouter.ask(router, RulesRouter.ASK_UNCLEAR)
        }

    fun dayPayload(d: SetGrammar.Result.DayItem, transcript: String): JsonObject = buildJsonObject {
        put("kind", d.kind)
        put("item", d.item)
        put("text", d.text ?: transcript.trim())
        d.exerciseId?.let { put("exercise_id", it) }
    }

    fun payload(v: SetValues, sets: Int?, said: String?, ctx: SetGrammar.Context): JsonObject = buildJsonObject {
        val ex = ctx.exercises.firstOrNull { it.id == v.exerciseId }
        val name = ex?.name ?: said
        name?.let { put("exercise", it.lowercase()) }
        v.exerciseId?.let { put("exercise_id", it) }
        sets?.let { put("sets", it) }
        v.setIndex?.let { put("set_index", it) }
        v.reps?.let { put("reps", it) }
        v.loadValue?.let { put("load_value", num(it)) }
        v.unit?.let { put("unit", it) }
        v.distanceM?.let { put("distance_m", num(it)) }
        v.rir?.let { put("rir", it) }
    }

    /**
     * A health_set payload back to SetValues with the grammar's defaults
     * (open card, last unit, next set index), through SetParser.fromModel.
     * A said `set_index` and a known `exercise_id` are kept. Null when it
     * holds no measure.
     */
    fun values(payload: JsonObject, ctx: SetGrammar.Context): SetValues? {
        val model = buildJsonObject {
            put("kind", "set")
            put("exercise", payload.s("exercise"))
            put("load", payload.d("load_value") ?: payload.d("load"))
            put("unit", payload.s("unit"))
            put("reps", payload.d("reps"))
            put("distance_m", payload.d("distance_m"))
            put("rir", payload.d("rir"))
        }
        val knownId = payload.s("exercise_id")?.takeIf { id -> ctx.exercises.any { it.id == id } }
        val ctx2 = if (knownId != null) SetGrammar.Context(ctx.exercises, knownId, ctx.lastSet, ctx.nextSetIndex) else ctx
        val entry = SetParser(null).fromModel(model, ctx2) as? SetGrammar.Result.SetEntry ?: return null
        var v = entry.values
        if (knownId != null && v.exerciseId == null) v = v.copy(exerciseId = knownId)
        if (knownId != null && v.exerciseId != knownId && payload.s("exercise") == null) v = v.copy(exerciseId = knownId)
        val idx = payload.d("set_index")?.toInt()?.takeIf { it >= 1 }
        if (idx != null) v = v.copy(setIndex = idx)
        return v
    }

    /** D10: exercise of today's plan, reps (or meters), load when the exercise takes one, RIR, and the server's rules. */
    fun complete(v: SetValues, ctx: SetGrammar.Context): Boolean {
        val ex = ctx.exercises.firstOrNull { it.id == v.exerciseId } ?: return false
        if (!ex.bodyweight && v.loadValue == null) return false
        return SetRules.problems(v, ex.isDistance).isEmpty()
    }

    private fun num(d: Double): Number = if (d == Math.floor(d) && !d.isInfinite() && kotlin.math.abs(d) < 1e15) d.toLong() else d

    const val MAX_SETS = 10
}

// ---------------------------------------------------------------- small JSON readers

internal fun JsonObject.s(k: String): String? =
    (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim()?.ifBlank { null }

internal fun JsonObject.d(k: String): Double? {
    val p = this[k] as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.doubleOrNull ?: p.contentOrNull?.trim()?.toDoubleOrNull()
}

internal fun JsonObject.b(k: String): Boolean? {
    val p = this[k] as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.booleanOrNull
}

internal fun kotlinx.serialization.json.JsonObjectBuilder.putBool(k: String, v: Boolean?) {
    if (v == null) put(k, JsonNull) else put(k, v)
}

/** The served projects as `id (name; alias, alias)` for prompts and chips. */
internal fun ProjectEntry.label(): String = name.ifBlank { projectId }
