package com.ouroboros.ring.floor

import com.ouroboros.ring.bigbrain.DoorResult
import com.ouroboros.ring.bigbrain.DoorTool
import com.ouroboros.ring.bigbrain.Fixtures
import com.ouroboros.ring.bigbrain.FloorItem
import com.ouroboros.ring.bigbrain.McpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class FloorModelsTest {

    private fun listFixture() = Fixtures.json("floor_list_result.json").jsonObject

    @Test fun floor_list_result_decodes_into_cards_with_their_actions() {
        val list = FloorModels.decode(listFixture())!!
        val cards = FloorModels.cards(list.items)
        assertEquals(1, cards.size)
        val c = cards.single()
        assertEquals("spec:physics-verifier", c.key)
        assertEquals("Physics verifier", c.name)
        assertEquals("Plan ready", c.label)
        assertEquals("Approve the plan and the build starts.", c.next)
        assertEquals("yours", c.band)
        assertEquals(BandTone.NEEDS_YOU, c.tone)
        assertEquals(listOf("approve", "hold"), c.buttons.map { it.action })
        assertEquals(listOf("Approve", "Hold"), c.buttons.map { it.label })
        assertEquals(listOf("spec:physics-verifier", "spec:physics-verifier"), c.buttons.map { it.target })
        assertEquals(listOf(false, true), c.buttons.map { it.needsNote })
        assertEquals(listOf(false, false), c.buttons.map { it.needsApproval })
    }

    @Test fun the_list_inside_a_door_answer_decodes_through_the_client_mapping() {
        val body = """{"jsonrpc": "2.0", "id": 2, "result": {"content": [{"type": "text", "text": "{}"}],
            "structuredContent": ${Fixtures.text("floor_list_result.json")}, "isError": false}}"""
        val r = McpClient.classify(200, body) as DoorResult.Ok
        assertEquals("Physics verifier", FloorModels.decode(r.structured)!!.items.single().title)
    }

    @Test fun cards_keep_the_door_order_and_unknown_keys_are_ignored() {
        val text = """{"ok": true, "extra": 1, "items": [
            {"key": "b", "title": "Second", "band": "Stuck", "actions": [], "new_key": "x"},
            {"key": "a", "title": "First", "band": "Running", "actions": []}]}"""
        val cards = FloorModels.cards(FloorModels.decodeText(text)!!.items)
        assertEquals(listOf("b", "a"), cards.map { it.key })
        assertEquals(listOf(BandTone.STUCK, BandTone.RUNNING), cards.map { it.tone })
    }

    @Test fun a_list_that_is_not_ok_is_not_a_list() {
        assertNull(FloorModels.decodeText("""{"ok": false, "items": []}"""))
        assertNull(FloorModels.decodeText("""{"ok": true}"""))
        assertNull(FloorModels.decode(JsonObject(emptyMap())))
    }

    @Test fun a_press_builds_the_exact_arguments_of_the_contract() {
        val args = FloorModels.actArgs("hold", "spec:physics-verifier", "waiting on the lawyer")
        val body = McpClient.buildRequest(3, DoorTool.FLOOR_ACT, args)
        Fixtures.assertSame(Fixtures.json("door_floor_act_call.json"), Json.parseToJsonElement(body), "floor_act call")
    }

    @Test fun a_refresh_builds_the_exact_floor_list_call() {
        val body = McpClient.buildRequest(2, DoorTool.FLOOR_LIST, JsonObject(emptyMap()))
        Fixtures.assertSame(Fixtures.json("door_floor_list_call.json"), Json.parseToJsonElement(body), "floor_list call")
    }

    @Test fun a_press_without_a_note_sends_no_note() {
        val args = FloorModels.actArgs("approve", "spec:physics-verifier", "  ")
        assertEquals(setOf("action", "target"), args.keys)
        assertEquals("approve" to "spec:physics-verifier", FloorModels.actOf(args))
    }

    @Test fun bands_read_as_the_floor_page_colors() {
        assertEquals(BandTone.NEEDS_YOU, FloorModels.tone("Needs you"))
        assertEquals(BandTone.RUNNING, FloorModels.tone("Running"))
        assertEquals(BandTone.STUCK, FloorModels.tone("Stuck"))
        assertEquals(BandTone.PAUSED, FloorModels.tone("Paused"))
        assertEquals(BandTone.NONE, FloorModels.tone(null))
        assertEquals(BandTone.NONE, FloorModels.tone("something new"))
    }

    @Test fun names_and_next_lines_are_cut_as_the_floor_page_cuts_them() {
        assertEquals("BIG BRAIN app", FloorModels.shortName("BIG BRAIN app: one voice-driven app for capture"))
        assertEquals("Harvest", FloorModels.shortName("Harvest - the second pass"))
        assertEquals("Door scope", FloorModels.shortName("Door scope (phone agent)"))
        val long = "word ".repeat(30).trim()
        val name = FloorModels.shortName(long)
        assertTrue(name.length <= FloorModels.NAME_CHARS)
        assertTrue(name.endsWith("..."))
        val item = FloorItem(key = "k", title = "T", next = "step ".repeat(60))
        val next = FloorModels.card(item).next!!
        assertTrue(next.length <= FloorModels.NEXT_CHARS)
        assertTrue(next.endsWith("..."))
        assertEquals("a b", FloorModels.cut("  a \n b ", 10))
    }

    @Test fun hold_and_reject_always_need_a_note() {
        val item = FloorModels.decodeText("""{"ok": true, "items": [{"key": "k", "title": "T", "actions": [
            {"action": "reject", "label": "Reject", "target": "t", "note_required": false},
            {"action": "start", "label": "Start", "target": "t", "needs_approval": true}]}]}""")!!.items.single()
        val buttons = FloorModels.card(item).buttons
        assertTrue(buttons[0].needsNote)
        assertFalse(buttons[1].needsNote)
        assertTrue(buttons[1].needsApproval)
    }

    @Test fun the_cached_list_says_when_it_came() {
        val zone = ZoneId.of("America/New_York")
        val now = Instant.parse("2026-12-14T15:00:00Z")
        assertEquals("from 9:42 AM", FloorModels.fromLine(Instant.parse("2026-12-14T14:42:00Z"), now, zone))
        assertEquals("from Dec 13, 9:42 AM", FloorModels.fromLine(Instant.parse("2026-12-13T14:42:00Z"), now, zone))
        assertNull(FloorModels.fromLine(null, now, zone))
    }
}
