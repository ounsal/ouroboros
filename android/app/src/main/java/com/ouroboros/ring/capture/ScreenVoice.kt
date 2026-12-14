package com.ouroboros.ring.capture

import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.bigbrain.Screen
import com.ouroboros.ring.route.RouteDecision
import com.ouroboros.ring.route.RouteInput
import com.ouroboros.ring.route.Router
import com.ouroboros.ring.route.RulesRouter
import com.ouroboros.ring.route.SetRoute
import com.ouroboros.ring.train.SetGrammar
import com.ouroboros.ring.train.SetValues
import com.ouroboros.ring.train.TrainEventRow
import com.ouroboros.ring.train.TrainToday
import com.ouroboros.ring.train.VoiceCommand
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * A screen's own reading of what he said, tried before the rules and the
 * model (plan bigbrain-app, D11). Null: not for this screen, the router goes on.
 */
fun interface ScreenVoice {
    suspend fun route(input: RouteInput): RouteDecision?
}

/**
 * The handlers of the screens on view. A tab registers while it is composed
 * and unregisters when it leaves. Keys are `tab` or `tab/detail`
 * (`health/train`, `floor`); a detail key wins over its tab key.
 */
class ScreenVoices {
    private val handlers = ConcurrentHashMap<String, ScreenVoice>()

    fun register(key: String, handler: ScreenVoice) { handlers[key] = handler }

    /** Removes [handler] only if it is still the one registered under [key]. */
    fun unregister(key: String, handler: ScreenVoice) { handlers.remove(key, handler) }

    fun forScreen(screen: Screen): ScreenVoice? =
        screen.detail?.let { handlers[key(screen.tab, it)] } ?: handlers[screen.tab]

    companion object {
        fun key(tab: String, detail: String? = null): String = if (detail == null) tab else "$tab/$detail"
        val TRAIN: String = key("health", "train")
        val FLOOR: String = key("floor")
    }
}

/**
 * What the Train tab shows when he speaks: today's plan, the open
 * exercise, the day items already closed (on the server or in the outbox),
 * the suggested next set of an exercise and the grammar context.
 */
data class TrainVoiceState(
    val today: TrainToday?,
    val openExerciseId: String?,
    val pendingEvents: List<TrainEventRow>,
    val suggested: (String) -> SetValues?,
    val grammar: SetGrammar.Context,
)

/**
 * The Train screen handler (plan bigbrain-app, D10): the tab's one-word
 * commands first, then SetGrammar against today's plan and the open card.
 *
 *  - `done`, `record`, `okay` and the rest of VoiceCommand: with an exercise
 *    open, its suggested next set; on the list, the first open day item
 *    (warm-up on a session day, then the stretch); with nothing open, one
 *    line asking.
 *  - `stretch` and `warm up`: that item done.
 *  - a set or a day phrase the grammar reads: health_set or health_day.
 *  - anything else: null, so the router tries the rules and the model. It
 *    never becomes a note behind his back.
 *
 * A complete set files with the 10-second undo through the same TrainRepo
 * write a confirm tap makes; an incomplete one opens the confirm card (the
 * controller and Filer do both). Plain Kotlin.
 */
class TrainScreenVoice(private val state: () -> TrainVoiceState) : ScreenVoice {

    override suspend fun route(input: RouteInput): RouteDecision? {
        val s = state()
        val text = input.transcript.trim()
        VoiceCommand.of(text)?.let { return command(it, text, s) }
        val read = SetRoute.read(text, s.grammar, strict = false) ?: return null
        return SetRoute.decision(RouterName.SCREEN, read, text, s.grammar)
    }

    private fun command(kind: VoiceCommand, said: String, s: TrainVoiceState): RouteDecision {
        val list = s.today
        val exercises = list?.exercises.orEmpty()
        val open = s.openExerciseId?.takeIf { id -> exercises.any { it.id == id } }
        if (kind == VoiceCommand.DONE && open != null) {
            val v = s.suggested(open) ?: SetValues(exerciseId = open)
            return RouteDecision(
                RouterName.SCREEN,
                Router.output(Destination.HEALTH_SET, null, SetRoute.payload(v, null, null, s.grammar), 1.0, null),
                complete = SetRoute.complete(v, s.grammar),
            )
        }
        fun closed(item: String) = s.pendingEvents.any { it.kind == "done" && it.item == item } ||
            list?.daily?.firstOrNull { it.item == item }?.status == "done"
        val item = when (kind) {
            VoiceCommand.STRETCH -> "stretch"
            VoiceCommand.WARMUP -> "warmup"
            VoiceCommand.DONE -> when {
                list == null -> null
                list.isSession && list.warmup.isNotEmpty() && !closed("warmup") -> "warmup"
                list.daily.any { it.item == "stretch" } && !closed("stretch") -> "stretch"
                else -> null
            }
        } ?: return RulesRouter.ask(RouterName.SCREEN, NOTHING_OPEN, 0.3)
        return RouteDecision(
            RouterName.SCREEN,
            Router.output(Destination.HEALTH_DAY, null, buildJsonObject {
                put("kind", "done")
                put("item", item)
                put("text", said)
            }, 1.0, null),
            complete = true,
        )
    }

    companion object {
        const val NOTHING_OPEN = "Nothing open to close. Open an exercise to log its set, or say what you did."
    }
}
