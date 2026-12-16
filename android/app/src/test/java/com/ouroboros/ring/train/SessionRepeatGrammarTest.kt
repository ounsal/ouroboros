package com.ouroboros.ring.train

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SessionRepeatGrammarTest {

    private val wednesday = LocalDate.parse("2026-12-16")
    private val monday = LocalDate.parse("2026-12-14")
    private val friday = LocalDate.parse("2026-12-18")

    private val exercises = listOf(
        SetGrammar.Exercise("db_press", "Dumbbell press", listOf("dumbbell press", "db press")),
        SetGrammar.Exercise("trap_bar_deadlift", "Trap-bar deadlift", listOf("trap bar", "deadlift")),
    )

    private fun ctx(open: String? = null) = SetGrammar.Context(exercises, open)

    @Test
    fun spokenRepeatPhrasesResolvePastDatesAndSessionLetter() {
        val m1 = SessionRepeatGrammar.parse("did session A Friday, same as last time", monday, ctx())
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("A", m1.sessionLetter)
        assertEquals(LocalDate.parse("2026-12-11"), m1.localDate)
        assertTrue(m1.letterSpoken)
        assertTrue(m1.dateClear)
        assertTrue(m1.complete)

        val m2 = SessionRepeatGrammar.parse("repeat last A", wednesday, ctx())
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("A", m2.sessionLetter)
        assertEquals(wednesday, m2.localDate)
        assertTrue(m2.complete)

        val m3 = SessionRepeatGrammar.parse("logged session A same as last time", wednesday, ctx())
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("A", m3.sessionLetter)
        assertEquals(wednesday, m3.localDate)
        assertTrue(m3.complete)

        val m4 = SessionRepeatGrammar.parse("repeat last session B yesterday", wednesday, ctx())
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("B", m4.sessionLetter)
        assertEquals(LocalDate.parse("2026-12-15"), m4.localDate)
        assertTrue(m4.complete)

        val m5 = SessionRepeatGrammar.parse("did session B on December 14, same as last time", wednesday, ctx())
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("B", m5.sessionLetter)
        assertEquals(LocalDate.parse("2026-12-14"), m5.localDate)
        assertTrue(m5.complete)
    }

    @Test
    fun bareWeekdayCountsTodayWhenTodayIsThatWeekdayUnlessHeSaidLast() {
        // Today is Friday 2026-12-18: "did session A Friday" -> today (2026-12-18).
        val sameDay = SessionRepeatGrammar.parse("did session A Friday", friday, ctx())
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("A", sameDay.sessionLetter)
        assertEquals(friday, sameDay.localDate)
        assertTrue(sameDay.complete)

        // Today is Friday 2026-12-18: "did session A last Friday" -> 7 days earlier (2026-12-11).
        val prevWeek = SessionRepeatGrammar.parse("did session A last Friday", friday, ctx())
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("A", prevWeek.sessionLetter)
        assertEquals(LocalDate.parse("2026-12-11"), prevWeek.localDate)
        assertTrue(prevWeek.complete)

        // Today is Wednesday 2026-12-16: both "Friday" and "last Friday" -> 2026-12-11.
        assertEquals(LocalDate.parse("2026-12-11"), PastDate.resolve("Friday", wednesday))
        assertEquals(LocalDate.parse("2026-12-11"), PastDate.resolve("last Friday", wednesday))
    }

    @Test
    fun sameAsLastTimeWithoutLetterUsesDueSessionAndWaitsForTap() {
        val m = SessionRepeatGrammar.parse(
            transcript = "same as last time",
            today = wednesday,
            ctx = ctx(open = null),
            dueLetter = { d -> if (d == wednesday) "A" else "B" },
        ) as SessionRepeatGrammar.Match.Repeat
        assertEquals("A", m.sessionLetter)
        assertEquals(wednesday, m.localDate)
        assertFalse(m.letterSpoken)
        assertFalse("letter was not spoken, so it must wait for his tap", m.complete)

        val fri = SessionRepeatGrammar.parse(
            transcript = "same as last time on Friday",
            today = wednesday,
            ctx = ctx(open = null),
            dueLetter = { d -> if (d == LocalDate.parse("2026-12-11")) "B" else "A" },
        ) as SessionRepeatGrammar.Match.Repeat
        assertEquals("B", fri.sessionLetter)
        assertEquals(LocalDate.parse("2026-12-11"), fri.localDate)
        assertFalse(fri.complete)

        // With an exercise card open on TrainTab, bare "same as last time" leaves the utterance for SetGrammar.
        assertNull(SessionRepeatGrammar.parse("same as last time", wednesday, ctx(open = "db_press")) { "A" })
        // Explicit "session" still matches whole-session repeat even if an exercise card is open.
        val explicit = SessionRepeatGrammar.parse("repeat last session", wednesday, ctx(open = "db_press")) { "B" }
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("B", explicit.sessionLetter)
        assertFalse(explicit.complete)
    }

    @Test
    fun futureDatesAreRefusedAndUnclearDatesOrLettersWaitForTap() {
        val futures = listOf(
            "did session A tomorrow, same as last time",
            "repeat last A next Friday",
            "did session B in 2 days, same as last time",
            "did session A on 2026-12-25",
            "did session A December 20, same as last time",
        )
        for (said in futures) {
            val res = SessionRepeatGrammar.parse(said, wednesday, ctx())
            assertTrue("expected future date refusal for '$said', got $res", res is SessionRepeatGrammar.Match.Ask)
            assertEquals(SessionRepeatGrammar.ASK_FUTURE_DATE, (res as SessionRepeatGrammar.Match.Ask).line)
        }
        assertNull(PastDate.resolve("tomorrow", wednesday))
        assertNull(PastDate.resolve("next Monday", wednesday))
        assertNull(PastDate.resolve("2026-12-25", wednesday))

        // Vague past day -> incomplete (waits for tap).
        val vagueDay = SessionRepeatGrammar.parse("did session A the other day, same as last time", wednesday, ctx())
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("A", vagueDay.sessionLetter)
        assertFalse(vagueDay.dateClear)
        assertFalse(vagueDay.complete)

        // Unknown letter C -> incomplete if due letter exists, else Ask.
        val badWithDue = SessionRepeatGrammar.parse("did session C Friday, same as last time", wednesday, ctx()) { "A" }
            as SessionRepeatGrammar.Match.Repeat
        assertEquals("A", badWithDue.sessionLetter)
        assertFalse(badWithDue.letterSpoken)
        assertFalse(badWithDue.complete)
    }

    @Test
    fun nearMissesAndOlderSetOrDayPhrasesNeverMatchRepeatGrammar() {
        val nearMisses = listOf(
            "session A was hard",
            "session B felt heavy on Friday",
            "how was session A",
            "what is in session B",
            "start session A",
            "skip session A",
            "skipped session A because the gym was closed",
            "missed session B",
            "2 by 25 pounds dumbbell press, 8 reps, 2 left",
            "deadlift 100 kilos 8 reps two left",
            "dumbbell press same as last time",
            "set 2 same as last time",
            "same again",
            "same again, one left",
            "stretching done",
            "warm-up done",
            "walked after lunch",
            "the gym was loud",
            "task: review session A on Friday",
            "remind me to log session A tomorrow",
            "note for big brain session A was hard",
            "dictation for big brain",
        )
        for (said in nearMisses) {
            assertNull("'$said' must not match SessionRepeatGrammar", SessionRepeatGrammar.parse(said, wednesday, ctx()) { "A" })
        }
    }

    @Test
    fun thisWeekdayLaterInTheWeekAndOtherFutureWordsAreRefused() {
        val ahead = listOf(
            "did session A this Friday, same as last time",
            "did session A this Thursday",
            "did session A coming Friday, same as last time",
            "did session A a week from now, same as last time",
            "did session A later today, same as last time",
        )
        for (said in ahead) {
            val res = SessionRepeatGrammar.parse(said, wednesday, ctx()) { "A" }
            assertFalse("'$said' must not log a day: $res", res is SessionRepeatGrammar.Match.Repeat)
        }
        // On the day itself, and earlier this week, "this <weekday>" is the day he means.
        val onIt = SessionRepeatGrammar.parse("did session A this Friday", friday, ctx()) as SessionRepeatGrammar.Match.Repeat
        assertEquals(friday, onIt.localDate)
        val before = SessionRepeatGrammar.parse("did session A this Monday", wednesday, ctx()) as SessionRepeatGrammar.Match.Repeat
        assertEquals(monday, before.localDate)
    }

    @Test
    fun aNegatedSentenceIsNeverARepeat() {
        val said = listOf(
            "I did not do session A, same as last time",
            "didn't do session A yesterday",
            "didn\u2019t do session A yesterday",
            "I never did session B on Friday",
            "did session A Friday, not same as last time",
        )
        for (s in said) {
            assertNull("'$s'", SessionRepeatGrammar.parse(s, wednesday, ctx()) { "A" })
            assertEquals(s, SessionRepeatGrammar.Spoken(null, null, SessionRepeatGrammar.ASK_NOT_DONE), SessionRepeatGrammar.spoken(s, wednesday))
        }
    }
}
