package com.helix.browser.adblock

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.preference.PreferenceManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide ad and tracker blocker. Holds the compiled filter sets, the
 * per-site allowlist and the lifetime counters.
 *
 * [check] is called from WebView's IO thread for every sub-resource, so it
 * only touches volatile fields and never does I/O.
 */
object AdBlocker {

    enum class Verdict { ALLOW, AD, TRACKER }

    /** Compiled rules, split so the two Settings switches stay independent. */
    class Filters(val ads: FilterSet, val trackers: FilterSet) {
        val ruleCount: Int get() = ads.ruleCount + trackers.ruleCount
    }

    private const val TAG = "AdBlocker"
    private const val KEY_ALLOWLIST = "adblock_allowlist"
    private const val KEY_ADS_BLOCKED = "ads_blocked_count"
    private const val KEY_TRACKERS_BLOCKED = "trackers_blocked_count"

    @Volatile private var filters = Filters(FilterSet.EMPTY, FilterSet.EMPTY)
    @Volatile private var allowlist: Set<String> = emptySet()
    @Volatile private var initialized = false

    private val pendingAds = AtomicInteger()
    private val pendingTrackers = AtomicInteger()

    val ruleCount: Int get() = filters.ruleCount

    /** Loads the allowlist now and the filter sets on a background thread. */
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val app = context.applicationContext
        allowlist = prefs(app).getStringSet(KEY_ALLOWLIST, emptySet())?.toSet() ?: emptySet()
        Thread({
            try {
                filters = FilterRepository.loadInitial(app)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to load filters", t)
            }
        }, "helix-adblock-init").start()
    }

    internal fun swap(newFilters: Filters) {
        filters = newFilters
    }

    /**
     * @param host lower-case host of the sub-resource request
     * @param pageHost host of the tab's top-level document, if known
     */
    fun check(
        host: String,
        pathAndQuery: String,
        pageHost: String?,
        blockAds: Boolean,
        blockTrackers: Boolean
    ): Verdict {
        if (!blockAds && !blockTrackers) return Verdict.ALLOW
        if (pageHost != null && isAllowlisted(pageHost)) return Verdict.ALLOW
        val thirdParty = Domains.isThirdParty(host, pageHost)
        val f = filters
        if (blockAds && f.ads.matches(host, pathAndQuery, thirdParty)) return Verdict.AD
        if (blockTrackers && f.trackers.matches(host, pathAndQuery, thirdParty)) return Verdict.TRACKER
        return Verdict.ALLOW
    }

    /**
     * True when a top-level navigation from [pageHost] to [host] should be
     * dropped as a pop-up/redirect ad. Same-site navigations are never
     * blocked, so a user can still open a listed site on purpose.
     */
    fun isPopupAd(host: String, pageHost: String?): Boolean {
        if (pageHost.isNullOrEmpty() || isAllowlisted(pageHost)) return false
        if (!Domains.isThirdParty(host, pageHost)) return false
        return filters.ads.matchesPopup(host)
    }

    // --- Per-site allowlist ("Disable ad blocking on this site") ---

    fun isAllowlisted(host: String): Boolean {
        val list = allowlist
        return list.isNotEmpty() && Domains.registrableDomain(host) in list
    }

    fun allowlistedSites(): List<String> = allowlist.sorted()

    fun setAllowlisted(context: Context, host: String, allowed: Boolean) {
        val site = Domains.registrableDomain(host)
        if (site.isEmpty()) return
        val updated = if (allowed) allowlist + site else allowlist - site
        allowlist = updated
        prefs(context).edit().putStringSet(KEY_ALLOWLIST, updated).apply()
    }

    // --- Counters ---

    fun recordBlocked(verdict: Verdict) {
        when (verdict) {
            Verdict.AD -> pendingAds.incrementAndGet()
            Verdict.TRACKER -> pendingTrackers.incrementAndGet()
            Verdict.ALLOW -> Unit
        }
    }

    fun adsBlocked(context: Context): Int =
        prefs(context).getInt(KEY_ADS_BLOCKED, 0) + pendingAds.get()

    fun trackersBlocked(context: Context): Int =
        prefs(context).getInt(KEY_TRACKERS_BLOCKED, 0) + pendingTrackers.get()

    /** Persists the in-memory counters; call when the UI goes to background. */
    fun flushCounters(context: Context) {
        val ads = pendingAds.getAndSet(0)
        val trackers = pendingTrackers.getAndSet(0)
        if (ads == 0 && trackers == 0) return
        val p = prefs(context)
        p.edit()
            .putInt(KEY_ADS_BLOCKED, p.getInt(KEY_ADS_BLOCKED, 0) + ads)
            .putInt(KEY_TRACKERS_BLOCKED, p.getInt(KEY_TRACKERS_BLOCKED, 0) + trackers)
            .apply()
    }

    fun resetCounters(context: Context) {
        pendingAds.set(0)
        pendingTrackers.set(0)
        prefs(context).edit().putInt(KEY_ADS_BLOCKED, 0).putInt(KEY_TRACKERS_BLOCKED, 0).apply()
    }

    private fun prefs(context: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context)
}
