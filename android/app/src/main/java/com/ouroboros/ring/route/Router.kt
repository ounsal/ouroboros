package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.ModelCall
import com.ouroboros.ring.bigbrain.PhoneConfig
import com.ouroboros.ring.bigbrain.ProjectEntry
import com.ouroboros.ring.bigbrain.RouteMode
import com.ouroboros.ring.bigbrain.RouteOutput
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.bigbrain.Screen
import com.ouroboros.ring.bigbrain.UtteranceKind
import com.ouroboros.ring.capture.ScreenVoices
import com.ouroboros.ring.train.SetGrammar
import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/** What the router reads: the words, the screen in view, the served config and the day. */
data class RouteInput(
    val transcript: String,
    val screen: Screen,
    val kind: String = UtteranceKind.SHORT,
    val config: PhoneConfig = PhoneConfig.DEFAULT,
    val today: LocalDate,
    /** The Floor card he has selected, as item words (its title), else null. */
    val selectedFloorItem: String? = null,
    /** The selected Floor card's key (item id): a press with a card selected acts on this card only. */
    val selectedFloorKey: String? = null,
)

/**
 * One router step's answer: a phone-route/1 object plus what the record
 * keeps about how it was made. [complete] says whether the payload can be
 * filed as it stands (CONTRACT section 2, decision rule).
 */
data class RouteDecision(
    val router: String,
    val output: RouteOutput,
    val complete: Boolean,
    val model: String? = null,
    val promptSha: String? = null,
    val raw: String? = null,
    val calls: List<ModelCall> = emptyList(),
) {
    val destination: String get() = output.destination
}

/** The decision and the mode the phone gives it, with the time routing took. */
data class Routed(val decision: RouteDecision, val mode: String, val latencyMs: Long)

/**
 * The on-device router (plan bigbrain-app, D11). Order:
 *
 *  1. the screen handler of the screen in view (the Train tab registers one:
 *     its commands and SetGrammar; the Floor tab one in S7);
 *  2. exact-phrase rules (`dictation for`, `note for`, `task`, `remind me to`,
 *     Floor verbs on a selected card);
 *  3. the set grammar on every screen (a set or day phrase needs no model);
 *  4. one Gemma call returning phone-route/1 with the shortlist of
 *     [ProjectShortlist] in the prompt.
 *
 * Without E4B on disk ([gemma] answers null) the deterministic steps run
 * alone and anything else is asked back. A dictation skips every step above:
 * it never reaches a screen handler, a task rule, the set grammar or the
 * model. Its destination is a project dictation, and the rules find the
 * project or ask for it.
 */
class Router(
    private val screens: ScreenVoices,
    private val rules: RulesRouter,
    private val gemma: () -> GemmaRouter?,
    private val grammarContext: () -> SetGrammar.Context,
    private val recentProjects: () -> List<String> = { emptyList() },
    private val clock: () -> Instant = { Instant.now() },
) {
    suspend fun route(input: RouteInput): Routed {
        val t0 = clock()
        val d = decide(input)
        val latency = Duration.between(t0, clock()).toMillis().coerceAtLeast(0)
        return Routed(d, modeOf(d.output, d.complete, input.config), latency)
    }

    private suspend fun decide(input: RouteInput): RouteDecision {
        if (input.transcript.isBlank()) {
            return if (input.kind == UtteranceKind.DICTATION) rules.dictationProjectAsk(input)
            else RulesRouter.ask(RouterName.RULES, RulesRouter.ASK_NO_WORDS)
        }
        // A dictation (over dictation_min_s, or opened with the dictation phrase) is a dictation:
        // no screen handler, task or set rule reads its opening words (finding 10).
        if (input.kind == UtteranceKind.DICTATION) return rules.dictation(input)
        // A short clip that opens a dictation ended because the short session ended: it holds only the
        // opening, so it is never filed as a dictation; one line asks (round 3, finding 4).
        if (RulesRouter.isDictationOpening(input.transcript)) return RulesRouter.ask(RouterName.RULES, RulesRouter.ASK_DICTATION_CUT, 0.3)
        screens.forScreen(input.screen)?.route(input)?.let { return it }
        rules.route(input)?.let { return it }
        val ctx = grammarContext()
        rules.grammar(input, ctx)?.let { return it }
        val g = gemma() ?: return RulesRouter.ask(RouterName.RULES, RulesRouter.ASK_NO_MODEL)
        val shortlist = ProjectShortlist.build(input.transcript, input.config.projects, recentProjects())
        return g.route(input, shortlist, ctx)
    }

    companion object {
        /**
         * The decision rule of CONTRACT section 2: below the tap threshold,
         * unclear or invalid output asks; at or over the auto threshold with a
         * complete payload and a destination served as auto files with undo;
         * everything else waits for his tap.
         */
        fun modeOf(output: RouteOutput, complete: Boolean, config: PhoneConfig): String = when {
            output.destination == Destination.UNCLEAR || output.destination !in Destination.ALL -> RouteMode.ASK
            output.confidence < config.thresholds.tap -> RouteMode.ASK
            output.confidence >= config.thresholds.auto && complete &&
                config.modeOf(output.destination) == RouteMode.AUTO -> RouteMode.AUTO
            else -> RouteMode.TAP
        }

        /** Projects named in [payload]-free outputs must be served; used by the steps. */
        fun served(projectId: String?, projects: List<ProjectEntry>): Boolean =
            projectId != null && projects.any { it.projectId == projectId }

        internal fun output(destination: String, projectId: String?, payload: JsonObject, confidence: Double, ask: String?) =
            RouteOutput(
                destination = destination,
                projectId = projectId,
                payload = payload,
                confidence = confidence.coerceIn(0.0, 1.0),
                ask = ask?.trim()?.take(RulesRouter.ASK_MAX)?.ifBlank { null },
            )
    }
}
