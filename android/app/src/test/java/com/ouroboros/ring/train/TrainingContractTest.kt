package com.ouroboros.ring.train

import com.ouroboros.ring.bigbrain.Fixtures
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

internal object TrainingFixtures {
    val NAMES = listOf(
        "repeat_preview_request.json",
        "repeat_preview_response.json",
        "repeat_commit_request.json",
        "repeat_commit_response.json",
        "repeat_conflict_error.json",
        "repeat_undo_request.json",
        "repeat_undo_response.json",
        "profile_get_response.json",
        "intake_turn_request.json",
        "intake_turn_proposal_response.json",
        "intake_turn_clarify_response.json",
        "intake_turn_unavailable_response.json",
        "profile_preview_request.json",
        "profile_confirm_request.json",
        "profile_confirm_response.json",
        "profile_confirm_stale_error.json",
        "profile_discard_request.json",
        "profile_discard_response.json",
    )

    fun text(name: String): String {
        val stream = TrainingFixtures::class.java.classLoader!!.getResourceAsStream("training/contract/$name")
            ?: error("missing training contract fixture $name")
        return stream.use { it.readBytes().decodeToString() }
    }

    fun json(name: String): JsonElement = Json.parseToJsonElement(text(name))
}

class TrainingContractTest {

    private fun <T> roundTrip(name: String, ser: KSerializer<T>): T {
        val raw = TrainingFixtures.text(name)
        assertTrue("$name must be pure ASCII", raw.all { it.code < 128 })
        val decoded = ser.decodeTrainingContract(raw) ?: run {
            fail("$name failed to decode")
            error("")
        }
        val reencoded = Json.parseToJsonElement(ser.encodeTrainingContract(decoded))
        Fixtures.assertSame(TrainingFixtures.json(name), reencoded, name)
        return decoded
    }

    @Test
    fun allEighteenTrainingFixturesArePresentAndAscii() {
        assertEquals(18, TrainingFixtures.NAMES.size)
        for (name in TrainingFixtures.NAMES) {
            val content = TrainingFixtures.text(name)
            assertTrue(name, content.isNotBlank())
            assertTrue(name, content.all { it.code < 128 })
        }
    }

    @Test
    fun repeatFixturesDecodeAndRoundTrip() {
        val previewReq = roundTrip("repeat_preview_request.json", RepeatPreviewRequest.serializer())
        assertEquals("A", previewReq.sessionLetter)
        assertEquals("2026-12-16", previewReq.localDate)

        val previewResp = roundTrip("repeat_preview_response.json", RepeatPreview.serializer())
        assertEquals(2, previewResp.setsToLog.size)
        assertEquals(4, previewResp.totalSetsToLog)
        assertEquals(listOf("kettlebell_swing"), previewResp.needsLoad)
        assertNull(previewResp.conflict)
        assertEquals("B", previewResp.nextSessionAfter!!.kind)
        assertTrue(previewResp.plainNeedsLoadLine()!!.contains("Kettlebell swing"))
        assertTrue(previewResp.plainSummaryLine().contains("2026-12-11"))

        val commitReq = roundTrip("repeat_commit_request.json", RepeatRequest.serializer())
        assertEquals("voice", commitReq.entry)
        assertFalse(commitReq.confirmOverwrite)
        assertNotNull(commitReq.utteranceId)

        val commitResp = roundTrip("repeat_commit_response.json", RepeatResponse.serializer())
        assertEquals(4, commitResp.stored)
        assertEquals("B", commitResp.nextSession!!.kind)

        val conflictErr = roundTrip("repeat_conflict_error.json", TrainingErrorResponse.serializer())
        assertEquals("session_conflict", conflictErr.error)
        assertEquals("B", conflictErr.conflict!!.letter)
        assertEquals(17, conflictErr.conflict!!.setsLogged)

        val undoReq = roundTrip("repeat_undo_request.json", RepeatUndoRequest.serializer())
        assertEquals("wrong date", undoReq.reason)

        val undoResp = roundTrip("repeat_undo_response.json", RepeatUndoResponse.serializer())
        assertEquals(4, undoResp.voided)
        assertEquals("A", undoResp.nextSession!!.kind)
    }

    @Test
    fun profileAndIntakeFixturesDecodeAndRoundTrip() {
        val profileView = roundTrip("profile_get_response.json", TrainingProfileView.serializer())
        assertEquals(1, profileView.profileVersion)
        assertEquals(2, profileView.programVersion)
        assertEquals("today", profileView.nextEffectiveLabel)
        assertTrue(profileView.profile.daily.postMealWalks.enabled)
        assertEquals(2, profileView.activeExercises.getValue("A").size)
        assertEquals(5, profileView.catalog.size)

        val turnReq = roundTrip("intake_turn_request.json", IntakeTurnRequest.serializer())
        assertEquals("voice", turnReq.mode)
        assertEquals("edit", turnReq.intentHint)

        val propReply = roundTrip("intake_turn_proposal_response.json", IntakeReply.serializer())
        assertEquals("proposal_ready", propReply.state)
        assertNotNull(propReply.proposal)
        assertEquals(2, propReply.proposal!!.diff.size)
        assertTrue(propReply.proposal!!.plainEffectiveLine().contains("today"))

        val clarifyReply = roundTrip("intake_turn_clarify_response.json", IntakeReply.serializer())
        assertEquals("needs_clarification", clarifyReply.state)
        assertEquals(2, clarifyReply.suggestions.size)
        assertNull(clarifyReply.proposal)

        val unavailReply = roundTrip("intake_turn_unavailable_response.json", IntakeReply.serializer())
        assertEquals("model_unavailable", unavailReply.state)
        assertFalse(unavailReply.modelAvailable)
        assertTrue(unavailReply.retryable)

        val tapPreviewReq = roundTrip("profile_preview_request.json", ProfilePreviewRequest.serializer())
        assertEquals("weekdays", tapPreviewReq.edits.schedule!!.mode)
        assertFalse(tapPreviewReq.edits.postMealWalks!!.enabled)

        val confirmReq = roundTrip("profile_confirm_request.json", ProfileConfirmRequest.serializer())
        assertEquals("f0e1d2c3-b4a5-4678-9abc-def012345678", confirmReq.proposalId)

        val confirmResp = roundTrip("profile_confirm_response.json", ProfileConfirmResponse.serializer())
        assertEquals(2, confirmResp.profileVersion)
        assertEquals(3, confirmResp.programVersion)

        val staleErr = roundTrip("profile_confirm_stale_error.json", TrainingErrorResponse.serializer())
        assertEquals("stale_base", staleErr.error)
        assertEquals(2, staleErr.currentProfileVersion)

        val discardReq = roundTrip("profile_discard_request.json", ProfileDiscardRequest.serializer())
        assertEquals("f0e1d2c3-b4a5-4678-9abc-def012345678", discardReq.proposalId)

        val discardResp = roundTrip("profile_discard_response.json", ProfileDiscardResponse.serializer())
        assertTrue(discardResp.discarded)
    }

    @Test
    fun missingRequiredKeysAreRefusedAndUnknownKeysAreIgnored() {
        fun <T> checkRequiredAndUnknown(name: String, ser: KSerializer<T>, requiredKeys: List<String>) {
            val full = TrainingFixtures.json(name).jsonObject
            for (k in requiredKeys) {
                val without = JsonObject(full - k)
                assertNull("$name without $k must fail decode", ser.decodeTrainingContract(without.toString()))
            }
            val withUnknown = JsonObject(full + ("future_server_field" to JsonPrimitive("ok")))
            assertNotNull("$name with unknown key must decode", ser.decodeTrainingContract(withUnknown.toString()))
        }

        checkRequiredAndUnknown("repeat_preview_request.json", RepeatPreviewRequest.serializer(), listOf("local_date", "session_letter"))
        checkRequiredAndUnknown("repeat_preview_response.json", RepeatPreview.serializer(), listOf("local_date", "session_letter", "sets_to_log", "needs_load", "conflict"))
        checkRequiredAndUnknown("repeat_commit_request.json", RepeatRequest.serializer(), listOf("repeat_id", "local_date", "session_letter", "entry"))
        checkRequiredAndUnknown("repeat_commit_response.json", RepeatResponse.serializer(), listOf("repeat_id", "stored", "set_ids", "next_session"))
        checkRequiredAndUnknown("repeat_conflict_error.json", TrainingErrorResponse.serializer(), listOf("error", "detail"))
        checkRequiredAndUnknown("repeat_undo_request.json", RepeatUndoRequest.serializer(), listOf("repeat_id"))
        checkRequiredAndUnknown("repeat_undo_response.json", RepeatUndoResponse.serializer(), listOf("repeat_id", "voided", "already_undone"))
        checkRequiredAndUnknown("profile_get_response.json", TrainingProfileView.serializer(), listOf("person", "profile_version", "profile", "catalog"))
        checkRequiredAndUnknown("intake_turn_request.json", IntakeTurnRequest.serializer(), listOf("session_id", "utterance", "mode"))
        checkRequiredAndUnknown("intake_turn_proposal_response.json", IntakeReply.serializer(), listOf("session_id", "turn_id", "state", "assistant_message", "suggestions", "proposal"))
        checkRequiredAndUnknown("profile_preview_request.json", ProfilePreviewRequest.serializer(), listOf("session_id", "edits"))
        checkRequiredAndUnknown("profile_confirm_request.json", ProfileConfirmRequest.serializer(), listOf("proposal_id"))
        checkRequiredAndUnknown("profile_confirm_response.json", ProfileConfirmResponse.serializer(), listOf("proposal_id", "profile_version", "effective_from"))
        checkRequiredAndUnknown("profile_discard_request.json", ProfileDiscardRequest.serializer(), listOf("proposal_id"))
        checkRequiredAndUnknown("profile_discard_response.json", ProfileDiscardResponse.serializer(), listOf("proposal_id", "discarded"))
    }

    /** This repo is public: the fixtures name no person and hold no real warm-up item (review round 1, finding 4). */
    @Test
    fun theFixturesAreTheSanitizedOnes() {
        val view = TrainingProfileView.serializer().decodeTrainingContract(TrainingFixtures.text("profile_get_response.json"))!!
        assertEquals("member", view.person)
        assertEquals("member", view.profile.person)
        assertEquals(listOf("example_warmup_item"), view.profile.ptWarmup.itemIds)
        val confirmed = ProfileConfirmResponse.serializer().decodeTrainingContract(TrainingFixtures.text("profile_confirm_response.json"))!!
        assertEquals("member", confirmed.person)
    }
}
