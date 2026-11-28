package com.helix.browser.billing

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClient.ProductType
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Helix Plus entitlement backed by Google Play Billing.
 *
 * Two products grant the same entitlement:
 *  - [SUBSCRIPTION_ID]: subscription with the base plan [BASE_PLAN_YEARLY]
 *    (optionally carrying a free-trial offer configured in Play Console)
 *  - [LIFETIME_ID]: non-consumable one-time product
 *
 * Prices are only ever taken from Play; when product details are unavailable
 * the paywall shows an "unavailable" state instead of a guessed price.
 */
class BillingManager private constructor(context: Context) : PurchasesUpdatedListener {

    enum class PlanType { YEARLY, LIFETIME }

    class Plan(
        val type: PlanType,
        val formattedPrice: String,
        /** Length of the free trial in days, 0 when the user gets none. */
        val trialDays: Int,
        internal val details: ProductDetails,
        internal val offerToken: String?
    )

    sealed class PlansState {
        object Loading : PlansState()
        object Unavailable : PlansState()
        class Ready(val plans: List<Plan>) : PlansState()
    }

    enum class PurchaseEvent { COMPLETED, PENDING, FAILED, ALREADY_OWNED }

    companion object {
        const val SUBSCRIPTION_ID = "helix_plus"
        const val BASE_PLAN_YEARLY = "yearly"
        const val LIFETIME_ID = "helix_plus_lifetime"

        private const val TAG = "BillingManager"
        private const val PREFS_NAME = "helix_billing"
        private const val KEY_IS_PREMIUM = "is_premium"
        private const val MAX_CONNECT_ATTEMPTS = 5
        private const val MAX_ACK_ATTEMPTS = 3

        // getInstance() always promotes the argument to applicationContext
        // below, so the singleton can never hold an Activity reference.
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: BillingManager? = null

        fun getInstance(context: Context): BillingManager {
            return instance ?: synchronized(this) {
                instance ?: BillingManager(context.applicationContext).also { instance = it }
            }
        }

        /** Free-trial length of an offer, from its zero-priced pricing phase. */
        internal fun trialDays(billingPeriods: List<Pair<Long, String>>): Int {
            val free = billingPeriods.firstOrNull { it.first == 0L } ?: return 0
            return isoPeriodToDays(free.second)
        }

        /** "P7D" -> 7, "P1W" -> 7, "P2W" -> 14, "P1M" -> 30. Unknown -> 0. */
        internal fun isoPeriodToDays(period: String): Int {
            val match = Regex("^P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)W)?(?:(\\d+)D)?$").find(period) ?: return 0
            val (y, m, w, d) = match.destructured
            return (y.toIntOrNull() ?: 0) * 365 + (m.toIntOrNull() ?: 0) * 30 +
                (w.toIntOrNull() ?: 0) * 7 + (d.toIntOrNull() ?: 0)
        }
    }

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())

    // The cached flag only bridges the gap until Play answers on this launch;
    // every successful purchase query overwrites it.
    private val _isPremium = MutableStateFlow(prefs.getBoolean(KEY_IS_PREMIUM, false))
    val isPremium: StateFlow<Boolean> = _isPremium.asStateFlow()

    private val _plans = MutableStateFlow<PlansState>(PlansState.Loading)
    val plans: StateFlow<PlansState> = _plans.asStateFlow()

    private val _events = MutableSharedFlow<PurchaseEvent>(
        extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<PurchaseEvent> = _events.asSharedFlow()

    private val billingClient = BillingClient.newBuilder(context)
        .setListener(this)
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    private var connecting = false
    private var connectAttempts = 0

    // Results of the two purchase queries; null until that query succeeded.
    private var subscriptionActive: Boolean? = null
    private var lifetimeOwned: Boolean? = null
    private var yearlyPlan: Plan? = null
    private var lifetimePlan: Plan? = null
    private var pendingDetailQueries = 0

    init {
        connect()
    }

    /** Re-checks entitlement and prices. Call from onResume of billing UI. */
    fun refresh() {
        if (_plans.value is PlansState.Unavailable) _plans.value = PlansState.Loading
        if (billingClient.isReady) {
            queryProducts()
            queryPurchases()
        } else {
            connectAttempts = 0
            connect()
        }
    }

    private fun connect() {
        if (connecting || billingClient.isReady) return
        connecting = true
        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                connecting = false
                if (result.responseCode == BillingResponseCode.OK) {
                    connectAttempts = 0
                    queryProducts()
                    queryPurchases()
                } else {
                    Log.w(TAG, "Billing setup failed: ${result.responseCode} ${result.debugMessage}")
                    retryConnect()
                }
            }

            override fun onBillingServiceDisconnected() {
                // enableAutoServiceReconnection() re-establishes the binding
                // on the next API call; nothing to do here.
                connecting = false
            }
        })
    }

    private fun retryConnect() {
        if (++connectAttempts >= MAX_CONNECT_ATTEMPTS) {
            if (_plans.value is PlansState.Loading) _plans.value = PlansState.Unavailable
            return
        }
        handler.postDelayed({ connect() }, 2000L shl connectAttempts)
    }

    // --- Products ---

    private fun queryProducts() {
        pendingDetailQueries = 2
        queryDetails(SUBSCRIPTION_ID, ProductType.SUBS) { details ->
            yearlyPlan = details?.let { yearlyPlanFrom(it) }
        }
        queryDetails(LIFETIME_ID, ProductType.INAPP) { details ->
            lifetimePlan = details?.oneTimePurchaseOfferDetails?.let { offer ->
                Plan(PlanType.LIFETIME, offer.formattedPrice, 0, details, null)
            }
        }
    }

    private fun queryDetails(productId: String, type: String, onResult: (ProductDetails?) -> Unit) {
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                listOf(
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(productId)
                        .setProductType(type)
                        .build()
                )
            )
            .build()
        billingClient.queryProductDetailsAsync(params) { result, detailsResult ->
            handler.post {
                val details = if (result.responseCode == BillingResponseCode.OK) {
                    detailsResult.productDetailsList.firstOrNull { it.productId == productId }
                } else null
                onResult(details)
                if (--pendingDetailQueries <= 0) publishPlans()
            }
        }
    }

    private fun publishPlans() {
        val available = listOfNotNull(yearlyPlan, lifetimePlan)
        _plans.value = if (available.isEmpty()) PlansState.Unavailable else PlansState.Ready(available)
    }

    // Picks the yearly base plan; among its offers prefers the one with a free
    // trial. Play only returns offers this account is eligible for.
    private fun yearlyPlanFrom(details: ProductDetails): Plan? {
        val offers = details.subscriptionOfferDetails
            ?.filter { it.basePlanId == BASE_PLAN_YEARLY }
            ?.takeIf { it.isNotEmpty() } ?: return null
        val scored = offers.map { offer ->
            val phases = offer.pricingPhases.pricingPhaseList
            offer to trialDays(phases.map { it.priceAmountMicros to it.billingPeriod })
        }
        val (offer, trial) = scored.maxByOrNull { it.second } ?: return null
        // The recurring price is the last phase (after any trial/intro phase).
        val price = offer.pricingPhases.pricingPhaseList.lastOrNull()?.formattedPrice ?: return null
        return Plan(PlanType.YEARLY, price, trial, details, offer.offerToken)
    }

    /** @return false when the purchase sheet could not be shown. */
    fun launchPurchase(activity: Activity, plan: Plan): Boolean {
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(plan.details)
            .apply { plan.offerToken?.let { setOfferToken(it) } }
            .build()
        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .build()
        val result = billingClient.launchBillingFlow(activity, flowParams)
        return result.responseCode == BillingResponseCode.OK
    }

    // --- Purchases / entitlement ---

    private fun queryPurchases() {
        queryPurchases(ProductType.SUBS, SUBSCRIPTION_ID) { subscriptionActive = it }
        queryPurchases(ProductType.INAPP, LIFETIME_ID) { lifetimeOwned = it }
    }

    private fun queryPurchases(type: String, productId: String, onOwned: (Boolean) -> Unit) {
        val params = QueryPurchasesParams.newBuilder().setProductType(type).build()
        billingClient.queryPurchasesAsync(params) { result, purchases ->
            if (result.responseCode != BillingResponseCode.OK) return@queryPurchasesAsync
            handler.post {
                onOwned(purchases.any { it.grants(productId) })
                purchases.forEach { acknowledgeIfNeeded(it) }
                updateEntitlement()
            }
        }
    }

    private fun Purchase.grants(productId: String): Boolean =
        purchaseState == Purchase.PurchaseState.PURCHASED && products.contains(productId)

    private fun updateEntitlement() {
        val sub = subscriptionActive
        val lifetime = lifetimeOwned
        // Revoke only once both queries have answered; a single known "true"
        // is enough to grant.
        val premium = when {
            sub == true || lifetime == true -> true
            sub == false && lifetime == false -> false
            else -> return
        }
        if (_isPremium.value != premium) {
            _isPremium.value = premium
            prefs.edit().putBoolean(KEY_IS_PREMIUM, premium).apply()
        }
    }

    override fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
        handler.post {
            when (result.responseCode) {
                BillingResponseCode.OK -> {
                    var completed = false
                    var pending = false
                    purchases.orEmpty().forEach { purchase ->
                        when {
                            purchase.grants(SUBSCRIPTION_ID) -> { subscriptionActive = true; completed = true }
                            purchase.grants(LIFETIME_ID) -> { lifetimeOwned = true; completed = true }
                            purchase.purchaseState == Purchase.PurchaseState.PENDING -> pending = true
                        }
                        acknowledgeIfNeeded(purchase)
                    }
                    updateEntitlement()
                    if (completed) _events.tryEmit(PurchaseEvent.COMPLETED)
                    else if (pending) _events.tryEmit(PurchaseEvent.PENDING)
                }
                BillingResponseCode.USER_CANCELED -> Unit
                BillingResponseCode.ITEM_ALREADY_OWNED -> {
                    queryPurchases()
                    _events.tryEmit(PurchaseEvent.ALREADY_OWNED)
                }
                else -> {
                    Log.w(TAG, "Purchase failed: ${result.responseCode} ${result.debugMessage}")
                    _events.tryEmit(PurchaseEvent.FAILED)
                }
            }
        }
    }

    // Play refunds purchases that are not acknowledged within three days, so a
    // failed acknowledge is retried here and again on every refresh().
    private fun acknowledgeIfNeeded(purchase: Purchase, attempt: Int = 1) {
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED || purchase.isAcknowledged) return
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        billingClient.acknowledgePurchase(params) { result ->
            if (result.responseCode != BillingResponseCode.OK && attempt < MAX_ACK_ATTEMPTS) {
                handler.postDelayed({ acknowledgeIfNeeded(purchase, attempt + 1) }, 5000L * attempt)
            }
        }
    }
}
