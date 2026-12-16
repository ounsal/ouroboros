package com.ouroboros.ring.train

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.temporal.ChronoUnit

/**
 * Past-only date resolver for retroactive workout logging (plan S4, D8).
 *
 * Rules:
 *  - Future dates ("tomorrow", "next Friday", "in 2 days", "a week from now",
 *    "this weekend", or a calendar date after [today]) are refused
 *    ([Result.Future]), never coerced to today or a past day.
 *  - "this <weekday>" is the day of this week (Monday first): later in the week
 *    it is a future date, today it is today, earlier it is that past day. When
 *    the next such day is nearer than the past one ("this Monday" on a Sunday)
 *    it may mean either, so it is [Result.Unclear].
 *  - A bare weekday ("Friday", "on Friday") resolves to the most recent past
 *    occurrence of that weekday; [today] counts if [today] is that weekday and
 *    he did not say "last" ("did session A Friday" on a Friday -> today;
 *    "did session A last Friday" on a Friday -> 7 days ago).
 *  - Vague past expressions ("the other day", "last week", "earlier this week")
 *    return [Result.Unclear] so the route waits for his tap.
 */
object PastDate {

    sealed class Result {
        data class None(val remaining: String) : Result()
        /** [explicit] is false for "tonight" and the like: today, but maybe still ahead of him. */
        data class Ok(val date: LocalDate, val explicit: Boolean, val remaining: String) : Result()
        data class Unclear(val fallbackDate: LocalDate, val remaining: String) : Result()
        data class Future(val spoken: String, val remaining: String) : Result()
    }

    private val DAYS = DayOfWeek.entries.associateBy { it.name.lowercase() }

    private val MONTHS = mapOf(
        "january" to Month.JANUARY, "jan" to Month.JANUARY,
        "february" to Month.FEBRUARY, "feb" to Month.FEBRUARY,
        "march" to Month.MARCH, "mar" to Month.MARCH,
        "april" to Month.APRIL, "apr" to Month.APRIL,
        "may" to Month.MAY,
        "june" to Month.JUNE, "jun" to Month.JUNE,
        "july" to Month.JULY, "jul" to Month.JULY,
        "august" to Month.AUGUST, "aug" to Month.AUGUST,
        "september" to Month.SEPTEMBER, "sep" to Month.SEPTEMBER, "sept" to Month.SEPTEMBER,
        "october" to Month.OCTOBER, "oct" to Month.OCTOBER,
        "november" to Month.NOVEMBER, "nov" to Month.NOVEMBER,
        "december" to Month.DECEMBER, "dec" to Month.DECEMBER,
    )

    private val WORD_NUM = mapOf(
        "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
        "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "a" to 1,
    )

    private const val WEEKDAYS = "monday|tuesday|wednesday|thursday|friday|saturday|sunday"
    private const val COUNT = "\\d+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|a|a few|a couple(?: of)?"

    private val FUTURE_PHRASE = Regex(
        "\\b(?:(?:on |for |by )?(?:the day after tomorrow|tomorrow|tmrw)(?: morning| afternoon| evening| night)?|" +
            "(?:on |for )?(?:the |this )?(?:next|coming|upcoming|following) (?:$WEEKDAYS|week|weekend|month|year|time)|" +
            "(?:on )?(?:$WEEKDAYS) (?:coming|after next)|" +
            "(?:$COUNT) (?:hours?|days?|weeks?|months?) from (?:now|today|tomorrow|$WEEKDAYS)|" +
            "in (?:$COUNT) (?:minutes?|hours?|days?|weeks?|months?)|" +
            "(?:later|soon)(?: on| today| tonight| this week| this month)?|" +
            "(?:on |for )?this weekend)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val UNCLEAR_PAST = Regex(
        "\\b(?:the other day|a few days ago|couple(?: of)? days ago|earlier this week|sometime last week|last week)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val ISO_DATE = Regex("\\b(?:on |for |from )?(\\d{4}-\\d{2}-\\d{2})\\b", RegexOption.IGNORE_CASE)

    private val MONTH_NAMES = MONTHS.keys.sortedByDescending { it.length }.joinToString("|")
    private val MONTH_DAY = Regex(
        "\\b(?:on |for |from )?($MONTH_NAMES)\\s+(\\d{1,2})(?:st|nd|rd|th)?(?:,?\\s*(\\d{4}))?\\b",
        RegexOption.IGNORE_CASE,
    )
    private val DAY_OF_MONTH = Regex(
        "\\b(?:on |for |from )?(?:the\\s+)?(\\d{1,2})(?:st|nd|rd|th)?\\s+of\\s+($MONTH_NAMES)(?:,?\\s*(\\d{4}))?\\b",
        RegexOption.IGNORE_CASE,
    )

    private val DAY_BEFORE_YESTERDAY = Regex(
        "\\b(?:on |for |from )?(?:the )?day before yesterday\\b",
        RegexOption.IGNORE_CASE,
    )

    private val DAYS_AGO = Regex(
        "\\b(\\d+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|a)\\s+days?\\s+ago\\b",
        RegexOption.IGNORE_CASE,
    )

    private val YESTERDAY = Regex(
        "\\b(?:on |for |from )?yesterday(?: morning| afternoon| evening| night)?\\b",
        RegexOption.IGNORE_CASE,
    )

    private val TODAY = Regex(
        "\\b(?:on |for )?(?:(earlier today|today|this morning)|tonight|this afternoon|this evening)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val WEEKDAY = Regex(
        "\\b(?:on |for |from )?(?:(last|this past|past)\\s+|(this)\\s+)?(monday|tuesday|wednesday|thursday|friday|saturday|sunday)(?: morning| afternoon| evening| night)?\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Extract one date phrase from [text] relative to [today], returning the date and remaining text. */
    fun extract(text: String, today: LocalDate): Result {
        FUTURE_PHRASE.find(text)?.let { m ->
            return Result.Future(m.value.trim(), cut(text, m.range))
        }
        ISO_DATE.find(text)?.let { m ->
            val raw = m.groupValues[1]
            val d = runCatching { LocalDate.parse(raw) }.getOrNull()
                ?: return Result.Unclear(today, cut(text, m.range))
            val rem = cut(text, m.range)
            return if (d.isAfter(today)) Result.Future(raw, rem) else Result.Ok(d, explicit = true, remaining = rem)
        }
        MONTH_DAY.find(text)?.let { m ->
            return resolveMonthDay(
                monthWord = m.groupValues[1],
                dayStr = m.groupValues[2],
                yearStr = m.groupValues[3],
                spoken = m.value.trim(),
                remaining = cut(text, m.range),
                today = today,
            )
        }
        DAY_OF_MONTH.find(text)?.let { m ->
            return resolveMonthDay(
                monthWord = m.groupValues[2],
                dayStr = m.groupValues[1],
                yearStr = m.groupValues[3],
                spoken = m.value.trim(),
                remaining = cut(text, m.range),
                today = today,
            )
        }
        UNCLEAR_PAST.find(text)?.let { m ->
            return Result.Unclear(today, cut(text, m.range))
        }
        DAY_BEFORE_YESTERDAY.find(text)?.let { m ->
            return Result.Ok(today.minusDays(2), explicit = true, remaining = cut(text, m.range))
        }
        DAYS_AGO.find(text)?.let { m ->
            val tok = m.groupValues[1].lowercase()
            val n = tok.toIntOrNull() ?: WORD_NUM[tok]
            if (n != null && n in 1..60) {
                return Result.Ok(today.minusDays(n.toLong()), explicit = true, remaining = cut(text, m.range))
            }
        }
        YESTERDAY.find(text)?.let { m ->
            return Result.Ok(today.minusDays(1), explicit = true, remaining = cut(text, m.range))
        }
        TODAY.find(text)?.let { m ->
            return Result.Ok(today, explicit = m.groupValues[1].isNotEmpty(), remaining = cut(text, m.range))
        }
        WEEKDAY.find(text)?.let { m ->
            val saidLast = m.groupValues[1].isNotEmpty()
            val target = DAYS.getValue(m.groupValues[3].lowercase())
            if (m.groupValues[2].isNotEmpty()) {
                val back = today.dayOfWeek.value - target.value
                val past = today.minusDays(back.toLong())
                return when {
                    back < 0 -> Result.Future(m.value.trim(), cut(text, m.range))
                    back > 3 -> Result.Unclear(past, cut(text, m.range))
                    else -> Result.Ok(past, explicit = true, remaining = cut(text, m.range))
                }
            }
            var d = if (saidLast) today.minusDays(1) else today
            while (d.dayOfWeek != target) d = d.minusDays(1)
            return Result.Ok(d, explicit = true, remaining = cut(text, m.range))
        }
        return Result.None(text.trim())
    }

    /**
     * Resolve a spoken date expression to a past-or-today [LocalDate].
     * Returns [today] when no date was spoken, or null when the date is in the
     * future or unclear.
     */
    fun resolve(text: String, today: LocalDate): LocalDate? = when (val r = extract(text, today)) {
        is Result.Ok -> r.date
        is Result.None -> today
        is Result.Future, is Result.Unclear -> null
    }

    private fun resolveMonthDay(
        monthWord: String,
        dayStr: String,
        yearStr: String,
        spoken: String,
        remaining: String,
        today: LocalDate,
    ): Result {
        val month = MONTHS[monthWord.lowercase()] ?: return Result.Unclear(today, remaining)
        val day = dayStr.toIntOrNull() ?: return Result.Unclear(today, remaining)
        val explicitYear = yearStr.takeIf { it.isNotBlank() }?.toIntOrNull()
        val year = explicitYear ?: today.year
        val candidate = runCatching { LocalDate.of(year, month, day) }.getOrNull()
            ?: return Result.Unclear(today, remaining)
        if (!candidate.isAfter(today)) {
            // "January 5" said in December, with no year: the one long past or the one ahead. He says which.
            if (explicitYear == null && ChronoUnit.DAYS.between(candidate, today) > 60) return Result.Unclear(candidate, remaining)
            return Result.Ok(candidate, explicit = true, remaining = remaining)
        }
        if (explicitYear == null && month.value > today.monthValue) {
            val prevYear = runCatching { candidate.minusYears(1) }.getOrNull()
            if (prevYear != null && ChronoUnit.DAYS.between(prevYear, today) in 1..60) {
                return Result.Ok(prevYear, explicit = true, remaining = remaining)
            }
        }
        return Result.Future(spoken, remaining)
    }

    private fun cut(text: String, range: IntRange): String =
        text.removeRange(range).replace(Regex("\\s+"), " ").trim()
}

/**
 * Deterministic grammar for retroactive whole-session repeat utterances (plan S4, J2).
 *
 * Matches:
 *  - "did session A Friday, same as last time", "did session A Friday"
 *  - "repeat last A", "repeat last session B", "repeat session A yesterday"
 *  - "logged session A same as last time", "session B same as last time"
 *  - "same as last time" (without a letter, when no exercise card is open:
 *    means the session due on that day, with letterSpoken = false so the card
 *    shows which session and waits for his tap before filing).
 *
 * A negated sentence ("did not", "didn't", "never") is never a repeat.
 *
 * Only a [Match.Repeat] that is complete may file by itself. What the model
 * proposes, and what a re-route chip asks for, is read back from his words by
 * [spoken] and waits for his tap; a day or letter he did not say is asked for.
 *
 * Rejects near misses and older phrases:
 *  - "session A was hard" (commentary, not a repeat/log command)
 *  - "2 by 25 pounds dumbbell press, 8 reps, 2 left" (set with measures)
 *  - "same again" (per-set repeat)
 *  - "skip session A", "stretching done", "walked after lunch" (day phrases)
 *  - "task ...", "remind me ...", "note for ...", "dictation for ..."
 */
object SessionRepeatGrammar {

    const val CONFIDENCE = 0.96
    const val ASK_FUTURE_DATE = "Cannot log a future session. Which past day did you do it?"
    const val ASK_WHICH_SESSION = "Which session did you do: Session A or Session B?"
    const val ASK_WHICH_DAY = "Which day did you do it? Say it with the day, or use Log a whole session on the Train tab."
    const val ASK_NOT_DONE = "That sounds like a session you did not do, so nothing is logged. Where does it go?"

    sealed class Match {
        data class Repeat(
            val sessionLetter: String?,
            val localDate: LocalDate,
            val letterSpoken: Boolean,
            val dateClear: Boolean,
        ) : Match() {
            val complete: Boolean get() = sessionLetter != null && letterSpoken && dateClear
        }

        data class Ask(val line: String) : Match()
    }

    /**
     * The letter and day found in his own words, for a repeat the grammar did
     * not match completely. [ask] is the line to ask when one is missing,
     * ahead of him, or the sentence says it was not done.
     */
    data class Spoken(val letter: String?, val date: LocalDate?, val ask: String?)

    private val NEGATED = Regex(
        "\\b(?:not|never|nor|neither|cannot|without|didnt|dont|doesnt|havent|hasnt|hadnt|wasnt|isnt|cant|couldnt|wont|wouldnt|" +
            "(?:did|do|does|have|has|had|was|is|ca|could|wo|would) ?n ?'? ?t|unable|failed to|forgot to)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** He says what he means to do, not what he did. */
    private val PLANNED = Regex(
        "\\b(?:will|i'll|ill|going to|gonna|plan to|planning to|plan on|planning on|want to|need to|have to|should|about to|let's|lets)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Words about time left over once one date was read: more than one day, or one the resolver does not know. */
    private val MORE_TIME = Regex(
        "\\b(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday|today|tonight|yesterday|tomorrow|next|coming|upcoming|" +
            "following|later|soon|ago|from now|days|weeks?|weekend|months?|years?|\\d{1,2}(?:st|nd|rd|th))\\b",
        RegexOption.IGNORE_CASE,
    )

    /** What may follow a spoken letter A, so the article in "workout a few days ago" is never Session A. */
    private const val AFTER_A = "(?=$|\\s+(?:on|for|from|in|at|and|but|again|yesterday|today|tonight|last|this|same|as|like|the|just|" +
        "monday|tuesday|wednesday|thursday|friday|saturday|sunday|\\d))"
    private val SPOKEN_LETTER = Regex(
        "\\b(?:(?:session|workout|routine)\\s+|repeat(?:ed)?\\s+(?:(?:my|the|last|prior|previous)\\s+)*)(?:(b)\\b|(a)\\b$AFTER_A)|" +
            "\\b(?:(?:the|my|last|another)\\s+(a)|(b))\\s+(?:session|workout|routine|day)\\b",
        RegexOption.IGNORE_CASE,
    )

    private fun normalize(s: String): String = s
        .replace("\u2019", "'")
        .replace(Regex("[,.;:!?]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun negated(transcript: String): Boolean = NEGATED.containsMatchIn(normalize(transcript))

    fun spoken(transcript: String, today: LocalDate): Spoken {
        val norm = normalize(transcript)
        if (NEGATED.containsMatchIn(norm)) return Spoken(null, null, ASK_NOT_DONE)
        val letter = SPOKEN_LETTER.findAll(norm)
            .map { m -> m.groupValues.drop(1).first { it.isNotEmpty() }.uppercase() }
            .distinct().toList().singleOrNull()
        val res = PastDate.extract(norm.replace(SAME_AS_LAST, " "), today)
        if (res is PastDate.Result.Future || PLANNED.containsMatchIn(norm)) return Spoken(letter, null, ASK_FUTURE_DATE)
        val date = (res as? PastDate.Result.Ok)?.takeIf { !MORE_TIME.containsMatchIn(it.remaining) }?.date
        return Spoken(letter, date, if (date == null) ASK_WHICH_DAY else if (letter == null) ASK_WHICH_SESSION else null)
    }

    private val EXCLUDED_PREFIX = Regex(
        "^(?:(?:add|create|make|new) (?:a |new )?task|task|to ?do|remind me|" +
            "(?:a |add a |new )?note (?:for|to|on)|" +
            "(?:start (?:a |the )?|begin (?:a )?|new )?(?:dictation|dictate)|" +
            "skip|skipped|skipping|miss|missed|start)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val SET_MEASURES = Regex(
        "\\b(?:\\d+(?:\\.\\d+)?\\s*(?:kg|kgs|kilo|kilos|kilograms?|lb|lbs|pounds?|reps?|repetitions?|m|meters?|metres?|sets?)|" +
            "rir|in reserve|in the tank|\\d+\\s+left|(?:to|too|none|zero)\\s+left|" +
            "set\\s+(?:number\\s+)?\\d+|(?:first|second|third|fourth|fifth|sixth)\\s+set|" +
            "\\d+\\s*(?:x|by|times)\\s*\\d+)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val SAME_AGAIN_ONLY = Regex("^same again\\b", RegexOption.IGNORE_CASE)

    private val REPEAT_VERB_LETTER = Regex(
        "\\brepeat\\s+(?:(?:my|the|last|prior|previous|whole|full|entire)\\s+)*(?:(?:session|workout)\\s+)?([a-z])\\b",
        RegexOption.IGNORE_CASE,
    )

    private val REPEAT_VERB_NO_LETTER = Regex(
        "\\brepeat\\s+(?:(?:my|the|last|prior|previous|today'?s|todays|whole|full|entire)\\s+)*(?:session|workout)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val SAME_AS_LAST = Regex(
        "\\b(?:the\\s+)?(?:exact\\s+)?(?:same\\s+(?:(?:session|workout)\\s+)?as\\s+(?:last(?:\\s+time)?|before)|" +
            "same\\s+as\\s+last(?:\\s+time)?|like\\s+last\\s+time|as\\s+last\\s+time)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val LOG_VERB = Regex(
        "^(?:i\\s+)?(?:just\\s+|already\\s+)?(?:did|logged|log|recorded|record|completed|finished)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val SESSION_WITH_LETTER = Regex(
        "\\b(?:(?:my|the|last|whole|full|entire)\\s+)*(?:session|workout)\\s+([a-z])\\b",
        RegexOption.IGNORE_CASE,
    )

    private val SESSION_WITHOUT_LETTER = Regex(
        "\\b(?:(?:my|the|today'?s|todays|last|whole|full|entire)\\s+)*(?:session|workout)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val ALLOWED_RESIDUAL = setOf(
        "i", "on", "for", "from", "at", "the", "my", "a", "and", "with", "all",
        "whole", "full", "entire", "of", "it", "please", "just",
    )

    fun parse(
        transcript: String,
        today: LocalDate,
        ctx: SetGrammar.Context? = null,
        dueLetter: (LocalDate) -> String? = { null },
    ): Match? {
        val cleaned = transcript.trim()
        if (cleaned.isBlank()) return null
        if (EXCLUDED_PREFIX.containsMatchIn(cleaned)) return null
        if (SAME_AGAIN_ONLY.containsMatchIn(cleaned)) return null

        val norm = normalize(cleaned)
        if (NEGATED.containsMatchIn(norm)) return null
        if (SET_MEASURES.containsMatchIn(norm)) return null
        if (ctx != null && SetGrammar.matchExercise(norm, ctx) != null) return null

        var work = norm
        var letter: String? = null
        var badLetter: String? = null
        var hasRepeat = false
        var hasLogVerb = false
        var hasSessionNoun = false

        REPEAT_VERB_LETTER.find(work)?.let { m ->
            val rawL = m.groupValues[1].uppercase()
            if (rawL == "A" || rawL == "B") letter = rawL else badLetter = rawL
            hasRepeat = true
            hasSessionNoun = true
            work = remove(work, m.range)
        } ?: REPEAT_VERB_NO_LETTER.find(work)?.let { m ->
            hasRepeat = true
            hasSessionNoun = true
            work = remove(work, m.range)
        }

        LOG_VERB.find(work)?.let { m ->
            hasLogVerb = true
            work = remove(work, m.range)
        }

        SAME_AS_LAST.find(work)?.let { m ->
            hasRepeat = true
            work = remove(work, m.range)
        }

        if (letter == null && badLetter == null) {
            SESSION_WITH_LETTER.find(work)?.let { m ->
                val rawL = m.groupValues[1].uppercase()
                if (rawL == "A" || rawL == "B") letter = rawL else badLetter = rawL
                hasSessionNoun = true
                work = remove(work, m.range)
            } ?: SESSION_WITHOUT_LETTER.find(work)?.let { m ->
                hasSessionNoun = true
                work = remove(work, m.range)
            }
        }

        // check again in case log verb or same_as_last stood after session noun ("session A did same as last time")
        if (!hasRepeat) {
            SAME_AS_LAST.find(work)?.let { m ->
                hasRepeat = true
                work = remove(work, m.range)
            }
        }

        // Must have either a repeat marker ("same as last time" / "repeat ...")
        // or an explicit completion verb + session letter ("did session A Friday").
        if (!hasRepeat && !(hasLogVerb && (letter != null || badLetter != null))) return null

        // Bare "same as last time" (no "session"/"workout") while an exercise card is open belongs to SetGrammar.
        if (!hasSessionNoun && ctx?.openExerciseId != null) return null

        val dateRes = PastDate.extract(work, today)
        val afterDate = when (dateRes) {
            is PastDate.Result.None -> dateRes.remaining
            is PastDate.Result.Ok -> dateRes.remaining
            is PastDate.Result.Unclear -> dateRes.remaining
            is PastDate.Result.Future -> dateRes.remaining
        }

        val leftover = afterDate
            .lowercase()
            .replace("'", "")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        if (leftover.any { it !in ALLOWED_RESIDUAL }) return null
        // "did session B and A": two sessions, not one.
        if (letter != null && leftover.zipWithNext().any { it == ("and" to "a") }) return null

        if (dateRes is PastDate.Result.Future) {
            return Match.Ask(ASK_FUTURE_DATE)
        }

        val resolvedDate = when (dateRes) {
            is PastDate.Result.Ok -> dateRes.date
            is PastDate.Result.None -> today
            is PastDate.Result.Unclear -> dateRes.fallbackDate
            is PastDate.Result.Future -> return Match.Ask(ASK_FUTURE_DATE)
        }
        // "repeat session A tonight" may still be ahead of him; "did session A this evening" is not.
        val dateClear = when (dateRes) {
            is PastDate.Result.Ok -> dateRes.explicit || hasLogVerb
            is PastDate.Result.None -> true
            else -> false
        }

        if (badLetter != null) {
            val inferred = dueLetter(resolvedDate)
            return if (inferred != null) {
                Match.Repeat(sessionLetter = inferred, localDate = resolvedDate, letterSpoken = false, dateClear = dateClear)
            } else {
                Match.Ask(ASK_WHICH_SESSION)
            }
        }

        if (letter != null) {
            return Match.Repeat(
                sessionLetter = letter!!,
                localDate = resolvedDate,
                letterSpoken = true,
                dateClear = dateClear,
            )
        }

        // "same as last time" without a letter: means the session due on that day; show which one before filing.
        val due = dueLetter(resolvedDate)
        return Match.Repeat(
            sessionLetter = due,
            localDate = resolvedDate,
            letterSpoken = false,
            dateClear = dateClear,
        )
    }

    private fun remove(s: String, range: IntRange): String =
        s.removeRange(range).replace(Regex("\\s+"), " ").trim()
}
