package com.ouroboros.ring.train

import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Review round 2, finding 4: a recognized utterance reaches disk before any parsing. */
class VoiceIntakeTest {

    @get:Rule val tmp = TemporaryFolder()

    private object NoServer : TrainApi {
        override suspend fun today(date: String, start: Boolean): PostResult = PostResult.NetworkError("offline")
        override suspend fun postSets(body: SetsBody): PostResult = PostResult.NetworkError("offline")
        override suspend fun postCompliance(body: ComplianceBody): PostResult = PostResult.NetworkError("offline")
    }

    /** A model that never answers until [gate] completes: Gemma still running when the tab goes away. */
    private class SlowLlm(val reply: String) : SetLlm {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        override val model = "fake-model"
        override suspend fun generate(prompt: String): String { calls++; gate.await(); return reply }
    }

    private val exercises = listOf(
        SetGrammar.Exercise("trap_bar_deadlift", "Trap-bar deadlift", listOf("trap bar", "deadlift")),
    )
    private val ctx = SetGrammar.Context(exercises, null)
    private val noteJson = """{"kind":"note","text":"left knee a bit sore"}"""

    private fun intake(llm: SetLlm?) = VoiceIntake(TrainRepo(tmp.root, NoServer), SetParser(llm))

    @Test fun transcript_is_on_disk_before_gemma_returns() = runTest {
        val slow = SlowLlm(noteJson)
        val first = intake(slow)
        val held = first.hold("left knee a bit sore", "2026-12-04")
        // On disk the moment recognition returns, before any parse.
        val onDisk = TrainRepo(tmp.root, NoServer).openDraft()!!
        assertEquals(listOf("left knee a bit sore"), onDisk.held.map { it.transcript })
        assertEquals("2026-12-04", onDisk.localDate)

        // The tab leaves while Gemma runs: the parse is cancelled.
        val job = launch { first.process(held, ctx, null) }
        testScheduler.advanceUntilIdle()
        assertEquals(1, slow.calls)
        job.cancel()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(held), TrainRepo(tmp.root, NoServer).openDraft()!!.held)

        // Reopening the tab finishes it: a note event and its parse row, with the ids fixed at recognition.
        val reopened = intake(SetParserTest.FakeLlm(noteJson))
        val out = reopened.resume(ctx, null)
        assertEquals(1, out.size)
        assertTrue(out.single() is VoiceIntake.Outcome.Note)
        val repo = TrainRepo(tmp.root, NoServer)
        assertNull(repo.openDraft())
        val pending = repo.pending()
        assertEquals(listOf("event:${held.rowId}", "parse:${held.parseId}"), pending.map { it.type + ":" + it.id })
        assertEquals("note", pending[1].parse!!.outcome)
        assertEquals("left knee a bit sore", pending[0].event!!.text)
        assertEquals("2026-12-04", pending[0].event!!.localDate)
        // Nothing is left to resume.
        assertEquals(emptyList<VoiceIntake.Outcome>(), reopened.resume(ctx, null))
    }

    @Test fun a_set_becomes_the_card_and_say_again_extends_it() = runTest {
        val vi = intake(null)
        val h1 = vi.hold("deadlift 100 kilos 8 reps two left", "2026-12-04")
        val card = vi.process(h1, ctx, null) as VoiceIntake.Outcome.Card
        assertEquals(SetValues("trap_bar_deadlift", 1, 100.0, "kg", 8, null, 2), card.record.values)
        val rec = TrainRepo(tmp.root, NoServer).openDraft()!!
        assertEquals(emptyList<HeldTranscript>(), rec.held)
        assertEquals(listOf(h1.parseId), rec.attempts.map { it.parse.parseId })
        assertEquals(PENDING_OUTCOME, rec.attempts.single().parse.outcome)

        // Say again with the card open: held on the same draft first, then added as an attempt.
        val h2 = vi.hold("105 kilos 8 reps one left", "2026-12-04")
        assertEquals(rec.setId, TrainRepo(tmp.root, NoServer).openDraft()!!.setId)
        val again = vi.process(h2, ctx, "trap_bar_deadlift") as VoiceIntake.Outcome.Card
        assertEquals(105.0, again.record.values.loadValue!!, 0.0)
        assertEquals("trap_bar_deadlift", again.record.values.exerciseId)
        assertEquals(listOf(h1.parseId, h2.parseId), again.record.attempts.map { it.parse.parseId })
        assertEquals(SetValues("trap_bar_deadlift", 1, 100.0, "kg", 8, null, 2), again.record.toDraft().original)
    }

    @Test fun resolving_the_card_keeps_an_utterance_still_in_flight() = runTest {
        val vi = intake(null)
        vi.process(vi.hold("deadlift 100 kilos 8 reps two left", "2026-12-04"), ctx, null)
        val inFlight = vi.hold("walked after lunch", "2026-12-04")
        val repo = TrainRepo(tmp.root, NoServer)
        repo.resolveDraft(listOf(OutboxLine.of(TrainParseRow(parseId = "x", transcript = "t", parser = "regex",
            outcome = "discarded"))))
        val left = repo.openDraft()!!
        assertEquals(listOf(inFlight), left.held)
        assertTrue(left.attempts.isEmpty())
        val out = vi.process(inFlight, ctx, null)
        assertTrue(out is VoiceIntake.Outcome.Logged)
        assertNull(repo.openDraft())
        assertEquals("walk", repo.pending().mapNotNull { it.event }.single().item)
    }

    @Test fun tap_edit_while_parsing_never_drops_the_held_transcript() = runTest {
        val vi = intake(null)
        vi.process(vi.hold("deadlift 100 kilos 8 reps two left", "2026-12-04"), ctx, null)
        val h = vi.hold("left knee sore", "2026-12-04")
        val repo = TrainRepo(tmp.root, NoServer)
        repo.updateDraft { it?.copy(values = it.values.copy(rir = 3)) }
        val rec = repo.openDraft()!!
        assertEquals(listOf(h), rec.held)
        assertEquals(3, rec.values.rir)
    }

    @Test fun say_again_on_a_routed_sets_own_card_is_held_there_and_read_into_that_card_only() = runTest {
        // Review round 3, finding 3: each routed set has its own card; a say-again changes that card alone.
        val repo = TrainRepo(tmp.root, NoServer)
        val v1 = SetValues("trap_bar_deadlift", 1, 100.0, "kg", 5, null, null)
        val v2 = SetValues("trap_bar_deadlift", 2, 120.0, "kg", 3, null, 1)
        for ((uid, v) in listOf("u1" to v1, "u2" to v2)) {
            repo.updateRouteDraft(uid) { DraftRecord("set-$uid", "2026-12-04", v, listOf(DraftAttempt(
                TrainParseRow(parseId = uid, transcript = "routed", parser = "regex", outcome = PENDING_OUTCOME), v))) }
        }
        val intake = intake(null)
        val held = intake.holdOnRoute("u1", "trap bar 105 kilos 5 reps 2 left")!!
        // Held on that card before any parse.
        assertEquals(listOf(held), repo.routeDraft("u1")!!.held)
        val out = intake.processOnRoute("u1", held, ctx)!!
        val card = repo.routeDraft("u1")!!
        assertEquals(card, out.record)
        assertTrue(card.held.isEmpty())
        assertEquals(105.0, card.values.loadValue!!, 0.0)
        assertEquals(2, card.values.rir)
        assertEquals(listOf("u1", held.parseId), card.attempts.map { it.parse.parseId })
        assertEquals("set-u1", card.setId)
        // The other set's card and the tab's own draft are untouched.
        assertEquals(v2, repo.routeDraft("u2")!!.values)
        assertNull(repo.openDraft())
        // A card that is gone holds nothing.
        assertNull(intake.holdOnRoute("u3", "anything"))
    }
}
