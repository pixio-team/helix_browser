package com.helix.browser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.helix.browser.R
import com.helix.browser.billing.BillingManager
import com.helix.browser.billing.BillingManager.Plan
import com.helix.browser.billing.BillingManager.PlanType
import com.helix.browser.billing.BillingManager.PlansState
import com.helix.browser.billing.BillingManager.PurchaseEvent
import com.helix.browser.databinding.ActivityPremiumBinding
import kotlinx.coroutines.launch

/**
 * Helix Plus paywall. Everything a buyer needs to decide is on this one
 * screen, as Play's subscription policy requires: what is included, the price
 * and billing period exactly as Play reports them, the trial length, how to
 * cancel, and a way to restore an existing purchase.
 */
class PremiumActivity : BaseActivity() {

    private lateinit var binding: ActivityPremiumBinding
    private lateinit var billing: BillingManager

    private var plans: List<Plan> = emptyList()
    private var selected: PlanType = PlanType.YEARLY

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPremiumBinding.inflate(layoutInflater)
        setContentView(binding.root)
        overridePendingTransitionCompat(R.anim.slide_in_right, R.anim.fade_out)
        billing = BillingManager.getInstance(this)

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.planYearly.setOnClickListener { select(PlanType.YEARLY) }
        binding.planLifetime.setOnClickListener { select(PlanType.LIFETIME) }
        binding.btnPurchase.setOnClickListener { purchase() }
        binding.btnRetry.setOnClickListener {
            showLoading()
            billing.refresh()
        }
        binding.btnRestore.setOnClickListener {
            billing.refresh()
            Toast.makeText(this, R.string.plus_restore_checking, Toast.LENGTH_SHORT).show()
        }
        binding.btnManage.setOnClickListener { openManageSubscription() }
        val privacyUrl = getString(R.string.privacy_policy_url)
        binding.btnPrivacy.isVisible = privacyUrl.isNotEmpty()
        binding.btnPrivacy.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(privacyUrl)))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { billing.plans.collect { render() } }
                launch { billing.isPremium.collect { render() } }
                launch { billing.events.collect { onPurchaseEvent(it) } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Picks up purchases completed outside this screen (Play Store app,
        // another device, a pending payment that cleared).
        billing.refresh()
    }

    override fun finish() {
        super.finish()
        overrideCloseTransitionCompat(R.anim.fade_in, R.anim.slide_out_left)
    }

    private fun showLoading() {
        binding.progress.isVisible = true
        binding.groupPlans.isVisible = false
        binding.groupUnavailable.isVisible = false
        binding.groupOwned.isVisible = false
    }

    private fun render() {
        val state = billing.plans.value
        val owned = billing.isPremium.value
        binding.groupOwned.isVisible = owned
        binding.progress.isVisible = !owned && state is PlansState.Loading
        binding.groupUnavailable.isVisible = !owned && state is PlansState.Unavailable
        binding.groupPlans.isVisible = !owned && state is PlansState.Ready
        if (owned || state !is PlansState.Ready) return

        plans = state.plans
        val yearly = plan(PlanType.YEARLY)
        val lifetime = plan(PlanType.LIFETIME)
        binding.planYearly.isVisible = yearly != null
        binding.planLifetime.isVisible = lifetime != null
        yearly?.let {
            binding.tvYearlyPrice.text = getString(R.string.plus_price_per_year, it.formattedPrice)
            binding.tvYearlyTrial.isVisible = it.trialDays > 0
            binding.tvYearlyTrial.text = resources.getQuantityString(R.plurals.plus_trial_badge, it.trialDays, it.trialDays)
        }
        lifetime?.let { binding.tvLifetimePrice.text = it.formattedPrice }
        if (plan(selected) == null) selected = plans.first().type
        select(selected)
    }

    private fun plan(type: PlanType): Plan? = plans.firstOrNull { it.type == type }

    private fun select(type: PlanType) {
        val plan = plan(type) ?: return
        selected = type
        binding.planYearly.isSelected = type == PlanType.YEARLY
        binding.planLifetime.isSelected = type == PlanType.LIFETIME
        when {
            type == PlanType.LIFETIME -> {
                binding.btnPurchase.text = getString(R.string.plus_cta_lifetime, plan.formattedPrice)
                binding.tvDisclosure.text = getString(R.string.plus_disclosure_lifetime, plan.formattedPrice)
            }
            plan.trialDays > 0 -> {
                binding.btnPurchase.setText(R.string.plus_cta_trial)
                binding.tvDisclosure.text = resources.getQuantityString(
                    R.plurals.plus_disclosure_trial, plan.trialDays, plan.trialDays, plan.formattedPrice
                )
            }
            else -> {
                binding.btnPurchase.text = getString(R.string.plus_cta_yearly, plan.formattedPrice)
                binding.tvDisclosure.text = getString(R.string.plus_disclosure_yearly, plan.formattedPrice)
            }
        }
    }

    private fun purchase() {
        val plan = plan(selected) ?: return
        if (!billing.launchPurchase(this, plan)) {
            Toast.makeText(this, R.string.plus_purchase_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun onPurchaseEvent(event: PurchaseEvent) {
        val message = when (event) {
            PurchaseEvent.COMPLETED -> R.string.plus_purchase_done
            PurchaseEvent.PENDING -> R.string.plus_purchase_pending
            PurchaseEvent.ALREADY_OWNED -> R.string.plus_purchase_restored
            PurchaseEvent.FAILED -> R.string.plus_purchase_failed
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun openManageSubscription() {
        val uri = Uri.parse("https://play.google.com/store/account/subscriptions").buildUpon()
            .appendQueryParameter("sku", BillingManager.SUBSCRIPTION_ID)
            .appendQueryParameter("package", packageName)
            .build()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.open_external_no_app, Toast.LENGTH_SHORT).show()
        }
    }
}
