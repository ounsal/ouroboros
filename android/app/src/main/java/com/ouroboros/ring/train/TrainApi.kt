package com.ouroboros.ring.train

import com.ouroboros.ring.health.HcContract
import com.ouroboros.ring.health.IntakeClient
import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** The four training routes, as the repo sees them. Tests use a fake. */
interface TrainApi {
    suspend fun today(date: String, start: Boolean = false): PostResult
    suspend fun postSets(body: SetsBody): PostResult
    suspend fun postCompliance(body: ComplianceBody): PostResult
}

/**
 * HttpURLConnection client for /training/... on the reader's service. It
 * uses the reader's base URL and token accessors (HealthSyncPrefs
 * effectiveUrl / effectiveToken) and its response classification, so there
 * is no second HTTP library and no second token store. The token is never
 * logged.
 */
class TrainHttpApi(
    private val baseUrl: suspend () -> String,
    private val token: suspend () -> String,
    private val timeoutMs: Int = 30_000,
) : TrainApi {

    override suspend fun today(date: String, start: Boolean): PostResult {
        val q = "date=" + URLEncoder.encode(date, "UTF-8") + if (start) "&start=1" else ""
        return call("GET", "/training/today?$q", null)
    }

    override suspend fun postSets(body: SetsBody): PostResult =
        call("POST", "/training/sets", TrainJson.encodeToString(SetsBody.serializer(), body).encodeToByteArray())

    override suspend fun postCompliance(body: ComplianceBody): PostResult =
        call("POST", "/training/compliance", TrainJson.encodeToString(ComplianceBody.serializer(), body).encodeToByteArray())

    private suspend fun call(method: String, path: String, body: ByteArray?): PostResult {
        val base = baseUrl().trim()
        val bearer = token().trim()
        if (base.isEmpty()) return PostResult.NotConfigured("intake URL not set")
        if (bearer.isEmpty()) return PostResult.NotConfigured("intake token not set")
        val url = serviceRoot(base) + path
        return withContext(Dispatchers.IO) { send(method, url, bearer, body) }
    }

    private fun send(method: String, url: String, bearer: String, body: ByteArray?): PostResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Authorization", "Bearer $bearer")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "identity")
                if (body != null) {
                    doOutput = true
                    setFixedLengthStreamingMode(body.size)
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            if (body != null) conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { s -> s.readBytes().decodeToString() } ?: ""
            IntakeClient.classify(code, text)
        } catch (e: IOException) {
            PostResult.NetworkError("${e.javaClass.simpleName}: ${e.message ?: ""}".trim())
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        /**
         * The reader's setting may hold the bare base or the full batch URL.
         * The training routes hang off the same service root.
         */
        fun serviceRoot(base: String): String {
            val b = base.trim().trimEnd('/')
            return if (b.endsWith(HcContract.BATCH_PATH)) b.removeSuffix(HcContract.BATCH_PATH) else b
        }
    }
}
