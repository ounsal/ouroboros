package com.ouroboros.ring.health

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Outcome of one POST, already sorted by the contract's response table. */
sealed class PostResult {
    /** 200: the only result that advances a token or cursor. */
    data class Ok(val body: String) : PostResult()
    /** 401: stop the run, set last_error. */
    data object Unauthorized : PostResult()
    /** 411: should never happen with a fixed-length body. */
    data object LengthRequired : PostResult()
    /** 413: halve the batch and retry. */
    data object TooLarge : PostResult()
    /** 422 or another 4xx: do not advance, set last_error, retry next period. */
    data class Invalid(val code: Int, val detail: String) : PostResult()
    /** 5xx: WorkManager retry with backoff. */
    data class ServerError(val code: Int) : PostResult()
    /** Network or tailnet down: WorkManager retry with backoff. */
    data class NetworkError(val message: String) : PostResult()
    /** No URL or token configured on the phone. */
    data class NotConfigured(val message: String) : PostResult()
}

fun interface IntakePoster {
    suspend fun post(body: ByteArray): PostResult
}

/**
 * HttpURLConnection POST of one hc-intake/1 batch. Fixed-length body (so
 * Content-Length is always sent), no compression, 30 s timeouts. The token
 * is never logged.
 */
class IntakeClient(
    private val baseUrl: suspend () -> String,
    private val token: suspend () -> String,
    private val timeoutMs: Int = 30_000,
) : IntakePoster {

    override suspend fun post(body: ByteArray): PostResult {
        val base = baseUrl().trim()
        val bearer = token().trim()
        if (base.isEmpty()) return PostResult.NotConfigured("intake URL not set")
        if (bearer.isEmpty()) return PostResult.NotConfigured("intake token not set")
        val url = batchUrl(base)
        return withContext(Dispatchers.IO) { send(url, bearer, body) }
    }

    private fun send(url: String, bearer: String, body: ByteArray): PostResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                useCaches = false
                instanceFollowRedirects = false
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("Authorization", "Bearer $bearer")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "identity")
            }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val text = readBody(conn, code)
            classify(code, text)
        } catch (e: IOException) {
            PostResult.NetworkError("${e.javaClass.simpleName}: ${e.message ?: ""}".trim())
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.use { s -> s.readBytes().decodeToString().take(MAX_ERROR_CHARS) } ?: ""
    }

    companion object {
        private const val MAX_ERROR_CHARS = 64 * 1024

        /** Accepts a bare base (http://host:port) or the full batch URL. */
        fun batchUrl(base: String): String {
            val b = base.trim().trimEnd('/')
            return if (b.endsWith(HcContract.BATCH_PATH)) b else b + HcContract.BATCH_PATH
        }

        fun classify(code: Int, body: String): PostResult = when {
            code == 200 -> PostResult.Ok(body)
            code == 401 -> PostResult.Unauthorized
            code == 411 -> PostResult.LengthRequired
            code == 413 -> PostResult.TooLarge
            code >= 500 -> PostResult.ServerError(code)
            else -> PostResult.Invalid(code, body.take(300))
        }
    }
}
