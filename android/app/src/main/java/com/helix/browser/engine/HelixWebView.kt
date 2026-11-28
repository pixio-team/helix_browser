package com.helix.browser.engine

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewDatabase
import androidx.core.view.NestedScrollingChild2
import androidx.core.view.NestedScrollingChildHelper
import androidx.core.view.ViewCompat

@SuppressLint("SetJavaScriptEnabled")
class HelixWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    startIncognito: Boolean = false
) : WebView(context, attrs, defStyleAttr), NestedScrollingChild2 {

    private val childHelper: NestedScrollingChildHelper = NestedScrollingChildHelper(this)
    private var lastY: Int = 0
    private val scrollOffset = IntArray(2)
    private val scrollConsumed = IntArray(2)
    private var nestedOffsetY: Int = 0

    private var incognito: Boolean = false

    /**
     * True when this view runs in the separate incognito WebView profile, so
     * its cookies, storage and cache are invisible to normal tabs (and the
     * other way round) and can be deleted as a unit.
     */
    var isIsolatedIncognito: Boolean = false
        private set

    /** Cookie jar this view actually uses (the profile's own when isolated). */
    val cookieManager: CookieManager
        get() = if (isIsolatedIncognito) {
            androidx.webkit.WebViewCompat.getProfile(this).cookieManager
        } else {
            CookieManager.getInstance()
        }

    /** The client installed by the host, kept typed so the UI can read per-page stats. */
    var helixClient: HelixWebViewClient? = null
        set(value) {
            field = value
            if (value != null) webViewClient = value
        }

    private var documentStartScript: String = ""
    private var documentStartHandler: androidx.webkit.ScriptHandler? = null

    /**
     * Registers [script] to run before any page script in every frame.
     * Returns false on WebView versions without the feature; the caller's
     * onPageStarted injection is then the only path.
     */
    fun setDocumentStartScript(script: String): Boolean {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return false
        }
        if (script == documentStartScript) return true
        documentStartHandler?.remove()
        documentStartHandler = null
        documentStartScript = script
        if (script.isNotEmpty()) {
            documentStartHandler = androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, script, setOf("*"))
        }
        return true
    }

    init {
        // The profile must be chosen before anything else touches this view.
        if (startIncognito &&
            androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
            try {
                androidx.webkit.ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE)
                androidx.webkit.WebViewCompat.setProfile(this, INCOGNITO_PROFILE)
                isIsolatedIncognito = true
            } catch (e: Exception) {
                android.util.Log.w("HelixWebView", "Incognito profile unavailable", e)
            }
        }

        isFocusable = true
        isFocusableInTouchMode = true

        setupSettings()
        // Default: accept third-party cookies on non-incognito tabs only.
        // Incognito state is applied later via setIncognitoMode().
        cookieManager.setAcceptThirdPartyCookies(this, true)

        isNestedScrollingEnabled = true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupSettings() {
        settings.apply {
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            // Block mixed content by default — production browsers reject http on https pages.
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            loadsImagesAutomatically = true
            blockNetworkImage = false
            // Disallow file:// and content:// from web content to prevent XSS->local file read.
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            // Safe browsing (network requests verified against Google's blocklist where supported)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            useWideViewPort = true
            loadWithOverviewMode = true
            defaultTextEncodingName = "UTF-8"
            
            val isTablet = context.resources.getBoolean(com.helix.browser.R.bool.is_tablet)
            userAgentString = if (isTablet) getDesktopUserAgent() else getDefaultUserAgent()
            if (isTablet) {
                useWideViewPort = true
                loadWithOverviewMode = true
            }

            // Set Accept-Language header based on current locale
            val locale = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                context.resources.configuration.locales[0]
            } else {
                @Suppress("DEPRECATION")
                context.resources.configuration.locale
            }
            val languageTag = locale.toLanguageTag()
            // Some websites prefer comma separated list (e.g. en-US,en;q=0.9)
            // But just the current one is usually enough for redirection
        }
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        isScrollbarFadingEnabled = true
        scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY
    }

    fun setDesktopMode(enabled: Boolean) {
        settings.userAgentString = if (enabled) getDesktopUserAgent() else getDefaultUserAgent()
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        reload()
    }

    fun setNightMode(enabled: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            settings.isAlgorithmicDarkeningAllowed = enabled
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            settings.forceDark = if (enabled) android.webkit.WebSettings.FORCE_DARK_ON else android.webkit.WebSettings.FORCE_DARK_OFF
        }
    }

    fun setIncognitoMode(enabled: Boolean) {
        incognito = enabled
        val cm = cookieManager
        if (enabled) {
            settings.savePassword = false
            settings.saveFormData = false
            // Block third-party cookies on this WebView only; do not flip the
            // global accept flag (that would affect all tabs).
            cm.setAcceptThirdPartyCookies(this, false)
            if (!isIsolatedIncognito) {
                // No separate profile on this WebView version: the best we
                // can do is keep the tab from writing to shared storage.
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                settings.databaseEnabled = false
                settings.domStorageEnabled = false
            }
        } else {
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.databaseEnabled = true
            settings.domStorageEnabled = true
            cm.setAcceptThirdPartyCookies(this, true)
        }
        clearHistory()
    }

    fun clearAllData(context: Context) {
        clearCache(true)
        clearHistory()
        clearFormData()
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebViewDatabase.getInstance(context).clearFormData()
        WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword()
    }

    // --- NestedScrollingChild2 Implementation ---
    override fun setNestedScrollingEnabled(enabled: Boolean) { childHelper.isNestedScrollingEnabled = enabled }
    override fun isNestedScrollingEnabled(): Boolean = childHelper.isNestedScrollingEnabled
    override fun startNestedScroll(axes: Int, type: Int): Boolean = childHelper.startNestedScroll(axes, type)
    override fun stopNestedScroll(type: Int) { childHelper.stopNestedScroll(type) }
    override fun hasNestedScrollingParent(type: Int): Boolean = childHelper.hasNestedScrollingParent(type)
    override fun dispatchNestedScroll(dxConsumed: Int, dyConsumed: Int, dxUnconsumed: Int, dyUnconsumed: Int, offsetInWindow: IntArray?, type: Int): Boolean =
        childHelper.dispatchNestedScroll(dxConsumed, dyConsumed, dxUnconsumed, dyUnconsumed, offsetInWindow, type)
    override fun dispatchNestedPreScroll(dx: Int, dy: Int, consumed: IntArray?, offsetInWindow: IntArray?, type: Int): Boolean =
        childHelper.dispatchNestedPreScroll(dx, dy, consumed, offsetInWindow, type)

    override fun startNestedScroll(axes: Int): Boolean = startNestedScroll(axes, ViewCompat.TYPE_TOUCH)
    override fun stopNestedScroll() = stopNestedScroll(ViewCompat.TYPE_TOUCH)
    override fun hasNestedScrollingParent(): Boolean = hasNestedScrollingParent(ViewCompat.TYPE_TOUCH)
    override fun dispatchNestedScroll(dxConsumed: Int, dyConsumed: Int, dxUnconsumed: Int, dyUnconsumed: Int, offsetInWindow: IntArray?): Boolean =
        dispatchNestedScroll(dxConsumed, dyConsumed, dxUnconsumed, dyUnconsumed, offsetInWindow, ViewCompat.TYPE_TOUCH)
    override fun dispatchNestedPreScroll(dx: Int, dy: Int, consumed: IntArray?, offsetInWindow: IntArray?): Boolean =
        dispatchNestedPreScroll(dx, dy, consumed, offsetInWindow, ViewCompat.TYPE_TOUCH)
    override fun dispatchNestedFling(velocityX: Float, velocityY: Float, consumed: Boolean): Boolean = childHelper.dispatchNestedFling(velocityX, velocityY, consumed)
    override fun dispatchNestedPreFling(velocityX: Float, velocityY: Float): Boolean = childHelper.dispatchNestedPreFling(velocityX, velocityY)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val event = MotionEvent.obtain(ev)
        val action = event.actionMasked

        if (action == MotionEvent.ACTION_DOWN) {
            nestedOffsetY = 0
        }
        val y = event.y.toInt()
        event.offsetLocation(0f, nestedOffsetY.toFloat())

        var returnValue = false
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                lastY = y
                startNestedScroll(ViewCompat.SCROLL_AXIS_VERTICAL, ViewCompat.TYPE_TOUCH)
                returnValue = super.onTouchEvent(event)
            }
            MotionEvent.ACTION_MOVE -> {
                var dy = lastY - y
                if (dispatchNestedPreScroll(0, dy, scrollConsumed, scrollOffset, ViewCompat.TYPE_TOUCH)) {
                    dy -= scrollConsumed[1]
                    event.offsetLocation(0f, (-scrollOffset[1]).toFloat())
                    nestedOffsetY += scrollOffset[1]
                }
                lastY = y - scrollOffset[1]
                
                val oldOffset = computeVerticalScrollOffset()
                returnValue = super.onTouchEvent(event)
                val newOffset = computeVerticalScrollOffset()
                
                val consumed = newOffset - oldOffset
                val unconsumed = dy - consumed
                if (dispatchNestedScroll(0, consumed, 0, unconsumed, scrollOffset, ViewCompat.TYPE_TOUCH)) {
                    nestedOffsetY += scrollOffset[1]
                    lastY -= scrollOffset[1]
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                returnValue = super.onTouchEvent(event)
                stopNestedScroll(ViewCompat.TYPE_TOUCH)
            }
            else -> returnValue = super.onTouchEvent(event)
        }
        event.recycle()
        return returnValue
    }

    // Built from the installed WebView's own UA so the Chrome version is
    // always current; a frozen version gets browsers flagged as outdated.
    // A getter, not a stored property: setupSettings() runs from the init
    // block, before properties declared below it are initialised.
    private val systemUserAgent: String
        get() = try { WebSettings.getDefaultUserAgent(context) } catch (e: Exception) { FALLBACK_USER_AGENT }

    private val chromeVersion: String
        get() = Regex("Chrome/([0-9.]+)").find(systemUserAgent)?.groupValues?.get(1) ?: "124.0.0.0"

    private fun getDefaultUserAgent(): String {
        // Drop the WebView markers ("; wv", "Version/4.0") that make sites
        // serve a reduced in-app page.
        return systemUserAgent.replace("; wv", "").replace("Version/4.0 ", "") + " HelixBrowser/1.0"
    }

    private fun getDesktopUserAgent(): String =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVersion Safari/537.36 HelixBrowser/1.0"

    companion object {
        private const val INCOGNITO_PROFILE = "helix-incognito"

        /**
         * Deletes everything incognito tabs stored. Only succeeds once no
         * WebView uses the profile, so call it after the last one is destroyed
         * (and at startup, to clean up after a crash).
         */
        fun deleteIncognitoProfile() {
            try {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
                    androidx.webkit.ProfileStore.getInstance().deleteProfile(INCOGNITO_PROFILE)
                }
            } catch (e: Exception) {
                // Still in use by a live incognito tab, or WebView unavailable.
            }
        }

        private const val FALLBACK_USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}
