package com.ouroboros.ring.train

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetParserTest {

    private val exercises = listOf(
        SetGrammar.Exercise("trap_bar_deadlift", "Trap-bar deadlift", listOf("trap bar", "deadlift")),
        SetGrammar.Exercise("farmer_carry", "Farmer carry", listOf("farmer carry"), isDistance = true),
    )
    private val ctx = SetGrammar.Context(exercises, "trap_bar_deadlift")

    class FakeLlm(val reply: String) : SetLlm {
        var calls = 0
        override val model = "fake-model"
        override suspend fun generate(prompt: String): String { calls++; return reply }
    }

    @Test fun grammar_match_never_calls_the_model() = runTest {
        val llm = FakeLlm("{}")
        val a = SetParser(llm).parse("deadlift 100 kilos 8 reps two left", ctx)
        assertEquals(0, llm.calls)
        assertEquals("regex", a.parser)
        assertNull(a.promptSha)
        assertEquals("set", a.output!!["kind"]!!.jsonPrimitive.content)
        val row = a.row("accepted", "s1")
        assertEquals("s1", row.setId)
        assertEquals("deadlift 100 kilos 8 reps two left", row.transcript)
    }

    @Test fun model_reads_what_the_grammar_cannot() = runTest {
        val llm = FakeLlm("""Sure: {"kind":"set","exercise":"farmer carry","load":20,"unit":"kilos","reps":null,"distance_m":40,"rir":1}""")
        val a = SetParser(llm).parse("did the farmer thing with twenties, the whole way, one more in me", ctx)
        assertEquals(1, llm.calls)
        assertEquals("gemma", a.parser)
        assertEquals("fake-model", a.model)
        assertEquals(64, a.promptSha!!.length)
        val v = (a.result as SetGrammar.Result.SetEntry).values
        assertEquals("farmer_carry", v.exerciseId)
        assertEquals(40.0, v.distanceM!!, 0.0)
        assertNull(v.reps)
        assertEquals("kg", v.unit)
    }

    @Test fun invalid_json_is_a_note_not_discarded() = runTest {
        val a = SetParser(FakeLlm("I am not sure what you mean")).parse("knee a bit sore", ctx)
        assertTrue(a.isNote)
        assertEquals("gemma", a.parser)
        val row = a.row("note")
        assertEquals("knee a bit sore", row.transcript)
        assertEquals("note", row.outcome)
    }

    @Test fun no_model_is_a_regex_note() = runTest {
        val a = SetParser(null).parse("knee a bit sore", ctx)
        assertTrue(a.isNote)
        assertEquals("regex", a.parser)
        assertEquals("knee a bit sore", a.output!!["text"]!!.jsonPrimitive.content)
    }

    @Test fun confirm_outcome_matches_decision_6() {
        val orig = SetValues("trap_bar_deadlift", 1, 100.0, "kg", 8, null, null)
        assertEquals("accepted", confirmOutcome(orig, orig.copy(rir = 2)))
        assertEquals("corrected", confirmOutcome(orig, orig.copy(reps = 7, rir = 2)))
        assertNull(confirmOutcome(null, orig))
    }
}
