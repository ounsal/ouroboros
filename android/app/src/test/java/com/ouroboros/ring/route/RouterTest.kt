package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.DestinationMode
import com.ouroboros.ring.bigbrain.Fixtures
import com.ouroboros.ring.bigbrain.PhoneConfig
import com.ouroboros.ring.bigbrain.RouteMode
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.bigbrain.Screen
import com.ouroboros.ring.bigbrain.UtteranceKind
import com.ouroboros.ring.bigbrain.decodeContract
import com.ouroboros.ring.capture.ScreenVoice
import com.ouroboros.ring.capture.ScreenVoices
import com.ouroboros.ring.capture.TrainScreenVoice
import com.ouroboros.ring.capture.TrainVoiceState
import com.ouroboros.ring.health.PostResult
import com.ouroboros.ring.train.ComplianceBody
import com.ouroboros.ring.train.DailyItem
import com.ouroboros.ring.train.SetGrammar
import com.ouroboros.ring.train.SetLlm
import com.ouroboros.ring.train.SetValues
import com.ouroboros.ring.train.SetsBody
import com.ouroboros.ring.train.TrainApi
import com.ouroboros.ring.train.TrainEventRow
import com.ouroboros.ring.train.TrainExercise
import com.ouroboros.ring.train.TrainToday
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Shared fakes and data for the route and capture tests. */
internal object RouteKit {
    val config: PhoneConfig = PhoneConfig.serializer().decodeContract(Fixtures.text("config_response.json"))!!
    /** A Monday. */
    val today: LocalDate = LocalDate.parse("2026-12-14")

    val exercises = listOf(
        SetGrammar.Exercise("db_press", "Dumbbell press", listOf("dumbbell press", "db press")),
        SetGrammar.Exercise("trap_bar_deadlift", "Trap-bar deadlift", listOf("trap bar", "deadlift")),
        SetGrammar.Exercise("plank", "Plank", bodyweight = true),
    )

    fun ctx(open: String? = null) = SetGrammar.Context(exercises, open)

    val capture = Screen("capture", null)
    val train = Screen("health", "train")
    val floor = Screen("floor", null)

    fun input(t: String, screen: Screen = capture, kind: String = UtteranceKind.SHORT, config: PhoneConfig = this.config) =
        RouteInput(t, screen, kind, config, today)

    fun configWith(destination: String, mode: String): PhoneConfig =
        config.copy(destinations = config.destinations + (destination to DestinationMode(mode)))

    class FakeLlm(var reply: String) : SetLlm {
        var calls = 0
        val prompts = mutableListOf<String>()
        override val model = "gemma-4-E4B-it.litertlm"
        override suspend fun generate(prompt: String): String { calls++; prompts += prompt; return reply }
    }

    object NoServer : TrainApi {
        override suspend fun today(date: String, start: Boolean): PostResult = PostResult.NetworkError("offline")
        override suspend fun postSets(body: SetsBody): PostResult = PostResult.NetworkError("offline")
        override suspend fun postCompliance(body: ComplianceBody): PostResult = PostResult.NetworkError("offline")
    }

    fun router(llm: SetLlm?, screens: ScreenVoices = ScreenVoices(), ctx: SetGrammar.Context = ctx()) =
        Router(screens, RulesRouter(), { llm?.let { GemmaRouter(it) } }, { ctx })

    /** Session A with a warm-up and the daily stretch, or a rest day with the stretch only. */
    fun plan(session: Boolean = false, stretchStatus: String = "pending") = TrainToday(
        date = today.toString(),
        kind = if (session) "A" else "rest",
        warmup = if (session) listOf(TrainExercise(id = "band_pull_apart", name = "Band pull-apart")) else emptyList(),
        exercises = if (session) listOf(TrainExercise(id = "db_press", name = "Dumbbell press", aliases = listOf("dumbbell press")))
            else emptyList(),
        daily = listOf(DailyItem(item = "stretch", status = stretchStatus)),
    )

    fun trainVoice(plan: TrainToday?, pending: List<TrainEventRow> = emptyList(), open: String? = null) = TrainScreenVoice {
        TrainVoiceState(
            today = plan, openExerciseId = open, pendingEvents = pending,
            suggested = { id -> SetValues(id, 1, 25.0, "lb", 8, null, 2) }, grammar = ctx(open),
        )
    }

    fun gemmaJson(destination: String, confidence: Double, payload: String = "{}", project: String? = null, ask: String? = null) =
        """{"destination":"$destination","project_id":${project?.let { "\"$it\"" } ?: "null"},"payload":$payload,"confidence":$confidence,"ask":${ask?.let { "\"$it\"" } ?: "null"}}"""
}

class RouterTest {

    private val set = "2 by 25 pounds dumbbell press, 8 reps, 2 left"

    @Test fun a_spoken_set_routes_through_the_grammar_on_any_screen_with_no_model_call() = runTest {
        for (screen in listOf(RouteKit.capture, RouteKit.floor, Screen("settings", null), Screen("health", "today"))) {
            val llm = RouteKit.FakeLlm("{}")
            val r = RouteKit.router(llm).route(RouteKit.input(set, screen))
            assertEquals(0, llm.calls)
            assertEquals(RouterName.GRAMMAR, r.decision.router)
            assertEquals(Destination.HEALTH_SET, r.decision.destination)
            val p = r.decision.output.payload
            assertEquals("dumbbell press", (p["exercise"] as JsonPrimitive).content)
            assertEquals("db_press", (p["exercise_id"] as JsonPrimitive).content)
            assertEquals(2, (p["sets"] as JsonPrimitive).content.toInt())
            assertEquals(25.0, (p["load_value"] as JsonPrimitive).content.toDouble(), 0.0)
            assertEquals("lb", (p["unit"] as JsonPrimitive).content)
            assertEquals(8, (p["reps"] as JsonPrimitive).content.toInt())
            assertEquals(2, (p["rir"] as JsonPrimitive).content.toInt())
            assertEquals(0.97, r.decision.output.confidence, 1e-9)
            assertTrue(r.decision.complete)
            assertEquals(RouteMode.AUTO, r.mode)
        }
    }

    @Test fun on_the_train_screen_the_screen_handler_reads_the_set_first() = runTest {
        val screens = ScreenVoices().apply { register(ScreenVoices.TRAIN, RouteKit.trainVoice(RouteKit.plan(session = true))) }
        val llm = RouteKit.FakeLlm("{}")
        val r = RouteKit.router(llm, screens).route(RouteKit.input(set, RouteKit.train))
        assertEquals(RouterName.SCREEN, r.decision.router)
        assertEquals(Destination.HEALTH_SET, r.decision.destination)
        assertEquals(0, llm.calls)
    }

    @Test fun stretch_and_okay_on_the_train_screen_close_the_stretch_or_ask_and_never_note() = runTest {
        val llm = RouteKit.FakeLlm(RouteKit.gemmaJson("health_note", 0.9, """{"text":"x"}"""))
        // A rest day with the stretch open: both basis transcripts close it.
        var screens = ScreenVoices().apply { register(ScreenVoices.TRAIN, RouteKit.trainVoice(RouteKit.plan())) }
        for (said in listOf("Stretch", "Okay")) {
            val r = RouteKit.router(llm, screens).route(RouteKit.input(said, RouteKit.train))
            assertEquals(said, Destination.HEALTH_DAY, r.decision.destination)
            assertEquals("stretch", (r.decision.output.payload["item"] as JsonPrimitive).content)
            assertEquals("done", (r.decision.output.payload["kind"] as JsonPrimitive).content)
            assertEquals(RouteMode.AUTO, r.mode)
        }
        // The stretch already done: "Okay" asks one line; "Stretch" still says the stretch.
        val done = TrainEventRow(eventId = "e1", localDate = RouteKit.today.toString(), kind = "done", item = "stretch", source = "tap")
        screens = ScreenVoices().apply { register(ScreenVoices.TRAIN, RouteKit.trainVoice(RouteKit.plan(), listOf(done))) }
        val ok = RouteKit.router(llm, screens).route(RouteKit.input("Okay", RouteKit.train))
        assertEquals(Destination.UNCLEAR, ok.decision.destination)
        assertEquals(RouteMode.ASK, ok.mode)
        val ask = ok.decision.output.ask!!
        assertTrue(ask.length <= RulesRouter.ASK_MAX)
        assertFalse(ask.contains('\n'))
        // No plan on the phone at all: the stretch still closes, "Okay" asks.
        screens = ScreenVoices().apply { register(ScreenVoices.TRAIN, RouteKit.trainVoice(null)) }
        assertEquals(Destination.HEALTH_DAY, RouteKit.router(llm, screens).route(RouteKit.input("Stretch", RouteKit.train)).decision.destination)
        assertEquals(RouteMode.ASK, RouteKit.router(llm, screens).route(RouteKit.input("Okay", RouteKit.train)).mode)
        assertEquals(0, llm.calls)
    }

    @Test fun okay_on_a_session_day_closes_the_warm_up_first_and_with_an_exercise_open_logs_its_set() = runTest {
        val screens = ScreenVoices().apply { register(ScreenVoices.TRAIN, RouteKit.trainVoice(RouteKit.plan(session = true))) }
        val r = RouteKit.router(null, screens).route(RouteKit.input("okay", RouteKit.train))
        assertEquals("warmup", (r.decision.output.payload["item"] as JsonPrimitive).content)
        val open = ScreenVoices().apply {
            register(ScreenVoices.TRAIN, RouteKit.trainVoice(RouteKit.plan(session = true), open = "db_press"))
        }
        val s = RouteKit.router(null, open).route(RouteKit.input("done", RouteKit.train))
        assertEquals(Destination.HEALTH_SET, s.decision.destination)
        assertTrue(s.decision.complete)
        assertEquals(RouteMode.AUTO, s.mode)
    }

    @Test fun with_no_model_on_disk_the_rules_still_make_a_card() = runTest {
        val router = RouteKit.router(null)
        val task = router.route(RouteKit.input("remind me to call the accountant tomorrow"))
        assertEquals(Destination.TASK, task.decision.destination)
        assertEquals(RouteMode.AUTO, task.mode)
        val other = router.route(RouteKit.input("the thing about the left knee"))
        assertEquals(Destination.UNCLEAR, other.decision.destination)
        assertEquals(RulesRouter.ASK_NO_MODEL, other.decision.output.ask)
        assertEquals(RouteMode.ASK, other.mode)
    }

    @Test fun invalid_model_output_low_confidence_and_unclear_each_ask() = runTest {
        val replies = listOf(
            "sure, I think it is a task",
            RouteKit.gemmaJson("task", 0.45, """{"title":"Call the bank","due":null,"notes":null}"""),
            RouteKit.gemmaJson("unclear", 0.9, ask = "Which one?"),
            RouteKit.gemmaJson("note", 0.95, """{"text":"x"}"""),
        )
        for (reply in replies) {
            val llm = RouteKit.FakeLlm(reply)
            val r = RouteKit.router(llm).route(RouteKit.input("the bank thing"))
            assertEquals(reply, RouteMode.ASK, r.mode)
            assertEquals(1, llm.calls)
            assertEquals(RouterName.GEMMA, r.decision.router)
            // Unclear and invalid output carry an ask line; a low-confidence route asks with the card's line.
            assertTrue(r.decision.destination == Destination.UNCLEAR || r.decision.output.confidence < 0.5)
            if (r.decision.destination == Destination.UNCLEAR) assertTrue(r.decision.output.ask!!.isNotBlank())
        }
    }

    @Test fun confidence_point_six_waits_for_a_tap() = runTest {
        val llm = RouteKit.FakeLlm(RouteKit.gemmaJson("task", 0.6, """{"title":"Call the bank","due":null,"notes":null}"""))
        val r = RouteKit.router(llm).route(RouteKit.input("the bank thing"))
        assertEquals(Destination.TASK, r.decision.destination)
        assertEquals(RouteMode.TAP, r.mode)
    }

    @Test fun the_decision_rule() {
        val c = RouteKit.config
        fun out(d: String, conf: Double) = Router.output(d, null, JsonObject(emptyMap()), conf, null)
        assertEquals(RouteMode.AUTO, Router.modeOf(out(Destination.TASK, 0.8), true, c))
        assertEquals(RouteMode.TAP, Router.modeOf(out(Destination.TASK, 0.79), true, c))
        assertEquals(RouteMode.TAP, Router.modeOf(out(Destination.TASK, 0.5), true, c))
        assertEquals(RouteMode.ASK, Router.modeOf(out(Destination.TASK, 0.49), true, c))
        assertEquals(RouteMode.TAP, Router.modeOf(out(Destination.TASK, 0.95), false, c))
        assertEquals(RouteMode.ASK, Router.modeOf(out(Destination.UNCLEAR, 0.95), true, c))
        // health_note is always tap; a destination served as tap never auto-files.
        assertEquals(RouteMode.TAP, Router.modeOf(out(Destination.HEALTH_NOTE, 0.99), true, c))
        assertEquals(RouteMode.TAP, Router.modeOf(out(Destination.TASK, 0.99), true, RouteKit.configWith(Destination.TASK, RouteMode.TAP)))
    }

    @Test fun a_dictation_never_reaches_the_model() = runTest {
        val llm = RouteKit.FakeLlm(RouteKit.gemmaJson("task", 0.99, """{"title":"x"}"""))
        val router = RouteKit.router(llm)
        val named = router.route(RouteKit.input("so for the brain I want the floor page to load faster", kind = UtteranceKind.DICTATION))
        assertEquals(Destination.PROJECT_DICTATION, named.decision.destination)
        assertEquals("bigbrain", named.decision.output.projectId)
        val unnamed = router.route(RouteKit.input("so I want the page to load faster", kind = UtteranceKind.DICTATION))
        assertEquals(RouteMode.ASK, unnamed.mode)
        assertEquals(RulesRouter.ASK_WHICH_DICTATION, unnamed.decision.output.ask)
        assertEquals(0, llm.calls)
    }

    @Test fun a_dictation_skips_the_screen_handler_even_when_its_opening_reads_as_a_set() = runTest {
        var asked = 0
        val train = RouteKit.trainVoice(RouteKit.plan(session = true))
        val screens = ScreenVoices().apply { register(ScreenVoices.TRAIN, ScreenVoice { asked++; train.route(it) }) }
        val router = RouteKit.router(RouteKit.FakeLlm("{}"), screens)
        val named = router.route(RouteKit.input(
            "dumbbell press 25 pounds 8 reps 2 left, and for the brain I want the floor page to load faster",
            RouteKit.train, kind = UtteranceKind.DICTATION))
        assertEquals(0, asked)
        assertEquals(Destination.PROJECT_DICTATION, named.decision.destination)
        assertEquals("bigbrain", named.decision.output.projectId)
        // No project said: it asks for the project, never a Health set or a task.
        val unnamed = router.route(RouteKit.input("dumbbell press 25 pounds 8 reps 2 left", RouteKit.train, kind = UtteranceKind.DICTATION))
        assertEquals(RouteMode.ASK, unnamed.mode)
        assertEquals(RulesRouter.ASK_WHICH_DICTATION, unnamed.decision.output.ask)
        val task = router.route(RouteKit.input("remind me to say this is long", kind = UtteranceKind.DICTATION))
        assertEquals(RulesRouter.ASK_WHICH_DICTATION, task.decision.output.ask)
        assertEquals(0, asked)
    }

    @Test fun a_screen_handler_comes_before_the_rules() = runTest {
        val screens = ScreenVoices()
        val mine = ScreenVoice { RulesRouter.ask(RouterName.SCREEN, "mine") }
        screens.register(ScreenVoices.FLOOR, mine)
        val r = RouteKit.router(null, screens).route(RouteKit.input("remind me to call mom", RouteKit.floor))
        assertEquals("mine", r.decision.output.ask)
        screens.unregister(ScreenVoices.FLOOR, mine)
        assertEquals(Destination.TASK, RouteKit.router(null, screens).route(RouteKit.input("remind me to call mom", RouteKit.floor)).decision.destination)
        assertNull(ScreenVoices().forScreen(RouteKit.train))
    }

    @Test fun the_model_gets_a_free_form_set_in_one_call() = runTest {
        val llm = RouteKit.FakeLlm(RouteKit.gemmaJson("health_set", 0.9,
            """{"exercise":"trap bar","sets":null,"reps":7,"load_value":105,"unit":"kg","rir":2}"""))
        // One measure only: the strict grammar leaves it, and the model reads it in one call.
        val m = RouteKit.router(llm).route(RouteKit.input("finished my trap bar work, seven reps on the heavy one"))
        assertEquals(1, llm.calls)
        assertEquals(RouterName.GEMMA, m.decision.router)
        assertEquals(Destination.HEALTH_SET, m.decision.destination)
        val p = m.decision.output.payload
        assertEquals("trap_bar_deadlift", (p["exercise_id"] as JsonPrimitive).content)
        assertTrue(m.decision.complete)
        assertEquals(RouteMode.AUTO, m.mode)
    }
}
