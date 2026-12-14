package com.ouroboros.ring.bigbrain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

/**
 * Outcome of one door tools/call, sorted by the CONTRACT's result table (D7).
 */
sealed class DoorResult {
    /** HTTP 200 and the tool ran. [pending]: the door filed it for a second agent's approval. */
    data class Ok(val structured: JsonObject, val pending: Boolean = false) : DoorResult()
    /** The door or the tool refused, with its words. Final: the op fails. */
    data class ToolError(val words: String) : DoorResult()
    /** HTTP 401: the pass stops. */
    data object Unauthorized : DoorResult()
    /** No connection was made (DNS, refused, connect timeout): safe to retry. */
    data class NotSent(val reason: String) : DoorResult()
    /** The request left and no full answer came back: never retried by a pass. */
    data class Unconfirmed(val reason: String) : DoorResult()
    /** No door URL or token built into this APK. Nothing was sent. */
    data class NotConfigured(val reason: String) : DoorResult()
}

/** The door as the outbox and the tabs see it. Tests use a fake. */
interface DoorClient {
    /** [session] is the Mcp-Session-Id: `phone:<utterance_id>`, or `phone:floor` for a list refresh. */
    suspend fun call(tool: String, arguments: JsonObject, session: String): DoorResult
}

/**
 * MCP over HTTP to the door: one JSON-RPC tools/call per POST, the phone's
 * bearer, no Origin header (the gateway answers 403 to one), no initialize.
 * `Connection: close` keeps the HTTP stack from reusing a stale socket and
 * silently re-sending a POST (task_create has no idempotency key). The token
 * is never logged; neither is a body.
 */
class McpClient(
    private val url: () -> String,
    private val token: () -> String,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) : DoorClient {

    private val nextId = AtomicLong(1)

    override suspend fun call(tool: String, arguments: JsonObject, session: String): DoorResult {
        val u = url().trim()
        val bearer = token().trim()
        if (u.isEmpty()) return DoorResult.NotConfigured("no door URL in this build")
        if (bearer.isEmpty()) return DoorResult.NotConfigured("no door token in this build")
        val body = buildRequest(nextId.getAndIncrement(), tool, arguments).encodeToByteArray()
        return withContext(Dispatchers.IO) { send(u, bearer, session, body) }
    }

    private fun send(url: String, bearer: String, session: String, body: ByteArray): DoorResult {
        var conn: HttpURLConnection? = null
        try {
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    doOutput = true
                    useCaches = false
                    instanceFollowRedirects = false
                    setFixedLengthStreamingMode(body.size)
                    setRequestProperty("Authorization", "Bearer $bearer")
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("Connection", "close")
                    setRequestProperty("Mcp-Session-Id", sessionLabel(session))
                }
                conn.connect()
            } catch (e: IOException) {
                return DoorResult.NotSent(describe(e))
            }
            // Connected: from here on the request may have reached the door.
            return try {
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.use { s -> s.readBytes().decodeToString() } ?: ""
                classify(code, text)
            } catch (e: IOException) {
                DoorResult.Unconfirmed(describe(e))
            }
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        /** The exact JSON-RPC body of one tools/call (door_task_call.json is one of these). */
        fun buildRequest(id: Long, tool: String, arguments: JsonObject): String =
            McpRequest.serializer().encodeContract(McpRequest(id = id, params = McpParams(tool, arguments)))

        /** Mcp-Session-Id is at most 256 visible ASCII characters. */
        fun sessionLabel(session: String): String =
            session.filter { it in '!'..'~' }.take(256).ifEmpty { "phone" }

        fun sessionFor(utteranceId: String): String = "phone:$utteranceId"
        const val SESSION_FLOOR = "phone:floor"
        const val SESSION_SETTINGS = "phone:settings"

        private fun describe(e: IOException) = "${e.javaClass.simpleName}: ${e.message ?: ""}".trim().take(200)

        /**
         * The CONTRACT's mapping. A pending answer (a Floor start waiting for
         * the second agent) comes back from the door as isError true with
         * structuredContent {ok: false, pending: true, id, expires, action}
         * (door approval.py); it is checked first and maps to Ok(pending).
         * A 5xx is Unconfirmed: the gateway may have passed the call on.
         */
        fun classify(code: Int, body: String): DoorResult {
            when {
                code == 401 -> return DoorResult.Unauthorized
                code == 200 -> Unit
                code >= 500 -> return DoorResult.Unconfirmed("HTTP $code")
                else -> return DoorResult.ToolError("HTTP $code")
            }
            val resp = McpResponse.serializer().decodeContract(body)
                ?: return DoorResult.Unconfirmed("unreadable door answer")
            resp.error?.let { return DoorResult.ToolError(it.message.ifBlank { "JSON-RPC error ${it.code}" }) }
            val result = resp.result ?: return DoorResult.Unconfirmed("door answer without a result")
            val sc = result.structuredContent ?: JsonObject(emptyMap())
            val pending = (sc["pending"] as? JsonPrimitive)?.booleanOrNull == true
            if (pending) return DoorResult.Ok(sc, pending = true)
            val okFalse = (sc["ok"] as? JsonPrimitive)?.booleanOrNull == false
            if (result.isError || okFalse) {
                val words = (sc["error"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: result.content.firstNotNullOfOrNull { it.text?.takeIf { t -> t.isNotBlank() } }
                    ?: "the door refused the call"
                return DoorResult.ToolError(words.take(500))
            }
            return DoorResult.Ok(sc)
        }
    }
}
