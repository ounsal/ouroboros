package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.Correction
import com.ouroboros.ring.bigbrain.CorrectionFrom
import com.ouroboros.ring.bigbrain.CorrectionKind
import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.Filed
import com.ouroboros.ring.bigbrain.FiledState
import com.ouroboros.ring.bigbrain.FiledVia
import com.ouroboros.ring.bigbrain.FinalRoute
import com.ouroboros.ring.bigbrain.RouteInfo
import com.ouroboros.ring.bigbrain.RouteMode
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.bigbrain.Utterance
import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.time.Instant

/** The states a route card shows (plan bigbrain-app, Notes; CONTRACT sections 2 and 3). */
enum class CardState {
    /** The transcript is stored; routing has not finished. */
    Heard,
    /** A confident route inside its undo window (10 seconds once the card is on screen). */
    Auto,
    /** A route that waits for his tap: middling confidence, an incomplete payload, or a destination served as tap. */
    NeedsTap,
    /** Unclear or low confidence: one line asking, and the chips. */
    Ask,
    /** Being filed: the window passed or he tapped, and no answer yet. */
    Filing,
    /** The destination holds it (or the GPU has it: sent, waiting for a second agent). */
    Landed,
    /** The door call left and no answer came back (D7): Retry. */
    Unconfirmed,
    /** Refused for good, with the words. */
    Failed,
    /** He undid a whole-session log that may have reached the server: its undo is queued and not confirmed yet. */
    Undoing,
    /** Cancelled before it left, or (a whole-session log) taken back on the server. */
    Undone,
}

/** What a card shows; built from the stored record and the controller's window deadline. */
data class CardView(
    val record: Utterance,
    val state: CardState,
    /** Whole seconds left in the undo window; null outside Auto. */
    val secondsLeft: Int?,
    val destination: String?,
    val projectId: String?,
    val askLine: String?,
    /** A correction made after the first item left the phone: that item stays where it went. */
    val firstItemStays: Boolean = false,
    /** A set that waits for the Train confirm card. */
    val onSetCard: Boolean = false,
    val dictationState: String? = null,
    val requestIds: List<String> = emptyList(),
    /** One line the card keeps showing (first filing may have landed, audio upload failed). */
    val note: String? = null,
    /** A whole-session log whose day already holds another session: filing it replaces that one. */
    val replaces: Boolean = false,
) {
    val utteranceId: String get() = record.utteranceId
    /** A whole-session log that left the undo window: Undo still takes it back, on the phone or on the server. */
    val canUndoSession: Boolean get() = (state == CardState.Filing || state == CardState.Landed) &&
        destination == Destination.HEALTH_SESSION_REPEAT && record.filed.via == FiledVia.TRAINING && record.filed.ref != null
    /** Undo on an Unconfirmed card drops the lost call; the card says it may have landed. */
    val canUndo: Boolean get() = state == CardState.Auto || state == CardState.NeedsTap || state == CardState.Ask ||
        state == CardState.Unconfirmed || canUndoSession
    /** The file button of a NeedsTap card. Replacing another session is permitted only by the button that says so. */
    val fileLabel: String get() = if (replaces) RouteCard.REPLACE_AND_FILE else RouteCard.FILE_IT
    /** A short clip with no words that may hold speech: Send to GPU or Drop. */
    val noWords: Boolean get() = state == CardState.Ask && record.route.output?.ask == RulesRouter.ASK_NO_WORDS
    /** The router failed (or the process died while routing): Re-route chips and Drop, never the placeholder. */
    val unrouted: Boolean get() = state == CardState.Ask && record.route.output?.ask == RouteCard.ASK_UNROUTED
    val canReroute: Boolean get() = state != CardState.Heard && state != CardState.Filing && state != CardState.Undoing
    val canConfirm: Boolean get() = state == CardState.NeedsTap
    val canRetry: Boolean get() = state == CardState.Unconfirmed
}

/**
 * The pure route card state machine. The record is the one truth: the
 * state is derived from it plus the undo deadline, and every change is a
 * function from record to record that the controller saves as a new rev
 * (CONTRACT section 3: a new rev at every change).
 */
object RouteCard {

    /** [undoing]: the server undo of the whole-session log this record names is queued (TrainRepo's outbox). */
    fun state(rec: Utterance, now: Instant, deadline: Instant?, undoing: Boolean = false): CardState {
        val f = rec.filed
        return when {
            f.state == FiledState.UNDONE -> CardState.Undone
            undoing -> CardState.Undoing
            f.state == FiledState.FAILED -> CardState.Failed
            f.state == FiledState.UNCONFIRMED -> CardState.Unconfirmed
            f.state == FiledState.LANDED || f.state == FiledState.SENT || f.state == FiledState.WAITING -> CardState.Landed
            rec.route.router == RouterName.NONE && rec.route.output == null -> CardState.Heard
            rec.final == null -> CardState.Ask
            // A training row is written when its window ends, so one that is queued is past its window, also
            // after a restart that lost the deadline: the 10 seconds never open again.
            f.via == FiledVia.TRAINING -> CardState.Filing
            isAutoRoute(rec) && (deadline == null || now.isBefore(deadline)) -> CardState.Auto
            f.via != FiledVia.NONE || isAutoRoute(rec) -> CardState.Filing
            else -> CardState.NeedsTap
        }
    }

    /** A confident route he has not changed: it files when its window ends. */
    fun isAutoRoute(rec: Utterance): Boolean =
        rec.route.mode == RouteMode.AUTO && rec.correction.kind == CorrectionKind.NONE && rec.final != null

    fun secondsLeft(now: Instant, deadline: Instant?): Int? {
        deadline ?: return null
        val ms = Duration.between(now, deadline).toMillis()
        return if (ms <= 0) 0 else ((ms + 999) / 1000).toInt()
    }

    fun view(
        rec: Utterance,
        now: Instant,
        deadline: Instant?,
        windowS: Int,
        firstItemStays: Boolean = false,
        dictationState: String? = null,
        requestIds: List<String> = emptyList(),
        note: String? = null,
        undoing: Boolean = false,
        replaces: Boolean = false,
    ): CardView {
        val st = state(rec, now, deadline, undoing)
        val dest = rec.final?.destination ?: rec.route.output?.destination
        return CardView(
            record = rec,
            state = st,
            secondsLeft = if (st == CardState.Auto) secondsLeft(now, deadline) ?: windowS else null,
            destination = dest,
            projectId = rec.final?.projectId ?: rec.route.output?.projectId,
            askLine = if (st == CardState.Ask) askLine(rec) else null,
            firstItemStays = firstItemStays,
            onSetCard = st == CardState.NeedsTap && dest == Destination.HEALTH_SET,
            dictationState = dictationState,
            requestIds = requestIds,
            note = note,
            replaces = replaces && st == CardState.NeedsTap,
        )
    }

    /** What an Undone card says: exactly what happened to the item, from the record's own words. */
    fun undoneLine(rec: Utterance, note: String? = null): String = when {
        note == MAY_HAVE_LANDED || rec.filed.error == MAY_HAVE_LANDED -> "Undone. The first filing may have landed."
        rec.filed.error == TAKEN_BACK -> "Undone. The logged session was taken back on the server."
        rec.filed.error == NOT_LOGGED -> "Undone. Nothing was logged."
        else -> "Undone. Nothing was sent."
    }

    /** The one line of an Ask card: the router's ask, else a plain question. */
    fun askLine(rec: Utterance): String =
        rec.route.output?.ask?.takeIf { it.isNotBlank() }
            ?: if (rec.route.output?.destination == Destination.FLOOR_ACTION) FLOOR_LATER else RulesRouter.ASK_UNCLEAR

    // ------------------------------------------------------------ transitions (record -> record)

    /** The router's answer: route block, model calls, and final (null when it asks). */
    fun routed(rec: Utterance, r: Routed, mode: String = r.mode): Utterance = rec.copy(
        route = RouteInfo(
            router = r.decision.router,
            model = r.decision.model,
            promptSha = r.decision.promptSha,
            output = r.decision.output,
            raw = r.decision.raw,
            latencyMs = r.latencyMs,
            mode = mode,
        ),
        calls = r.decision.calls,
        final = if (mode == RouteMode.ASK) null
            else FinalRoute(r.decision.output.destination, r.decision.output.projectId, r.decision.output.payload),
    )

    fun shown(rec: Utterance): Utterance? = if (rec.shown) null else rec.copy(shown = true)

    /** Undo: the record says undo and undone; [why] when something had left the phone before (see [undoneLine]). */
    fun undo(rec: Utterance, at: String, why: String? = null): Utterance = rec.copy(
        correction = Correction(CorrectionKind.UNDO, at, from(rec)),
        filed = Filed(FiledState.UNDONE, FiledVia.NONE, null, null, why, at),
    )

    /** He chose another destination (re-route) or answered an ask; filing starts over. */
    fun corrected(rec: Utterance, kind: String, destination: String, projectId: String?, payload: JsonObject, at: String): Utterance =
        rec.copy(
            correction = Correction(kind, at, from(rec)),
            final = FinalRoute(destination, projectId, payload),
            filed = Filed.PENDING_NONE,
        )

    fun filed(rec: Utterance, filed: Filed): Utterance? = if (rec.filed == filed) null else rec.copy(filed = filed)

    private fun from(rec: Utterance): CorrectionFrom? {
        val d = rec.final?.destination ?: rec.route.output?.destination ?: return null
        return CorrectionFrom(d, rec.final?.projectId ?: rec.route.output?.projectId)
    }

    /** Every destination a Re-route or an answer offers, in chip order. */
    val REROUTE_DESTINATIONS = listOf(
        Destination.TASK, Destination.PROJECT_NOTE, Destination.HEALTH_SET,
        Destination.HEALTH_SESSION_REPEAT, Destination.HEALTH_DAY,
        Destination.HEALTH_NOTE, Destination.PROJECT_DICTATION, Destination.FLOOR_ACTION,
    )

    /**
     * The destination chips of Re-route (or an ask card). The card's own
     * destination is left out, except a project note or a dictation: those
     * pick a project next, so the same kind moves him to another project (a
     * Pusula note becomes a Big Brain note, round 3, finding 5). A dictation
     * needs the recording.
     */
    fun rerouteChoices(current: String?, state: CardState, hasAudio: Boolean): List<String> =
        REROUTE_DESTINATIONS
            .filter { it != current || state == CardState.Ask || it == Destination.PROJECT_NOTE || it == Destination.PROJECT_DICTATION }
            .filter { it != Destination.PROJECT_DICTATION || hasAudio }

    const val FILE_IT = "File it"
    const val REPLACE_AND_FILE = "Replace and file"

    /** On the record and the card when a lost call was undone or re-routed (finding 11). */
    const val MAY_HAVE_LANDED = "first filing may have landed"

    /** On the record of an undone whole-session log: the server had it and took it back, or had refused it. */
    const val TAKEN_BACK = "taken back on the server"
    const val NOT_LOGGED = "nothing was logged"

    /** The ask line of a card whose routing failed (review round 2, finding 3). */
    const val ASK_UNROUTED = "Could not work out where this goes. Re-route or Drop."

    /** The ask line of a Floor action that matched no offered action (the resolver's own line is kept in memory). */
    const val FLOOR_LATER = "Which Floor card and action? Open the Floor tab and select the card."
}
