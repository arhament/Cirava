package com.cirava.app.features.assistant

import com.cirava.app.testing.en
import com.cirava.app.core.text.raw
import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.assistant.AssistantAvailability
import com.cirava.app.domain.assistant.AssistantGateway
import com.cirava.app.domain.assistant.AssistantResult
import com.cirava.app.domain.assistant.PersonLabels
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.contract.v1.AskAssistantResponse
import com.cirava.contract.v1.AssistantCardDto
import com.cirava.contract.v1.AssistantLimits
import com.cirava.contract.v1.AssistantMessageDto
import com.cirava.contract.v1.AssistantOutcomes
import com.cirava.contract.v1.AssistantReasons
import com.cirava.contract.v1.AssistantRoles
import com.cirava.contract.v1.TaskDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Optional

/**
 * The assistant screen's state (docs/adr/0049): there is no assistant where the server has none, the
 * conversation sent back is only what was really answered, labels go only with a question, and a
 * suggested task exists only once the person taps it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun reset() = Dispatchers.resetMain()

    private val now = Instant.parse("2026-10-29T12:00:00Z")
    private val me = AccountId("11111111-1111-1111-1111-111111111111")
    private val sara = AccountId("22222222-2222-2222-2222-222222222222")
    private val circle = CircleId("33333333-3333-3333-3333-333333333333")

    private class SignedIn(account: AccountId, now: Instant) : IdentityRepository {
        override val sessionState: StateFlow<SessionState> =
            MutableStateFlow(SessionState.Authenticated(Session(account, DeviceId("d"), AuthenticationMethod.Passkey, now, now.plusSeconds(3600))))
        override suspend fun awaitSessionState() = sessionState.value
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() = Unit
    }

    private inner class FakeGateway : AssistantGateway {
        var status: AssistantResult<AssistantAvailability> = AssistantResult.Ok(AssistantAvailability.Available("claude-opus-5-5"))
        val asked = ArrayList<Triple<List<AssistantMessageDto>, Map<AccountId, String>, ZoneId>>()
        val answers = ArrayDeque<AssistantResult<AskAssistantResponse>>()
        val confirmed = ArrayList<String>()
        var confirmResult: AssistantResult<TaskDto> = AssistantResult.Ok(task("Buy milk"))
        override suspend fun status() = status
        override suspend fun ask(circleId: CircleId, messages: List<AssistantMessageDto>, labels: Map<AccountId, String>, zone: ZoneId): AssistantResult<AskAssistantResponse> {
            asked += Triple(messages, labels, zone)
            return answers.removeFirstOrNull() ?: AssistantResult.Ok(answer("Fine."))
        }
        override suspend fun confirm(proposalId: String): AssistantResult<TaskDto> { confirmed += proposalId; return confirmResult }
    }

    private fun answer(text: String, cards: List<AssistantCardDto> = emptyList(), grounded: Boolean = true) =
        AskAssistantResponse(text, AssistantOutcomes.ANSWERED, grounded, cards, "claude-opus-5-5", now)

    private fun task(title: String) = TaskDto(
        taskId = "t1", circleId = circle.value, creator = me.value, title = title, assignKind = "Unassigned",
        state = "Open", createdAt = now, updatedAt = now
    )

    private val gateway = FakeGateway()

    private fun viewModel(gateway: AssistantGateway? = this.gateway) = AssistantViewModel(
        SignedIn(me, now), LocalCircleRepository(), Optional.ofNullable(gateway), PersonLabels { mapOf(sara to "Sara") }
    ).also { it.zone = { ZoneOffset.ofHours(5) } }

    @Test
    fun `with no backend there is no assistant and nothing is asked`() = runTest(dispatcher) {
        val vm = viewModel(gateway = null)
        vm.open(circle); vm.ask("Where is Sara?"); advanceUntilIdle()
        assertEquals(AssistantAvailabilityState.NoBackend, vm.state.value.availability)
        assertTrue(vm.state.value.exchanges.isEmpty())
    }

    @Test
    fun `a server without a provider is shown as not set up and nothing is sent`() = runTest(dispatcher) {
        gateway.status = AssistantResult.Ok(AssistantAvailability.NotSetUp)
        val vm = viewModel()
        vm.open(circle); advanceUntilIdle()
        vm.ask("Where is Sara?"); advanceUntilIdle()
        assertEquals(AssistantAvailabilityState.NotSetUp, vm.state.value.availability)
        assertTrue(gateway.asked.isEmpty())
    }

    @Test
    fun `a question goes with the person's labels and their zone, and its answer is kept with its cards`() = runTest(dispatcher) {
        val card = AssistantCardDto.MemberUnavailable("c1", now, sara.value, "NotShared")
        gateway.answers += AssistantResult.Ok(answer("Sara isn't sharing her location with you [c1].", listOf(card)))
        val vm = viewModel()
        vm.open(circle); advanceUntilIdle()
        assertEquals("You", vm.state.value.nameOf(me.value).en())
        assertEquals("Sara", vm.state.value.nameOf(sara.value).en())
        assertEquals(AssistantState.UNNAMED, vm.state.value.nameOf("someone-else"))

        vm.ask("  Where is Sara?  "); advanceUntilIdle()
        val (messages, labels, zone) = gateway.asked.single()
        assertEquals(listOf(AssistantMessageDto(AssistantRoles.PERSON, "Where is Sara?")), messages)
        assertEquals(mapOf(sara to "Sara"), labels)
        assertEquals(ZoneOffset.ofHours(5), zone)
        val reply = vm.state.value.exchanges.single().reply as AssistantReply.Answered
        assertEquals(listOf(card), reply.response.cards)
        assertFalse(vm.state.value.asking)
    }

    @Test
    fun `only answered exchanges are sent back, so the turns always alternate`() = runTest(dispatcher) {
        gateway.answers += AssistantResult.Ok(answer("Sara was updated 3 minutes ago [c1]."))
        gateway.answers += AssistantResult.Unreachable
        gateway.answers += AssistantResult.Ok(answer("Nothing planned."))
        val vm = viewModel()
        vm.open(circle); advanceUntilIdle()
        vm.ask("Where is Sara?"); advanceUntilIdle()
        vm.ask("Is anyone driving?"); advanceUntilIdle()
        vm.ask("Anything tonight?"); advanceUntilIdle()
        assertTrue(vm.state.value.exchanges[1].reply is AssistantReply.Failed)
        assertEquals(
            listOf(
                AssistantMessageDto(AssistantRoles.PERSON, "Where is Sara?"),
                AssistantMessageDto(AssistantRoles.ASSISTANT, "Sara was updated 3 minutes ago [c1]."),
                AssistantMessageDto(AssistantRoles.PERSON, "Anything tonight?")
            ),
            gateway.asked.last().first
        )
    }

    @Test
    fun `the history sent stays inside the server's limit`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.open(circle); advanceUntilIdle()
        repeat(9) { vm.ask("Question $it"); advanceUntilIdle() }
        val last = gateway.asked.last().first
        assertTrue(last.size <= AssistantLimits.MAX_MESSAGES)
        assertEquals(AssistantRoles.PERSON, last.first().role)
        assertEquals("Question 8", last.last().text)
    }

    @Test
    fun `learning from an answer that the assistant is not set up changes the screen to say so`() = runTest(dispatcher) {
        gateway.answers += AssistantResult.Refused("The assistant isn't set up on this server.", AssistantReasons.NOT_CONFIGURED)
        val vm = viewModel()
        vm.open(circle); advanceUntilIdle()
        vm.ask("Hi"); advanceUntilIdle()
        assertEquals(AssistantAvailabilityState.NotSetUp, vm.state.value.availability)
    }

    @Test
    fun `a suggested task is added only by the person's tap, once`() = runTest(dispatcher) {
        val proposal = AssistantCardDto.ProposedTask("c1", now, "p-1", "Buy milk", null, null, now.plusSeconds(600))
        gateway.answers += AssistantResult.Ok(answer("I've suggested it [c1].", listOf(proposal)))
        val vm = viewModel()
        vm.open(circle); advanceUntilIdle()
        vm.ask("Remind us to buy milk"); advanceUntilIdle()
        assertTrue("an answer adds nothing", gateway.confirmed.isEmpty())
        val id = vm.state.value.exchanges.single().id
        vm.confirm(id, "p-1"); vm.confirm(id, "p-1"); advanceUntilIdle()
        assertEquals(listOf("p-1"), gateway.confirmed)
        val reply = vm.state.value.exchanges.single().reply as AssistantReply.Answered
        assertEquals(AssistantConfirmation.Confirmed("Buy milk"), reply.confirmations["p-1"])
    }

    @Test
    fun `a suggestion that could not be added says so`() = runTest(dispatcher) {
        val proposal = AssistantCardDto.ProposedTask("c1", now, "p-1", "Buy milk", null, null, now.plusSeconds(600))
        gateway.answers += AssistantResult.Ok(answer("Suggested [c1].", listOf(proposal)))
        gateway.confirmResult = AssistantResult.Refused("That suggestion has expired or was already used. Ask again if you still want it.")
        val vm = viewModel()
        vm.open(circle); advanceUntilIdle()
        vm.ask("Remind us"); advanceUntilIdle()
        vm.confirm(vm.state.value.exchanges.single().id, "p-1"); advanceUntilIdle()
        val reply = vm.state.value.exchanges.single().reply as AssistantReply.Answered
        assertTrue(reply.confirmations["p-1"] is AssistantConfirmation.Failed)
    }

    // ---- what the screen says -------------------------------------------------------------------------

    private val zone = ZoneOffset.ofHours(5)

    @Test
    fun `an alert card says who was told, and that emergency services were not`() {
        val alert = AssistantCardDto.Alert("c1", now, "a1", sara.value, "HelpRequested", "Open", now.minusSeconds(120))
        val lines = AssistantCopy.lines(alert, { if (it == sara.value) "Sara".raw() else "?".raw() }, now, zone, now).map { it.en() }
        assertEquals("Sara — asked for help", lines[0])
        assertTrue(lines.any { it == "Circle members were notified in Cirava. Emergency services were not contacted." })
        assertTrue(lines.any { it.contains("nobody has responded yet") })
    }

    @Test
    fun `a location card gives its age and every caveat it carries`() {
        val card = AssistantCardDto.MemberLocation("c1", now, sara.value, 31.5, 74.3, 20f, now.minusSeconds(240), "Recent", approximate = true, mocked = true)
        val lines = AssistantCopy.lines(card, { "Sara".raw() }, now, zone, now).map { it.en() }
        assertEquals("Sara — location from 16:56", lines[0])
        assertEquals("4 minutes before this answer · Recent", lines[1])
        assertTrue(lines.any { it.startsWith("Approximate") })
        assertTrue(lines.any { it.contains("simulated") })
        assertFalse("no coordinate is written out", lines.any { it.contains("31.5") || it.contains("74.3") })
    }

    @Test
    fun `an answer that read nothing from Cirava is labelled as unchecked`() {
        assertTrue(AssistantCopy.outcomeNote(AssistantOutcomes.ANSWERED, grounded = false)!!.en().startsWith("Not checked"))
        assertEquals(null, AssistantCopy.outcomeNote(AssistantOutcomes.ANSWERED, grounded = true))
        assertTrue(AssistantCopy.outcomeNote(AssistantOutcomes.REFUSED, grounded = true)!!.en().contains("declined"))
    }
}
