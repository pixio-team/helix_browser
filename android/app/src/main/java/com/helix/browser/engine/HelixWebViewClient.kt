package com.helix.browser.engine

import android.app.AlertDialog
import android.graphics.Bitmap
import android.net.http.SslError
import android.util.Log
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.net.toUri
import com.helix.browser.adblock.AdBlocker

class HelixWebViewClient(
    private val onPageStarted: (url: String, favicon: Bitmap?) -> Unit,
    private val onPageFinished: (url: String) -> Unit,
    private val onPageError: (url: String, errorCode: Int, description: String) -> Unit,
    private val shouldOverrideUrl: ((url: String) -> Boolean)? = null,
    private val isAdBlockEnabled: () -> Boolean = { false },
    private val isTrackerBlockEnabled: () -> Boolean = { false },
    private val isHttpsUpgradeEnabled: () -> Boolean = { false },
    private val isHttpsOnlyModeEnabled: () -> Boolean = { false },
    private val getPrivacyScripts: () -> String = { "" },
    private val onExternalUrl: (url: String, hasGesture: Boolean) -> Unit = { _, _ -> }
) : WebViewClient() {

    private companion object {
        const val TAG = "HelixWebViewClient"
        val EMPTY_BODY = ByteArray(0)
    }

    // Host of the tab's top-level document. Written from the IO thread (main
    // frame request) and the UI thread (onPageStarted), read from the IO thread.
    @Volatile private var pageHost: String? = null

    private val blockedOnPage = java.util.concurrent.atomic.AtomicInteger(0)

    /** Ads and trackers blocked since the current page started loading. */
    val blockedOnPageCount: Int get() = blockedOnPage.get()

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? {
        val uri = request.url
        val scheme = uri.scheme
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase() ?: return null

        // Never block the document the user asked for: an empty main-frame
        // response is a blank page with no explanation.
        if (request.isForMainFrame) {
            if (host != pageHost) {
                pageHost = host
                blockedOnPage.set(0)
            }
            return null
        }

        val query = uri.encodedQuery
        val path = uri.encodedPath.orEmpty()
        val verdict = AdBlocker.check(
            host,
            if (query.isNullOrEmpty()) path else "$path?$query",
            pageHost,
            isAdBlockEnabled(),
            isTrackerBlockEnabled()
        )
        if (verdict == AdBlocker.Verdict.ALLOW) return null
        blockedOnPage.incrementAndGet()
        AdBlocker.recordBlocked(verdict)
        return WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(EMPTY_BODY))
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        url.toUri().host?.lowercase()?.let { host ->
            if (host != pageHost) {
                pageHost = host
                blockedOnPage.set(0)
            }
        }
        injectPrivacyScripts(view)
        onPageStarted(url, favicon)
    }

    override fun onPageFinished(view: WebView, url: String) {
        super.onPageFinished(view, url)
        // Re-inject for SPA navigations (e.g. YouTube) where no full reload occurs.
        injectPrivacyScripts(view)
        onPageFinished(url)
    }

    private fun injectPrivacyScripts(view: WebView) {
        val scripts = try { getPrivacyScripts() } catch (e: Exception) {
            Log.w(TAG, "getPrivacyScripts threw", e); return
        }
        if (scripts.isEmpty()) return
        try {
            view.evaluateJavascript(scripts) { /* result ignored */ }
        } catch (e: IllegalStateException) {
            // WebView destroyed mid-evaluation — safe to ignore.
            Log.d(TAG, "evaluateJavascript on destroyed WebView: ${e.message}")
        } catch (e: Throwable) {
            Log.w(TAG, "evaluateJavascript failed", e)
        }
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError
    ) {
        if (request.isForMainFrame) {
            // The site has no working https endpoint: fall back to the http
            // URL the user originally followed instead of an error page.
            val failedHost = request.url.host?.lowercase()
            if (request.url.scheme == "https" && failedHost != null && failedHost == upgradedHost &&
                !isHttpsOnlyModeEnabled()) {
                upgradedHost = null
                httpsFailedHost = failedHost
                view.loadUrl(request.url.toString().replaceFirst("https://", "http://"))
                return
            }
            val errorCode = error.errorCode
            val description = error.description?.toString() ?: "Unknown error"
            onPageError(request.url.toString(), errorCode, description)
            val errorHtml = buildErrorPage(view.context, request.url.toString(), description)
            view.loadDataWithBaseURL(null, errorHtml, "text/html", "UTF-8", null)
        }
    }

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse
    ) {
        // Only handle main frame errors
        if (request.isForMainFrame && errorResponse.statusCode >= 400) {
            super.onReceivedHttpError(view, request, errorResponse)
        }
    }

    @android.annotation.SuppressLint("WebViewClientOnReceivedSslError")
    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        val context = view.context
        // Strict HTTPS-Only mode refuses any cert override; cancel without
        // prompting and show the interstitial.
        if (isHttpsOnlyModeEnabled()) {
            handler.cancel()
            view.loadDataWithBaseURL(null, buildSslErrorPage(context, error.url, error.primaryError),
                "text/html", "UTF-8", null)
            return
        }
        val errorMessage = when (error.primaryError) {
            SslError.SSL_UNTRUSTED -> context.getString(com.helix.browser.R.string.ssl_untrusted)
            SslError.SSL_EXPIRED -> context.getString(com.helix.browser.R.string.ssl_expired)
            SslError.SSL_IDMISMATCH -> context.getString(com.helix.browser.R.string.ssl_id_mismatch)
            SslError.SSL_NOTYETVALID -> context.getString(com.helix.browser.R.string.ssl_not_yet_valid)
            SslError.SSL_DATE_INVALID -> context.getString(com.helix.browser.R.string.ssl_date_invalid)
            SslError.SSL_INVALID -> context.getString(com.helix.browser.R.string.ssl_invalid)
            else -> context.getString(com.helix.browser.R.string.ssl_unknown)
        }

        try {
            AlertDialog.Builder(context)
                .setTitle(context.getString(com.helix.browser.R.string.ssl_title))
                .setMessage(context.getString(com.helix.browser.R.string.ssl_message, errorMessage, error.url))
                .setPositiveButton(context.getString(com.helix.browser.R.string.continue_button)) { _, _ ->
                    handler.proceed()
                }
                .setNegativeButton(context.getString(com.helix.browser.R.string.go_back_button)) { _, _ ->
                    handler.cancel()
                }
                .setOnCancelListener {
                    handler.cancel()
                }
                .setCancelable(true)
                .show()
        } catch (e: Exception) {
            // If dialog can't be shown (e.g., activity destroyed), cancel
            handler.cancel()
            val errorHtml = buildSslErrorPage(context, error.url, error.primaryError)
            view.loadDataWithBaseURL(null, errorHtml, "text/html", "UTF-8", null)
        }
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val uri = request.url
        val url = uri.toString()
        val scheme = uri.scheme?.lowercase()

        if (scheme != "http" && scheme != "https") {
            return when (scheme) {
                "about", "data", "blob", "javascript" -> false
                // intent:, market:, tel:, mailto:… belong to other apps. The
                // host decides (and asks the user) instead of WebView showing
                // ERR_UNKNOWN_URL_SCHEME or silently doing nothing.
                else -> {
                    if (request.isForMainFrame) onExternalUrl(url, request.hasGesture())
                    true
                }
            }
        }

        // Sub-frame navigations are filtered in shouldInterceptRequest; the
        // rules below would otherwise hijack the top frame on their behalf.
        if (!request.isForMainFrame) return false

        // Drop cross-site redirects to known pop-up ad networks. Links the
        // user follows within a site, and listed sites typed in the address
        // bar, are unaffected.
        val host = uri.host?.lowercase()
        if (host != null && isAdBlockEnabled() && AdBlocker.isPopupAd(host, pageHost)) {
            return true
        }

        if (scheme == "http") {
            // HTTPS-Only Mode (strict): refuse cleartext entirely.
            if (isHttpsOnlyModeEnabled()) {
                val upgraded = PrivacyManager.upgradeToHttps(url)
                if (upgraded != null) {
                    view.loadUrl(upgraded)
                } else {
                    val html = buildHttpsOnlyInterstitial(view.context, url)
                    view.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                }
                return true
            }
            // HTTPS upgrade (best-effort). A host that already failed over
            // https in this tab is left on http so the user is not stuck.
            if (isHttpsUpgradeEnabled() && host != null && host != httpsFailedHost) {
                PrivacyManager.upgradeToHttps(url)?.let { upgraded ->
                    upgradedHost = host
                    view.loadUrl(upgraded)
                    return true
                }
            }
        }

        return shouldOverrideUrl?.invoke(url) ?: false
    }

    // Best-effort HTTPS upgrade bookkeeping: the host we last upgraded, and
    // the host whose upgraded load failed (retried once over plain http).
    private var upgradedHost: String? = null
    private var httpsFailedHost: String? = null

    private fun escapeHtml(text: String): String = android.text.TextUtils.htmlEncode(text)

    private fun buildErrorPage(context: android.content.Context, url: String, description: String): String {
        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <style>
                    body { font-family: -apple-system, sans-serif; background: #000; color: #fff;
                           display: flex; align-items: center; justify-content: center;
                           min-height: 100vh; margin: 0; flex-direction: column; text-align: center; padding: 24px; }
                    .icon { font-size: 64px; margin-bottom: 16px; }
                    h1 { font-size: 22px; font-weight: 600; color: #fff; margin-bottom: 8px; }
                    p { color: #999; font-size: 14px; margin: 4px 0; max-width: 320px; }
                    .url { color: #0095F6; word-break: break-all; margin-top: 12px; font-size: 13px; }
                    button { margin-top: 24px; padding: 12px 32px; border-radius: 24px; border: none;
                             background: #0095F6; color: white; font-size: 16px; font-weight: 600; cursor: pointer; }
                </style>
            </head>
            <body>
                <div class="icon">⚠️</div>
                <h1>${context.getString(com.helix.browser.R.string.error_page_title)}</h1>
                <p>${escapeHtml(description)}</p>
                <p class="url">${escapeHtml(url)}</p>
                <button onclick="history.back()">${context.getString(com.helix.browser.R.string.error_page_go_back)}</button>
            </body>
            </html>
        """.trimIndent()
    }

    private fun buildHttpsOnlyInterstitial(context: android.content.Context, url: String): String {
        return """
            <!DOCTYPE html>
            <html>
            <head><meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
                body { font-family: -apple-system, sans-serif; background: #000; color: #fff;
                       display: flex; align-items: center; justify-content: center;
                       min-height: 100vh; margin: 0; flex-direction: column; text-align: center; padding: 24px; }
                .icon { font-size: 64px; margin-bottom: 16px; }
                h1 { font-size: 22px; font-weight: 600; color: #FF9500; margin-bottom: 8px; }
                p { color: #999; font-size: 14px; max-width: 320px; }
                .url { color: #FF9500; word-break: break-all; margin-top: 12px; font-size: 13px; }
            </style></head>
            <body>
                <div class="icon">🔒</div>
                <h1>${context.getString(com.helix.browser.R.string.https_only_blocked_title)}</h1>
                <p>${context.getString(com.helix.browser.R.string.https_only_blocked_message)}</p>
                <p class="url">${escapeHtml(url)}</p>
            </body>
            </html>
        """.trimIndent()
    }

    private fun buildSslErrorPage(context: android.content.Context, url: String, errorCode: Int): String {
        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <style>
                    body { font-family: -apple-system, sans-serif; background: #000; color: #fff;
                           display: flex; align-items: center; justify-content: center;
                           min-height: 100vh; margin: 0; flex-direction: column; text-align: center; padding: 24px; }
                    .icon { font-size: 64px; margin-bottom: 16px; }
                    h1 { font-size: 22px; font-weight: 600; color: #FF3B30; margin-bottom: 8px; }
                    p { color: #999; font-size: 14px; max-width: 320px; }
                    .url { color: #FF3B30; word-break: break-all; margin-top: 12px; font-size: 13px; }
                    button { margin-top: 24px; padding: 12px 32px; border-radius: 24px; border: none;
                             background: #FF3B30; color: white; font-size: 16px; font-weight: 600; cursor: pointer; }
                </style>
            </head>
            <body>
                <div class="icon">🔒</div>
                <h1>${context.getString(com.helix.browser.R.string.ssl_error_page_title)}</h1>
                <p>${context.getString(com.helix.browser.R.string.ssl_error_page_message, errorCode)}</p>
                <p class="url">${escapeHtml(url)}</p>
                <button onclick="history.back()">${context.getString(com.helix.browser.R.string.ssl_error_page_go_back)}</button>
            </body>
            </html>
        """.trimIndent()
    }
}
