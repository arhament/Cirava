package com.cirava.app.data.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.cirava.contract.v1.BillingProducts
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** A plan Google Play offers this phone, priced by Play in the person's own currency. */
data class PlanOffer(
    val productId: String,
    val name: String,
    /** Play's formatted price, e.g. "Rs 900.00". Never computed here. */
    val price: String,
    /** ISO-8601 billing period from Play, e.g. "P1M". */
    val period: String,
    /** Play's handle for this offer; opaque to everything but [PlayStore.launch]. */
    val handle: Any
)

/** A purchase as the phone's Play Store reports it. Only a hint: the server verifies it with Play. */
data class StorePurchase(val productIds: List<String>, val token: String, val pending: Boolean)

sealed interface StoreUpdate {
    data class Purchased(val purchases: List<StorePurchase>) : StoreUpdate
    data object Cancelled : StoreUpdate
    data class Failed(val code: Int) : StoreUpdate
}

/** The screen Play's purchase sheet opens over. Asked for only when the sheet opens. */
fun interface PurchaseHost {
    fun activity(): Activity
}

sealed interface StoreResult<out T> {
    data class Ok<T>(val value: T) : StoreResult<T>
    /** Play Billing is not usable on this phone right now (no Play Store, no Google account, service down). */
    data class Unavailable(val code: Int) : StoreResult<Nothing>
}

/**
 * Google Play on this phone, as far as membership needs it. [PlayBillingStore] is the real one;
 * tests provide their own, since Play's dialogs cannot be driven from a test.
 */
interface PlayStore {
    val updates: SharedFlow<StoreUpdate>
    suspend fun offers(): StoreResult<List<PlanOffer>>
    suspend fun owned(): StoreResult<List<StorePurchase>>

    /** Opens Play's purchase sheet. The outcome arrives on [updates]. */
    suspend fun launch(host: PurchaseHost, offer: PlanOffer, obfuscatedAccountId: String): StoreResult<Unit>
}

/**
 * Play Billing Library 8. The obfuscated account id ties a purchase to the Cirava account that
 * made it, so the server can refuse a token redeemed by anybody else (docs/adr/0052).
 */
class PlayBillingStore(context: Context) : PlayStore {
    private val mutableUpdates = MutableSharedFlow<StoreUpdate>(extraBufferCapacity = 8)
    override val updates: SharedFlow<StoreUpdate> = mutableUpdates.asSharedFlow()

    private val client: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener { result, purchases ->
            mutableUpdates.tryEmit(
                when (result.responseCode) {
                    BillingClient.BillingResponseCode.OK -> StoreUpdate.Purchased(purchases.orEmpty().map { it.toStore() })
                    BillingClient.BillingResponseCode.USER_CANCELED -> StoreUpdate.Cancelled
                    else -> StoreUpdate.Failed(result.responseCode)
                }
            )
        }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    private suspend fun connect(): Int {
        if (client.isReady) return BillingClient.BillingResponseCode.OK
        return suspendCancellableCoroutine { cont ->
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: com.android.billingclient.api.BillingResult) {
                    if (cont.isActive) cont.resume(result.responseCode)
                }
                override fun onBillingServiceDisconnected() = Unit
            })
        }
    }

    override suspend fun offers(): StoreResult<List<PlanOffer>> {
        val code = connect()
        if (code != BillingClient.BillingResponseCode.OK) return StoreResult.Unavailable(code)
        val params = QueryProductDetailsParams.newBuilder().setProductList(
            BillingProducts.ALL.map { id ->
                QueryProductDetailsParams.Product.newBuilder().setProductId(id).setProductType(BillingClient.ProductType.SUBS).build()
            }
        ).build()
        return suspendCancellableCoroutine { cont ->
            client.queryProductDetailsAsync(params) { result, found ->
                if (!cont.isActive) return@queryProductDetailsAsync
                if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                    cont.resume(StoreResult.Unavailable(result.responseCode))
                    return@queryProductDetailsAsync
                }
                val offers = found.productDetailsList.mapNotNull { product ->
                    // The base plan (no offer id) when there is one: its price is the one that recurs.
                    val offer = product.subscriptionOfferDetails?.let { list -> list.firstOrNull { it.offerId == null } ?: list.firstOrNull() } ?: return@mapNotNull null
                    val phase = offer.pricingPhases.pricingPhaseList.lastOrNull() ?: return@mapNotNull null
                    PlanOffer(product.productId, product.name, phase.formattedPrice, phase.billingPeriod, product to offer.offerToken)
                }
                cont.resume(StoreResult.Ok(offers.sortedBy { BillingProducts.ALL.indexOf(it.productId) }))
            }
        }
    }

    override suspend fun owned(): StoreResult<List<StorePurchase>> {
        val code = connect()
        if (code != BillingClient.BillingResponseCode.OK) return StoreResult.Unavailable(code)
        val params = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()
        return suspendCancellableCoroutine { cont ->
            client.queryPurchasesAsync(params) { result, purchases ->
                if (!cont.isActive) return@queryPurchasesAsync
                cont.resume(
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) StoreResult.Ok(purchases.map { it.toStore() })
                    else StoreResult.Unavailable(result.responseCode)
                )
            }
        }
    }

    override suspend fun launch(host: PurchaseHost, offer: PlanOffer, obfuscatedAccountId: String): StoreResult<Unit> {
        val code = connect()
        if (code != BillingClient.BillingResponseCode.OK) return StoreResult.Unavailable(code)
        @Suppress("UNCHECKED_CAST")
        val handle = offer.handle as Pair<ProductDetails, String>
        val (product, offerToken) = handle
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(product).setOfferToken(offerToken).build()))
            .setObfuscatedAccountId(obfuscatedAccountId)
            .build()
        val result = client.launchBillingFlow(host.activity(), params)
        return if (result.responseCode == BillingClient.BillingResponseCode.OK) StoreResult.Ok(Unit) else StoreResult.Unavailable(result.responseCode)
    }

    private fun Purchase.toStore() = StorePurchase(products, purchaseToken, pending = purchaseState == Purchase.PurchaseState.PENDING)
}
