package com.ouroboros.ring.train

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The voice draft on disk (train_draft.json). Two halves:
 *
 *  - [DraftRecord.held]: transcripts written the moment speech recognition
 *    returns, before any parsing (grammar or Gemma), each with the parse id,
 *    time and outbox row id it will keep (VoiceIntake). Parsing removes a held
 *    transcript in the same write that stores its result, so a parse that is
 *    cancelled (tab left, rotation, process death) leaves it here and
 *    reopening Train parses it again with the same ids (the server
 *    deduplicates a repeat).
 *  - the open confirm card: [DraftRecord.attempts] with their parse rows at
 *    outcome "pending", the values shown and the set id. Accept or Cancel
 *    resolves it: the rows go to the outbox and the card half is cleared
 *    (TrainRepo.resolveDraft); the file goes when nothing is held either.
 */
@Serializable
data class HeldTranscript(
    @SerialName("parse_id") val parseId: String,
    val at: String,
    val transcript: String,
    /** The id of the event a day phrase or note becomes. */
    @SerialName("row_id") val rowId: String,
)

@Serializable
data class DraftAttempt(
    val parse: TrainParseRow,
    /** The set the parse read; null for a note attempt. */
    val values: SetValues? = null,
)

@Serializable
data class DraftRecord(
    @SerialName("set_id") val setId: String,
    @SerialName("local_date") val localDate: String,
    val values: SetValues = SetValues(),
    val attempts: List<DraftAttempt> = emptyList(),
    val notes: List<DraftAttempt> = emptyList(),
    val held: List<HeldTranscript> = emptyList(),
) {
    /** True when a confirm card is open (something he said read as a set, or a say-again note). */
    val hasCard: Boolean get() = attempts.isNotEmpty() || notes.isNotEmpty()

    /** The card to show; [routeId] names the routed set whose own card this is (null: the tab's own draft). */
    fun toDraft(routeId: String? = null): ConfirmDraft = ConfirmDraft(
        values = values,
        attempts = attempts.map { it.toAttempt() },
        notes = notes.map { it.toAttempt() },
        setId = setId,
        localDate = localDate,
        routeId = routeId,
    )
}

/** train_route_drafts.json: the own card of each routed set that waits for his tap, by utterance id (round 3, finding 3). */
@Serializable
data class RouteDrafts(val drafts: Map<String, DraftRecord> = emptyMap())

const val PENDING_OUTCOME = "pending"

internal fun ParseAttempt.toDraftAttempt() = DraftAttempt(
    parse = row(PENDING_OUTCOME),
    values = (result as? SetGrammar.Result.SetEntry)?.values,
)

private fun DraftAttempt.toAttempt() = ParseAttempt(
    parseId = parse.parseId, at = parse.at ?: "", transcript = parse.transcript, parser = parse.parser,
    model = parse.model, promptSha = parse.promptSha, output = parse.output,
    result = values?.let { SetGrammar.Result.SetEntry(it) } ?: SetGrammar.Result.NoMatch,
)

/** The same draft with its set id and day fixed (kept when already set). */
fun ConfirmDraft.persistable(today: String): ConfirmDraft =
    copy(setId = setId ?: TrainRepo.newId(), localDate = localDate ?: today)

/** The record to persist, or null when nothing was said (a tap-only card) or the draft is not persistable yet. */
fun ConfirmDraft.toRecord(): DraftRecord? {
    if (attempts.isEmpty() && notes.isEmpty()) return null
    val id = setId ?: return null
    val day = localDate ?: return null
    return DraftRecord(id, day, values, attempts.map { it.toDraftAttempt() }, notes.map { it.toDraftAttempt() })
}
