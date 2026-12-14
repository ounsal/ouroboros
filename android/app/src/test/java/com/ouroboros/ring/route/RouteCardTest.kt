package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.CorrectionKind
import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.Filed
import com.ouroboros.ring.bigbrain.FiledState
import com.ouroboros.ring.bigbrain.FiledVia
import com.ouroboros.ring.bigbrain.Fixtures
import com.ouroboros.ring.bigbrain.RouteMode
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.bigbrain.Utterance
import com.ouroboros.ring.bigbrain.decodeContract
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class RouteCardTest {

    private val now = Instant.parse("2026-12-14T12:00:00Z")

    /** rev 1 of the contract's smoke record: transcript stored, not routed. */
    private val heard: Utterance = run {
        val text = Fixtures.text("utterances_post_request.json")
        val rec = kotlinx.serialization.json.Json.parseToJsonElement(text)
            .let { (it as JsonObject)["records"] as kotlinx.serialization.json.JsonArray }[0].toString()
        Utterance.serializer().decodeContract(rec)!!
    }

    private fun routed(dest: String, conf: Double, complete: Boolean, mode: String? = null): Utterance {
        val d = RouteDecision(RouterName.RULES, Router.output(dest, null, JsonObject(mapOf("title" to JsonPrimitive("x"))), conf, null), complete)
        val m = mode ?: Router.modeOf(d.output, complete, RouteKit.config)
        return RouteCard.routed(heard, Routed(d, m, 3))
    }

    @Test fun states_follow_the_record() {
        assertEquals(CardState.Heard, RouteCard.state(heard, now, null))
        val ask = routed(Destination.UNCLEAR, 0.2, false)
        assertEquals(CardState.Ask, RouteCard.state(ask, now, null))
        assertNull(ask.final)
        val tap = routed(Destination.TASK, 0.6, true)
        assertEquals(RouteMode.TAP, tap.route.mode)
        assertEquals(CardState.NeedsTap, RouteCard.state(tap, now, null))
        assertEquals(Destination.TASK, tap.final!!.destination)
        val auto = routed(Destination.TASK, 0.9, true)
        assertEquals(CardState.Auto, RouteCard.state(auto, now, null))
        val deadline = now.plusSeconds(10)
        assertEquals(CardState.Auto, RouteCard.state(auto, now.plusMillis(9_999), deadline))
        assertEquals(CardState.Filing, RouteCard.state(auto, deadline, deadline))
        fun f(state: String, via: String = FiledVia.DOOR) = auto.copy(filed = Filed(state, via, null, null, null, null))
        assertEquals(CardState.Auto, RouteCard.state(f(FiledState.PENDING), now, deadline))
        assertEquals(CardState.Filing, RouteCard.state(f(FiledState.PENDING), deadline.plusSeconds(1), deadline))
        assertEquals(CardState.Landed, RouteCard.state(f(FiledState.LANDED), now, deadline))
        assertEquals(CardState.Landed, RouteCard.state(f(FiledState.SENT), now, null))
        assertEquals(CardState.Landed, RouteCard.state(f(FiledState.WAITING), now, null))
        assertEquals(CardState.Unconfirmed, RouteCard.state(f(FiledState.UNCONFIRMED), now, null))
        assertEquals(CardState.Failed, RouteCard.state(f(FiledState.FAILED), now, null))
        assertEquals(CardState.Undone, RouteCard.state(f(FiledState.UNDONE, FiledVia.NONE), now, null))
        // A tapped card being filed.
        assertEquals(CardState.Filing, RouteCard.state(tap.copy(filed = Filed(FiledState.PENDING, FiledVia.TRAINING, "s1", null, null, null)), now, null))
    }

    @Test fun undo_records_the_correction_and_nothing_filed() {
        val auto = routed(Destination.TASK, 0.9, true)
        val u = RouteCard.undo(auto, "2026-12-14T12:00:05Z")
        assertEquals(CorrectionKind.UNDO, u.correction.kind)
        assertEquals("2026-12-14T12:00:05Z", u.correction.at)
        assertEquals(Destination.TASK, u.correction.from!!.destination)
        assertEquals(FiledState.UNDONE, u.filed.state)
        assertEquals(FiledVia.NONE, u.filed.via)
        assertEquals(CardState.Undone, RouteCard.state(u, now, null))
        assertFalse(RouteCard.isAutoRoute(u))
    }

    @Test fun reroute_and_answer_keep_where_it_came_from() {
        val auto = routed(Destination.PROJECT_NOTE, 0.9, true)
        val r = RouteCard.corrected(auto, CorrectionKind.REROUTE, Destination.TASK, null, JsonObject(emptyMap()), "t")
        assertEquals(CorrectionKind.REROUTE, r.correction.kind)
        assertEquals(Destination.PROJECT_NOTE, r.correction.from!!.destination)
        assertEquals(Destination.TASK, r.final!!.destination)
        assertEquals(Filed.PENDING_NONE, r.filed)
        // A corrected card is no longer an auto route: it waits for (or is) his tap.
        assertEquals(CardState.NeedsTap, RouteCard.state(r, now, null))
        val ask = routed(Destination.UNCLEAR, 0.2, false)
        val a = RouteCard.corrected(ask, CorrectionKind.ANSWER, Destination.TASK, null, JsonObject(emptyMap()), "t")
        assertEquals(Destination.UNCLEAR, a.correction.from!!.destination)
        assertEquals(CorrectionKind.ANSWER, a.correction.kind)
    }

    @Test fun shown_changes_once_and_the_route_block_is_written() {
        val r = routed(Destination.TASK, 0.9, true)
        assertFalse(r.shown)
        val s = RouteCard.shown(r)!!
        assertTrue(s.shown)
        assertNull(RouteCard.shown(s))
        assertEquals(RouterName.RULES, r.route.router)
        assertEquals(3L, r.route.latencyMs)
        assertEquals(RouteMode.AUTO, r.route.mode)
    }

    @Test fun views_count_down_and_carry_the_ask_line() {
        assertEquals(10, RouteCard.secondsLeft(now, now.plusSeconds(10)))
        assertEquals(1, RouteCard.secondsLeft(now.plusMillis(9_001), now.plusSeconds(10)))
        assertEquals(0, RouteCard.secondsLeft(now.plusSeconds(11), now.plusSeconds(10)))
        val auto = RouteCard.view(routed(Destination.TASK, 0.9, true), now, null, 10)
        assertEquals(10, auto.secondsLeft)
        assertTrue(auto.canUndo)
        val ask = RouteCard.view(routed(Destination.UNCLEAR, 0.2, false), now, null, 10)
        assertEquals(RulesRouter.ASK_UNCLEAR, ask.askLine)
        val floor = RouteCard.routed(heard, Routed(RouteDecision(RouterName.GEMMA,
            Router.output(Destination.FLOOR_ACTION, null, JsonObject(emptyMap()), 0.9, null), true), RouteMode.ASK, 1))
        assertEquals(RouteCard.FLOOR_LATER, RouteCard.view(floor, now, null, 10).askLine)
    }

    @Test fun re_route_keeps_the_project_note_and_dictation_chips_for_another_project() {
        // Review round 3, finding 5: a filed Pusula note can move to Big Brain as a note.
        for (st in listOf(CardState.Landed, CardState.Auto, CardState.NeedsTap, CardState.Failed)) {
            assertTrue(st.name, Destination.PROJECT_NOTE in RouteCard.rerouteChoices(Destination.PROJECT_NOTE, st, hasAudio = false))
            assertTrue(st.name, Destination.PROJECT_DICTATION in RouteCard.rerouteChoices(Destination.PROJECT_DICTATION, st, hasAudio = true))
        }
        // Any other destination leaves its own chip out, except on an ask card.
        assertFalse(Destination.TASK in RouteCard.rerouteChoices(Destination.TASK, CardState.Landed, hasAudio = true))
        assertTrue(Destination.TASK in RouteCard.rerouteChoices(Destination.TASK, CardState.Ask, hasAudio = true))
        // A dictation needs the recording.
        assertFalse(Destination.PROJECT_DICTATION in RouteCard.rerouteChoices(Destination.TASK, CardState.Landed, hasAudio = false))
        assertEquals(RouteCard.REROUTE_DESTINATIONS.size - 1, RouteCard.rerouteChoices(Destination.TASK, CardState.Landed, hasAudio = true).size)
    }
}
