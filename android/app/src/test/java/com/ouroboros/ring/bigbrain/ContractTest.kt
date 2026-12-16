package com.ouroboros.ring.bigbrain

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigDecimal

/** Loads a CONTRACT fixture from src/test/resources/phone/contract. */
internal object Fixtures {
    val NAMES = listOf(
        "route_output_examples.json", "utterance_short_set.json", "utterance_task_reroute.json",
        "utterance_dictation.json", "error_response.json", "config_response.json",
        "utterances_post_request.json", "utterances_post_response.json", "utterance_status_response.json",
        "audio_open_request.json", "audio_state_response.json", "dictation_request.json",
        "dictation_note_request.json", "dictation_response.json", "door_task_call.json",
        "door_floor_list_call.json", "door_floor_act_call.json", "door_result_ok.json",
        "door_result_error.json", "floor_list_result.json",
    )

    fun text(name: String): String {
        val stream = Fixtures::class.java.classLoader!!.getResourceAsStream("phone/contract/$name")
            ?: error("missing fixture $name")
        return stream.use { it.readBytes().decodeToString() }
    }

    fun json(name: String): JsonElement = Json.parseToJsonElement(text(name))

    /** JSON equality with numbers compared by value (900 equals 900.0). */
    fun same(a: JsonElement, b: JsonElement): Boolean = when {
        a is JsonObject && b is JsonObject -> a.keys == b.keys && a.keys.all { same(a[it]!!, b[it]!!) }
        a is JsonArray && b is JsonArray -> a.size == b.size && a.indices.all { same(a[it], b[it]) }
        a is JsonNull || b is JsonNull -> a is JsonNull && b is JsonNull
        a is JsonPrimitive && b is JsonPrimitive -> when {
            a.isString || b.isString -> a.isString == b.isString && a.content == b.content
            else -> {
                val x = a.content.toBigDecimalOrNull()
                val y = b.content.toBigDecimalOrNull()
                if (x != null && y != null) x.compareTo(y) == 0 else a.content == b.content
            }
        }
        else -> false
    }

    fun assertSame(expected: JsonElement, actual: JsonElement, what: String) {
        if (!same(expected, actual)) fail("$what differs:\nexpected $expected\nactual   $actual")
    }
}

class ContractTest {

    /** Decode a fixture with [ser], re-encode it, and compare to the fixture's JSON. */
    private fun <T> roundTrip(name: String, ser: KSerializer<T>): T {
        val decoded = ser.decodeContract(Fixtures.text(name)) ?: run { fail("$name does not decode"); error("") }
        val again = Json.parseToJsonElement(ser.encodeContract(decoded))
        Fixtures.assertSame(Fixtures.json(name), again, name)
        return decoded
    }

    @Test
    fun everyFixtureIsPresentAndHasATest() {
        for (n in Fixtures.NAMES) assertTrue(n, Fixtures.text(n).isNotBlank())
        assertEquals(20, Fixtures.NAMES.size)
    }

    @Test
    fun routeOutputExamplesRoundTrip() {
        val list = roundTrip("route_output_examples.json", ListSerializer(RouteOutput.serializer()))
        assertEquals(7, list.size)
        assertEquals(
            listOf(
                "health_set",
                "health_session_repeat",
                "task",
                "project_dictation",
                "project_note",
                "floor_action",
                "unclear",
            ),
            list.map { it.destination },
        )
        list.forEach { assertTrue(it.destination in Destination.ALL); assertEquals(SCHEMA_ROUTE, it.schema) }
        assertEquals("A", list[1].payload["session_letter"]!!.jsonPrimitive.content)
        assertEquals("2026-12-11", list[1].payload["local_date"]!!.jsonPrimitive.content)
        assertEquals("Is that a note for a project, or a task?", list.last().ask)
    }

    @Test
    fun utteranceRecordsRoundTrip() {
        val set = roundTrip("utterance_short_set.json", Utterance.serializer())
        assertEquals(4, set.rev)
        assertEquals(RouterName.GRAMMAR, set.route.router)
        assertEquals(FiledState.LANDED, set.filed.state)
        assertEquals(262188L, set.audio!!.bytes)

        val task = roundTrip("utterance_task_reroute.json", Utterance.serializer())
        assertNull(task.audio)
        assertEquals(AudioReason.RECOGNIZER_ONLY, task.audioReason)
        assertEquals(CorrectionKind.REROUTE, task.correction.kind)
        assertEquals("project_note", task.correction.from!!.destination)
        assertEquals("phone:a2c4e6f8-1b3d-4f5a-8c7e-9d0b1a2c3e4f", task.filed.doorCallId)
        assertEquals(1, task.calls.size)

        val dict = roundTrip("utterance_dictation.json", Utterance.serializer())
        assertEquals(UtteranceKind.DICTATION, dict.kind)
        assertEquals(FiledState.SENT, dict.filed.state)
        assertEquals("bigbrain", dict.final!!.projectId)
    }

    @Test
    fun routeShapesRoundTrip() {
        val err = roundTrip("error_response.json", ErrorResponse.serializer())
        assertEquals("unknown project", err.error)
        val cfg = roundTrip("config_response.json", PhoneConfig.serializer())
        assertEquals(0.8, cfg.thresholds.auto, 0.0)
        assertEquals(1_048_576L, cfg.chunkBytes)
        assertEquals(RouteMode.TAP, cfg.modeOf(Destination.HEALTH_NOTE))
        assertEquals(RouteMode.AUTO, cfg.modeOf(Destination.HEALTH_SESSION_REPEAT))
        assertEquals(RouteMode.AUTO, cfg.modeOf(Destination.TASK))
        assertEquals(listOf("big brain", "the brain"), cfg.projects.first().aliases)

        val post = roundTrip("utterances_post_request.json", UtterancesPost.serializer())
        assertEquals(1, post.records.size)
        val rec = Utterance.serializer().decodeContract(post.records[0].toString())
        assertNotNull("the posted record is a phone-utterance/1", rec)
        assertTrue(rec!!.test)
        assertNull(rec.final)

        val resp = roundTrip("utterances_post_response.json", UtterancesPostResponse.serializer())
        assertEquals(1, resp.stored)

        val status = roundTrip("utterance_status_response.json", UtteranceStatus.serializer())
        assertEquals(listOf("a1b2c3d4", "0f9e8d7c"), status.dictation!!.requestIds)
        assertTrue(status.dictation!!.finished)

        val open = roundTrip("audio_open_request.json", AudioOpen.serializer())
        assertEquals(28_800_044L, open.bytes)
        val st = roundTrip("audio_state_response.json", AudioState.serializer())
        assertEquals(3_145_728L, st.received)

        val d = roundTrip("dictation_request.json", DictationRequest.serializer())
        assertNull(d.text); assertNull(d.wantsRequests)
        val n = roundTrip("dictation_note_request.json", DictationRequest.serializer())
        assertEquals("note", n.kind); assertNull(n.audioId); assertEquals(false, n.wantsRequests)
        val dr = roundTrip("dictation_response.json", DictationResponse.serializer())
        assertEquals("queued", dr.state)
    }

    @Test
    fun doorShapesRoundTrip() {
        val call = roundTrip("door_task_call.json", McpRequest.serializer())
        assertEquals("task_create", call.params.name)
        roundTrip("door_floor_list_call.json", McpRequest.serializer())
        val act = roundTrip("door_floor_act_call.json", McpRequest.serializer())
        assertEquals("spec:physics-verifier", act.params.arguments["target"]!!.jsonPrimitive.content)

        val ok = roundTrip("door_result_ok.json", McpResponse.serializer())
        assertEquals(false, ok.result!!.isError)
        val bad = roundTrip("door_result_error.json", McpResponse.serializer())
        assertEquals(true, bad.result!!.isError)

        val floor = roundTrip("floor_list_result.json", FloorList.serializer())
        assertEquals(1, floor.items.size)
        assertEquals(listOf("approve", "hold"), floor.items[0].actions.map { it.action })
        assertTrue(floor.items[0].actions[1].noteRequired)
    }

    @Test
    fun aRecordLackingARequiredKeyIsRefused() {
        val full = Fixtures.json("utterance_short_set.json").jsonObject
        for (key in listOf("utterance_id", "rev", "transcript", "route", "filed", "shown", "audio")) {
            val cut = JsonObject(full - key)
            assertNull("record without $key must not decode", Utterance.serializer().decodeContract(cut.toString()))
        }
        // Unknown keys are ignored.
        val extra = JsonObject(full + ("later_key" to JsonPrimitive(1)))
        assertNotNull(Utterance.serializer().decodeContract(extra.toString()))
    }

    @Test
    fun defaultConfigCarriesTheContractNumbers() {
        val d = PhoneConfig.DEFAULT
        val served = PhoneConfig.serializer().decodeContract(Fixtures.text("config_response.json"))!!
        assertEquals(served.thresholds, d.thresholds)
        assertEquals(served.undoWindowS, d.undoWindowS)
        assertEquals(served.dictationMinS, d.dictationMinS)
        assertEquals(served.chunkBytes, d.chunkBytes)
        assertEquals(served.maxAudioBytes, d.maxAudioBytes)
        assertEquals(served.destinations, d.destinations)
        assertTrue(d.projects.isEmpty())
    }

    @Test
    fun numberCompareIsByValue() {
        assertTrue(Fixtures.same(JsonPrimitive(900), JsonPrimitive(900.0)))
        assertTrue(!Fixtures.same(JsonPrimitive("900"), JsonPrimitive(900)))
        assertEquals(0, BigDecimal("0.80").compareTo(BigDecimal("0.8")))
    }
}
