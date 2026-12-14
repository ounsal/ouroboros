package com.ouroboros.ring.train

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * From recognized speech to the outbox or the confirm card (review round 2,
 * finding 4). Plain JVM, so it tests without a device.
 *
 *  1. [hold]: the transcript is written to train_draft.json the moment
 *     recognition returns, before any parsing, with the parse id, time and
 *     row id it keeps from then on. Call it under NonCancellable.
 *  2. [process]: the grammar, then Gemma, read it. The result replaces the
 *     held transcript in one write: a set opens (or, with a card open,
 *     extends) the confirm card; a day phrase or a note goes to the outbox
 *     as an event plus its parse row. A cancelled parse leaves the
 *     transcript held.
 *  3. [resume]: on reopening Train, every held transcript is parsed again
 *     with its fixed ids; the server deduplicates anything sent twice.
 */
class VoiceIntake(
    private val repo: TrainRepo,
    private val parser: SetParser,
) {
    sealed class Outcome {
        /** The confirm card to show, as written to disk. [message] explains a say-again that read no set. */
        data class Card(val record: DraftRecord, val message: String? = null) : Outcome()
        data class Logged(val item: SetGrammar.Result.DayItem) : Outcome()
        data class Note(val text: String) : Outcome()
    }

    /** Hold [transcript] on disk for [localDate] (the day of a new draft; an open draft keeps its own day). */
    suspend fun hold(transcript: String, localDate: String): HeldTranscript = withContext(Dispatchers.IO) {
        val h = HeldTranscript(parseId = TrainRepo.newId(), at = parser.now(), transcript = transcript,
            rowId = TrainRepo.newId())
        repo.updateDraft { cur ->
            (cur ?: DraftRecord(setId = TrainRepo.newId(), localDate = localDate)).let { it.copy(held = it.held + h) }
        }
        h
    }

    /**
     * Parse one held transcript and store its result. [openId] is the open
     * exercise card. Returns null when the transcript is no longer held
     * (another pass already stored it).
     */
    suspend fun process(held: HeldTranscript, ctx: SetGrammar.Context, openId: String?): Outcome? {
        val attempt = parser.parse(held.transcript, ctx, id = held.parseId, at = held.at)
        return withContext(Dispatchers.IO) { store(held, attempt, openId) }
    }

    /** Parse every held transcript, oldest first (reopening Train). */
    suspend fun resume(ctx: SetGrammar.Context, openId: String?): List<Outcome> {
        val out = ArrayList<Outcome>()
        val held = withContext(Dispatchers.IO) { repo.openDraft()?.held.orEmpty() }
        for (h in held) process(h, ctx, openId)?.let { out.add(it) }
        return out
    }

    private fun store(held: HeldTranscript, a: ParseAttempt, openId: String?): Outcome? {
        val cur = repo.openDraft() ?: return null
        if (cur.held.none { it.parseId == held.parseId }) return null
        val set = a.result as? SetGrammar.Result.SetEntry
        val day = a.result as? SetGrammar.Result.DayItem
        if (!cur.hasCard && set == null) {
            // A day phrase or a note: an event and its parse row; the held transcript leaves in the same step.
            return if (day != null) {
                repo.resolveHeld(held, listOf(
                    OutboxLine.of(event(held, cur.localDate, day.kind, day.item, day.text, day.exerciseId)),
                    OutboxLine.of(a.row("accepted"))))
                Outcome.Logged(day)
            } else {
                repo.resolveHeld(held, listOf(
                    OutboxLine.of(event(held, cur.localDate, "note", null, held.transcript, openId)),
                    OutboxLine.of(a.row("note"))))
                Outcome.Note(held.transcript)
            }
        }
        // A set opens the card; with a card open (say again) a set replaces its values, keeping the
        // exercise when unsaid, and anything else is kept as a note attempt. Computed from the draft on
        // disk under the file lock, so a transcript held or a tap edit written meanwhile stays.
        val written = repo.updateDraft { d ->
            if (d == null || d.held.none { it.parseId == held.parseId }) return@updateDraft d
            val rest = d.held.filter { it.parseId != held.parseId }
            when {
                !d.hasCard && set != null -> d.copy(values = set.values, attempts = listOf(a.toDraftAttempt()), held = rest)
                set != null -> d.copy(values = set.values.copy(exerciseId = set.values.exerciseId ?: d.values.exerciseId),
                    attempts = d.attempts + a.toDraftAttempt(), held = rest)
                else -> d.copy(notes = d.notes + a.toDraftAttempt(), held = rest)
            }
        } ?: return null
        val msg = if (set == null) "Did not catch a set in \"${held.transcript}\". The card keeps its values." else null
        return Outcome.Card(written, msg)
    }

    // ------------------------------------------------------------ say again on a routed set's own card

    /**
     * Say again on the own card of the set [routeId] routed (round 3,
     * finding 3): the transcript is held in THAT card's draft first, with
     * the same hold rule as [hold]. Null when the card is gone.
     */
    suspend fun holdOnRoute(routeId: String, transcript: String): HeldTranscript? = withContext(Dispatchers.IO) {
        val h = HeldTranscript(parseId = TrainRepo.newId(), at = parser.now(), transcript = transcript,
            rowId = TrainRepo.newId())
        repo.updateRouteDraft(routeId) { cur -> cur?.copy(held = cur.held + h) }?.let { h }
    }

    /**
     * Read a transcript held on [routeId]'s card into that card only: a set
     * replaces its values (keeping the exercise when unsaid), anything else
     * is a note attempt; the held transcript leaves in the same write.
     */
    suspend fun processOnRoute(routeId: String, held: HeldTranscript, ctx: SetGrammar.Context): Outcome.Card? {
        val a = parser.parse(held.transcript, ctx, id = held.parseId, at = held.at)
        val set = a.result as? SetGrammar.Result.SetEntry
        return withContext(Dispatchers.IO) {
            var stored = false
            val written = repo.updateRouteDraft(routeId) { d ->
                if (d == null || d.held.none { it.parseId == held.parseId }) return@updateRouteDraft d
                stored = true
                val rest = d.held.filter { it.parseId != held.parseId }
                if (set != null) d.copy(values = set.values.copy(exerciseId = set.values.exerciseId ?: d.values.exerciseId),
                    attempts = d.attempts + a.toDraftAttempt(), held = rest)
                else d.copy(notes = d.notes + a.toDraftAttempt(), held = rest)
            }
            if (!stored || written == null) null
            else Outcome.Card(written, if (set == null) "Did not catch a set in \"${held.transcript}\". The card keeps its values." else null)
        }
    }

    private fun event(h: HeldTranscript, day: String, kind: String, item: String?, text: String?, exerciseId: String?) =
        TrainEventRow(eventId = h.rowId, localDate = day, kind = kind, item = item, exerciseId = exerciseId,
            text = text, source = "voice", at = h.at)
}
