package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.time.Instant

/**
 * Membership (docs/adr/0052). Cirava Plus adds conveniences; it never adds safety. Everything a
 * person needs to be found, to check in, to ask for help, to be called and to be told stays free,
 * with or without a membership, and stays working when a membership lapses.
 */
object BillingProducts {
    /** One person's Plus. */
    const val PLUS = "cirava_plus"

    /** Plus for the purchaser and the members of one circle they own, up to [BillingLimits.FAMILY_MAX_MEMBERS]. */
    const val PLUS_FAMILY = "cirava_plus_family"

    val ALL = listOf(PLUS, PLUS_FAMILY)
}

/** What Plus unlocks, by name. Deliberately short: nothing here may be safety. */
object PlusFeatures {
    /** The assistant: every question is paid for by Cirava to a model provider. */
    const val ASSISTANT = "assistant"

    /** More than [BillingLimits.FREE_AUTOMATIONS] automation rules. Existing rules never stop when Plus ends. */
    const val MORE_AUTOMATIONS = "more_automations"

    val ALL = listOf(ASSISTANT, MORE_AUTOMATIONS)
}

object BillingLimits {
    const val FREE_AUTOMATIONS = 3
    const val FAMILY_MAX_MEMBERS = 6
}

object BillingPlans {
    const val FREE = "free"
    const val PLUS = "plus"
}

/** Where a Plus entitlement comes from. */
object EntitlementSources {
    const val OWN = "own"
    const val FAMILY = "family"

    /** Membership is not enforced on this deployment: everyone has every feature, and is told so. */
    const val NOT_ENFORCED = "not_enforced"
}

/** Google Play's subscription states, as the server reports them (subscriptionsv2 `subscriptionState`). */
object PurchaseStates {
    const val ACTIVE = "active"
    const val IN_GRACE_PERIOD = "in_grace_period"
    const val ON_HOLD = "on_hold"
    const val PAUSED = "paused"
    const val CANCELED = "canceled"
    const val EXPIRED = "expired"
    const val PENDING = "pending"
    const val UNKNOWN = "unknown"
}

object BillingReasons {
    const val PLUS_REQUIRED = "PlusRequired"
    const val NOT_CONFIGURED = "BillingNotConfigured"
    const val PROVIDER_UNAVAILABLE = "BillingProviderUnavailable"
    const val PURCHASE_INVALID = "PurchaseInvalid"
    const val PURCHASE_OTHER_ACCOUNT = "PurchaseBelongsToAnotherAccount"
    const val FAMILY_NOT_ALLOWED = "FamilyCircleNotAllowed"
}

@Serializable
data class EntitlementsResponse(
    /** [BillingPlans.FREE] or [BillingPlans.PLUS]. */
    val plan: String,
    /** [EntitlementSources]; null on the free plan. */
    val source: String? = null,
    /** [PlusFeatures] this person may use now. */
    val features: List<String>,
    /** The purchase behind an [EntitlementSources.OWN] Plus, as Play last reported it. */
    val purchase: PurchaseDto? = null,
    /** The circle a family plan covers, if this person bought one and chose it. */
    val familyCircleId: String? = null,
    /** False while this deployment does not enforce membership: every feature is then available. */
    val enforced: Boolean,
    /** True when this deployment can verify a purchase. False means buying is not offered. */
    val purchasable: Boolean,
    val freeAutomations: Int = BillingLimits.FREE_AUTOMATIONS,
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class PurchaseDto(
    val productId: String,
    val state: String,
    /** When access ends if nothing renews it. */
    @Serializable(InstantIso::class) val expiresAt: Instant? = null,
    val autoRenewing: Boolean = false,
    val testPurchase: Boolean = false
)

@Serializable
data class RegisterPurchaseRequest(
    val productId: String,
    val purchaseToken: String,
    /** Only for [BillingProducts.PLUS_FAMILY]: the circle it covers. */
    val familyCircleId: String? = null
)

@Serializable
data class SetFamilyCircleRequest(val circleId: String? = null)

/**
 * The account a Play purchase is bound to, without telling Google who the person is: the app
 * passes this as `obfuscatedAccountId`, and the server refuses a purchase token whose binding is
 * another account's. 64 hex characters, Play's maximum.
 */
object BillingIdentity {
    fun obfuscate(accountId: String): String =
        MessageDigest.getInstance("SHA-256").digest("cirava-billing:$accountId".toByteArray()).joinToString("") { "%02x".format(it) }
}
