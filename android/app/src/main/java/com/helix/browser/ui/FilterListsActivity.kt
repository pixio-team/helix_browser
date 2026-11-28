package com.helix.browser.ui

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.helix.browser.R
import com.helix.browser.adblock.AdBlocker
import com.helix.browser.adblock.FilterRepository
import com.helix.browser.billing.BillingManager
import com.helix.browser.databinding.ActivityFilterListsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows which filter lists power ad blocking and lets the user manage them. */
class FilterListsActivity : BaseActivity() {

    private lateinit var binding: ActivityFilterListsBinding
    private var updating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFilterListsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        overridePendingTransitionCompat(R.anim.slide_in_right, R.anim.fade_out)

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.btnUpdate.setOnClickListener { updateNow() }
        binding.btnAddCustom.setOnClickListener { onAddCustom() }

        lifecycleScope.launch {
            // Entitlement can change while this screen is open (purchase flow).
            BillingManager.getInstance(this@FilterListsActivity).isPremium.collect { render() }
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun finish() {
        super.finish()
        overrideCloseTransitionCompat(R.anim.fade_in, R.anim.slide_out_left)
    }

    private fun isPremium() = BillingManager.getInstance(this).isPremium.value

    private fun render() {
        val lastUpdate = FilterRepository.lastUpdate(this)
        binding.tvStatus.text = if (lastUpdate == 0L) {
            getString(R.string.filter_lists_summary_seed, AdBlocker.ruleCount)
        } else {
            getString(
                R.string.filter_lists_summary, AdBlocker.ruleCount,
                DateUtils.getRelativeTimeSpanString(lastUpdate, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            )
        }

        binding.builtInContainer.removeAllViews()
        FilterRepository.builtInLists.forEach { list ->
            addRow(binding.builtInContainer, list.title, listSubtitle(list), null)
        }

        binding.customContainer.removeAllViews()
        FilterRepository.customLists(this).forEach { list ->
            addRow(binding.customContainer, list.title, listSubtitle(list)) { confirmRemove(list) }
        }
        binding.btnAddCustom.setText(
            if (isPremium()) R.string.filter_lists_add_custom else R.string.filter_lists_add_custom_plus
        )

        binding.allowlistContainer.removeAllViews()
        val sites = AdBlocker.allowlistedSites()
        binding.tvAllowlistEmpty.isVisible = sites.isEmpty()
        sites.forEach { site ->
            addRow(binding.allowlistContainer, site, null) { confirmReEnable(site) }
        }
    }

    private fun listSubtitle(list: FilterRepository.FilterList): String {
        val rules = FilterRepository.ruleCount(this, list)
        return if (rules < 0) getString(R.string.filter_list_not_downloaded)
        else getString(R.string.filter_list_rules, rules)
    }

    private fun addRow(container: LinearLayout, title: String, subtitle: String?, onClick: (() -> Unit)?) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_filter_list, container, false)
        row.findViewById<TextView>(R.id.title).text = title
        row.findViewById<TextView>(R.id.subtitle).apply {
            text = subtitle
            isVisible = subtitle != null
        }
        if (onClick != null) row.setOnClickListener { onClick() } else row.isClickable = false
        container.addView(row)
    }

    private fun updateNow() {
        if (updating) return
        updating = true
        binding.btnUpdate.isEnabled = false
        binding.btnUpdate.setText(R.string.filter_lists_updating)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { FilterRepository.update(applicationContext) }
            updating = false
            binding.btnUpdate.isEnabled = true
            binding.btnUpdate.setText(R.string.filter_lists_update_now)
            val total = FilterRepository.builtInLists.size + if (isPremium()) FilterRepository.customLists(this@FilterListsActivity).size else 0
            val message = when {
                result.failed == 0 -> getString(R.string.filter_lists_update_done)
                result.failed >= total -> getString(R.string.filter_lists_update_failed)
                else -> getString(R.string.filter_lists_update_partial, result.failed)
            }
            Toast.makeText(this@FilterListsActivity, message, Toast.LENGTH_LONG).show()
            render()
        }
    }

    private fun onAddCustom() {
        if (!isPremium()) {
            startActivity(Intent(this, PremiumActivity::class.java))
            return
        }
        val padding = (20 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            hint = getString(R.string.filter_lists_add_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.hint_color))
        }
        val frame = android.widget.FrameLayout(this).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.filter_lists_add_custom)
            .setMessage(R.string.filter_lists_add_message)
            .setView(frame)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (FilterRepository.addCustomList(this, input.text.toString())) {
                    render()
                    updateNow()
                } else {
                    Toast.makeText(this, R.string.filter_lists_add_invalid, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmRemove(list: FilterRepository.FilterList) {
        MaterialAlertDialogBuilder(this)
            .setTitle(list.title)
            .setMessage(R.string.filter_lists_remove_message)
            .setPositiveButton(R.string.filter_lists_remove) { _, _ ->
                FilterRepository.removeCustomList(this, list)
                render()
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { FilterRepository.recompile(applicationContext) }
                    render()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmReEnable(site: String) {
        MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.filter_lists_allowlist_remove, site))
            .setPositiveButton(R.string.filter_lists_turn_on) { _, _ ->
                AdBlocker.setAllowlisted(this, site, false)
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
