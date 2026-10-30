package com.cirava.backend.billing

import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instantOrNull
import com.cirava.contract.v1.BillingIdentity
import com.cirava.contract.v1.BillingLimits
import com.cirava.contract.v1.BillingPlans
import com.cirava.contract.v1.BillingProducts
import com.cirava.contract.v1.BillingReasons
import com.cirava.contract.v1.EntitlementSources
import com.cirava.contract.v1.EntitlementsResponse
import com.cirava.contract.v1.PlusFeatures
import com.cirava.contract.v1.PurchaseDto
import com.cirava.contract.v1.PurchaseStates
import com.cirava.contract.v1.RegisterPurchaseRequest
import org.slf4j.LoggerFactory
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Membership (docs/adr/0052). Decides, from purchases Play itself confirmed, whether a person has
 * Plus — their own, or through a family plan on a circle they are in — and nothing else.
 *
 * Two rules hold everywhere:
 * - Nothing here is consulted by a safety feature. A person with no purchase, a lapsed purchase,
 *   or a deployment with no billing at all has every safety feature.
 * - The phone's word is never enough. A purchase counts only once the Play Developer API has
 *   answered for its token, bound to this account; a notification only prompts a re-read from Play.
 *
 * With [enforced] off (the default, and every deployment's state until the owner configures Play),
 * everyone has every Plus feature and the response says so — nobody loses anything they had.
 */
class BillingService(
    private val db: Db,
    private val clock: Clock,
    private val play: PlayPurchases?,
    val enforced: Boolean
) {
    private val log = LoggerFactory.getLogger("cirava.billing")

    val purchasable: Boolean get() = play != null

    sealed interface Failure {
        data object NotConfigured : Failure
        data object Unavailable : Failure
        data class Invalid(val reason: String) : Failure
        data class Conflict(val reason: String) : Failure
        data class Denied(val reason: String) : Failure
    }

    sealed interface Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>
        data class Refused(val failure: Failure) : Outcome<Nothing>
    }

    /** Whether [actor] may use [feature] now. Always true while membership is not enforced. */
    suspend fun allows(actor: UUID, feature: String): Boolean = feature in entitlements(actor).features

    suspend fun entitlements(actor: UUID): EntitlementsResponse {
        val now = clock.instant()
        if (!enforced) {
            return EntitlementsResponse(
                plan = BillingPlans.PLUS, source = EntitlementSources.NOT_ENFORCED, features = PlusFeatures.ALL,
                purchase = db.read { tx -> ownBest(tx, actor, now) }?.toDto(), enforced = false, purchasable = purchasable, serverTime = now
            )
        }
        refreshLapsed(actor, now)
        return db.read { tx ->
            val own = ownBest(tx, actor, now)
            val ownEntitled = own != null && entitles(own.state, own.expiresAt, now)
            val family = if (ownEntitled) null else familyCovering(tx, actor, now)
            val plus = ownEntitled || family != null
            EntitlementsResponse(
                plan = if (plus) BillingPlans.PLUS else BillingPlans.FREE,
                source = when { ownEntitled -> EntitlementSources.OWN; family != null -> EntitlementSources.FAMILY; else -> null },
                features = if (plus) PlusFeatures.ALL else emptyList(),
                purchase = own?.toDto(),
                familyCircleId = own?.familyCircleId?.toString(),
                enforced = true,
                purchasable = purchasable,
                serverTime = now
            )
        }
    }

    /** A purchase the app just completed (or found on start): verified with Play, bound to [actor], acknowledged. */
    suspend fun register(actor: UUID, request: RegisterPurchaseRequest): Outcome<EntitlementsResponse> {
        val play = play ?: return Outcome.Refused(Failure.NotConfigured)
        if (request.productId !in BillingProducts.ALL || request.purchaseToken.isBlank() || request.purchaseToken.length > MAX_TOKEN) {
            return Outcome.Refused(Failure.Invalid(BillingReasons.PURCHASE_INVALID))
        }
        val family = request.familyCircleId?.let { uuidOrNull(it) ?: return Outcome.Refused(Failure.Invalid(BillingReasons.FAMILY_NOT_ALLOWED)) }
        if (family != null && request.productId != BillingProducts.PLUS_FAMILY) return Outcome.Refused(Failure.Invalid(BillingReasons.FAMILY_NOT_ALLOWED))

        // A token another account already holds is theirs, whatever this request says.
        val holder = db.read { tx -> tx.queryOne("SELECT account_id FROM billing_purchases WHERE purchase_token = ?", request.purchaseToken) { it.getObject("account_id", UUID::class.java) } }
        if (holder != null && holder != actor) return Outcome.Refused(Failure.Conflict(BillingReasons.PURCHASE_OTHER_ACCOUNT))

        val sub = try { play.subscription(request.purchaseToken) } catch (e: PlayRejected) {
            return Outcome.Refused(Failure.Invalid(BillingReasons.PURCHASE_INVALID))
        } catch (e: PlayUnavailable) {
            log.warn("billing.play_unavailable during=register reason={}", e.message)
            return Outcome.Refused(Failure.Unavailable)
        }
        if (request.productId !in sub.productIds) return Outcome.Refused(Failure.Invalid(BillingReasons.PURCHASE_INVALID))
        // Bound when bought: the app passes this account's obfuscated id, so a token lifted from
        // someone else's phone cannot be redeemed here.
        if (sub.obfuscatedAccountId != BillingIdentity.obfuscate(actor.toString())) return Outcome.Refused(Failure.Conflict(BillingReasons.PURCHASE_OTHER_ACCOUNT))

        val now = clock.instant()
        val refused = db.transaction { tx ->
            if (family != null && !ownsActiveCircle(tx, actor, family)) return@transaction BillingReasons.FAMILY_NOT_ALLOWED
            upsert(tx, request.purchaseToken, actor, request.productId, sub, now)
            if (family != null) tx.execute("UPDATE billing_purchases SET family_circle_id = ?, updated_at = ? WHERE purchase_token = ?", family, now, request.purchaseToken)
            null
        }
        if (refused != null) return Outcome.Refused(Failure.Denied(refused))
        acknowledgeIfNeeded(request.productId, request.purchaseToken, sub)
        return Outcome.Ok(entitlements(actor))
    }

    /** Points this person's family plan at a circle they own, or at none. */
    suspend fun setFamilyCircle(actor: UUID, circleId: String?): Outcome<EntitlementsResponse> {
        val circle = circleId?.let { uuidOrNull(it) ?: return Outcome.Refused(Failure.Invalid(BillingReasons.FAMILY_NOT_ALLOWED)) }
        val now = clock.instant()
        val refused = db.transaction { tx ->
            val plan = tx.query(
                "SELECT * FROM billing_purchases WHERE account_id = ? AND product_id = ? AND superseded_by IS NULL", actor, BillingProducts.PLUS_FAMILY
            ) { it.toRow() }.firstOrNull { entitles(it.state, it.expiresAt, now) } ?: return@transaction BillingReasons.FAMILY_NOT_ALLOWED
            if (circle != null && !ownsActiveCircle(tx, actor, circle)) return@transaction BillingReasons.FAMILY_NOT_ALLOWED
            tx.execute("UPDATE billing_purchases SET family_circle_id = ?, updated_at = ? WHERE purchase_token = ?", circle, now, plan.token)
            null
        }
        if (refused != null) return Outcome.Refused(Failure.Denied(refused))
        return Outcome.Ok(entitlements(actor))
    }

    /**
     * Play said something changed about [purchaseToken] (a real-time developer notification). The
     * notification's own content is not trusted: the purchase is read again from Play. A token this
     * server has never registered is ignored — the app registers it.
     */
    suspend fun refresh(purchaseToken: String): Boolean {
        val play = play ?: return false
        val row = db.read { tx -> tx.queryOne("SELECT * FROM billing_purchases WHERE purchase_token = ?", purchaseToken) { it.toRow() } } ?: return false
        val sub = try { play.subscription(purchaseToken) } catch (e: PlayRejected) {
            db.transaction { tx -> tx.execute("UPDATE billing_purchases SET state = ?, verified_at = ?, updated_at = ? WHERE purchase_token = ?", PurchaseStates.EXPIRED, clock.instant(), clock.instant(), purchaseToken) }
            return true
        }
        db.transaction { tx -> upsert(tx, purchaseToken, row.account, row.productId, sub, clock.instant()) }
        acknowledgeIfNeeded(row.productId, purchaseToken, sub)
        return true
    }

    // ---- internals -------------------------------------------------------------------------------

    private class Row(
        val token: String, val account: UUID, val productId: String, val state: String, val expiresAt: Instant?,
        val autoRenewing: Boolean, val acknowledged: Boolean, val testPurchase: Boolean, val familyCircleId: UUID?
    ) {
        fun toDto() = PurchaseDto(productId, state, expiresAt, autoRenewing, testPurchase)
    }

    private fun ResultSet.toRow() = Row(
        getString("purchase_token"), getObject("account_id", UUID::class.java), getString("product_id"), getString("state"),
        instantOrNull("expires_at"), getBoolean("auto_renewing"), getBoolean("acknowledged"), getBoolean("test_purchase"),
        getObject("family_circle_id", UUID::class.java)
    )

    /** The person's most useful current purchase: an entitling one if any, else the latest. */
    private fun ownBest(tx: Tx, actor: UUID, now: Instant): Row? {
        val rows = tx.query("SELECT * FROM billing_purchases WHERE account_id = ? AND superseded_by IS NULL ORDER BY updated_at DESC", actor) { it.toRow() }
        return rows.firstOrNull { entitles(it.state, it.expiresAt, now) } ?: rows.firstOrNull()
    }

    /**
     * A family plan covering [actor]: bought by the active owner of an active circle the actor is an
     * active member of, and the actor among its first [BillingLimits.FAMILY_MAX_MEMBERS] active members.
     */
    private fun familyCovering(tx: Tx, actor: UUID, now: Instant): Row? = tx.query(
        """
        SELECT p.* FROM billing_purchases p
        JOIN circles c ON c.id = p.family_circle_id AND c.lifecycle = 'active'
        JOIN memberships owner ON owner.circle_id = c.id AND owner.account_id = p.account_id AND owner.role = 'Owner' AND owner.state = 'Active'
        JOIN (
            SELECT circle_id, account_id, row_number() OVER (PARTITION BY circle_id ORDER BY since, account_id) AS place
            FROM memberships WHERE state = 'Active'
        ) m ON m.circle_id = c.id AND m.account_id = ?
        WHERE p.product_id = ? AND p.superseded_by IS NULL AND m.place <= ?
        """.trimIndent(),
        actor, BillingProducts.PLUS_FAMILY, BillingLimits.FAMILY_MAX_MEMBERS
    ) { it.toRow() }.firstOrNull { entitles(it.state, it.expiresAt, now) }

    private fun ownsActiveCircle(tx: Tx, actor: UUID, circle: UUID): Boolean = tx.queryOne(
        "SELECT 1 FROM memberships m JOIN circles c ON c.id = m.circle_id WHERE m.circle_id = ? AND m.account_id = ? AND m.role = 'Owner' AND m.state = 'Active' AND c.lifecycle = 'active'",
        circle, actor
    ) { true } == true

    private fun upsert(tx: Tx, token: String, account: UUID, productId: String, sub: PlaySubscription, now: Instant) {
        tx.execute(
            """
            INSERT INTO billing_purchases (purchase_token, account_id, product_id, state, expires_at, auto_renewing, acknowledged, test_purchase, verified_at, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (purchase_token) DO UPDATE SET state = EXCLUDED.state, expires_at = EXCLUDED.expires_at,
                auto_renewing = EXCLUDED.auto_renewing, acknowledged = billing_purchases.acknowledged OR EXCLUDED.acknowledged,
                test_purchase = EXCLUDED.test_purchase, verified_at = EXCLUDED.verified_at, updated_at = EXCLUDED.updated_at
            """.trimIndent(),
            token, account, productId, sub.state, sub.expiresAt, sub.autoRenewing, sub.acknowledged, sub.testPurchase, now, now, now
        )
        // An upgrade or resubscription replaces the purchase it links to — only ever one of this account's own.
        sub.linkedPurchaseToken?.let { old ->
            tx.execute("UPDATE billing_purchases SET superseded_by = ?, updated_at = ? WHERE purchase_token = ? AND account_id = ?", token, now, old, account)
        }
    }

    /** Play refunds a purchase not acknowledged within three days; a failure is retried on the next refresh. */
    private suspend fun acknowledgeIfNeeded(productId: String, token: String, sub: PlaySubscription) {
        if (sub.acknowledged || sub.state !in setOf(PurchaseStates.ACTIVE, PurchaseStates.IN_GRACE_PERIOD)) return
        val play = play ?: return
        try {
            play.acknowledge(productId, token)
            db.transaction { tx -> tx.execute("UPDATE billing_purchases SET acknowledged = true, updated_at = ? WHERE purchase_token = ?", clock.instant(), token) }
        } catch (e: PlayUnavailable) {
            log.warn("billing.acknowledge_failed reason={}", e.message)
        }
    }

    /** A purchase whose expiry passed while we heard nothing (a missed notification): ask Play once. */
    private suspend fun refreshLapsed(actor: UUID, now: Instant) {
        if (play == null) return
        val lapsed = db.read { tx ->
            tx.query(
                "SELECT purchase_token FROM billing_purchases WHERE account_id = ? AND superseded_by IS NULL AND state IN ('active', 'in_grace_period') AND expires_at < ? AND verified_at < ?",
                actor, now, now.minus(RECHECK_AFTER)
            ) { it.getString("purchase_token") }
        }
        lapsed.forEach { token -> runCatching { refresh(token) }.onFailure { log.warn("billing.refresh_failed reason={}", it::class.simpleName) } }
    }

    private fun uuidOrNull(s: String) = runCatching { UUID.fromString(s) }.getOrNull()

    companion object {
        private const val MAX_TOKEN = 512

        /** A renewal Play has not told us about yet is believed for this long past the old expiry. */
        val RENEWAL_LEEWAY: Duration = Duration.ofDays(3)

        /** How often a lapsed-looking purchase is re-read from Play, at most. */
        val RECHECK_AFTER: Duration = Duration.ofMinutes(10)

        /**
         * Play's states mapped to access. Active and in its grace period (a payment problem Play is
         * retrying): yes. Canceled: until the paid time runs out. On hold, paused, pending, expired: no.
         */
        fun entitles(state: String, expiresAt: Instant?, now: Instant): Boolean = when (state) {
            PurchaseStates.ACTIVE, PurchaseStates.IN_GRACE_PERIOD -> expiresAt == null || now.isBefore(expiresAt.plus(RENEWAL_LEEWAY))
            PurchaseStates.CANCELED -> expiresAt != null && now.isBefore(expiresAt)
            else -> false
        }
    }
}
