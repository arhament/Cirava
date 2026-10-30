package com.cirava.app.features.membership

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.data.billing.BillingGateway
import com.cirava.app.data.billing.BillingResult
import com.cirava.app.data.billing.PlanOffer
import com.cirava.app.data.billing.PlayStore
import com.cirava.app.data.billing.PurchaseHost
import com.cirava.app.data.billing.StoreResult
import com.cirava.app.data.billing.StoreUpdate
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.contract.v1.BillingIdentity
import com.cirava.contract.v1.BillingProducts
import com.cirava.contract.v1.EntitlementsResponse
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** What Play can sell on this phone right now. */
sealed interface StoreState {
    data object Checking : StoreState
    data class Ready(val offers: List<PlanOffer>) : StoreState
    /** This deployment does not sell membership yet: the server cannot verify a purchase. */
    data object NotOnSale : StoreState
    /** Google Play is not usable on this phone (no Play Store, no account, or its service is down). */
    data object PlayUnavailable : StoreState
}

sealed interface MembershipState {
    data object NoBackend : MembershipState
    data object Loading : MembershipState
    data object Unreachable : MembershipState
    data class Content(
        val entitlements: EntitlementsResponse,
        val store: StoreState,
        val busy: Boolean = false
    ) : MembershipState
}

/**
 * Membership (docs/adr/0052). Every line the screen shows is the server's answer or Play's: the
 * plan comes from the server, which verified the purchase with Play; prices come from Play. A
 * purchase is called done only when the server says Plus is on.
 */
@HiltViewModel
class MembershipViewModel @Inject constructor(
    gateway: Optional<BillingGateway>,
    private val store: PlayStore,
    private val identity: IdentityRepository
) : ViewModel() {
    private val gateway: BillingGateway? = gateway.orElse(null)
    private val mutableState = MutableStateFlow<MembershipState>(if (this.gateway == null) MembershipState.NoBackend else MembershipState.Loading)
    val state: StateFlow<MembershipState> = mutableState.asStateFlow()

    private val mutableMessage = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = mutableMessage.asStateFlow()

    /** The circle a family plan bought now should cover; chosen on the screen before buying. */
    private var pendingFamilyCircle: String? = null

    init {
        viewModelScope.launch {
            store.updates.collect { update ->
                when (update) {
                    is StoreUpdate.Purchased -> registerAll(update.purchases.map { Triple(it.productIds, it.token, it.pending) }, fromPurchase = true)
                    StoreUpdate.Cancelled -> busy(false)
                    is StoreUpdate.Failed -> { mutableMessage.value = "Google Play couldn't complete that. Nothing was charged by Cirava."; busy(false) }
                }
            }
        }
    }

    fun refresh() {
        val gateway = gateway ?: return
        viewModelScope.launch {
            val entitlements = when (val r = gateway.entitlements()) {
                is BillingResult.Ok -> r.value
                is BillingResult.Refused -> { mutableMessage.value = r.message; mutableState.value = MembershipState.Unreachable; return@launch }
                BillingResult.Unreachable -> { mutableState.value = MembershipState.Unreachable; return@launch }
            }
            mutableState.value = MembershipState.Content(entitlements, if (entitlements.purchasable) StoreState.Checking else StoreState.NotOnSale)
            if (!entitlements.purchasable) return@launch
            val storeState = when (val offers = store.offers()) {
                is StoreResult.Ok -> StoreState.Ready(offers.value)
                is StoreResult.Unavailable -> StoreState.PlayUnavailable
            }
            mutableState.update { (it as? MembershipState.Content)?.copy(store = storeState) ?: it }
            // A purchase Play holds but the server has not seen (the app closed mid-purchase, a new phone):
            // hand it over now. The server verifies it; nothing here assumes it is good.
            (store.owned() as? StoreResult.Ok)?.value?.let { owned ->
                val known = entitlements.purchase
                registerAll(owned.filter { known == null || it.productIds.firstOrNull() != known.productId || known.state != "active" }
                    .map { Triple(it.productIds, it.token, it.pending) }, fromPurchase = false)
            }
        }
    }

    fun buy(host: PurchaseHost, offer: PlanOffer, familyCircleId: String?) {
        val account = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId ?: return
        pendingFamilyCircle = familyCircleId.takeIf { offer.productId == BillingProducts.PLUS_FAMILY }
        busy(true)
        viewModelScope.launch {
            if (store.launch(host, offer, BillingIdentity.obfuscate(account.value)) is StoreResult.Unavailable) {
                mutableMessage.value = "Google Play isn't available on this phone right now."
                busy(false)
            }
        }
    }

    fun setFamilyCircle(circleId: String?) {
        val gateway = gateway ?: return
        busy(true)
        viewModelScope.launch {
            when (val r = gateway.setFamilyCircle(circleId)) {
                is BillingResult.Ok -> { show(r.value); mutableMessage.value = if (circleId == null) "Your family plan covers only you now." else "Your family plan now covers that circle." }
                is BillingResult.Refused -> { mutableMessage.value = r.message; busy(false) }
                BillingResult.Unreachable -> { mutableMessage.value = "Cirava couldn't be reached. Nothing changed."; busy(false) }
            }
        }
    }

    fun consumeMessage() { mutableMessage.value = null }

    private suspend fun registerAll(purchases: List<Triple<List<String>, String, Boolean>>, fromPurchase: Boolean) {
        val gateway = gateway ?: return
        for ((products, token, pending) in purchases) {
            if (pending) {
                mutableMessage.value = "Your payment is pending with Google Play. Plus starts when Google Play confirms it."
                continue
            }
            val product = products.firstOrNull { it in BillingProducts.ALL } ?: continue
            when (val r = gateway.register(product, token, pendingFamilyCircle.takeIf { product == BillingProducts.PLUS_FAMILY })) {
                is BillingResult.Ok -> {
                    show(r.value)
                    if (fromPurchase) mutableMessage.value = if (r.value.plan == "plus") "Cirava Plus is on. Thank you." else "Google Play reported the purchase, but Cirava couldn't confirm it yet."
                }
                is BillingResult.Refused -> mutableMessage.value = r.message
                // The purchase is safe with Play; the next refresh hands it over again.
                BillingResult.Unreachable -> mutableMessage.value = "Your purchase is safe with Google Play. Cirava will confirm it when it can be reached."
            }
        }
        pendingFamilyCircle = null
        busy(false)
    }

    private fun show(entitlements: EntitlementsResponse) {
        mutableState.update { (it as? MembershipState.Content)?.copy(entitlements = entitlements, busy = false) ?: MembershipState.Content(entitlements, StoreState.Checking) }
    }

    private fun busy(on: Boolean) {
        mutableState.update { (it as? MembershipState.Content)?.copy(busy = on) ?: it }
    }
}
