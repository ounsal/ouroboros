package com.ouroboros.ring.train

/**
 * Regex grammar for spoken sets and day phrases (plan T11). Pure Kotlin,
 * no Android imports.
 *
 * Set forms, spec form first:
 *   "<exercise>, <load> <unit>, <reps> reps, <n> left"
 *   "<load> <unit> for|by|times|x <reps>"
 *   "<reps> reps at <load> [unit]"
 *   "same again", "<n> in reserve", optional "set <n>" (n >= 1; "set zero" means the next
 *   unlogged set), "<n> meters" for a carry,
 *   "<n> each side" for a per-side set.
 * Number words up to two hundred (and past it), "point five", "and a half".
 * In the RIR slot "to" and "too" read as two.
 *
 * Day phrases: "warm up done", "stretching done", "walked after <meal>",
 * "skip|skipped <item> [because <reason>]".
 */
object SetGrammar {

    /** One of today's exercises, as the grammar needs it. */
    data class Exercise(
        val id: String,
        val name: String,
        val aliases: List<String> = emptyList(),
        val isDistance: Boolean = false,
        val perSide: Boolean = false,
        val bodyweight: Boolean = false,
    )

    /**
     * What the grammar resolves against: today's exercises, the open card,
     * the last stored set per exercise and the next unlogged set index.
     */
    class Context(
        val exercises: List<Exercise>,
        val openExerciseId: String? = null,
        val lastSet: (String) -> SetValues? = { null },
        val nextSetIndex: (String) -> Int = { 1 },
    )

    sealed class Result {
        /** A set, resolved: exercise, set index and unit filled by the defaults. */
        data class SetEntry(val values: SetValues, val sameAgain: Boolean = false) : Result()
        /** A compliance phrase: kind done or missed, item, his reason or meal. */
        data class DayItem(
            val kind: String,
            val item: String,
            val text: String? = null,
            val exerciseId: String? = null,
        ) : Result()
        data object NoMatch : Result()
    }

    /** Fields as spoken, before the defaults. */
    data class Raw(
        val exerciseId: String? = null,
        val setIndex: Int? = null,
        val load: Double? = null,
        val unit: String? = null,
        val reps: Int? = null,
        val distanceM: Double? = null,
        val rir: Int? = null,
        val sameAgain: Boolean = false,
    ) {
        val hasMeasure: Boolean get() = load != null || reps != null || distanceM != null || rir != null || sameAgain
    }

    fun parse(transcript: String, ctx: Context): Result {
        val s = numberize(normalize(transcript))
        if (s.isBlank()) return Result.NoMatch
        dayPhrase(s, ctx)?.let { return it }
        val raw = extract(s, ctx) ?: return Result.NoMatch
        return Result.SetEntry(resolve(raw, ctx), raw.sameAgain)
    }

    // ---------------- normalization ----------------

    fun normalize(text: String): String {
        var t = text.lowercase()
            .replace("\u2019", "").replace("'", "")
            .replace('-', ' ')
            .replace(Regex("(\\d),(\\d{3})"), "$1$2")
            .replace(Regex("(\\d)([a-z])"), "$1 $2")
            .replace(Regex("([a-z])(\\d)"), "$1 $2")
            .replace(Regex("[^a-z0-9.]"), " ")
        t = t.replace(Regex("(?<!\\d)\\.|\\.(?!\\d)"), " ")
        return t.replace(Regex("\\s+"), " ").trim()
    }

    private val SMALL = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6,
        "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12,
        "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17,
        "eighteen" to 18, "nineteen" to 19,
    )
    private val TENS = mapOf(
        "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60,
        "seventy" to 70, "eighty" to 80, "ninety" to 90,
    )
    private val DIGITS = Regex("\\d+(\\.\\d+)?")

    private enum class Last { NONE, SMALL, TEN, HUNDRED, AND }

    /** Number words to digits: "one hundred and twenty two point five" -> "122.5". */
    fun numberize(s: String): String {
        if (s.isBlank()) return s
        val tok = s.split(' ')
        val out = ArrayList<String>()
        var i = 0
        while (i < tok.size) {
            val (v, next) = readNumber(tok, i)
            if (v != null && next > i) {
                out.add(fmt(v)); i = next
            } else {
                out.add(tok[i]); i++
            }
        }
        return out.joinToString(" ")
    }

    private fun isWordNum(t: String?) = t != null && (t in SMALL || t in TENS)

    private fun readNumber(tok: List<String>, start: Int): Pair<Double?, Int> {
        var i = start
        val at = { k: Int -> tok.getOrNull(k) }
        var total = 0.0
        var cur = 0.0
        var last = Last.NONE
        if (DIGITS.matches(tok[i])) {
            cur = tok[i].toDouble(); i++; last = Last.SMALL
        } else if (tok[i] == "a" && at(i + 1) == "hundred") {
            cur = 1.0; i++; last = Last.SMALL
        }
        while (i < tok.size) {
            val t = tok[i]
            val small = SMALL[t]
            val ten = TENS[t]
            if (small != null && (last == Last.NONE || last == Last.HUNDRED || last == Last.AND ||
                    (last == Last.TEN && small in 1..9))) {
                cur += small; last = Last.SMALL; i++
            } else if (ten != null && (last == Last.NONE || last == Last.HUNDRED || last == Last.AND)) {
                cur += ten; last = Last.TEN; i++
            } else if (t == "hundred" && last == Last.SMALL && cur in 1.0..9.0) {
                total += cur * 100; cur = 0.0; last = Last.HUNDRED; i++
            } else if (t == "and" && last != Last.NONE && at(i + 1) == "a" && at(i + 2) == "half") {
                cur += 0.5; i += 3; break
            } else if (t == "and" && last == Last.HUNDRED && isWordNum(at(i + 1))) {
                last = Last.AND; i++
            } else if (t == "point" && last != Last.NONE && last != Last.AND &&
                    (SMALL[at(i + 1)]?.let { it <= 9 } == true || at(i + 1)?.matches(Regex("\\d+")) == true)) {
                i++
                val frac = StringBuilder()
                while (i < tok.size) {
                    val d = SMALL[tok[i]]
                    if (d != null && d <= 9) { frac.append(d); i++ }
                    else if (tok[i].matches(Regex("\\d+"))) { frac.append(tok[i]); i++; break }
                    else break
                }
                cur += ("0.$frac").toDouble()
                break
            } else break
        }
        if (last == Last.NONE) return null to start
        if (last == Last.AND) i-- // a trailing "and" is not part of the number
        return (total + cur) to i
    }

    private fun fmt(v: Double): String =
        if (v == Math.floor(v) && !v.isInfinite()) v.toLong().toString() else v.toString()

    // ---------------- day phrases ----------------

    private val SKIP = Regex("\\b(?:skip|skipped|skipping|skip the|missed|miss)\\s+(?:the |my |todays )?(.+?)(?:\\s+(?:because|cause|since|as)\\s+(.+))?$")
    private val WARMUP_DONE = Regex("\\bwarm ?ups? (?:is |are )?(?:done|finished|complete)\\b|\\b(?:done|finished)(?: with)? (?:the |my )?warm ?ups?\\b")
    private val STRETCH_DONE = Regex("\\bstretch(?:ing|es)? (?:is |are )?(?:done|finished|complete)\\b|\\b(?:done|finished)(?: with)? (?:the |my )?stretch(?:ing|es)?\\b|^(?:i )?stretched\\b")
    private val WALKED_AFTER = Regex("\\b(?:walked|went for a walk|took a walk|walk) after (.+)$")
    private val WALK_DONE = Regex("\\bwalk (?:is )?(?:done|finished)\\b|\\b(?:done|finished)(?: with)? (?:the |my )?walk\\b")

    private fun dayPhrase(s: String, ctx: Context): Result? {
        SKIP.find(s)?.let { m ->
            val what = m.groupValues[1].trim()
            val reason = m.groupValues.getOrNull(2)?.trim()?.ifBlank { null }
            val item = itemOf(what)
            if (item != null) return Result.DayItem("missed", item, reason)
            val ex = matchExercise(what, ctx)
            if (ex != null) return Result.DayItem("missed", "strength", reason, ex.id)
            return null
        }
        if (WARMUP_DONE.containsMatchIn(s)) return Result.DayItem("done", "warmup")
        if (STRETCH_DONE.containsMatchIn(s)) return Result.DayItem("done", "stretch")
        WALKED_AFTER.find(s)?.let { m -> return Result.DayItem("done", "walk", m.groupValues[1].trim()) }
        if (WALK_DONE.containsMatchIn(s)) return Result.DayItem("done", "walk")
        return null
    }

    /** Item words to the event item: warmup, stretch, walk, steps, strength. */
    fun itemOf(text: String): String? {
        val t = " " + numberize(normalize(text)) + " "
        return when {
            Regex(" warm ?ups? ").containsMatchIn(t) -> "warmup"
            Regex(" stretch(es|ing)? ").containsMatchIn(t) -> "stretch"
            Regex(" walk(s|ing)? ").containsMatchIn(t) -> "walk"
            Regex(" steps? ").containsMatchIn(t) -> "steps"
            Regex(" (session|workout|training|gym|lifting|strength|lift|weights) ").containsMatchIn(t) -> "strength"
            else -> null
        }
    }

    // ---------------- sets ----------------

    private const val N = "(\\d+(?:\\.\\d+)?)"

    private fun synonyms(s: String): String {
        var t = " $s "
        t = t.replace(Regex(" (?:r i r|rir) $N "), " $1 left ")
        t = t.replace(Regex(" (?:left in the tank|in the tank|left in reserve|in reserve|reps in reserve|rir) "), " left ")
        t = t.replace(Regex("(\\d) (?:kilo grams|kilograms|kilogram|kilos|kilo|kgs|kg|k) "), "$1 kg ")
        t = t.replace(Regex("(\\d) (?:pounds|pound|lbs|lb) "), "$1 lb ")
        t = t.replace(Regex("(\\d) (?:meters|meter|metres|metre|m) "), "$1 m ")
        t = t.replace(Regex(" (?:repetitions|repetition|reps|rep) "), " reps ")
        t = t.replace(Regex(" (?:in )?(?:each|per|a) (?:hand) "), " ")
        t = t.replace(Regex(" (?:each|per|a) (?:side|leg|arm) "), " side ")
        t = t.replace(Regex("(\\d|kg|lb) (?:x|times|by) (\\d)"), "$1 for $2")
        t = t.replace(Regex(" (?:body weight|bodyweight) "), " 0 kg ")
        return t.replace(Regex("\\s+"), " ")
    }

    private val ORDINAL = mapOf(
        "first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5, "sixth" to 6,
    )

    /** The spoken fields, or null when nothing set-like was said. */
    fun extract(s: String, ctx: Context): Raw? {
        val ex = matchExercise(s, ctx)
        var t = synonyms(s)
        var raw = Raw(exerciseId = ex?.id)
        fun cut(m: MatchResult) { t = t.replaceRange(m.range, " ; ") }

        Regex(" (?:$N|to|too|none|nothing|zero|no) (?:reps )?left ").find(t)?.let { m ->
            val g = m.groupValues[1]
            raw = raw.copy(rir = if (g.isEmpty()) {
                val w = m.value.trim().substringBefore(' ')
                if (w == "to" || w == "too") 2 else 0
            } else g.toDouble().toInt())
            cut(m)
        }
        Regex(" same(?: again| as (?:last|before)(?: time)?| one)? ").find(t)?.let { m ->
            raw = raw.copy(sameAgain = true); cut(m)
        }
        Regex(" set (?:number )?(\\d+) ").find(t)?.let { m ->
            // "set zero" is no index: the next unlogged set, never a set 0 the server refuses.
            raw = raw.copy(setIndex = m.groupValues[1].toInt().takeIf { it >= 1 }); cut(m)
        } ?: Regex(" (first|second|third|fourth|fifth|sixth|(\\d+) (?:st|nd|rd|th)) set ").find(t)?.let { m ->
            val idx = ORDINAL[m.groupValues[1]] ?: m.groupValues[2].toIntOrNull()
            if (idx != null) { raw = raw.copy(setIndex = idx); cut(m) }
        }
        Regex(" $N ?(kg|lb)? for $N(?: (reps|m))?(?: side)? ").find(t)?.let { m ->
            val n2 = m.groupValues[3].toDouble()
            raw = if (m.groupValues[4] == "m") raw.copy(load = m.groupValues[1].toDouble(), distanceM = n2)
            else raw.copy(load = m.groupValues[1].toDouble(), reps = n2.toInt())
            raw = raw.copy(unit = m.groupValues[2].ifEmpty { null })
            cut(m)
        }
        Regex(" $N reps(?: side)? at $N ?(kg|lb)? ").find(t)?.let { m ->
            raw = raw.copy(reps = m.groupValues[1].toDouble().toInt(), load = m.groupValues[2].toDouble(),
                unit = m.groupValues[3].ifEmpty { raw.unit })
            cut(m)
        }
        if (raw.distanceM == null) Regex(" $N m(?: side)? ").find(t)?.let { m ->
            raw = raw.copy(distanceM = m.groupValues[1].toDouble()); cut(m)
        }
        if (raw.load == null) Regex(" $N (kg|lb) ").find(t)?.let { m ->
            raw = raw.copy(load = m.groupValues[1].toDouble(), unit = m.groupValues[2]); cut(m)
        }
        if (raw.reps == null) Regex(" $N (?:reps(?: side)?|side) ").find(t)?.let { m ->
            raw = raw.copy(reps = m.groupValues[1].toDouble().toInt()); cut(m)
        }
        if (raw.load == null) Regex(" at $N ").find(t)?.let { m ->
            raw = raw.copy(load = m.groupValues[1].toDouble()); cut(m)
        }
        return if (raw.hasMeasure) raw else null
    }

    /** Apply the defaults: open card, last unit else kg, next unlogged set, same again. */
    fun resolve(raw: Raw, ctx: Context): SetValues {
        val exId = raw.exerciseId ?: ctx.openExerciseId
        val ex = ctx.exercises.firstOrNull { it.id == exId }
        val last = exId?.let { ctx.lastSet(it) }
        var load = raw.load
        var unit = raw.unit
        var reps = raw.reps
        var dist = raw.distanceM
        var rir = raw.rir
        if (raw.sameAgain && last != null) {
            if (load == null) { load = last.loadValue; if (unit == null) unit = last.unit }
            if (reps == null) reps = last.reps
            if (dist == null) dist = last.distanceM
            if (rir == null) rir = last.rir
        }
        if (ex != null) {
            if (ex.isDistance) {
                if (dist == null && reps != null) dist = reps.toDouble()
                reps = null
            } else {
                dist = null
            }
            if (ex.bodyweight && load == null) load = 0.0
        }
        unit = unit ?: last?.unit ?: "kg"
        val setIndex = raw.setIndex?.takeIf { it >= 1 } ?: exId?.let { ctx.nextSetIndex(it) }?.takeIf { it >= 1 } ?: 1
        return SetValues(
            exerciseId = exId, setIndex = setIndex, loadValue = load, unit = unit,
            reps = reps, distanceM = dist, rir = rir,
        )
    }

    /**
     * The longest alias (or name) of today's exercises found as whole words
     * in [s]. A tie between two exercises goes to the open card, else none.
     */
    fun matchExercise(s: String, ctx: Context): Exercise? {
        val text = " " + numberize(normalize(s)) + " "
        var best: Exercise? = null
        var bestLen = 0
        var tie = false
        for (ex in ctx.exercises) {
            val names = (ex.aliases + ex.name + ex.id.replace('_', ' ')).map { numberize(normalize(it)) }
                .filter { it.isNotBlank() }
            val len = names.filter { text.contains(" $it ") }.maxOfOrNull { it.length } ?: continue
            when {
                len > bestLen -> { best = ex; bestLen = len; tie = false }
                len == bestLen && best?.id != ex.id -> {
                    tie = true
                    if (ex.id == ctx.openExerciseId) best = ex
                }
            }
        }
        if (tie && best?.id != ctx.openExerciseId) return null
        return best
    }

    // ---------------- spoken numbers (rest cue) ----------------

    /** 90 -> "ninety", 150 -> "one hundred fifty". */
    fun spokenNumber(n: Int): String {
        if (n < 0) return "minus " + spokenNumber(-n)
        val small = SMALL.entries.associate { it.value to it.key }
        val tens = TENS.entries.associate { it.value to it.key }
        fun under100(x: Int): String = when {
            x < 20 -> small.getValue(x)
            x % 10 == 0 -> tens.getValue(x)
            else -> tens.getValue(x / 10 * 10) + " " + small.getValue(x % 10)
        }
        if (n < 100) return under100(n)
        if (n < 1000) {
            val h = small.getValue(n / 100) + " hundred"
            return if (n % 100 == 0) h else h + " " + under100(n % 100)
        }
        return n.toString()
    }
}
