package com.ouroboros.ring.bigbrain

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A scripted HTTP/1.1 server on the loopback, built on ServerSocket (the
 * JDK's HttpServer is not on the Android unit-test classpath). Records every
 * request; [handler] picks the answer.
 */
internal class FakeHttp : Closeable {
    class Req(val method: String, val target: String, val headers: Map<String, String>, val body: ByteArray) {
        val path: String get() = target.substringBefore('?')
        val query: String get() = target.substringAfter('?', "")
        fun header(name: String): String? = headers[name.lowercase()]
        val text: String get() = body.decodeToString()
    }

    sealed class Action {
        data class Respond(val code: Int, val body: String = "", val type: String = "application/json") : Action()
        /** Read the request, then never answer (the client's read timeout fires). */
        data object Hang : Action()
        /** Read the request, then close the socket with no answer. */
        data object Drop : Action()
    }

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val stop = CountDownLatch(1)
    val requests = CopyOnWriteArrayList<Req>()

    @Volatile var handler: (Req) -> Action = { Action.Respond(200, "{}") }

    val port: Int get() = server.localPort
    fun url(path: String) = "http://127.0.0.1:$port$path"

    init {
        Thread {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                Thread { serve(s) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun serve(s: Socket): Unit = s.use { sock ->
        val input = sock.getInputStream()
        val requestLine = readLine(input) ?: return@use
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return@use
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(body, off, len - off)
            if (n < 0) break
            off += n
        }
        val parts = requestLine.split(' ')
        val req = Req(parts[0], parts.getOrElse(1) { "/" }, headers, body)
        requests += req
        when (val a = handler(req)) {
            is Action.Respond -> {
                val bytes = a.body.encodeToByteArray()
                val head = "HTTP/1.1 ${a.code} X\r\nContent-Type: ${a.type}\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                sock.getOutputStream().apply { write(head.encodeToByteArray()); write(bytes); flush() }
            }
            Action.Hang -> { stop.await(10, TimeUnit.SECONDS) }
            Action.Drop -> Unit
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    override fun close() {
        stop.countDown()
        server.close()
    }

    companion object {
        /** A port nothing listens on: connect is refused. */
        fun closedPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    }
}

class McpClientTest {

    private val http = FakeHttp()
    private val token = "dummy-door-token"

    @After fun tearDown() = http.close()

    private fun client(url: String = http.url("/door/mcp"), tok: String = token, readMs: Int = 2_000) =
        McpClient(url = { url }, token = { tok }, connectTimeoutMs = 2_000, readTimeoutMs = readMs)

    private fun args(name: String): JsonObject =
        Fixtures.json(name).jsonObject["params"]!!.jsonObject["arguments"]!!.jsonObject

    @Test
    fun buildsTheExactRequestsOfTheFixtures() {
        Fixtures.assertSame(
            Fixtures.json("door_task_call.json"),
            Json.parseToJsonElement(McpClient.buildRequest(1, "task_create", args("door_task_call.json"))),
            "task_create call",
        )
        Fixtures.assertSame(
            Fixtures.json("door_floor_list_call.json"),
            Json.parseToJsonElement(McpClient.buildRequest(2, "floor_list", JsonObject(emptyMap()))),
            "floor_list call",
        )
        Fixtures.assertSame(
            Fixtures.json("door_floor_act_call.json"),
            Json.parseToJsonElement(McpClient.buildRequest(3, "floor_act", args("door_floor_act_call.json"))),
            "floor_act call",
        )
    }

    @Test
    fun okResultOverTheWireWithTheContractHeaders() = runTest {
        http.handler = { FakeHttp.Action.Respond(200, Fixtures.text("door_result_ok.json")) }
        val session = McpClient.sessionFor("a2c4e6f8-1b3d-4f5a-8c7e-9d0b1a2c3e4f")
        val r = client().call("task_create", args("door_task_call.json"), session)

        assertTrue(r is DoorResult.Ok)
        r as DoorResult.Ok
        assertEquals(false, r.pending)
        assertEquals("dGFzazE", r.structured["id"]!!.jsonPrimitive.content)

        assertEquals(1, http.requests.size)
        val req = http.requests[0]
        assertEquals("POST", req.method)
        assertEquals("/door/mcp", req.path)
        assertEquals("Bearer $token", req.header("Authorization"))
        assertEquals("application/json", req.header("Content-Type"))
        assertEquals("application/json", req.header("Accept"))
        assertEquals("phone:a2c4e6f8-1b3d-4f5a-8c7e-9d0b1a2c3e4f", req.header("Mcp-Session-Id"))
        assertNull("never an Origin header", req.header("Origin"))
        assertEquals(req.body.size.toString(), req.header("Content-Length"))
        // The first call of a client is id 1: the body is door_task_call.json exactly.
        Fixtures.assertSame(Fixtures.json("door_task_call.json"), Json.parseToJsonElement(req.text), "sent body")
    }

    @Test
    fun errorResultIsToolErrorWithTheDoorsWords() = runTest {
        http.handler = { FakeHttp.Action.Respond(200, Fixtures.text("door_result_error.json")) }
        val r = client().call("floor_act", args("door_floor_act_call.json"), McpClient.SESSION_FLOOR)
        assertEquals(DoorResult.ToolError("refused: that action is no longer offered for this item"), r)
    }

    @Test
    fun http401IsUnauthorized() = runTest {
        http.handler = { FakeHttp.Action.Respond(401, """{"error":"unauthorized"}""") }
        assertEquals(DoorResult.Unauthorized, client().call("door_whoami", JsonObject(emptyMap()), "phone:settings"))
    }

    @Test
    fun noConnectionIsNotSent() = runTest {
        val r = client(url = "http://127.0.0.1:${FakeHttp.closedPort()}/door/mcp")
            .call("task_create", args("door_task_call.json"), "phone:x")
        assertTrue("connect refused is NotSent, got $r", r is DoorResult.NotSent)
    }

    @Test
    fun readTimeoutAfterTheRequestLeftIsUnconfirmed() = runTest {
        http.handler = { FakeHttp.Action.Hang }
        val r = client(readMs = 300).call("task_create", args("door_task_call.json"), "phone:x")
        assertTrue("read timeout is Unconfirmed, got $r", r is DoorResult.Unconfirmed)
        assertEquals("sent exactly once, never re-sent by the HTTP stack", 1, http.requests.size)
    }

    @Test
    fun resetAfterTheRequestLeftIsUnconfirmed() = runTest {
        http.handler = { FakeHttp.Action.Drop }
        val r = client().call("task_create", args("door_task_call.json"), "phone:x")
        assertTrue("a dropped connection is Unconfirmed, got $r", r is DoorResult.Unconfirmed)
        assertEquals(1, http.requests.size)
    }

    @Test
    fun pendingAnswerOfTheDoorIsOkPending() {
        // The real shape of door approval.py: tool_error(message, pending=True, id, expires, action).
        val body = """{"jsonrpc": "2.0", "id": 3, "result": {"content": [{"type": "text", "text": "{\"action\": \"floor.door.start\", \"error\": \"pending: floor.door.start needs a second agent's approval; id p-1, expires 2026-12-15T09:00:00Z\", \"expires\": \"2026-12-15T09:00:00Z\", \"id\": \"p-1\", \"ok\": false, \"pending\": true}"}], "structuredContent": {"ok": false, "error": "pending: floor.door.start needs a second agent's approval; id p-1, expires 2026-12-15T09:00:00Z", "pending": true, "id": "p-1", "expires": "2026-12-15T09:00:00Z", "action": "floor.door.start"}, "isError": true}}"""
        val r = McpClient.classify(200, body)
        assertTrue(r is DoorResult.Ok)
        assertEquals(true, (r as DoorResult.Ok).pending)
        assertEquals("p-1", r.structured["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun otherAnswersMapToTheTable() {
        assertEquals(
            DoorResult.ToolError("Unknown tool: nope"),
            McpClient.classify(200, """{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"Unknown tool: nope"}}"""),
        )
        assertEquals(DoorResult.ToolError("HTTP 403"), McpClient.classify(403, ""))
        assertEquals(DoorResult.ToolError("HTTP 405"), McpClient.classify(405, ""))
        assertEquals(DoorResult.ToolError("HTTP 413"), McpClient.classify(413, ""))
        assertTrue(McpClient.classify(502, "") is DoorResult.Unconfirmed)
        assertTrue(McpClient.classify(200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"res") is DoorResult.Unconfirmed)
        // ok false without isError is still a refusal; the words fall back to the text content.
        val words = McpClient.classify(
            200, """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"no such item"}],"structuredContent":{"ok":false},"isError":false}}""",
        )
        assertEquals(DoorResult.ToolError("no such item"), words)
    }

    @Test
    fun noTokenSendsNothing() = runTest {
        val r = client(tok = "").call("door_whoami", JsonObject(emptyMap()), "phone:settings")
        assertTrue(r is DoorResult.NotConfigured)
        assertEquals(0, http.requests.size)
        val r2 = McpClient(url = { "" }, token = { token }).call("door_whoami", JsonObject(emptyMap()), "phone:settings")
        assertTrue(r2 is DoorResult.NotConfigured)
    }

    @Test
    fun sessionLabelIsVisibleAsciiAndShort() {
        assertEquals("phone:abc", McpClient.sessionLabel("phone:abc"))
        assertEquals(256, McpClient.sessionLabel("x".repeat(400)).length)
        assertEquals("phone:ab", McpClient.sessionLabel("phone: a\nb"))
    }
}
