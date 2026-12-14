package com.ouroboros.ring.floor

import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.Fixtures
import com.ouroboros.ring.bigbrain.FloorItem
import com.ouroboros.ring.bigbrain.RouteMode
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.capture.ScreenVoices
import com.ouroboros.ring.route.FloorResolution
import com.ouroboros.ring.route.RouteKit
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloorResolveTest {

    private val physics: FloorItem = FloorModels.decode(Fixtures.json("floor_list_result.json").jsonObject)!!.items.single()

    private fun item(key: String, title: String, vararg actions: String, approval: Boolean = false): FloorItem {
        val acts = actions.joinToString(",") {
            """{"action": "$it", "label": "${it.replaceFirstChar { c -> c.uppercaseChar() }}", "target": "$key@v1",
               "note_required": ${it == "hold" || it == "reject"}, "job": null, "needs_approval": $approval}"""
        }
        return FloorModels.decodeText("""{"ok": true, "items": [{"key": "$key", "title": "$title", "actions": [$acts]}]}""")!!.items.single()
    }

    private val bigbrain = item("spec:bigbrain-app", "BIG BRAIN app: one voice-driven app", "approve", "hold")
    private val bigbrain2 = item("spec:bigbrain-app-phase-2", "BIG BRAIN app phase 2", "approve")
    private val door = item("spec:door-scope", "Door scope", "hold", "resume")

    /** [key]: the card selected when he spoke (the routers send it as item_key with its title as item_words). */
    private fun payload(action: String?, words: String?, note: String? = null, target: String? = null, key: String? = null): JsonObject =
        Json.parseToJsonElement(buildString {
            append("{")
            append("\"action\": ").append(action?.let { "\"$it\"" } ?: "null")
            append(", \"item_words\": ").append(words?.let { "\"$it\"" } ?: "null")
            append(", \"note\": ").append(note?.let { "\"$it\"" } ?: "null")
            target?.let { append(", \"target\": \"$it\"") }
            key?.let { append(", \"item_key\": \"$it\"") }
            append("}")
        }).jsonObject

    private fun resolver(vararg items: FloorItem) = FloorResolve({ items.toList() })

    @Test fun approve_the_bigbrain_app_with_one_matching_offer_resolves_to_it() {
        val r = resolver(physics, bigbrain, door).resolve(payload("approve", "the bigbrain app"))
        assertEquals(FloorResolution.Press("approve", "spec:bigbrain-app@v1", null), r)
    }

    @Test fun with_two_matching_offers_it_asks_which() {
        val r = resolver(physics, bigbrain, bigbrain2).resolve(payload("approve", "the bigbrain app")) as FloorResolution.Ask
        assertTrue(r.line, r.line.startsWith("Which one:"))
        assertTrue(r.line, r.line.contains("BIG BRAIN app phase 2") && r.line.contains("BIG BRAIN app or") )
        assertTrue(r.line.length <= 120)
    }

    @Test fun with_none_it_says_nothing_is_offered() {
        // Round 3, finding 1: a named card not on the list is said so, never matched by a shared word.
        val r = resolver(physics, door).resolve(payload("approve", "the bigbrain app")) as FloorResolution.Ask
        assertEquals("The bigbrain app is not on Floor now", r.line)
        val none = resolver(door).resolve(payload("approve", "door scope")) as FloorResolution.Ask
        assertEquals("Nothing on Floor offers approve now.", none.line)
    }

    @Test fun two_titles_holding_every_word_ask_even_when_only_one_offers_the_action() {
        // Both titles hold "big brain app" and only one offers hold: exactly one card must hold every word
        // (round 3, finding 1), so it asks; the offered verb never picks the card.
        val r = resolver(bigbrain, bigbrain2).resolve(payload("hold", "big brain app", "waiting on the lawyer")) as FloorResolution.Ask
        assertTrue(r.line, r.line.startsWith("Which one:"))
        // His words naming one of them alone press it.
        assertEquals(FloorResolution.Press("hold", "spec:bigbrain-app@v1", "waiting on the lawyer"),
            resolver(bigbrain, bigbrain2).resolve(payload("hold", "big brain voice driven app", "waiting on the lawyer")))
    }

    @Test fun hold_without_a_note_asks_for_the_note() {
        val r = resolver(physics).resolve(payload("hold", "physics verifier")) as FloorResolution.Ask
        assertEquals("What is the note for the hold on Physics verifier?", r.line)
        val ok = resolver(physics).resolve(payload("hold", "physics verifier", "waiting on the lawyer"))
        assertEquals(FloorResolution.Press("hold", "spec:physics-verifier", "waiting on the lawyer"), ok)
    }

    @Test fun the_selected_card_is_used_when_no_card_is_named() {
        val r = resolver(physics, bigbrain).resolve(payload("approve", null, key = "spec:physics-verifier"))
        assertEquals(FloorResolution.Press("approve", "spec:physics-verifier", null), r)
        val noneSelected = resolver(physics).resolve(payload("approve", null)) as FloorResolution.Ask
        assertEquals("Approve Physics verifier? Say its name.", noneSelected.line)
        val notOnIt = resolver(physics, door).resolve(payload("approve", "Door scope", key = "spec:door-scope")) as FloorResolution.Ask
        assertEquals("Door scope no longer offers Approve", notOnIt.line)
    }

    @Test fun an_exact_key_wins_and_twin_titles_ask_unless_the_selection_carried_its_key() {
        val twin = item("spec:physics-verifier-2", "Physics verifier", "approve")
        assertEquals(FloorResolution.Press("approve", "spec:physics-verifier", null),
            resolver(physics, twin).resolve(payload("approve", "spec:physics-verifier")))
        assertTrue(resolver(physics, twin).resolve(payload("approve", "Physics verifier")) is FloorResolution.Ask)
        // A bare verb with the twin selected: the routers send its key and title, and that card is pressed.
        assertEquals(FloorResolution.Press("approve", "spec:physics-verifier-2@v1", null),
            resolver(physics, twin).resolve(payload("approve", "Physics verifier", key = "spec:physics-verifier-2")))
    }

    @Test fun a_resolved_target_stands_only_while_it_is_offered() {
        val p = payload("approve", "physics verifier", target = "spec:physics-verifier")
        assertEquals(FloorResolution.Press("approve", "spec:physics-verifier", null), resolver(physics).resolve(p))
        val gone = resolver(door).resolve(p) as FloorResolution.Ask
        assertTrue(gone.line.startsWith("Nothing on Floor offers") || gone.line == FloorResolve.NO_LONGER)
        val changed = resolver(item("spec:physics-verifier", "Physics verifier", "approve")).resolve(p) as FloorResolution.Ask
        assertEquals(FloorResolve.NO_LONGER, changed.line)
    }

    @Test fun start_needing_approval_resolves_and_is_sent() {
        val built = item("spec:harvest", "Harvest", "start-spec", approval = true)
        assertEquals(FloorResolution.Press("start-spec", "spec:harvest@v1", null),
            resolver(built).resolve(payload("start", "harvest")))
        assertEquals(FloorResolution.Press("start-spec", "spec:harvest@v1", null),
            resolver(built).resolve(payload("switch on", "harvest")))
    }

    @Test fun no_list_or_no_action_asks() {
        assertEquals(FloorResolution.Ask(FloorResolve.NOT_LOADED), FloorResolve({ null }).resolve(payload("approve", "x")))
        assertEquals(FloorResolution.Ask(FloorResolve.ASK_ACTION), resolver(physics).resolve(payload(null, "physics verifier")))
        assertEquals(FloorResolution.Ask(FloorResolve.ASK_ACTION), resolver(physics).resolve(payload("frobnicate", "physics verifier")))
    }

    @Test fun a_selected_card_that_no_longer_offers_approve_asks_and_never_presses_a_similar_title() = runTest {
        // Review round 1, finding 2: Physics Verifier is selected after it stopped offering Approve.
        val verifier = item("spec:physics-verifier", "Physics Verifier", "hold")
        val simulation = item("spec:physics-simulation", "Physics Simulation", "approve")
        val gone = FloorResolution.Ask("Physics Verifier no longer offers Approve")
        val d = FloorScreenVoice({ listOf(verifier, simulation) }, { verifier }).route(RouteKit.input("approve", RouteKit.floor))!!
        assertEquals(verifier.key, s(d.output.payload, "item_key"))
        assertEquals(gone, resolver(verifier, simulation).resolve(d.output.payload))
        // The key travels with the payload: the same answer once the Floor tab's selection is gone.
        assertEquals(gone, resolver(verifier, simulation).resolve(d.output.payload))
        // The rules (and the model) carry the selected key too.
        val rules = com.ouroboros.ring.route.RulesRouter().route(
            RouteKit.input("approve").copy(selectedFloorItem = verifier.title, selectedFloorKey = verifier.key))!!
        assertEquals(gone, resolver(verifier, simulation).resolve(rules.output.payload))
        // A target resolved at routing time stands only on that card.
        val p = JsonObject(d.output.payload + ("target" to JsonPrimitive("spec:physics-simulation@v1")))
        assertEquals(gone, resolver(verifier, simulation).resolve(p))
        // While it still offers Approve, the selected card is the one pressed.
        val both = item("spec:physics-verifier", "Physics Verifier", "approve")
        assertEquals(FloorResolution.Press("approve", "spec:physics-verifier@v1", null),
            resolver(both, simulation).resolve(d.output.payload))
        // Words naming another card are a target: the selection does not apply (round 3, finding 1).
        val other = FloorScreenVoice({ listOf(physics, bigbrain) }, { physics }).route(RouteKit.input("approve the bigbrain app", RouteKit.floor))!!
        assertNull(s(other.output.payload, "item_key"))
        assertEquals(FloorResolution.Press("approve", "spec:bigbrain-app@v1", null), resolver(physics, bigbrain).resolve(other.output.payload))
        // No card selected: the title search keeps its one-match rule.
        assertEquals(FloorResolution.Press("approve", "spec:physics-simulation@v1", null),
            resolver(verifier, simulation).resolve(payload("approve", "physics simulation")))
    }

    @Test fun with_no_card_selected_the_words_match_every_card_never_only_the_ones_offering_the_action() = runTest {
        // Review round 2, finding 1: Verifier stopped offering Approve; nothing is selected.
        val verifier = item("spec:physics-verifier", "Physics Verifier", "hold")
        val simulation = item("spec:physics-simulation", "Physics Simulation", "approve")
        val d = FloorScreenVoice({ listOf(verifier, simulation) }, { null }).route(RouteKit.input("approve Physics Verifier", RouteKit.floor))!!
        assertNull(s(d.output.payload, "item_key"))
        assertEquals(FloorResolution.Ask("Physics Verifier does not offer Approve now"),
            resolver(verifier, simulation).resolve(d.output.payload))
        // The rules router's payload resolves the same way.
        val rules = com.ouroboros.ring.route.RulesRouter().route(RouteKit.input("approve Physics Verifier"))
        if (rules != null && rules.destination == Destination.FLOOR_ACTION) {
            assertEquals(FloorResolution.Ask("Physics Verifier does not offer Approve now"),
                resolver(verifier, simulation).resolve(rules.output.payload))
        }
        // Words matching two cards ask which, even though only one of them offers Approve.
        val which = resolver(verifier, simulation).resolve(payload("approve", "physics")) as FloorResolution.Ask
        assertEquals("Which one: Physics Verifier or Physics Simulation?", which.line)
        // Exactly one card matches and it offers the action: pressed.
        assertEquals(FloorResolution.Press("approve", "spec:physics-simulation@v1", null),
            resolver(verifier, simulation).resolve(payload("approve", "physics simulation")))
        // A card named that offers nothing like it, while another card does: never the other card.
        val door = item("spec:door-scope", "Door scope", "hold")
        assertEquals(FloorResolution.Ask("Door scope does not offer Approve now"),
            resolver(door, simulation).resolve(payload("approve", "door scope")))
    }

    @Test fun a_named_target_needs_every_word_in_exactly_one_title_and_never_falls_back_to_the_selection() = runTest {
        // Review round 3, finding 1: Physics Verifier is off the list; Physics Simulation offers Approve.
        val simulation = item("spec:physics-simulation", "Physics Simulation", "approve")
        val scope = item("spec:door-scope", "Door scope", "approve", "hold")
        val gone = FloorResolution.Ask("Physics Verifier is not on Floor now")
        // Nothing selected: the one shared word "Physics" is never enough.
        val none = FloorScreenVoice({ listOf(simulation, scope) }, { null }).route(RouteKit.input("approve Physics Verifier", RouteKit.floor))!!
        assertEquals(gone, resolver(simulation, scope).resolve(none.output.payload))
        // Simulation selected: the named target is still matched by its words alone.
        val sel = FloorScreenVoice({ listOf(simulation, scope) }, { simulation }).route(RouteKit.input("approve Physics Verifier", RouteKit.floor))!!
        assertNull(s(sel.output.payload, "item_key"))
        assertEquals(gone, resolver(simulation, scope).resolve(sel.output.payload))
        // The rules (a card selected, any tab) and the model's payload read the phrase the same way.
        val rules = com.ouroboros.ring.route.RulesRouter().route(
            RouteKit.input("approve Physics Verifier").copy(selectedFloorItem = simulation.title, selectedFloorKey = simulation.key))!!
        assertEquals(gone, resolver(simulation, scope).resolve(rules.output.payload))
        val llm = RouteKit.FakeLlm(RouteKit.gemmaJson("floor_action", 0.9, """{"action":"approve","item_words":"Physics Verifier","note":null}"""))
        val model = RouteKit.router(llm).route(
            RouteKit.input("please approve physics verifier").copy(selectedFloorItem = simulation.title, selectedFloorKey = simulation.key))
        assertEquals(Destination.FLOOR_ACTION, model.decision.destination)
        assertEquals(gone, resolver(simulation, scope).resolve(model.decision.output.payload))
        // Without a note break the words after the verb are the target, never a note on the selected card.
        val noBreak = FloorScreenVoice({ listOf(simulation, scope) }, { scope }).route(RouteKit.input("hold waiting on the lawyer", RouteKit.floor))!!
        assertEquals(FloorResolution.Ask("Waiting on the lawyer is not on Floor now"), resolver(simulation, scope).resolve(noBreak.output.payload))
        // An utterance naming no target acts on the selected card.
        val bare = FloorScreenVoice({ listOf(simulation, scope) }, { simulation }).route(RouteKit.input("approve", RouteKit.floor))!!
        assertEquals(FloorResolution.Press("approve", "spec:physics-simulation@v1", null), resolver(simulation, scope).resolve(bare.output.payload))
        val pronoun = FloorScreenVoice({ listOf(simulation, scope) }, { scope }).route(RouteKit.input("hold it, waiting on the lawyer", RouteKit.floor))!!
        assertEquals(FloorResolution.Press("hold", "spec:door-scope@v1", "waiting on the lawyer"), resolver(simulation, scope).resolve(pronoun.output.payload))
        // Every significant word must be in the title: one extra word is not on Floor.
        assertEquals(FloorResolution.Ask("Physics simulation scope is not on Floor now"),
            resolver(simulation, scope).resolve(payload("approve", "physics simulation scope")))
        assertEquals(FloorResolution.Press("approve", "spec:physics-simulation@v1", null),
            resolver(simulation, scope).resolve(payload("approve", "the physics simulation")))
    }

    // ------------------------------------------------------------ the Floor screen handler

    private fun s(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.contentOrNull

    @Test fun hold_with_a_card_selected_acts_on_that_card_with_the_note() = runTest {
        val voice = FloorScreenVoice({ listOf(physics, bigbrain) }, { physics })
        val d = voice.route(RouteKit.input("hold, waiting on the lawyer", RouteKit.floor))!!
        assertEquals(RouterName.SCREEN, d.router)
        assertEquals(Destination.FLOOR_ACTION, d.destination)
        assertEquals("hold", s(d.output.payload, "action"))
        assertEquals("Physics verifier", s(d.output.payload, "item_words"))
        assertEquals("waiting on the lawyer", s(d.output.payload, "note"))
        assertTrue(d.complete)
        val r = resolver(physics, bigbrain).resolve(d.output.payload)
        val args = FloorModels.actArgs((r as FloorResolution.Press).action, r.target, r.note)
        assertEquals(Fixtures.json("door_floor_act_call.json").jsonObject["params"]!!.jsonObject["arguments"], args)
    }

    @Test fun approve_with_a_card_selected_needs_no_more_words() = runTest {
        val voice = FloorScreenVoice({ listOf(physics) }, { physics })
        val d = voice.route(RouteKit.input("Approve", RouteKit.floor))!!
        assertEquals("approve", s(d.output.payload, "action"))
        assertEquals("Physics verifier", s(d.output.payload, "item_words"))
        assertNull(s(d.output.payload, "note"))
    }

    @Test fun naming_another_card_wins_over_the_selected_one() = runTest {
        val voice = FloorScreenVoice({ listOf(physics, bigbrain) }, { physics })
        val d = voice.route(RouteKit.input("approve the bigbrain app", RouteKit.floor))!!
        assertEquals("the bigbrain app", s(d.output.payload, "item_words"))
        assertNull(s(d.output.payload, "note"))
    }

    @Test fun with_no_card_selected_the_words_name_the_card_and_the_note() = runTest {
        val voice = FloorScreenVoice({ listOf(physics, bigbrain) }, { null })
        val d = voice.route(RouteKit.input("hold the physics verifier, waiting on the lawyer", RouteKit.floor))!!
        assertEquals("the physics verifier", s(d.output.payload, "item_words"))
        assertEquals("waiting on the lawyer", s(d.output.payload, "note"))
        val bare = voice.route(RouteKit.input("approve", RouteKit.floor))!!
        assertNull(s(bare.output.payload, "item_words"))
        assertTrue(!bare.complete)
    }

    @Test fun anything_else_is_not_for_the_floor_screen() = runTest {
        val voice = FloorScreenVoice({ listOf(physics) }, { physics })
        assertNull(voice.route(RouteKit.input("remind me to call the accountant tomorrow", RouteKit.floor)))
        assertNull(voice.route(RouteKit.input("holding pattern", RouteKit.floor)))
    }

    @Test fun on_the_floor_tab_the_router_takes_the_screen_handler_first_and_files_with_undo() = runTest {
        val screens = ScreenVoices()
        screens.register(ScreenVoices.FLOOR, FloorScreenVoice({ listOf(physics) }, { physics }))
        val routed = RouteKit.router(null, screens).route(RouteKit.input("hold, waiting on the lawyer", RouteKit.floor))
        assertEquals(RouterName.SCREEN, routed.decision.router)
        assertEquals(Destination.FLOOR_ACTION, routed.decision.destination)
        assertEquals(RouteMode.AUTO, routed.mode)
        val tapOnly = RouteKit.router(null, screens).route(
            RouteKit.input("hold, waiting on the lawyer", RouteKit.floor, config = RouteKit.configWith(Destination.FLOOR_ACTION, RouteMode.TAP)))
        assertEquals(RouteMode.TAP, tapOnly.mode)
    }
}
