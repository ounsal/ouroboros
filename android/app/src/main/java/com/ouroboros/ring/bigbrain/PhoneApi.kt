package com.ouroboros.ring.bigbrain

import com.ouroboros.ring.health.IntakeClient
import com.ouroboros.ring.health.PostResult
import com.ouroboros.ring.train.TrainHttpApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * The /phone routes on the health intake (CONTRACT section 4), as the
 * outbox sees them. Every answer is a [PostResult] sorted by
 * IntakeClient.classify, the same table the Health Connect reader and the
 * Train tab use. Tests use a fake.
 */
interface PhoneApi {
    suspend fun config(): PostResult
    suspend fun postUtterances(body: UtterancesPost): PostResult
    suspend fun utteranceStatus(utteranceId: String): PostResult
    suspend fun openAudio(body: AudioOpen): PostResult
    suspend fun putChunk(audioId: String, offset: Long, bytes: ByteArray): PostResult
    suspend fun audioState(audioId: String): PostResult
    suspend fun postDictation(body: DictationRequest): PostResult
}

/**
 * HttpURLConnection client for /phone/... on the intake. Base URL and token
 * come from the reader's accessors (HealthSyncPrefs effectiveUrl and
 * effectiveToken), so there is no second token store. Fixed-length bodies
 * (Content-Length is always sent). The token and bodies are never logged.
 */
class PhoneHttpApi(
    private val baseUrl: suspend () -> String,
    private val token: suspend () -> String,
    private val timeoutMs: Int = 30_000,
) : PhoneApi {

    override suspend fun config(): PostResult = call("GET", "/phone/config", null, null)

    override suspend fun postUtterances(body: UtterancesPost): PostResult =
        call("POST", "/phone/utterances", UtterancesPost.serializer().encodeContract(body).encodeToByteArray(), JSON)

    override suspend fun utteranceStatus(utteranceId: String): PostResult =
        call("GET", "/phone/utterances/" + seg(utteranceId), null, null)

    override suspend fun openAudio(body: AudioOpen): PostResult =
        call("POST", "/phone/audio", AudioOpen.serializer().encodeContract(body).encodeToByteArray(), JSON)

    override suspend fun putChunk(audioId: String, offset: Long, bytes: ByteArray): PostResult =
        call("PUT", "/phone/audio/" + seg(audioId) + "/chunk?offset=$offset", bytes, OCTET)

    override suspend fun audioState(audioId: String): PostResult =
        call("GET", "/phone/audio/" + seg(audioId), null, null)

    override suspend fun postDictation(body: DictationRequest): PostResult =
        call("POST", "/phone/dictations", DictationRequest.serializer().encodeContract(body).encodeToByteArray(), JSON)

    private suspend fun call(method: String, path: String, body: ByteArray?, contentType: String?): PostResult {
        val base = baseUrl().trim()
        val bearer = token().trim()
        if (base.isEmpty()) return PostResult.NotConfigured("intake URL not set")
        if (bearer.isEmpty()) return PostResult.NotConfigured("intake token not set")
        val url = TrainHttpApi.serviceRoot(base) + path
        return withContext(Dispatchers.IO) { send(method, url, bearer, body, contentType) }
    }

    private fun send(method: String, url: String, bearer: String, body: ByteArray?, contentType: String?): PostResult {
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
                    setRequestProperty("Content-Type", contentType ?: JSON)
                }
            }
            if (body != null) conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { s -> s.readBytes().decodeToString().take(MAX_BODY_CHARS) } ?: ""
            IntakeClient.classify(code, text)
        } catch (e: IOException) {
            PostResult.NetworkError("${e.javaClass.simpleName}: ${e.message ?: ""}".trim())
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        private const val JSON = "application/json"
        private const val OCTET = "application/octet-stream"
        private const val MAX_BODY_CHARS = 4 * 1024 * 1024

        private fun seg(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
