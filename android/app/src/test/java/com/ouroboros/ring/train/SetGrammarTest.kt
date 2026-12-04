package com.ouroboros.ring.train

import com.ouroboros.ring.train.SetGrammar.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetGrammarTest {

    // Minimal fixtures: names and aliases only, as today's plan carries them.
    private val sessionA = listOf(
        SetGrammar.Exercise("trap_bar_deadlift", "Trap-bar deadlift", listOf("trap bar", "trap bar deadlift", "hex bar", "deadlift")),
        SetGrammar.Exercise("rfe_split_squat", "RFE split squat", listOf("split squat", "Bulgarian split squat", "Bulgarian"), perSide = true),
        SetGrammar.Exercise("db_bench_press", "DB bench press", listOf("DB bench", "dumbbell bench", "bench press", "bench")),
        SetGrammar.Exercise("farmer_carry", "Farmer carry", listOf("farmer carry", "farmers carry", "farmer's carry", "farmer walk"), isDistance = true),
        SetGrammar.Exercise("pallof_press", "Pallof press", listOf("pallof", "pallof press"), perSide = true),
    )
    private val sessionB = listOf(
        SetGrammar.Exercise("romanian_deadlift", "Romanian deadlift", listOf("RDL", "Romanian", "Romanian deadlift", "deadlift")),
        SetGrammar.Exercise("leg_press", "Leg press", listOf("leg press")),
        SetGrammar.Exercise("seated_db_overhead_press", "Seated dumbbell overhead press", listOf("overhead press", "shoulder press", "OHP", "press")),
        SetGrammar.Exercise("suitcase_carry", "Suitcase carry", listOf("suitcase carry", "suitcase"), isDistance = true, perSide = true),
        SetGrammar.Exercise("dead_bug", "Dead bug", listOf("dead bug", "dead bugs", "deadbug"), bodyweight = true),
    )

    private fun ctx(
        exercises: List<SetGrammar.Exercise> = sessionA,
        open: String? = null,
        last: Map<String, SetValues> = emptyMap(),
        next: Map<String, Int> = emptyMap(),
    ) = SetGrammar.Context(exercises, open, { last[it] }, { next[it] ?: 1 })

    private fun set(text: String, c: SetGrammar.Context = ctx()): SetValues {
        val r = SetGrammar.parse(text, c)
        assertTrue("expected a set for '$text', got $r", r is Result.SetEntry)
        return (r as Result.SetEntry).values
    }

    @Test fun deadlift_100_kilos_8_reps_two_left() {
        val v = set("Deadlift, 100 kilos, 8 reps, two left")
        assertEquals(SetValues("trap_bar_deadlift", 1, 100.0, "kg", 8, null, 2), v)
        // Spoken as words too.
        assertEquals(v, set("deadlift one hundred kilos eight reps two left"))
    }

    @Test fun eighty_kilos_for_eight() {
        val v = set("eighty kilos for eight", ctx(open = "trap_bar_deadlift"))
        assertEquals(80.0, v.loadValue!!, 0.0)
        assertEquals("kg", v.unit)
        assertEquals(8, v.reps)
        assertNull(v.rir)
        assertEquals(set("80 kg x 8", ctx(open = "trap_bar_deadlift")), v)
        assertEquals(set("eighty kilos times eight", ctx(open = "trap_bar_deadlift")), v)
    }

    @Test fun eight_reps_at_eighty() {
        val v = set("eight reps at eighty", ctx(open = "db_bench_press"))
        assertEquals(SetValues("db_bench_press", 1, 80.0, "kg", 8, null, null), v)
        val w = set("ten reps at twenty two point five kilos, one in reserve", ctx(open = "db_bench_press"))
        assertEquals(22.5, w.loadValue!!, 0.0)
        assertEquals(10, w.reps)
        assertEquals(1, w.rir)
    }

    @Test fun pounds_keeps_unit_lb() {
        val v = set("trap bar 225 pounds for 5, 3 left")
        assertEquals("lb", v.unit)
        assertEquals(225.0, v.loadValue!!, 0.0)
        // No unit spoken: the last set's unit for that exercise, not kg.
        val c = ctx(open = "trap_bar_deadlift", last = mapOf("trap_bar_deadlift" to v), next = mapOf("trap_bar_deadlift" to 2))
        val next = set("two hundred thirty five for five, two left", c)
        assertEquals("lb", next.unit)
        assertEquals(235.0, next.loadValue!!, 0.0)
        assertEquals(2, next.setIndex)
        // No unit and no last set: kg.
        assertEquals("kg", set("100 for 5", ctx(open = "trap_bar_deadlift")).unit)
    }

    @Test fun same_again_copies_last_set() {
        val last = SetValues("db_bench_press", 1, 22.5, "kg", 10, null, 2)
        val c = ctx(open = "db_bench_press", last = mapOf("db_bench_press" to last), next = mapOf("db_bench_press" to 2))
        val r = SetGrammar.parse("same again", c) as Result.SetEntry
        assertTrue(r.sameAgain)
        assertEquals(SetValues("db_bench_press", 2, 22.5, "kg", 10, null, 2), r.values)
        // A spoken field wins over the copy.
        assertEquals(1, set("same again, one left", c).rir)
    }

    @Test fun to_left_reads_as_two() {
        assertEquals(2, set("100 kilos 8 reps to left", ctx(open = "trap_bar_deadlift")).rir)
        assertEquals(2, set("100 kilos 8 reps too left", ctx(open = "trap_bar_deadlift")).rir)
        assertEquals(0, set("100 kilos 8 reps none left", ctx(open = "trap_bar_deadlift")).rir)
        assertEquals(3, set("100 kilos 8 reps 3 in reserve", ctx(open = "trap_bar_deadlift")).rir)
    }

    @Test fun no_exercise_uses_open_card() {
        val v = set("20 kilos 10 reps 2 left", ctx(open = "db_bench_press", next = mapOf("db_bench_press" to 3)))
        assertEquals("db_bench_press", v.exerciseId)
        assertEquals(3, v.setIndex)
        // Nothing open and nothing spoken: the card asks.
        assertNull(set("20 kilos 10 reps 2 left").exerciseId)
        // A spoken set number wins over the next unlogged one.
        assertEquals(2, set("set 2, 20 kilos 10 reps", ctx(open = "db_bench_press", next = mapOf("db_bench_press" to 3))).setIndex)
    }

    @Test fun alias_resolves_within_todays_session() {
        assertEquals("trap_bar_deadlift", set("deadlift 100 kg 8 reps 2 left", ctx(sessionA)).exerciseId)
        assertEquals("romanian_deadlift", set("deadlift 80 kg 10 reps 2 left", ctx(sessionB)).exerciseId)
        // The longest alias wins: "leg press" is not "press".
        assertEquals("leg_press", set("leg press 120 kilos for 12", ctx(sessionB)).exerciseId)
        assertEquals("seated_db_overhead_press", set("overhead press 20 kilos for 10 one left", ctx(sessionB)).exerciseId)
        assertEquals("rfe_split_squat", set("Bulgarian 16 kilos 10 reps 2 left", ctx(sessionA)).exerciseId)
        assertEquals("farmer_carry", set("farmer's carry 30 kilos 40 meters", ctx(sessionA)).exerciseId)
    }

    @Test fun meters_for_carry_fill_distance_not_reps() {
        val v = set("farmer carry 30 kilos 40 meters 2 left")
        assertEquals(40.0, v.distanceM!!, 0.0)
        assertNull(v.reps)
        assertEquals(30.0, v.loadValue!!, 0.0)
        val m = set("suitcase 20 kg 30 m each side", ctx(sessionB))
        assertEquals("suitcase_carry", m.exerciseId)
        assertEquals(30.0, m.distanceM!!, 0.0)
        assertNull(m.reps)
        // "for 40" on a carry is the distance.
        val f = set("twenty kilos for forty", ctx(open = "farmer_carry"))
        assertEquals(40.0, f.distanceM!!, 0.0)
        assertNull(f.reps)
    }

    @Test fun per_side_reps() {
        val v = set("pallof 10 kilos 10 each side 2 left")
        assertEquals("pallof_press", v.exerciseId)
        assertEquals(10, v.reps)
        assertEquals(10.0, v.loadValue!!, 0.0)
        assertEquals(8, set("split squat 16 kilos 8 reps per leg 1 left").reps)
    }

    @Test fun bodyweight_move_loads_zero() {
        val v = set("dead bug 8 reps 3 left", ctx(sessionB))
        assertEquals(0.0, v.loadValue!!, 0.0)
        assertEquals(8, v.reps)
    }

    @Test fun number_words_to_two_hundred() {
        assertEquals("200", SetGrammar.numberize("two hundred"))
        assertEquals("122.5", SetGrammar.numberize("one hundred and twenty two point five"))
        assertEquals("100", SetGrammar.numberize("a hundred"))
        assertEquals("17.5", SetGrammar.numberize("seventeen and a half"))
        assertEquals("8 reps 2 left", SetGrammar.numberize("eight reps two left"))
        assertEquals("ninety", SetGrammar.spokenNumber(90))
        assertEquals("one hundred fifty", SetGrammar.spokenNumber(150))
    }

    @Test fun stretching_done_is_compliance() {
        assertEquals(Result.DayItem("done", "stretch"), SetGrammar.parse("stretching done", ctx()))
        assertEquals(Result.DayItem("done", "warmup"), SetGrammar.parse("warm-up done", ctx()))
        assertEquals(Result.DayItem("done", "walk", "lunch"), SetGrammar.parse("walked after lunch", ctx()))
    }

    @Test fun skipped_with_reason_is_missed() {
        assertEquals(
            Result.DayItem("missed", "stretch", "my back was tight"),
            SetGrammar.parse("skipped stretching because my back was tight", ctx()),
        )
        assertEquals(Result.DayItem("missed", "walk", null), SetGrammar.parse("skip the walk", ctx()))
        assertEquals(
            Result.DayItem("missed", "strength", "knee", "pallof_press"),
            SetGrammar.parse("skipped pallof because knee", ctx()),
        )
    }

    @Test fun free_sentence_is_no_match() {
        assertEquals(Result.NoMatch, SetGrammar.parse("left knee a bit sore", ctx(open = "trap_bar_deadlift")))
        assertEquals(Result.NoMatch, SetGrammar.parse("the deadlift felt heavy today", ctx()))
        assertEquals(Result.NoMatch, SetGrammar.parse("", ctx()))
    }

    @Test fun set_zero_is_no_index_so_the_next_unlogged_set() {
        // Round 2 finding 6: "set zero" never produces index 0.
        val v = set("deadlift, set zero, 100 kilos, 8 reps, two left", ctx(next = mapOf("trap_bar_deadlift" to 3)))
        assertEquals(3, v.setIndex)
        assertEquals(100.0, v.loadValue!!, 0.0)
        assertEquals(8, v.reps)
        assertEquals(2, v.rir)
        assertEquals(1, set("deadlift set 0 100 kilos 8 reps two left").setIndex)
        assertEquals(2, set("deadlift set 2 100 kilos 8 reps two left").setIndex)
    }

    @Test fun accept_needs_what_the_server_needs() {
        // Round 2 finding 6: the card validates with records.validate_set's rules before Accept.
        val ok = SetValues("trap_bar_deadlift", 1, 100.0, "kg", 8, null, 2)
        assertEquals(emptyList<String>(), SetRules.problems(ok, isDistance = false))
        assertTrue(SetRules.problems(ok.copy(setIndex = 0), false).any { it.contains("set_index") })
        assertTrue(SetRules.problems(ok.copy(setIndex = null), false).any { it.contains("set_index") })
        assertTrue(SetRules.problems(ok.copy(unit = null), false).any { it.contains("unit") })
        assertTrue(SetRules.problems(ok.copy(unit = "stone"), false).any { it.contains("unit") })
        assertTrue(SetRules.problems(ok.copy(rir = null), false).any { it.contains("rir") })
        assertTrue(SetRules.problems(ok.copy(reps = null), false).any { it.contains("reps") })
        assertTrue(SetRules.problems(ok.copy(exerciseId = null), false).any { it.contains("exercise") })
        assertTrue(SetRules.problems(ok.copy(loadValue = -1.0), false).any { it.contains("load") })
        val carry = SetValues("farmer_carry", 1, 24.0, "kg", null, 40.0, 2)
        assertEquals(emptyList<String>(), SetRules.problems(carry, isDistance = true))
        assertTrue(SetRules.problems(carry.copy(distanceM = null), true).any { it.contains("distance_m") })
        // The spoken set-zero utterance resolves to a set the server takes.
        val spoken = set("deadlift, set zero, 100 kilos, 8 reps, two left")
        assertEquals(emptyList<String>(), SetRules.problems(spoken, isDistance = false))
    }
}
