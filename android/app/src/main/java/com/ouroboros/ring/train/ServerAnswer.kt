package com.ouroboros.ring.train

import com.ouroboros.ring.health.PostResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The error body of a training route: {"error": code, "detail": one line}.
 * Read leniently, because the 400 bodies of the service carry no detail.
 */
data class ServerRefusal(
    val code: String,
    val detail: String?,
    val suggestedEffectiveFrom: String? = null,
)

/** What an answer of a training route means, in one place for every screen, and how it reads in plain words. */
object ServerAnswer {
    const val NO_PROFILE = "no_profile"
    const val UNKNOWN_PROPOSAL = "unknown_proposal"
    const val STALE_BASE = "stale_base"
    const val TODAY_STARTED = "today_started"
    const val PROPOSAL_INVALID = "proposal_invalid"
    const val PROPOSAL_CONFIRMED = "proposal_confirmed"
    const val PROPOSAL_SUPERSEDED = "proposal_superseded"
    const val PROPOSAL_DISCARDED = "proposal_discarded"
    const val REPEAT_ID_CONFLICT = "repeat_id_conflict"
    const val UNKNOWN_REPEAT = "unknown_repeat"
    const val FUTURE_DATE = "future_date"

    /** The codes that answer a request for good; any other 4xx without the service's own body is no answer. */
    val REFUSED = setOf(400, 409, 422)

    private const val DETAIL_MAX = 300

    /** The service's own error body, or null when there is none (a missing route, a proxy page). */
    fun refusal(res: PostResult): ServerRefusal? {
        if (res !is PostResult.Invalid) return null
        val body = runCatching { TrainJson.parseToJsonElement(res.detail) }.getOrNull() as? JsonObject ?: return null
        fun text(key: String) = (body[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return ServerRefusal(text("error") ?: return null, text("detail"), text("suggested_effective_from"))
    }

    /**
     * The request was turned away before any training code read it (token,
     * length, no such route, nothing set on the phone). Nothing was stored, and
     * the same request goes through once that is put right.
     */
    fun notThrough(res: PostResult): Boolean = when (res) {
        PostResult.Unauthorized, PostResult.LengthRequired, is PostResult.NotConfigured -> true
        is PostResult.Invalid -> res.code !in 200..299 && res.code !in REFUSED && refusal(res) == null
        else -> false
    }

    /** The server read the request and refused it: the same body is refused again. */
    fun refusedForGood(res: PostResult): Boolean =
        res is PostResult.TooLarge || (res is PostResult.Invalid && res.code !in 200..299 && !notThrough(res))

    /** Why it did not work: one or two plain sentences, the server's own whenever it sent one he can use. */
    fun why(res: PostResult): String = when (res) {
        is PostResult.Ok -> UNREADABLE
        PostResult.Unauthorized -> "The server refused this phone's intake token. Check it in Settings."
        PostResult.LengthRequired -> "The server does not take requests the way this phone sends them (411)."
        PostResult.TooLarge -> "It is too large for the server (413)."
        is PostResult.ServerError -> "The server had a problem (${res.code})."
        is PostResult.NetworkError -> "The server could not be reached. Check the connection."
        is PostResult.NotConfigured -> "The intake URL or token is not set on this phone. Set it in Settings."
        is PostResult.Invalid -> whyInvalid(res)
    }

    private fun whyInvalid(res: PostResult.Invalid): String {
        val said = refusal(res)
        return when {
            said?.code == NO_PROFILE ->
                "No training profile is stored on the server yet. It has to be set up there before the phone can change it."
            said?.code == REPEAT_ID_CONFLICT -> "The server already has another session under this log's number. Sending it again gives it a new one."
            said?.detail != null -> sentence(said.detail)
            said != null -> sentence("The server refused it: ${said.code}")
            res.code in 200..299 -> UNREADABLE
            res.code == 404 || res.code == 405 -> "The server does not have this feature yet (${res.code})."
            else -> "The server refused it without saying why (${res.code})."
        }
    }

    /** [text] with a capital first letter and one closing mark. */
    fun sentence(text: String): String {
        val t = text.trim().take(DETAIL_MAX).replaceFirstChar { it.uppercaseChar() }
        return if (t.endsWith("?") || t.endsWith("!")) t else t.trimEnd('.') + "."
    }

    private const val UNREADABLE = "The server's answer could not be read."
}
