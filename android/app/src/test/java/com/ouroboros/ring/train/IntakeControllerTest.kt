package com.ouroboros.ring.train

import com.ouroboros.ring.health.PostResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class IntakeControllerTest {

    @get:Rule val tmp = TemporaryFolder()

    private class FakeIntakeApi : TrainApi {
        var profileBody: String = TrainingFixtures.text("profile_get_response.json")
        /** Set: what GET /training/profile answers instead of [profileBody]. */
        var profileResult: PostResult? = null
        var todayBody: String = TrainRepoTest.TODAY_JSON
        var turnResponse: suspend (IntakeTurnRequest) -> PostResult = {
            PostResult.Ok(TrainingFixtures.text("intake_turn_proposal_response.json"))
        }
        var previewResponse: suspend (ProfilePreviewRequest) -> PostResult = {
            PostResult.Ok(TrainingFixtures.text("intake_turn_proposal_response.json"))
        }
        var confirmResponse: suspend (ProfileConfirmRequest) -> PostResult = {
            PostResult.Ok(TrainingFixtures.text("profile_confirm_response.json"))
        }
        var discardResponse: suspend (ProfileDiscardRequest) -> PostResult = {
            PostResult.Ok(TrainingFixtures.text("profile_discard_response.json"))
        }

        var profileLoads = 0
        var todayLoads = 0
        val turns = mutableListOf<IntakeTurnRequest>()
        val previews = mutableListOf<ProfilePreviewRequest>()
        val confirms = mutableListOf<ProfileConfirmRequest>()
        val discards = mutableListOf<ProfileDiscardRequest>()

        override suspend fun today(date: String, start: Boolean): PostResult {
            todayLoads++
            return PostResult.Ok(todayBody)
        }

        override suspend fun postSets(body: SetsBody): PostResult = PostResult.Ok("{}")
        override suspend fun postCompliance(body: ComplianceBody): PostResult = PostResult.Ok("{}")

        override suspend fun profile(): PostResult {
            profileLoads++
            return profileResult ?: PostResult.Ok(profileBody)
        }

        override suspend fun intakeTurn(body: IntakeTurnRequest): PostResult {
            turns += body
            return turnResponse(body)
        }

        override suspend fun previewProfile(body: ProfilePreviewRequest): PostResult {
            previews += body
            return previewResponse(body)
        }

        override suspend fun confirmProfile(body: ProfileConfirmRequest): PostResult {
            confirms += body
            return confirmResponse(body)
        }

        override suspend fun discardProfile(body: ProfileDiscardRequest): PostResult {
            discards += body
            return discardResponse(body)
        }
    }

    /** A controller over the kept files, as an app start makes it; [load] false: nothing read yet. */
    private suspend fun TestScope.makeController(api: FakeIntakeApi, load: Boolean = true): IntakeController {
        val repo = TrainRepo(tmp.root, api)
        return IntakeController(
            dir = tmp.root,
            repo = repo,
            todayProvider = { LocalDate.parse("2026-12-16") },
            scope = backgroundScope,
            io = UnconfinedTestDispatcher(testScheduler),
        ).also { if (load) it.load() }
    }

    private val draft get() = File(tmp.root, IntakeController.DRAFT_FILE)

    @Test
    fun conversationClarificationDiffCardAndActivateFlow() = runTest {
        val api = FakeIntakeApi()
        val controller = makeController(api)
        controller.open("edit")
        assertTrue(controller.state.value.isOpen)
        assertEquals(1, api.profileLoads)
        assertEquals("every_n_days", controller.state.value.tapEdits.scheduleMode)

        // Turn 1: ambiguous utterance -> needs_clarification with chips.
        api.turnResponse = { PostResult.Ok(TrainingFixtures.text("intake_turn_clarify_response.json")) }
        val rev = controller.state.value.typedRev
        controller.setTypedText("Swap out deadlift")
        assertEquals("his own typing never resets the field", rev, controller.state.value.typedRev)
        assertTrue(controller.sendTurn())
        assertEquals("", controller.state.value.typedText)
        assertEquals("sending empties the field", rev + 1, controller.state.value.typedRev)
        assertEquals(2, controller.state.value.suggestions.size)
        assertEquals("Which exercise did you mean?", controller.state.value.question)
        assertNull(controller.state.value.proposal)

        // Turn 2: tap a clarifying chip -> proposal_ready diff card.
        api.turnResponse = { PostResult.Ok(TrainingFixtures.text("intake_turn_proposal_response.json")) }
        val chip = controller.state.value.suggestions.first()
        assertTrue(controller.pickSuggestion(chip))
        assertEquals(2, api.turns.size)
        assertEquals("Trap-bar deadlift", api.turns[1].utterance)
        assertEquals(api.turns[0].sessionId, api.turns[1].sessionId)

        val prop = controller.state.value.proposal!!
        assertEquals("f0e1d2c3-b4a5-4678-9abc-def012345678", prop.proposalId)
        assertEquals("Takes effect today (2026-12-16).", prop.plainEffectiveLine())
        assertEquals("Walks after meals: 3 x 10 min -> off", IntakeController.plainDiffLine(prop.diff[0]))
        assertEquals("Training days: every 2 days -> monday, wednesday, friday", IntakeController.plainDiffLine(prop.diff[1]))
        val swap = prop.diff[0].copy(field = "substitutions.bench", before = "Bench press", after = "Push-up")
        assertEquals("Swap: Bench press -> Push-up", IntakeController.plainDiffLine(swap))

        // Activate -> confirms proposal, reloads profile, and refreshes today's plan.
        assertTrue(controller.activateProposal())
        assertEquals(1, api.confirms.size)
        assertEquals("f0e1d2c3-b4a5-4678-9abc-def012345678", api.confirms.single().proposalId)
        assertNull(controller.state.value.proposal)
        assertEquals(2, api.profileLoads)
        assertEquals(1, api.todayLoads)
        assertTrue(controller.state.value.statusMessage!!.contains("2026-12-16"))
    }

    @Test
    fun modelUnavailableFallsBackToZeroModelTapPreviewAndDiscard() = runTest {
        val api = FakeIntakeApi()
        api.turnResponse = { PostResult.Ok(TrainingFixtures.text("intake_turn_unavailable_response.json")) }
        val controller = makeController(api)
        controller.open()

        assertTrue(controller.sendTurn("Turn off walks after meals", mode = "voice"))
        assertTrue(controller.state.value.modelUnavailable)
        assertTrue("quick adjustments must open automatically when model is busy", controller.state.value.showQuickAdjustments)
        assertEquals("Turn off walks after meals", controller.state.value.retryUtterance)

        // Zero-model tap path builds the preview with 0 extra intakeTurn calls.
        val turnsBeforeTap = api.turns.size
        controller.updateTapEdits {
            it.copy(
                scheduleMode = "weekdays",
                weekdays = listOf("monday", "wednesday", "friday"),
                walksEnabled = false,
                ptWarmupEnabled = true,
            )
        }
        assertTrue(controller.previewTapEdits())
        assertEquals(turnsBeforeTap, api.turns.size)
        assertEquals(1, api.previews.size)
        assertFalse(api.previews.single().edits.postMealWalks!!.enabled)
        assertTrue(api.previews.single().edits.ptWarmupEnabled!!)
        assertNotNull(controller.state.value.proposal)

        // Discard clears the proposal and posts /training/profile/discard.
        assertTrue(controller.discardProposal())
        assertEquals(1, api.discards.size)
        assertNull(controller.state.value.proposal)
    }

    @Test
    fun staleBaseAndTodayStarted409ReloadProfileAndExplainPlainly() = runTest {
        val api = FakeIntakeApi()
        val controller = makeController(api)
        controller.open()
        assertTrue(controller.sendTurn("Turn off walks"))
        assertNotNull(controller.state.value.proposal)

        // 1. stale_base 409 -> clears stale diff card, reloads profile, plain message with no jargon.
        api.confirmResponse = {
            PostResult.Invalid(409, TrainingFixtures.text("profile_confirm_stale_error.json"))
        }
        api.profileBody = TrainingFixtures.text("profile_get_response.json")
            .replace("\"profile_version\": 1", "\"profile_version\": 2")
        val loadsBefore = api.profileLoads
        assertFalse(controller.activateProposal())
        assertNull(controller.state.value.proposal)
        assertEquals(loadsBefore + 1, api.profileLoads)
        assertEquals(2, controller.state.value.profileView!!.profileVersion)
        val staleMsg = controller.state.value.errorMessage!!
        assertFalse(staleMsg.contains("stale_base"))
        assertFalse(staleMsg.contains("profile_version"))

        // 2. today_started 409 -> clears diff card, reloads profile, mentions tomorrow.
        assertTrue(controller.previewTapEdits())
        api.confirmResponse = {
            PostResult.Invalid(
                409,
                """{"error":"today_started","detail":"Today already has a started session; preview again for tomorrow.","suggested_effective_from":"2026-12-17"}""",
            )
        }
        assertFalse(controller.activateProposal())
        assertNull(controller.state.value.proposal)
        assertTrue(controller.state.value.errorMessage!!.contains("tomorrow"))
        assertTrue(controller.state.value.errorMessage!!.contains("2026-12-17"))

        // 3. Transient network error keeps the open diff card so nothing is lost.
        assertTrue(controller.previewTapEdits())
        val openPropId = controller.state.value.proposal!!.proposalId
        api.confirmResponse = { PostResult.NetworkError("connection reset") }
        assertFalse(controller.activateProposal())
        assertEquals(openPropId, controller.state.value.proposal?.proposalId)
    }

    @Test
    fun openSheetTypedTextAndOpenDiffCardSurviveProcessRestart() = runTest {
        val api = FakeIntakeApi()
        val first = makeController(api)
        first.open()
        first.sendTurn("Switch to Monday Wednesday Friday")
        first.setTypedText("Also fewer walks")
        first.flush()
        testScheduler.runCurrent()
        val savedProposal = first.state.value.proposal!!

        // Simulate rotation / leaving the app / process death: new controller over the same files.
        val restored = makeController(api)
        assertTrue(restored.state.value.isOpen)
        assertEquals("Also fewer walks", restored.state.value.typedText)
        assertEquals(savedProposal.proposalId, restored.state.value.proposal?.proposalId)
        assertEquals(first.state.value.messages, restored.state.value.messages)
        assertNotNull(restored.state.value.profileView)
    }

    @Test
    fun doubleTapWhileInFlightNeverSendsTwoCommits() = runTest {
        val api = FakeIntakeApi()
        val controller = makeController(api)
        controller.open()
        controller.sendTurn("Turn off walks")

        val gate = CompletableDeferred<Unit>()
        api.confirmResponse = {
            gate.await()
            PostResult.Ok(TrainingFixtures.text("profile_confirm_response.json"))
        }

        val firstTap = async { controller.activateProposal() }
        testScheduler.runCurrent()
        assertTrue(controller.state.value.busy)
        assertTrue(controller.state.value.activating)

        // Second tap while first is in flight returns false immediately without calling confirmProfile again.
        val secondTap = controller.activateProposal()
        assertFalse(secondTap)
        assertEquals(1, api.confirms.size)

        gate.complete(Unit)
        assertTrue(firstTap.await())
        assertEquals(1, api.confirms.size)
        assertFalse(controller.state.value.busy)
    }

    @Test
    fun anotherMessageOrATapChangeRemovesTheOldDiffCardAlsoAfterARestart() = runTest {
        val api = FakeIntakeApi()
        val controller = makeController(api)
        controller.open()

        // Another message whose answer is only a question: the old card is not its answer.
        assertTrue(controller.sendTurn("Turn off walks"))
        assertNotNull(controller.state.value.proposal)
        api.turnResponse = { PostResult.Ok(TrainingFixtures.text("intake_turn_clarify_response.json")) }
        assertTrue(controller.sendTurn("Swap out deadlift"))
        assertNull(controller.state.value.proposal)
        assertFalse(controller.activateProposal())
        assertNull(makeController(api).state.value.proposal)

        // Another message that never got an answer.
        assertTrue(controller.previewTapEdits())
        api.turnResponse = { PostResult.NetworkError("timeout") }
        assertFalse(controller.sendTurn("Keep the walks"))
        assertNull(controller.state.value.proposal)
        assertNull(makeController(api).state.value.proposal)

        // A changed tap control.
        assertTrue(controller.previewTapEdits())
        assertNotNull(controller.state.value.proposal)
        controller.updateTapEdits { it }
        assertNotNull("nothing changed, the card stands", controller.state.value.proposal)
        controller.updateTapEdits { it.copy(walksEnabled = !it.walksEnabled) }
        assertNull(controller.state.value.proposal)
        assertEquals(IntakeController.PREVIEW_OUTDATED, controller.state.value.statusMessage)
        testScheduler.runCurrent()
        val restarted = makeController(api)
        assertNull(restarted.state.value.proposal)
        assertFalse(restarted.activateProposal())
        assertTrue("an outdated card is never confirmed", api.confirms.isEmpty())

        // A fresh profile does not undo the choice he just made.
        val his = controller.state.value.tapEdits
        controller.refreshProfile()
        assertEquals(his, controller.state.value.tapEdits)
    }

    @Test
    fun anInterruptedSendComesBackWithRetry() = runTest {
        val api = FakeIntakeApi()
        api.turnResponse = { awaitCancellation() }
        val controller = makeController(api)
        controller.open()
        val send = backgroundScope.launch { controller.sendTurn("Turn off walks") }
        testScheduler.runCurrent()
        assertTrue(controller.state.value.sendingTurn)

        // The process died while the request was out: the next start offers Retry.
        val restarted = makeController(api)
        assertFalse(restarted.state.value.busy)
        assertEquals("Turn off walks", restarted.state.value.retryUtterance)
        assertEquals(IntakeController.INTERRUPTED, restarted.state.value.errorMessage)

        // Cancelled in the same process: the same.
        send.cancel()
        testScheduler.runCurrent()
        assertFalse(controller.state.value.busy)
        assertEquals("Turn off walks", controller.state.value.retryUtterance)
        assertEquals(IntakeController.INTERRUPTED, controller.state.value.errorMessage)

        api.turnResponse = { PostResult.Ok(TrainingFixtures.text("intake_turn_proposal_response.json")) }
        assertTrue(restarted.retryLastTurn())
        assertNotNull(restarted.state.value.proposal)
        assertNull(restarted.state.value.retryUtterance)
        assertEquals("his message shows once", 1, restarted.state.value.messages.count { it.role == "user" })
    }

    @Test
    fun typingIsWrittenOnceHeStopsAndAtOnceOnFlushAndTheConstructorReadsNothing() = runTest {
        val api = FakeIntakeApi()
        val controller = makeController(api)
        controller.open()
        val before = draft.readText()
        for (n in 1..20) controller.setTypedText("swap".repeat(n))
        assertEquals("no write per keystroke", before, draft.readText())
        assertEquals("swap".repeat(20), controller.state.value.typedText)
        advanceTimeBy(1_000); runCurrent()
        assertTrue(draft.readText().contains("swap".repeat(20)))

        controller.setTypedText("leaving now")
        controller.flush()
        runCurrent()
        assertTrue(draft.readText().contains("leaving now"))

        val next = makeController(api, load = false)
        assertEquals("", next.state.value.typedText)
        next.flush(); runCurrent()
        assertTrue("a controller that read nothing overwrites nothing", draft.readText().contains("leaving now"))
        val rev = next.state.value.typedRev
        next.load()
        assertEquals("leaving now", next.state.value.typedText)
        assertTrue("restored text resets the field", next.state.value.typedRev > rev)
    }

    // ---------------- fix round 2 ----------------

    private fun refusal(status: Int, code: String, detail: String) =
        PostResult.Invalid(status, """{"error":"$code","detail":"$detail"}""")
    private val lostReply = PostResult.NetworkError("SocketTimeoutException: timeout")
    private val noRoute = PostResult.Invalid(404, "Not Found")

    private suspend fun TestScope.withCard(api: FakeIntakeApi): IntakeController {
        val controller = makeController(api)
        controller.open()
        assertTrue(controller.sendTurn("Turn off walks"))
        assertNotNull(controller.state.value.proposal)
        return controller
    }

    @Test
    fun discardOfAnActivatedChangeSaysItIsActiveAndNeverDiscarded() = runTest {
        val api = FakeIntakeApi()
        val controller = withCard(api)

        // Activate commits on the server and its reply is lost.
        api.confirmResponse = { lostReply }
        assertFalse(controller.activateProposal())
        assertNotNull("the card stays", controller.state.value.proposal)
        assertTrue(controller.state.value.errorMessage!!.contains("may already be active"))

        api.discardResponse = { refusal(409, "proposal_confirmed", "That preview is already active.") }
        api.profileBody = api.profileBody.replace("\"profile_version\": 1", "\"profile_version\": 2")
        val profileLoads = api.profileLoads
        val todayLoads = api.todayLoads
        val activations = controller.activations.value
        assertFalse("nothing was discarded", controller.discardProposal())
        val s = controller.state.value
        assertNull(s.proposal)
        assertFalse(s.statusMessage!!.contains("Changes discarded"))
        assertTrue(s.statusMessage, s.statusMessage!!.contains("already activated"))
        assertTrue("from when", s.statusMessage!!.contains("2026-12-16"))
        assertEquals(profileLoads + 1, api.profileLoads)
        assertEquals(2, s.profileView!!.profileVersion)
        assertEquals(todayLoads + 1, api.todayLoads)
        assertEquals("the Train tab shows the new plan", activations + 1, controller.activations.value)
    }

    @Test
    fun aConfirmWithoutAnAnswerStaysMaybeActiveAlsoAfterARestartAndActivateAgainIsSafe() = runTest {
        val api = FakeIntakeApi()
        val controller = withCard(api)
        api.confirmResponse = { awaitCancellation() }
        backgroundScope.launch { controller.activateProposal() }
        testScheduler.runCurrent()

        // The process dies with the request out.
        val restarted = makeController(api)
        assertNotNull(restarted.state.value.proposal)
        assertTrue(restarted.state.value.mayBeActive)

        // Offline now: Discard claims nothing either way.
        api.discardResponse = { PostResult.NetworkError("offline") }
        assertFalse(restarted.discardProposal())
        assertTrue(restarted.state.value.errorMessage!!.contains("may already be active"))

        for (unclear in listOf(lostReply, PostResult.ServerError(503), PostResult.Ok("<html>login</html>"))) {
            api.confirmResponse = { unclear }
            assertFalse(restarted.activateProposal())
            assertTrue("$unclear", restarted.state.value.mayBeActive)
            assertTrue("$unclear", restarted.state.value.errorMessage!!.contains("may already be active"))
        }

        api.confirmResponse = {
            PostResult.Ok(TrainingFixtures.text("profile_confirm_response.json").replace("\"already_confirmed\": false", "\"already_confirmed\": true"))
        }
        assertTrue(restarted.activateProposal())
        assertNull(restarted.state.value.proposal)
        assertFalse(restarted.state.value.mayBeActive)
        assertTrue(restarted.state.value.statusMessage!!.contains("already saved"))
    }

    @Test
    fun aConfirmThatNeverReachedTheServerDoesNotClaimItMayBeActive() = runTest {
        val api = FakeIntakeApi()
        val controller = withCard(api)
        val expected = mapOf(
            PostResult.NetworkError("UnknownHostException: server") to "could not be reached",
            PostResult.Unauthorized to "token",
            PostResult.LengthRequired to "411",
            noRoute to "does not have this feature yet",
            PostResult.NotConfigured("intake URL not set") to "Settings",
        )
        for ((answer, words) in expected) {
            api.confirmResponse = { answer }
            assertFalse(controller.activateProposal())
            val s = controller.state.value
            assertNotNull("$answer: the card stays", s.proposal)
            assertFalse("$answer", s.mayBeActive)
            assertTrue("$answer: ${s.errorMessage}", s.errorMessage!!.contains(words))
            assertTrue("$answer: ${s.errorMessage}", s.errorMessage!!.contains("Nothing was changed"))
        }
    }

    @Test
    fun everyRefusalOfActivateClearsTheCardAndSaysWhy() = runTest {
        val expired = "The start day on this preview (2026-12-15) has passed; preview again."
        val cases = listOf(
            refusal(409, "today_started", expired) to expired,
            refusal(409, "proposal_invalid", "This preview no longer fits the program; preview again.") to "no longer fits the program",
            refusal(409, "proposal_superseded", "A later message replaced it.") to "later message",
            refusal(409, "proposal_discarded", "That preview was discarded; preview again.") to "already discarded",
            refusal(409, "stale_base", "Profile changed since this preview (now version 2); preview again.") to "Your program changed",
            refusal(404, "unknown_proposal", "No preview has this id; preview again.") to "does not have that preview",
            refusal(404, "no_profile", "No training profile is stored yet.") to "No training profile is stored on the server",
            refusal(422, "invalid_request", "proposal_id must be a UUID") to "Proposal_id must be a UUID",
            PostResult.Invalid(400, """{"error":"bad json"}""") to "bad json",
            PostResult.TooLarge to "too large",
        )
        for ((answer, words) in cases) {
            val api = FakeIntakeApi()
            val controller = withCard(api)
            api.confirmResponse = { answer }
            assertFalse(controller.activateProposal())
            val s = controller.state.value
            assertNull("$answer: the card goes", s.proposal)
            assertFalse("$answer", s.busy)
            assertTrue("$answer: ${s.errorMessage}", s.errorMessage!!.contains(words))
            assertFalse("$answer is no connection error", s.errorMessage!!.contains("reach"))
            assertFalse("$answer", s.errorMessage!!.contains("session already started"))
        }

        // After a lost reply, a malformed second request proves nothing about the first.
        val api = FakeIntakeApi()
        val controller = withCard(api)
        api.confirmResponse = { lostReply }
        controller.activateProposal()
        api.confirmResponse = { refusal(422, "invalid_request", "proposal_id must be a UUID") }
        controller.activateProposal()
        assertNull(controller.state.value.proposal)
        assertFalse(controller.state.value.errorMessage!!.contains("Nothing was changed"))
        assertTrue(controller.state.value.errorMessage!!.contains("may have activated"))
    }

    @Test
    fun everyRefusalOfDiscardTellsTheTruth() = runTest {
        // The server has no such preview: nothing of it can be active.
        var api = FakeIntakeApi()
        var controller = withCard(api)
        api.discardResponse = { refusal(404, "unknown_proposal", "No preview has this id; preview again.") }
        assertTrue(controller.discardProposal())
        assertNull(controller.state.value.proposal)
        assertTrue(controller.state.value.statusMessage!!.contains("nothing to discard"))

        // Not discarded, and the same request would be refused again: the card goes and the message says so.
        for (answer in listOf(refusal(422, "invalid_request", "proposal_id must be a UUID"), PostResult.TooLarge)) {
            api = FakeIntakeApi(); controller = withCard(api)
            api.discardResponse = { answer }
            assertFalse(controller.discardProposal())
            assertNull(controller.state.value.proposal)
            assertNull(controller.state.value.statusMessage)
            assertTrue(controller.state.value.errorMessage!!.contains("did not discard it"))
        }

        // No answer: the card stays.
        for (answer in listOf(PostResult.Unauthorized, PostResult.LengthRequired, noRoute, PostResult.ServerError(503), lostReply,
            PostResult.Ok("<html>login</html>"))) {
            api = FakeIntakeApi(); controller = withCard(api)
            api.discardResponse = { answer }
            assertFalse("$answer", controller.discardProposal())
            assertNotNull("$answer", controller.state.value.proposal)
            assertTrue("$answer", controller.state.value.errorMessage!!.contains("tap Discard again"))
        }
    }

    @Test
    fun everyFailureOfATurnOrAPreviewSaysWhyAndWhatToDo() = runTest {
        // answer, its words, and whether the same message is worth sending again
        val cases = listOf(
            Triple(PostResult.Unauthorized, "token", true),
            Triple(PostResult.LengthRequired, "411", true),
            Triple(noRoute, "does not have this feature yet", true),
            Triple(refusal(404, "no_profile", "No training profile is stored yet."), "No training profile is stored on the server", true),
            Triple(PostResult.ServerError(503), "503", true),
            Triple(PostResult.NetworkError("offline"), "could not be reached", true),
            Triple(PostResult.Ok("<html>login</html>"), "could not be read", true),
            Triple(PostResult.TooLarge, "too large", false),
            Triple(PostResult.Invalid(400, """{"error":"bad json"}"""), "bad json", false),
            Triple(refusal(422, "invalid_edits", "Pick at least one training day."), "Pick at least one training day.", false),
        )
        for ((answer, words, again) in cases) {
            val api = FakeIntakeApi()
            val controller = makeController(api)
            controller.open()
            api.turnResponse = { answer }
            assertFalse(controller.sendTurn("Turn off walks"))
            assertTrue("turn $answer: ${controller.state.value.errorMessage}", controller.state.value.errorMessage!!.contains(words))
            assertEquals("turn $answer", if (again) "Turn off walks" else null, controller.state.value.retryUtterance)

            api.previewResponse = { answer }
            controller.updateTapEdits { it.copy(walksEnabled = false) }
            assertFalse(controller.previewTapEdits())
            assertTrue("preview $answer: ${controller.state.value.errorMessage}", controller.state.value.errorMessage!!.contains(words))
            assertFalse("his choices stay", controller.state.value.tapEdits.walksEnabled)
        }
    }

    @Test
    fun aProfileThatDoesNotLoadSaysWhyUntilItLoads() = runTest {
        val api = FakeIntakeApi()
        val controller = makeController(api)
        val cases = mapOf(
            refusal(404, "no_profile", "No training profile is stored yet.") to "No training profile is stored on the server",
            PostResult.Unauthorized to "token",
            noRoute to "does not have this feature yet",
            PostResult.ServerError(503) to "503",
            PostResult.NetworkError("offline") to "could not be reached",
            PostResult.Ok("<html>login</html>") to "could not be read",
        )
        for ((answer, words) in cases) {
            api.profileResult = answer
            controller.open()
            assertTrue("$answer: ${controller.state.value.profileError}", controller.state.value.profileError!!.contains(words))
        }
        api.profileResult = null
        assertNotNull(controller.refreshProfile())
        assertNull(controller.state.value.profileError)
    }
}
