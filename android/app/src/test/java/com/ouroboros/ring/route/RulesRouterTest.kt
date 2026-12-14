package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.RouterName
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class RulesRouterTest {

    private val rules = RulesRouter()

    private fun str(d: RouteDecision, k: String) = (d.output.payload[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    @Test fun dictation_for_big_brain_is_a_dictation_for_bigbrain() {
        for (said in listOf("dictation for big brain", "Dictation for BIG BRAIN.", "start a dictation for the brain", "dictate for bigbrain")) {
            val d = rules.route(RouteKit.input(said))!!
            assertEquals(said, Destination.PROJECT_DICTATION, d.destination)
            assertEquals("bigbrain", d.output.projectId)
            assertEquals(RouterName.RULES, d.router)
            assertEquals(0.99, d.output.confidence, 1e-9)
            assertTrue(d.complete)
            assertEquals(JsonNull, d.output.payload["wants_requests"])
        }
        assertTrue(RulesRouter.isDictationOpening("dictation for"))
        assertTrue(RulesRouter.isDictationOpening("Dictation for big brain"))
        assertFalse(RulesRouter.isDictationOpening("my dictation for later"))
    }

    @Test fun a_feature_request_said_in_the_opening_sets_wants_requests() {
        val yes = rules.route(RouteKit.input("dictation for pusula, this is a feature request"))!!
        assertEquals("pusula", yes.output.projectId)
        assertEquals(JsonPrimitive(true), yes.output.payload["wants_requests"])
        val no = rules.route(RouteKit.input("dictation for pusula, not a feature request"))!!
        assertEquals(JsonPrimitive(false), no.output.payload["wants_requests"])
    }

    @Test fun a_dictation_for_an_unknown_project_asks_which() {
        val d = rules.route(RouteKit.input("dictation for the garden shed"))!!
        assertEquals(Destination.UNCLEAR, d.destination)
        assertEquals(RulesRouter.ASK_WHICH_DICTATION, d.output.ask)
    }

    @Test fun remind_me_to_becomes_a_task_with_a_due_date() {
        val d = rules.route(RouteKit.input("remind me to call the accountant tomorrow"))!!
        assertEquals(Destination.TASK, d.destination)
        assertEquals("Call the accountant", str(d, "title"))
        assertEquals("2026-12-15", str(d, "due"))
        assertNull(str(d, "notes"))
        assertTrue(d.complete)

        val f = rules.route(RouteKit.input("task: send the invoice to Ali on Friday"))!!
        assertEquals("Send the invoice to Ali", str(f, "title"))
        assertEquals("2026-12-18", str(f, "due"))

        val n = rules.route(RouteKit.input("add a task renew the passport"))!!
        assertEquals("Renew the passport", str(n, "title"))
        assertNull(str(n, "due"))
    }

    @Test fun due_dates() {
        val mon = LocalDate.parse("2026-12-14")
        assertEquals("call mom" to mon, Due.read("call mom today", mon))
        assertEquals(mon.plusDays(2), Due.read("pay rent the day after tomorrow", mon).second)
        assertEquals(mon.plusDays(3), Due.read("ship it in three days", mon).second)
        assertEquals(mon.plusWeeks(1), Due.read("review the plan next week", mon).second)
        // A weekday is the next one after today, never today.
        assertEquals(LocalDate.parse("2026-12-21"), Due.read("gym on monday", mon).second)
        assertEquals("water the plants" to null, Due.read("water the plants", mon))
    }

    @Test fun note_for_a_project_is_a_project_note() {
        val d = rules.route(RouteKit.input("note for pusula ask the pilot school for the October numbers"))!!
        assertEquals(Destination.PROJECT_NOTE, d.destination)
        assertEquals("pusula", d.output.projectId)
        assertEquals("Ask the pilot school for the October numbers", str(d, "text"))
        val unknown = rules.route(RouteKit.input("note for the garden: buy seeds"))!!
        assertEquals(Destination.UNCLEAR, unknown.destination)
        assertEquals(RulesRouter.ASK_WHICH_NOTE, unknown.output.ask)
    }

    @Test fun floor_verbs_need_a_selected_card() {
        assertNull(rules.route(RouteKit.input("hold, waiting on the lawyer")))
        val d = rules.route(RouteKit.input("hold, waiting on the lawyer").copy(selectedFloorItem = "physics verifier"))!!
        assertEquals(Destination.FLOOR_ACTION, d.destination)
        assertEquals("hold", str(d, "action"))
        assertEquals("physics verifier", str(d, "item_words"))
        assertEquals("waiting on the lawyer", str(d, "note"))
    }

    @Test fun anything_else_is_not_a_rule() {
        assertNull(rules.route(RouteKit.input("left knee a bit sore")))
        assertNull(rules.route(RouteKit.input("tasks are piling up")))
    }

    @Test fun the_grammar_on_any_screen_wants_two_measures() {
        val ctx = RouteKit.ctx()
        assertNull(rules.grammar(RouteKit.input("call the accountant at 5"), ctx))
        assertNull(rules.grammar(RouteKit.input("same again"), ctx))
        val set = rules.grammar(RouteKit.input("dumbbell press 25 pounds 8 reps 2 left"), ctx)!!
        assertEquals(Destination.HEALTH_SET, set.destination)
        assertEquals(RouterName.GRAMMAR, set.router)
        assertTrue(set.complete)
        val noRir = rules.grammar(RouteKit.input("dumbbell press 25 pounds 8 reps"), ctx)!!
        assertEquals(Destination.HEALTH_SET, noRir.destination)
        assertFalse(noRir.complete)
        val day = rules.grammar(RouteKit.input("stretching done"), ctx)!!
        assertEquals(Destination.HEALTH_DAY, day.destination)
        assertEquals("stretch", str(day, "item"))
        // An exercise not in today's plan routes as a set and is incomplete (it opens the confirm card).
        val other = rules.grammar(RouteKit.input("2x 25 lbs incline curl, 10 reps, 1 left"), ctx)!!
        assertEquals("incline curl", str(other, "exercise"))
        assertEquals("2", str(other, "sets"))
        assertFalse(other.complete)
    }

    @Test fun payloads_for_a_tapped_destination() {
        val ctx = RouteKit.ctx()
        val input = RouteKit.input("call the accountant tomorrow about the Texas filing")
        val (task, ok) = rules.payloadFor(Destination.TASK, input.transcript, null, input, ctx, hasAudio = false)
        assertTrue(ok)
        assertEquals("Call the accountant about the Texas filing", (task["title"] as JsonPrimitive).content)
        assertEquals("2026-12-15", (task["due"] as JsonPrimitive).content)
        val (note, noteOk) = rules.payloadFor(Destination.PROJECT_NOTE, input.transcript, "bigbrain", input, ctx, false)
        assertTrue(noteOk)
        assertNotNull(note["text"])
        assertFalse(rules.payloadFor(Destination.PROJECT_NOTE, input.transcript, "nosuch", input, ctx, false).second)
        assertFalse(rules.payloadFor(Destination.PROJECT_DICTATION, input.transcript, "bigbrain", input, ctx, hasAudio = false).second)
        assertTrue(rules.payloadFor(Destination.PROJECT_DICTATION, input.transcript, "bigbrain", input, ctx, hasAudio = true).second)
        assertFalse(rules.payloadFor(Destination.HEALTH_SET, input.transcript, null, input, ctx, false).second)
    }
}
