package com.helix.browser

import android.app.Application
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.helix.browser.adblock.AdBlocker
import com.helix.browser.adblock.FilterUpdateWorker
import com.helix.browser.data.AppDatabase
import com.helix.browser.data.BookmarkRepository
import com.helix.browser.data.HistoryRepository
import com.helix.browser.billing.BillingManager
import com.helix.browser.engine.PrivacyManager
import com.helix.browser.tabs.TabManager
import com.helix.browser.utils.Prefs
import java.io.ByteArrayInputStream

class HelixApp : Application() {

    val database by lazy { AppDatabase.getInstance(this) }
    val bookmarkRepository by lazy { BookmarkRepository(database.bookmarkDao()) }
    val historyRepository by lazy { HistoryRepository(database.historyDao()) }
    val tabManager by lazy { TabManager() }
    val billingManager by lazy { BillingManager.getInstance(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Install crash handler FIRST so any later init failure is captured.
        HelixCrashHandler.install(this)
        // Init billing early so subscription status is ready
        billingManager
        AdBlocker.init(this)
        try {
            FilterUpdateWorker.schedule(this)
        } catch (e: IllegalStateException) {
            // WorkManager not initialised (unit tests run without the
            // androidx.startup provider). Lists can still be updated by hand.
            android.util.Log.w("HelixApp", "Filter updates not scheduled", e)
        }
        installServiceWorkerFilter()
        // Incognito data from a previous run that ended without cleanup.
        try {
            com.helix.browser.engine.HelixWebView.deleteIncognitoProfile()
        } catch (t: Throwable) {
            android.util.Log.w("HelixApp", "Incognito cleanup skipped", t)
        }
    }

    // Requests made by service workers never reach a WebViewClient, so without
    // this a site's worker could fetch ads and trackers unfiltered.
    private fun installServiceWorkerFilter() {
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                    val uri = request.url
                    if (uri.scheme != "http" && uri.scheme != "https") return null
                    val host = uri.host?.lowercase() ?: return null
                    // The owning page is unknown here, so only rules that apply
                    // regardless of first/third party can match.
                    val verdict = AdBlocker.check(
                        host, uri.encodedPath.orEmpty(), null,
                        Prefs.isAdBlockEnabled(this@HelixApp),
                        PrivacyManager.isBlockTrackersEnabled(this@HelixApp)
                    )
                    if (verdict == AdBlocker.Verdict.ALLOW) return null
                    AdBlocker.recordBlocked(verdict)
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                }
            })
        } catch (t: Throwable) {
            // No WebView provider installed/enabled: the browser cannot work
            // anyway, but the process must still start to show an error.
            android.util.Log.w("HelixApp", "Service worker filter unavailable", t)
        }
    }

    companion object {
        lateinit var instance: HelixApp
            private set
    }
}
