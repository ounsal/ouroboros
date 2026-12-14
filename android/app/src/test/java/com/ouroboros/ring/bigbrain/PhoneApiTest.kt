package com.ouroboros.ring.bigbrain

import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneApiTest {

    private val http = FakeHttp()
    private val token = "dummy-intake-token"

    @After fun tearDown() = http.close()

    private fun api(base: String = http.url(""), tok: String = token) =
        PhoneHttpApi(baseUrl = { base }, token = { tok }, timeoutMs = 2_000)

    private fun last() = http.requests.last()

    @Test
    fun configIsAnAuthorizedGet() = runTest {
        http.handler = { FakeHttp.Action.Respond(200, Fixtures.text("config_response.json")) }
        val r = api().config()
        assertTrue(r is PostResult.Ok)
        val cfg = PhoneConfig.serializer().decodeContract((r as PostResult.Ok).body)
        assertEquals(10, cfg!!.undoWindowS)
        assertEquals("GET", last().method)
        assertEquals("/phone/config", last().path)
        assertEquals("Bearer $token", last().header("Authorization"))
        assertEquals(0, last().body.size)
    }

    @Test
    fun theReadersBatchUrlServesAsBase() = runTest {
        // HealthSyncPrefs may hold the full Health Connect batch URL; /phone hangs off the same root.
        api(base = http.url("/v1/hc/batch")).config()
        assertEquals("/phone/config", last().path)
    }

    @Test
    fun postUtterancesSendsTheContractBody() = runTest {
        http.handler = { FakeHttp.Action.Respond(200, Fixtures.text("utterances_post_response.json")) }
        val body = UtterancesPost.serializer().decodeContract(Fixtures.text("utterances_post_request.json"))!!
        val r = api().postUtterances(body)
        assertTrue(r is PostResult.Ok)
        assertEquals("POST", last().method)
        assertEquals("/phone/utterances", last().path)
        assertEquals("application/json", last().header("Content-Type"))
        assertEquals(last().body.size.toString(), last().header("Content-Length"))
        Fixtures.assertSame(Fixtures.json("utterances_post_request.json"), Json.parseToJsonElement(last().text), "utterances body")
    }

    @Test
    fun audioRoutes() = runTest {
        http.handler = { FakeHttp.Action.Respond(200, Fixtures.text("audio_state_response.json")) }
        val open = AudioOpen.serializer().decodeContract(Fixtures.text("audio_open_request.json"))!!
        assertTrue(api().openAudio(open) is PostResult.Ok)
        assertEquals("POST", last().method)
        assertEquals("/phone/audio", last().path)
        Fixtures.assertSame(Fixtures.json("audio_open_request.json"), Json.parseToJsonElement(last().text), "audio open body")

        val chunk = ByteArray(1000) { (it % 251).toByte() }
        assertTrue(api().putChunk(open.audioId, 3_145_728, chunk) is PostResult.Ok)
        assertEquals("PUT", last().method)
        assertEquals("/phone/audio/${open.audioId}/chunk", last().path)
        assertEquals("offset=3145728", last().query)
        assertEquals("application/octet-stream", last().header("Content-Type"))
        assertEquals("1000", last().header("Content-Length"))
        assertArrayEquals(chunk, last().body)

        assertTrue(api().audioState(open.audioId) is PostResult.Ok)
        assertEquals("GET", last().method)
        assertEquals("/phone/audio/${open.audioId}", last().path)
    }

    @Test
    fun dictationAndStatusRoutes() = runTest {
        http.handler = { req ->
            if (req.method == "POST") FakeHttp.Action.Respond(200, Fixtures.text("dictation_response.json"))
            else FakeHttp.Action.Respond(200, Fixtures.text("utterance_status_response.json"))
        }
        val d = DictationRequest.serializer().decodeContract(Fixtures.text("dictation_request.json"))!!
        assertTrue(api().postDictation(d) is PostResult.Ok)
        assertEquals("/phone/dictations", last().path)
        Fixtures.assertSame(Fixtures.json("dictation_request.json"), Json.parseToJsonElement(last().text), "dictation body")

        val r = api().utteranceStatus(d.utteranceId)
        assertEquals("GET", last().method)
        assertEquals("/phone/utterances/${d.utteranceId}", last().path)
        val st = UtteranceStatus.serializer().decodeContract((r as PostResult.Ok).body)
        assertEquals("filed", st!!.dictation!!.state)
    }

    @Test
    fun answersAreSortedLikeTheIntake() = runTest {
        http.handler = { FakeHttp.Action.Respond(401, """{"error":"unauthorized"}""") }
        assertEquals(PostResult.Unauthorized, api().config())

        http.handler = { FakeHttp.Action.Respond(409, """{"error":"wrong offset","received":2097152}""") }
        val r = api().putChunk("a", 0, ByteArray(4))
        assertTrue(r is PostResult.Invalid)
        r as PostResult.Invalid
        assertEquals(409, r.code)
        assertEquals(2_097_152L, ErrorResponse.serializer().decodeContract(r.detail)!!.received)

        http.handler = { FakeHttp.Action.Respond(422, Fixtures.text("error_response.json")) }
        assertEquals(422, (api().postDictation(
            DictationRequest.serializer().decodeContract(Fixtures.text("dictation_note_request.json"))!!,
        ) as PostResult.Invalid).code)

        http.handler = { FakeHttp.Action.Respond(503, "") }
        assertEquals(PostResult.ServerError(503), api().config())

        val off = PhoneHttpApi(baseUrl = { "http://127.0.0.1:${FakeHttp.closedPort()}" }, token = { token }, timeoutMs = 2_000)
        assertTrue(off.config() is PostResult.NetworkError)
    }

    @Test
    fun noTokenSendsNothing() = runTest {
        assertTrue(api(tok = "").config() is PostResult.NotConfigured)
        assertTrue(api(base = "").config() is PostResult.NotConfigured)
        assertEquals(0, http.requests.size)
    }
}
