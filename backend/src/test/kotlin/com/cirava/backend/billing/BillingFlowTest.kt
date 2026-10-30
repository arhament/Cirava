package com.cirava.backend.billing

import com.cirava.backend.Backend
import com.cirava.backend.assistant.AssistantModel
import com.cirava.backend.assistant.ModelReply
import com.cirava.backend.assistant.ModelRequest
import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.ActionDto
import com.cirava.contract.v1.AskAssistantRequest
import com.cirava.contract.v1.AssistantMessageDto
import com.cirava.contract.v1.AssistantRoles
import com.cirava.contract.v1.BillingIdentity
import com.cirava.contract.v1.BillingPlans
import com.cirava.contract.v1.BillingProducts
import com.cirava.contract.v1.BillingReasons
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateAutomationRequest
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.EntitlementSources
import com.cirava.contract.v1.EntitlementsResponse
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.PlusFeatures
import com.cirava.contract.v1.PurchaseStates
import com.cirava.contract.v1.RaiseSafetyAlertRequest
import com.cirava.contract.v1.RegisterPurchaseRequest
import com.cirava.contract.v1.SafetyAlertCauses
import com.cirava.contract.v1.SafetySessionKinds
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SetFamilyCircleRequest
import com.cirava.contract.v1.StartSafetySessionRequest
import com.cirava.contract.v1.TriggerDto
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.opentelemetry.api.OpenTelemetry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Membership end to end (docs/adr/0052), against a Play Developer API the test controls: a purchase
 * counts only once Play confirms it for this account; Play's states map to access as the ADR says;
 * a family plan covers a circle; a notification re-reads Play. And, first: a free person with
 * enforcement on still has every safety feature.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingFlowTest {

    /** Play as the test wants it: purchases by token, and every acknowledge recorded. */
    class FakePlay : PlayPurchases {
        val purchases = HashMap<String, PlaySubscription>()
        val acknowledged = ArrayList<String>()
        var unavailable = false
        override suspend fun subscription(purchaseToken: String): PlaySubscription {
            if (unavailable) throw PlayUnavailable("test: unavailable")
            return purchases[purchaseToken] ?: throw PlayRejected("test: unknown token")
        }
        override suspend fun acknowledge(productId: String, purchaseToken: String) {
            if (unavailable) throw PlayUnavailable("test: unavailable")
            acknowledged += purchaseToken
            purchases[purchaseToken] = purchases.getValue(purchaseToken).copy(acknowledged = true)
        }
    }

    private class AnsweringModel : AssistantModel {
        override val id = "test-model"
        override suspend fun reply(request: ModelRequest): ModelReply = ModelReply.Final("Fine.")
    }

    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val play = FakePlay()
    private val secret = "rtdn-secret-for-tests-only-0123456789"
    private val enforced: Backend = backend(enforced = true)
    private val open: Backend = backend(enforced = false, withPlay = false)
    private val json = IdentityClient.json

    private fun backend(enforced: Boolean, withPlay: Boolean = true): Backend {
        val billing = if (withPlay) BackendConfig.Billing("play", "{}", "com.cirava.app", enforced, secret) else BackendConfig.Billing.NONE
        return Backend(
            TestInfra.config().copy(billing = billing), TestInfra.openDb(), TestInfra.openRedis(), OpenTelemetry.noop(), clock,
            email = sink, assistantModel = AnsweringModel(), playPurchases = if (withPlay) play else null
        )
    }

    @BeforeEach
    fun clean() {
        runBlocking { TestInfra.clear(enforced.db) }
        sink.clear(); play.purchases.clear(); play.acknowledged.clear(); play.unavailable = false
        clock.set(Instant.parse("2026-10-30T12:00:00Z"))
    }

    @AfterAll
    fun close() { enforced.close(); open.close() }

    // ---- helpers ----------------------------------------------------------------------------------

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-bill-$name-1", name)).session

    private suspend fun <T> HttpClient.send(path: String, grant: SessionGrant, serializer: KSerializer<T>, body: T, put: Boolean = false): HttpResponse {
        val build: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(serializer, body))
        }
        return if (put) put(path, build) else post(path, build)
    }

    private suspend fun HttpClient.entitlements(grant: SessionGrant): EntitlementsResponse =
        get("/v1/billing/entitlements") { auth(grant) }.parse(EntitlementsResponse.serializer())

    private suspend fun HttpClient.circle(owner: SessionGrant, vararg others: SessionGrant): String {
        val circle = send("/v1/circles", owner, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent"))
            .parse(CircleMutationResponse.serializer()).view.circle.circleId
        for (other in others) {
            clock.advance(1)
            val inv = send("/v1/circles/$circle/invitations", owner, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId))
                .parse(CreateInvitationResponse.serializer())
            assertEquals(HttpStatusCode.OK, send("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token)).status)
        }
        return circle
    }

    private fun bought(token: String, owner: SessionGrant, product: String = BillingProducts.PLUS, state: String = PurchaseStates.ACTIVE, expires: Instant? = clock.instant().plusSeconds(30L * 86400)) {
        play.purchases[token] = PlaySubscription(state, listOf(product), expires, autoRenewing = true, acknowledged = false,
            obfuscatedAccountId = BillingIdentity.obfuscate(owner.accountId), linkedPurchaseToken = null, testPurchase = true)
    }

    private suspend fun HttpClient.register(grant: SessionGrant, token: String, product: String = BillingProducts.PLUS, family: String? = null) =
        send("/v1/billing/purchases", grant, RegisterPurchaseRequest.serializer(), RegisterPurchaseRequest(product, token, family))

    private suspend fun HttpClient.ask(grant: SessionGrant, circle: String) = post("/v1/assistant/ask") {
        auth(grant); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(AskAssistantRequest.serializer(), AskAssistantRequest(circle, listOf(AssistantMessageDto(AssistantRoles.PERSON, "Where is everyone?")), emptyMap(), "Asia/Karachi")))
    }

    private suspend fun HttpClient.rule(grant: SessionGrant, circle: String) = send(
        "/v1/automations", grant, CreateAutomationRequest.serializer(),
        CreateAutomationRequest(automationId = UUID.randomUUID().toString(), circleId = circle, trigger = TriggerDto.GatheringCancelled,
            conditions = emptyList(), action = ActionDto.NotifyCircle, cooldownSeconds = 0L)
    )

    /** Signs [name] in again after the clock moved past the access token's life. Same account. */
    private suspend fun HttpClient.again(name: String): SessionGrant = signIn(this, name)

    private fun HttpResponse.reason(): String? = runBlocking { Regex("\"reason\":\"([^\"]+)\"").find(bodyAsText())?.groupValues?.get(1) }

    // ---- the principle ----------------------------------------------------------------------------

    @Test
    fun aFreePerson_withEnforcementOn_hasEverySafetyFeature() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana")
        val circle = client.circle(ana)
        assertEquals(BillingPlans.FREE, client.entitlements(ana).plan)
        val checkIn = client.send("/v1/circles/$circle/safety/sessions", ana, StartSafetySessionRequest.serializer(),
            StartSafetySessionRequest(UUID.randomUUID().toString(), SafetySessionKinds.CHECK_IN, note = "walking home", createdAt = clock.instant(), expectedUntil = clock.instant().plusSeconds(1800)))
        assertEquals(HttpStatusCode.Created, checkIn.status, checkIn.bodyAsText())
        val help = client.send("/v1/circles/$circle/safety/alerts", ana, RaiseSafetyAlertRequest.serializer(),
            RaiseSafetyAlertRequest(UUID.randomUUID().toString(), SafetyAlertCauses.HELP_REQUESTED, createdAt = clock.instant()))
        assertEquals(HttpStatusCode.Created, help.status, help.bodyAsText())
    }

    @Test
    fun withoutEnforcement_everyoneHasEverything_andIsToldSo_andBuyingIsNotOffered() = TestInfra.app(open) {
        val ana = signIn(client, "ana")
        val e = client.entitlements(ana)
        assertEquals(BillingPlans.PLUS, e.plan)
        assertEquals(EntitlementSources.NOT_ENFORCED, e.source)
        assertEquals(PlusFeatures.ALL, e.features)
        assertEquals(false, e.enforced)
        assertEquals(false, e.purchasable)
        val circle = client.circle(ana)
        assertEquals(HttpStatusCode.OK, client.ask(ana, circle).status)
        val refused = client.register(ana, "token-1")
        assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
        assertEquals(BillingReasons.NOT_CONFIGURED, refused.reason())
    }

    // ---- the gates --------------------------------------------------------------------------------

    @Test
    fun plusFeatures_areRefusedWithoutPlus_andAllowedWithIt() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana")
        val circle = client.circle(ana)
        val refused = client.ask(ana, circle)
        assertEquals(HttpStatusCode.PaymentRequired, refused.status)
        assertEquals(BillingReasons.PLUS_REQUIRED, refused.reason())

        repeat(3) { assertEquals(HttpStatusCode.Created, client.rule(ana, circle).status) }
        val fourth = client.rule(ana, circle)
        assertEquals(HttpStatusCode.PaymentRequired, fourth.status, fourth.bodyAsText())

        bought("token-ana", ana)
        assertEquals(HttpStatusCode.OK, client.register(ana, "token-ana").status)
        assertEquals(HttpStatusCode.OK, client.ask(ana, circle).status)
        assertEquals(HttpStatusCode.Created, client.rule(ana, circle).status)

        // Lapsing never stops a rule: the four are still there and still enabled.
        clock.set(clock.instant().plusSeconds(40L * 86400))
        play.purchases["token-ana"] = play.purchases.getValue("token-ana").copy(state = PurchaseStates.EXPIRED)
        assertEquals(BillingPlans.FREE, client.entitlements(client.again("ana")).plan)
        val count = enforced.db.read { tx -> tx.queryOne("SELECT count(*) FROM automations WHERE owner = ? AND enabled", UUID.fromString(ana.accountId)) { it.getInt(1) } }
        assertEquals(4, count)
    }

    // ---- purchases --------------------------------------------------------------------------------

    @Test
    fun aPurchase_isVerifiedWithPlay_boundToTheAccount_andAcknowledgedOnce() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana")
        val ben = signIn(client, "ben")
        bought("token-ana", ana)
        val e = client.register(ana, "token-ana").parse(EntitlementsResponse.serializer())
        assertEquals(BillingPlans.PLUS, e.plan)
        assertEquals(EntitlementSources.OWN, e.source)
        assertEquals(PurchaseStates.ACTIVE, e.purchase?.state)
        assertEquals(listOf("token-ana"), play.acknowledged)
        // Registering again is harmless and does not acknowledge twice.
        assertEquals(HttpStatusCode.OK, client.register(ana, "token-ana").status)
        assertEquals(listOf("token-ana"), play.acknowledged)

        // Ben cannot redeem Ana's token, whether or not it is already registered.
        assertEquals(HttpStatusCode.Conflict, client.register(ben, "token-ana").status)
        bought("token-ana-2", ana)
        val stolen = client.register(ben, "token-ana-2")
        assertEquals(HttpStatusCode.Conflict, stolen.status)
        assertEquals(BillingReasons.PURCHASE_OTHER_ACCOUNT, stolen.reason())
        assertEquals(BillingPlans.FREE, client.entitlements(ben).plan)
    }

    @Test
    fun whatPlayDoesNotConfirm_doesNotCount() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana")
        assertEquals(HttpStatusCode.BadRequest, client.register(ana, "made-up-token").status)
        bought("token-family", ana, product = BillingProducts.PLUS_FAMILY)
        assertEquals(HttpStatusCode.BadRequest, client.register(ana, "token-family", product = BillingProducts.PLUS).status, "the product must be the one Play sold")
        bought("token-ana", ana)
        play.unavailable = true
        val down = client.register(ana, "token-ana")
        assertEquals(HttpStatusCode.ServiceUnavailable, down.status)
        assertEquals(BillingReasons.PROVIDER_UNAVAILABLE, down.reason())
        assertEquals(BillingPlans.FREE, client.entitlements(ana).plan)
    }

    @Test
    fun playStates_mapToAccess_graceYes_canceledUntilPaidTime_holdNo() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana")
        bought("token-ana", ana, state = PurchaseStates.IN_GRACE_PERIOD)
        assertEquals(BillingPlans.PLUS, client.register(ana, "token-ana").parse(EntitlementsResponse.serializer()).plan)

        play.purchases["token-ana"] = play.purchases.getValue("token-ana").copy(state = PurchaseStates.CANCELED, expiresAt = clock.instant().plusSeconds(86400))
        assertTrue(runBlocking { enforced.billing.refresh("token-ana") })
        assertEquals(BillingPlans.PLUS, client.entitlements(ana).plan, "canceled keeps access until the paid time ends")
        clock.set(clock.instant().plusSeconds(2 * 86400))
        val later = client.again("ana")
        assertEquals(BillingPlans.FREE, client.entitlements(later).plan)

        play.purchases["token-ana"] = play.purchases.getValue("token-ana").copy(state = PurchaseStates.ON_HOLD, expiresAt = clock.instant().plusSeconds(86400))
        runBlocking { enforced.billing.refresh("token-ana") }
        assertEquals(BillingPlans.FREE, client.entitlements(later).plan, "account hold: Play stopped the subscription")
    }

    @Test
    fun aRenewalWeWereNotToldAbout_isFoundByAskingPlay_whenTheOldExpiryPasses() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana")
        bought("token-ana", ana, expires = clock.instant().plusSeconds(86400))
        client.register(ana, "token-ana")
        // Play renewed it; no notification reached us. Past the leeway, the entitlement read asks Play.
        play.purchases["token-ana"] = play.purchases.getValue("token-ana").copy(expiresAt = clock.instant().plusSeconds(40L * 86400))
        clock.set(clock.instant().plusSeconds(5L * 86400))
        val e = client.entitlements(client.again("ana"))
        assertEquals(BillingPlans.PLUS, e.plan)
        assertEquals(clock.instant().plusSeconds(35L * 86400), e.purchase?.expiresAt)
    }

    // ---- family -----------------------------------------------------------------------------------

    @Test
    fun aFamilyPlan_coversTheCircleItNames_andOnlyACircleTheBuyerOwns() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana")
        val ben = signIn(client, "ben")
        val cai = signIn(client, "cai")
        val anas = client.circle(ana, ben)
        val cais = client.circle(cai, ana)
        bought("token-fam", ana, product = BillingProducts.PLUS_FAMILY)

        val notOwned = client.register(ana, "token-fam", BillingProducts.PLUS_FAMILY, family = cais)
        assertEquals(HttpStatusCode.Forbidden, notOwned.status)
        assertEquals(BillingReasons.FAMILY_NOT_ALLOWED, notOwned.reason())

        val e = client.register(ana, "token-fam", BillingProducts.PLUS_FAMILY, family = anas).parse(EntitlementsResponse.serializer())
        assertEquals(anas, e.familyCircleId)
        assertEquals(EntitlementSources.FAMILY, client.entitlements(ben).source)
        assertEquals(BillingPlans.FREE, client.entitlements(cai).plan, "Cai is not in the covered circle")

        // Pointing it elsewhere moves the cover; pointing it at nothing ends it.
        assertEquals(HttpStatusCode.OK, client.send("/v1/billing/family", ana, SetFamilyCircleRequest.serializer(), SetFamilyCircleRequest(null), put = true).status)
        assertEquals(BillingPlans.FREE, client.entitlements(ben).plan)
        assertEquals(BillingPlans.PLUS, client.entitlements(ana).plan, "the buyer keeps their own")
    }

    @Test
    fun aFamilyPlan_coversItsFirstSixActiveMembers() = TestInfra.app(enforced) {
        val people = (1..7).map { signIn(client, "p$it") }
        val owner = people.first()
        val circle = client.circle(owner, *people.drop(1).toTypedArray())
        bought("token-fam", owner, product = BillingProducts.PLUS_FAMILY)
        client.register(owner, "token-fam", BillingProducts.PLUS_FAMILY, family = circle)
        val plans = people.map { client.entitlements(it).plan }
        assertEquals(List(6) { BillingPlans.PLUS } + BillingPlans.FREE, plans)
    }

    // ---- notifications ----------------------------------------------------------------------------

    @Test
    fun aPlayNotification_reReadsPlay_andIgnoresItsOwnClaims() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana")
        bought("token-ana", ana)
        client.register(ana, "token-ana")
        // Play now says expired. The notification only names the token.
        play.purchases["token-ana"] = play.purchases.getValue("token-ana").copy(state = PurchaseStates.EXPIRED)
        val data = Base64.getEncoder().encodeToString(
            """{"version":"1.0","packageName":"com.cirava.app","eventTimeMillis":"1","subscriptionNotification":{"version":"1.0","notificationType":13,"purchaseToken":"token-ana","subscriptionId":"cirava_plus"}}""".toByteArray()
        )
        val envelope = """{"message":{"data":"$data","messageId":"1"},"subscription":"projects/x/subscriptions/y"}"""
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/billing/rtdn?token=wrong") { contentType(ContentType.Application.Json); setBody(envelope) }.status)
        assertEquals(BillingPlans.PLUS, client.entitlements(ana).plan)
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/billing/rtdn?token=$secret") { contentType(ContentType.Application.Json); setBody(envelope) }.status)
        assertEquals(BillingPlans.FREE, client.entitlements(ana).plan)

        // Another app's notification, or Play being down, changes nothing here; down asks Pub/Sub to retry.
        val other = Base64.getEncoder().encodeToString("""{"packageName":"com.other","subscriptionNotification":{"purchaseToken":"token-ana"}}""".toByteArray())
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/billing/rtdn?token=$secret") { contentType(ContentType.Application.Json); setBody("""{"message":{"data":"$other"}}""") }.status)
        play.unavailable = true
        assertEquals(HttpStatusCode.ServiceUnavailable, client.post("/v1/billing/rtdn?token=$secret") { contentType(ContentType.Application.Json); setBody(envelope) }.status)
    }

    @Test
    fun playStateNames_mapOneToOne() {
        assertEquals(PurchaseStates.ACTIVE, GooglePlayPurchases.state("SUBSCRIPTION_STATE_ACTIVE"))
        assertEquals(PurchaseStates.IN_GRACE_PERIOD, GooglePlayPurchases.state("SUBSCRIPTION_STATE_IN_GRACE_PERIOD"))
        assertEquals(PurchaseStates.ON_HOLD, GooglePlayPurchases.state("SUBSCRIPTION_STATE_ON_HOLD"))
        assertEquals(PurchaseStates.UNKNOWN, GooglePlayPurchases.state("SUBSCRIPTION_STATE_SOMETHING_NEW"))
        val parsed = GooglePlayPurchases.parse(kotlinx.serialization.json.Json.parseToJsonElement(
            """{"subscriptionState":"SUBSCRIPTION_STATE_ACTIVE","acknowledgementState":"ACKNOWLEDGEMENT_STATE_PENDING","testPurchase":{},
               "externalAccountIdentifiers":{"obfuscatedExternalAccountId":"abc"},"linkedPurchaseToken":"old",
               "lineItems":[{"productId":"cirava_plus","expiryTime":"2026-12-01T00:00:00Z","autoRenewingPlan":{"autoRenewEnabled":true}}]}"""
        ) as kotlinx.serialization.json.JsonObject)
        assertEquals(PlaySubscription(PurchaseStates.ACTIVE, listOf("cirava_plus"), Instant.parse("2026-12-01T00:00:00Z"), true, false, "abc", "old", true), parsed)
    }
}
