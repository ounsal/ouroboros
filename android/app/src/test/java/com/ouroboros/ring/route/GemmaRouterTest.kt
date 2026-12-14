package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.ProjectEntry
import com.ouroboros.ring.bigbrain.RouteMode
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.train.SetLlm
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class GemmaRouterTest {

    private val projects = RouteKit.config.projects

    private suspend fun route(reply: String, said: String = "the accountant thing", shortlist: List<ProjectEntry> = projects) =
        GemmaRouter(RouteKit.FakeLlm(reply)).route(RouteKit.input(said), shortlist, RouteKit.ctx())

    @Test fun a_valid_task_is_read_with_its_call_kept() = runTest {
        val raw = RouteKit.gemmaJson("task", 0.88, """{"title":"call the accountant","due":"2026-12-15","notes":null}""")
        val llm = RouteKit.FakeLlm("Here you go: $raw")
        val d = GemmaRouter(llm).route(RouteKit.input("call the accountant tomorrow"), projects, RouteKit.ctx())
        assertEquals(RouterName.GEMMA, d.router)
        assertEquals(Destination.TASK, d.destination)
        assertEquals("Call the accountant", (d.output.payload["title"] as JsonPrimitive).content)
        assertEquals("2026-12-15", (d.output.payload["due"] as JsonPrimitive).content)
        assertTrue(d.complete)
        assertEquals(llm.model, d.model)
        assertEquals(GemmaRouter.PROMPT_SHA, d.promptSha)
        assertEquals("Here you go: $raw", d.raw)
        val call = d.calls.single()
        assertEquals("route", call.task)
        assertEquals(GemmaRouter.PROMPT_SHA, call.promptSha)
        val input = call.input.jsonObject
        assertEquals("capture", input["screen"]!!.jsonObject["tab"]!!.jsonPrimitive.content)
        assertEquals(listOf("bigbrain", "pusula"), input["projects"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("call the accountant tomorrow", input["transcript"]!!.jsonPrimitive.content)
        assertEquals("Here you go: $raw", call.output.jsonPrimitive.content)
    }

    @Test fun invalid_json_an_unknown_destination_and_a_failing_model_end_in_unclear() = runTest {
        for (reply in listOf("I am not sure", "{\"destination\": ", RouteKit.gemmaJson("note", 0.9), """{"destination":"task"}""")) {
            val d = route(reply)
            assertEquals(reply, Destination.UNCLEAR, d.destination)
            assertEquals(RulesRouter.ASK_UNCLEAR, d.output.ask)
            assertFalse(d.complete)
            assertEquals(1, d.calls.size)
            assertEquals(RouteMode.ASK, Router.modeOf(d.output, d.complete, RouteKit.config))
        }
        val failing = object : SetLlm {
            override val model = "m"
            override suspend fun generate(prompt: String): String = error("engine gone")
        }
        val d = GemmaRouter(failing).route(RouteKit.input("x"), projects, RouteKit.ctx())
        assertEquals(Destination.UNCLEAR, d.destination)
        assertNull(d.raw)
    }

    @Test fun a_project_outside_the_served_list_asks_which_project() = runTest {
        val d = route(RouteKit.gemmaJson("project_note", 0.9, """{"text":"x"}""", project = "nosuch"))
        assertEquals(Destination.UNCLEAR, d.destination)
        assertEquals(RulesRouter.ASK_WHICH_PROJECT, d.output.ask)
        val ok = route(RouteKit.gemmaJson("project_note", 0.71, """{"text":"Ask the pilot school."}""", project = "pusula"))
        assertEquals(Destination.PROJECT_NOTE, ok.destination)
        assertEquals("pusula", ok.output.projectId)
        assertEquals(RouteMode.TAP, Router.modeOf(ok.output, ok.complete, RouteKit.config))
    }

    @Test fun confidence_bands() = runTest {
        val payload = """{"title":"Call the bank","due":null,"notes":null}"""
        fun mode(d: RouteDecision) = Router.modeOf(d.output, d.complete, RouteKit.config)
        assertEquals(RouteMode.ASK, mode(route(RouteKit.gemmaJson("task", 0.49, payload))))
        assertEquals(RouteMode.TAP, mode(route(RouteKit.gemmaJson("task", 0.60, payload))))
        assertEquals(RouteMode.AUTO, mode(route(RouteKit.gemmaJson("task", 0.85, payload))))
        // A confident unclear still asks, with the model's own line.
        val u = route(RouteKit.gemmaJson("unclear", 0.95, ask = "Is that for Pusula or a task?"))
        assertEquals(RouteMode.ASK, mode(u))
        assertEquals("Is that for Pusula or a task?", u.output.ask)
    }

    @Test fun a_set_payload_is_read_through_set_parser_from_model() = runTest {
        val full = route(RouteKit.gemmaJson("health_set", 0.9,
            """{"exercise":"db press","sets":2,"reps":8,"load_value":25,"unit":"pounds","rir":2}"""))
        assertEquals(Destination.HEALTH_SET, full.destination)
        assertEquals("db_press", (full.output.payload["exercise_id"] as JsonPrimitive).content)
        assertEquals("lb", (full.output.payload["unit"] as JsonPrimitive).content)
        assertEquals("2", (full.output.payload["sets"] as JsonPrimitive).content)
        assertTrue(full.complete)
        val noRir = route(RouteKit.gemmaJson("health_set", 0.9, """{"exercise":"db press","reps":8,"load_value":25,"unit":"lb"}"""))
        assertFalse(noRir.complete)
        assertEquals(RouteMode.TAP, Router.modeOf(noRir.output, noRir.complete, RouteKit.config))
        val nothing = route(RouteKit.gemmaJson("health_set", 0.9, """{"exercise":"db press"}"""))
        assertFalse(nothing.complete)
    }

    @Test fun the_prompt_carries_the_day_the_screen_and_the_shortlist() = runTest {
        val many = (1..20).map { ProjectEntry("p$it", "Project $it") }
        val shortlist = ProjectShortlist.build("note for project 7", many, listOf("p3"))
        assertTrue(shortlist.size <= 8)
        val prompt = GemmaRouter.prompt(RouteKit.input("note for project 7", RouteKit.train), shortlist)
        assertTrue(prompt.startsWith(GemmaRouter.PROMPT_TEMPLATE))
        assertTrue(prompt.contains("TODAY: 2026-12-14 (monday)"))
        assertTrue(prompt.contains("SCREEN: health/train"))
        val line = prompt.lines().first { it.startsWith("PROJECTS: ") }
        assertEquals(shortlist.size, line.removePrefix("PROJECTS: ").split("; ").size)
        assertTrue(line.startsWith("PROJECTS: p7 "))
        assertTrue(prompt.endsWith("OUTPUT:"))
        val sha = MessageDigest.getInstance("SHA-256").digest(GemmaRouter.PROMPT_TEMPLATE.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(sha, GemmaRouter.PROMPT_SHA)
        assertTrue(GemmaRouter.PROMPT_TEMPLATE.all { it.code in 9..126 })
    }

    @Test fun an_empty_payload_falls_back_to_his_words_for_notes() = runTest {
        val d = GemmaRouter(RouteKit.FakeLlm(RouteKit.gemmaJson("health_note", 0.9)))
            .route(RouteKit.input("left knee a bit sore"), projects, RouteKit.ctx())
        assertEquals("left knee a bit sore", (d.output.payload["text"] as JsonPrimitive).content)
        assertEquals(RouteMode.TAP, Router.modeOf(d.output, d.complete, RouteKit.config))
        assertEquals(JsonObject(emptyMap()), route(RouteKit.gemmaJson("unclear", 0.1)).output.payload)
    }
}
