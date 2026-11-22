package com.cirava.app.features.membership

import com.cirava.app.testing.en
import com.cirava.app.data.billing.BillingGateway
import com.cirava.app.data.billing.BillingResult
import com.cirava.app.data.billing.PlanOffer
import com.cirava.app.data.billing.PlayStore
import com.cirava.app.data.billing.PurchaseHost
import com.cirava.app.data.billing.StorePurchase
import com.cirava.app.data.billing.StoreResult
import com.cirava.app.data.billing.StoreUpdate
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.contract.v1.BillingIdentity
import com.cirava.contract.v1.BillingPlans
import com.cirava.contract.v1.BillingProducts
import com.cirava.contract.v1.EntitlementSources
import com.cirava.contract.v1.EntitlementsResponse
import com.cirava.contract.v1.PlusFeatures
import com.cirava.contract.v1.PurchaseDto
import com.cirava.contract.v1.PurchaseStates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Optional

/**
 * The membership screen's state (docs/adr/0052): the plan is the server's, prices are Play's, a
 * purchase is "on" only when the server says so, and a purchase the server has not seen is handed over.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MembershipViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun reset() = Dispatchers.resetMain()

    private val now = Instant.parse("2026-10-30T12:00:00Z")
    private val me = AccountId("11111111-1111-1111-1111-111111111111")
    private val free = EntitlementsResponse(BillingPlans.FREE, null, emptyList(), enforced = true, purchasable = true, serverTime = now)
    private val plus = free.copy(plan = BillingPlans.PLUS, source = EntitlementSources.OWN, features = PlusFeatures.ALL,
        purchase = PurchaseDto(BillingProducts.PLUS, PurchaseStates.ACTIVE, now.plusSeconds(86400 * 30), autoRenewing = true))
    private val offer = PlanOffer(BillingProducts.PLUS, "Cirava Plus", "Rs 900.00", "P1M", Unit)

    private class Gateway(var entitlements: BillingResult<EntitlementsResponse>) : BillingGateway {
        var registerAnswer: BillingResult<EntitlementsResponse>? = null
        val registered = mutableListOf<Pair<String, String?>>()
        override suspend fun entitlements() = entitlements
        override suspend fun register(productId: String, purchaseToken: String, familyCircleId: String?): BillingResult<EntitlementsResponse> {
            registered += purchaseToken to familyCircleId
            return registerAnswer ?: entitlements
        }
        override suspend fun setFamilyCircle(circleId: String?) = entitlements
    }

    private class Store : PlayStore {
        val flow = MutableSharedFlow<StoreUpdate>(extraBufferCapacity = 8)
        override val updates: SharedFlow<StoreUpdate> = flow
        var offers: StoreResult<List<PlanOffer>> = StoreResult.Ok(emptyList())
        var owned: StoreResult<List<StorePurchase>> = StoreResult.Ok(emptyList())
        val launched = mutableListOf<String>()
        override suspend fun offers() = offers
        override suspend fun owned() = owned
        override suspend fun launch(host: PurchaseHost, offer: PlanOffer, obfuscatedAccountId: String): StoreResult<Unit> {
            launched += obfuscatedAccountId
            return StoreResult.Ok(Unit)
        }
    }

    private inner class Identity : IdentityRepository {
        private val state = MutableStateFlow<SessionState>(SessionState.Authenticated(Session(me, DeviceId("d1"), AuthenticationMethod.EmailCode, now, now.plusSeconds(3600))))
        override val sessionState: StateFlow<SessionState> = state.asStateFlow()
        override suspend fun awaitSessionState() = state.value
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() = Unit
    }

    private fun vm(gateway: Gateway?, store: Store = Store()) = MembershipViewModel(Optional.ofNullable(gateway), store, Identity())

    @Test
    fun `with no backend the screen says membership is not available`() {
        assertEquals(MembershipState.NoBackend, vm(null).state.value)
    }

    @Test
    fun `a deployment that cannot verify purchases offers none, and Play is not even asked`() = runTest(dispatcher) {
        val store = Store().apply { offers = StoreResult.Ok(listOf(offer)) }
        val model = vm(Gateway(BillingResult.Ok(free.copy(purchasable = false, enforced = false))), store)
        model.refresh(); advanceUntilIdle()
        assertEquals(StoreState.NotOnSale, (model.state.value as MembershipState.Content).store)
    }

    @Test
    fun `prices come from Play, and Play being unavailable is said, not hidden`() = runTest(dispatcher) {
        val store = Store().apply { offers = StoreResult.Ok(listOf(offer)) }
        val model = vm(Gateway(BillingResult.Ok(free)), store)
        model.refresh(); advanceUntilIdle()
        assertEquals(StoreState.Ready(listOf(offer)), (model.state.value as MembershipState.Content).store)
        store.offers = StoreResult.Unavailable(3)
        model.refresh(); advanceUntilIdle()
        assertEquals(StoreState.PlayUnavailable, (model.state.value as MembershipState.Content).store)
    }

    @Test
    fun `a purchase is bound to this account, and is Plus only once the server says so`() = runTest(dispatcher) {
        val gateway = Gateway(BillingResult.Ok(free))
        val store = Store().apply { offers = StoreResult.Ok(listOf(offer)) }
        val model = vm(gateway, store)
        model.refresh(); advanceUntilIdle()
        model.buy({ error("the fake store never opens a sheet") }, offer, null); advanceUntilIdle()
        assertEquals(listOf(BillingIdentity.obfuscate(me.value)), store.launched)

        // Play says bought, but the server could not confirm it: not Plus, and said so.
        gateway.registerAnswer = BillingResult.Ok(free)
        store.flow.emit(StoreUpdate.Purchased(listOf(StorePurchase(listOf(BillingProducts.PLUS), "tok-1", pending = false)))); advanceUntilIdle()
        assertEquals(BillingPlans.FREE, (model.state.value as MembershipState.Content).entitlements.plan)
        assertEquals("Google Play reported the purchase, but Cirava couldn't confirm it yet.", model.message.value?.en())

        gateway.registerAnswer = BillingResult.Ok(plus)
        store.flow.emit(StoreUpdate.Purchased(listOf(StorePurchase(listOf(BillingProducts.PLUS), "tok-1", pending = false)))); advanceUntilIdle()
        assertEquals(BillingPlans.PLUS, (model.state.value as MembershipState.Content).entitlements.plan)
        assertEquals("Cirava Plus is on. Thank you.", model.message.value?.en())
    }

    @Test
    fun `a pending payment is not sent to the server and is described as pending`() = runTest(dispatcher) {
        val gateway = Gateway(BillingResult.Ok(free))
        val store = Store()
        val model = vm(gateway, store)
        model.refresh(); advanceUntilIdle()
        store.flow.emit(StoreUpdate.Purchased(listOf(StorePurchase(listOf(BillingProducts.PLUS), "tok-p", pending = true)))); advanceUntilIdle()
        assertTrue(gateway.registered.isEmpty())
        assertTrue(model.message.value!!.en().contains("pending"))
    }

    @Test
    fun `a purchase Play holds but the server has not seen is handed over on opening`() = runTest(dispatcher) {
        val gateway = Gateway(BillingResult.Ok(free)).apply { registerAnswer = BillingResult.Ok(plus) }
        val store = Store().apply { owned = StoreResult.Ok(listOf(StorePurchase(listOf(BillingProducts.PLUS), "tok-old", pending = false))) }
        val model = vm(gateway, store)
        model.refresh(); advanceUntilIdle()
        assertEquals(listOf("tok-old" to null), gateway.registered)
        assertEquals(BillingPlans.PLUS, (model.state.value as MembershipState.Content).entitlements.plan)
    }

    @Test
    fun `an unreachable server keeps the purchase safe and says so`() = runTest(dispatcher) {
        val gateway = Gateway(BillingResult.Ok(free)).apply { registerAnswer = BillingResult.Unreachable }
        val store = Store()
        val model = vm(gateway, store)
        model.refresh(); advanceUntilIdle()
        store.flow.emit(StoreUpdate.Purchased(listOf(StorePurchase(listOf(BillingProducts.PLUS), "tok-1", pending = false)))); advanceUntilIdle()
        assertEquals("Your purchase is safe with Google Play. Cirava will confirm it when it can be reached.", model.message.value?.en())
    }

    @Test
    fun `the plan line says what Play said, in words`() {
        val date = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC)
        assertEquals("Renews on 2026-11-29.", purchaseLine(plus.purchase, date).en())
        assertEquals("Cancelled. Plus stays on until 2026-11-29.", purchaseLine(plus.purchase!!.copy(state = PurchaseStates.CANCELED), date).en())
        assertTrue(purchaseLine(plus.purchase!!.copy(state = PurchaseStates.IN_GRACE_PERIOD), date).en().startsWith("Google Play couldn't take the last payment"))
        assertEquals("a month", period("P1M").en())
        assertEquals("per P2W", period("P2W").en())
    }
}
