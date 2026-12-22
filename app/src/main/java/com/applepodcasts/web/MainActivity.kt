package com.applepodcasts.web

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import com.applepodcasts.web.databinding.ActivityMainBinding
import java.util.Locale

class MainActivity : AppCompatActivity(), PodcastPlaybackService.PlaybackCommandListener {

    companion object {
        private const val HOME_URL = "https://podcasts.apple.com/us/new"
        private const val PODCASTS_HOST = "podcasts.apple.com"
        private const val JS_BRIDGE_NAME = "AndroidPodcastBridge"

        private val DEFAULT_HEADERS = mapOf(
            "Accept-Language" to "en-US,en;q=0.9"
        )

        // Matches any two-letter storefront code segment at the beginning of a podcasts.apple.com path
        private val STOREFRONT_PATH_REGEX = Regex("^/([a-zA-Z]{2})(/.*)?$")

        private val APPLE_EXACT_DOMAINS = setOf(
            "podcasts.apple.com",
            "idmsa.apple.com",
            "appleid.apple.com",
            "account.apple.com",
            "iforgot.apple.com",
            "apple.com",
            "icloud.com",
            "itunes.apple.com",
            "apps.apple.com",
            "music.apple.com"
        )

        private val APPLE_AUTH_DOMAINS = setOf(
            "idmsa.apple.com",
            "appleid.apple.com",
            "account.apple.com",
            "iforgot.apple.com"
        )
    }

    private lateinit var binding: ActivityMainBinding

    private var authPopupDialog: Dialog? = null
    private var authPopupWebView: WebView? = null
    private var lastVisitedHost: String? = null
    private var isMainFrameError = false
    private var isMediaPlaying = false
    private var lastLoadedUrl: String = HOME_URL

    // Fullscreen video podcast support
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var customViewContainer: FrameLayout? = null
    private var savedOrientation: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permission result handled gracefully; audio playback works regardless */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarAppearance()
        setupEdgeToEdgeInsets()
        setupCookiePersistence()
        setupSwipeRefresh()
        setupOfflineRetry()
        configureWebView(binding.webView, isPopup = false)
        setupBackNavigation()
        requestNotificationPermissionIfNeeded()

        PodcastPlaybackService.commandListener = this

        val initialUrl = extractInitialUrl(intent) ?: HOME_URL
        lastLoadedUrl = initialUrl
        if (isNetworkAvailable()) {
            showOffline(false)
            binding.webView.loadUrl(initialUrl, DEFAULT_HEADERS)
        } else {
            showOffline(true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val deepLinkUrl = extractInitialUrl(intent)
        if (deepLinkUrl != null) {
            lastLoadedUrl = deepLinkUrl
            if (isNetworkAvailable()) {
                showOffline(false)
                binding.webView.loadUrl(deepLinkUrl, DEFAULT_HEADERS)
            } else {
                showOffline(true)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        PodcastPlaybackService.commandListener = this
        binding.webView.onResume()
        binding.webView.resumeTimers()
        applySystemBarAppearance()
    }

    override fun onPause() {
        // Persist all cookies, session tokens, and auth state immediately to disk.
        // Do NOT call webView.onPause() or pauseTimers() so audio/video playback
        // and pre-buffering never stall when locking the screen or switching apps.
        flushCookies()
        super.onPause()
    }

    override fun onStop() {
        flushCookies()
        super.onStop()
    }

    override fun onDestroy() {
        flushCookies()
        hideCustomView()
        dismissAuthPopup()
        if (PodcastPlaybackService.commandListener === this) {
            PodcastPlaybackService.commandListener = null
        }
        binding.webView.removeJavascriptInterface(JS_BRIDGE_NAME)
        binding.webView.destroy()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance()
    }

    // -------------------------------------------------------------------------
    // Edge-to-Edge & System Bars (Android 15+ Safe)
    // -------------------------------------------------------------------------

    private fun setupEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.updatePadding(
                left = insets.left,
                top = insets.top,
                right = insets.right,
                bottom = insets.bottom
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    private fun applySystemBarAppearance() {
        val isDarkMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val bgColor = ContextCompat.getColor(this, R.color.surface_background)

        @Suppress("DEPRECATION")
        window.statusBarColor = bgColor
        @Suppress("DEPRECATION")
        window.navigationBarColor = bgColor

        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDarkMode
        controller.isAppearanceLightNavigationBars = !isDarkMode
    }

    // -------------------------------------------------------------------------
    // Cookie & Session Persistence
    // -------------------------------------------------------------------------

    private fun setupCookiePersistence() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(binding.webView, true)
    }

    private fun flushCookies() {
        CookieManager.getInstance().flush()
    }

    // -------------------------------------------------------------------------
    // Pull-to-Refresh & Offline UI
    // -------------------------------------------------------------------------

    private fun setupSwipeRefresh() {
        val purple = ContextCompat.getColor(this, R.color.podcasts_purple)
        val surface = ContextCompat.getColor(this, R.color.surface_background)
        binding.swipeRefreshLayout.setColorSchemeColors(purple)
        binding.swipeRefreshLayout.setProgressBackgroundColorSchemeColor(surface)

        // Enable pull-to-refresh only when WebView is scrolled strictly to the top
        binding.swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            binding.webView.scrollY > 0 || customView != null
        }

        binding.swipeRefreshLayout.setOnRefreshListener {
            if (isNetworkAvailable()) {
                showOffline(false)
                val current = enforceUsStorefront(binding.webView.url ?: lastLoadedUrl)
                binding.webView.loadUrl(current, DEFAULT_HEADERS)
            } else {
                binding.swipeRefreshLayout.isRefreshing = false
                showOffline(true)
            }
        }
    }

    private fun setupOfflineRetry() {
        binding.retryButton.setOnClickListener {
            if (isNetworkAvailable()) {
                showOffline(false)
                val target = enforceUsStorefront(lastLoadedUrl)
                binding.webView.loadUrl(target, DEFAULT_HEADERS)
            } else {
                showOffline(true)
            }
        }
    }

    private fun showOffline(show: Boolean) {
        binding.offlineView.visibility = if (show) View.VISIBLE else View.GONE
        binding.swipeRefreshLayout.visibility = if (show) View.GONE else View.VISIBLE
        if (show) {
            binding.progressBar.visibility = View.GONE
        }
    }

    // -------------------------------------------------------------------------
    // WebView Configuration
    // -------------------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(webView: WebView, isPopup: Boolean) {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        // Ensure hardware-accelerated rendering for smooth video podcasts
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.isVerticalScrollBarEnabled = true
        webView.isHorizontalScrollBarEnabled = false
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false

            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false

            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true

            // Allow mixed-content third-party HTTP podcast audio/video enclosures
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            allowFileAccess = false
            allowContentAccess = true

            // Clean modern Android Chrome User-Agent without the "; wv" WebView token
            userAgentString = buildCleanChromeUserAgent(userAgentString)
        }

        if (!isPopup) {
            webView.addJavascriptInterface(PodcastJsBridge(), JS_BRIDGE_NAME)
        }

        webView.webViewClient = createWebViewClient(isPopup)
        webView.webChromeClient = createWebChromeClient(isPopup)
    }

    private fun buildCleanChromeUserAgent(defaultUa: String): String {
        val cleaned = defaultUa
            .replace("; wv)", ")")
            .replace("; wv", "")
            .replace(Regex("\\s+Version/\\d+\\.\\d+"), "")
            .trim()
        return cleaned.ifEmpty {
            "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; Mobile) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        }
    }

    private fun createWebViewClient(isPopup: Boolean): WebViewClient {
        return object : WebViewClient() {

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val uri = request.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.US) ?: return false

                if (scheme == "http" || scheme == "https") {
                    val host = uri.host?.lowercase(Locale.US).orEmpty()

                    // If an auth popup redirects back to podcasts.apple.com, flush session,
                    // dismiss the popup, and refresh the parent WebView so login state takes effect.
                    if (isPopup && host == PODCASTS_HOST) {
                        flushCookies()
                        val target = enforceUsStorefront(uri.toString())
                        dismissAuthPopup()
                        binding.webView.loadUrl(target, DEFAULT_HEADERS)
                        return true
                    }

                    // Keep all Apple Podcasts & Apple Account domains inside the app
                    if (isAppleInternalDomain(host)) {
                        val rewritten = enforceUsStorefront(uri.toString())
                        if (rewritten != uri.toString()) {
                            view.loadUrl(rewritten, DEFAULT_HEADERS)
                            return true
                        }
                        return false
                    }

                    // Route third-party links to Chrome Custom Tabs
                    openInCustomTab(uri)
                    return true
                }

                // Handle mailto:, tel:, etc. gracefully via system intent
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!isPopup) {
                    isMainFrameError = false
                    if (!url.isNullOrBlank()) {
                        lastLoadedUrl = enforceUsStorefront(url)
                    }
                    binding.progressBar.visibility = View.VISIBLE
                }

                // Flush immediately when leaving an Apple Auth domain
                val currentHost = url?.let { Uri.parse(it).host?.lowercase(Locale.US) }
                if (wasAuthDomainTransition(lastVisitedHost, currentHost)) {
                    flushCookies()
                }
                lastVisitedHost = currentHost
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                // Always persist cookies/session tokens to disk on page load completion
                flushCookies()

                if (!isPopup) {
                    binding.swipeRefreshLayout.isRefreshing = false
                    binding.progressBar.visibility = View.GONE

                    if (!isMainFrameError) {
                        showOffline(false)
                    }

                    injectStorefrontGuardJs(view)
                    injectPodcastAudioBridgeJs(view)
                }
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                if (!isPopup && request.isForMainFrame) {
                    isMainFrameError = true
                    binding.swipeRefreshLayout.isRefreshing = false
                    binding.progressBar.visibility = View.GONE
                    showOffline(true)
                }
            }
        }
    }

    private fun createWebChromeClient(isPopup: Boolean): WebChromeClient {
        return object : WebChromeClient() {

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (!isPopup) {
                    binding.progressBar.progress = newProgress
                    binding.progressBar.visibility = if (newProgress in 1..99) {
                        View.VISIBLE
                    } else {
                        View.GONE
                    }
                }
            }

            /**
             * Grant Protected Media ID (Widevine EME / DRM) permission so DRM-protected
             * audio and video streams inside Apple Podcasts Web can decrypt and play.
             */
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val granted = request.resources.filter { resource ->
                        resource == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                    }.toTypedArray()
                    if (granted.isNotEmpty()) {
                        request.grant(granted)
                    } else {
                        request.deny()
                    }
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }

                savedOrientation = requestedOrientation
                customView = view
                customViewCallback = callback

                val decor = window.decorView as FrameLayout
                val container = FrameLayout(this@MainActivity).apply {
                    setBackgroundColor(Color.BLACK)
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
                customViewContainer = container
                decor.addView(container)

                val controller = WindowInsetsControllerCompat(window, window.decorView)
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())

                binding.swipeRefreshLayout.visibility = View.GONE
            }

            override fun onHideCustomView() {
                hideCustomView()
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popupWebView = showAuthPopupDialog()
                transport.webView = popupWebView
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                super.onCloseWindow(window)
                flushCookies()
                if (isPopup) {
                    dismissAuthPopup()
                    binding.webView.reload()
                }
            }
        }
    }

    private fun hideCustomView() {
        val container = customViewContainer ?: return
        val decor = window.decorView as FrameLayout
        decor.removeView(container)
        customViewContainer = null
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null

        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
        requestedOrientation = savedOrientation
        binding.swipeRefreshLayout.visibility = View.VISIBLE
    }

    // -------------------------------------------------------------------------
    // In-App Auth Popup Dialog (Shares CookieManager & Settings)
    // -------------------------------------------------------------------------

    private fun showAuthPopupDialog(): WebView {
        dismissAuthPopup()

        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.surface_background))
        }

        val header = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (52 * resources.displayMetrics.density).toInt()
            )
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.surface_elevated))
            setPadding(
                (16 * resources.displayMetrics.density).toInt(),
                0,
                (8 * resources.displayMetrics.density).toInt(),
                0
            )
        }

        val titleView = TextView(this).apply {
            text = getString(R.string.sign_in_title)
            textSize = 16f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL or Gravity.START
            )
        }

        val closeButton = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            contentDescription = getString(R.string.action_close)
            setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            background = null
            layoutParams = FrameLayout.LayoutParams(
                (44 * resources.displayMetrics.density).toInt(),
                (44 * resources.displayMetrics.density).toInt(),
                Gravity.CENTER_VERTICAL or Gravity.END
            )
            setOnClickListener {
                flushCookies()
                dismissAuthPopup()
            }
        }

        header.addView(titleView)
        header.addView(closeButton)

        val popupWebView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.surface_background))
        }

        configureWebView(popupWebView, isPopup = true)

        container.addView(header)
        container.addView(popupWebView)

        ViewCompat.setOnApplyWindowInsetsListener(container) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.updatePadding(
                left = insets.left,
                top = insets.top,
                right = insets.right,
                bottom = insets.bottom
            )
            windowInsets
        }

        dialog.setContentView(container)
        dialog.setOnDismissListener {
            flushCookies()
            authPopupWebView?.destroy()
            authPopupWebView = null
            authPopupDialog = null
        }

        authPopupDialog = dialog
        authPopupWebView = popupWebView
        dialog.show()
        return popupWebView
    }

    private fun dismissAuthPopup() {
        authPopupDialog?.let { dialog ->
            if (dialog.isShowing) {
                dialog.dismiss()
            }
        }
        authPopupWebView?.destroy()
        authPopupWebView = null
        authPopupDialog = null
    }

    // -------------------------------------------------------------------------
    // US Storefront Lock & Domain Routing
    // -------------------------------------------------------------------------

    private fun extractInitialUrl(intent: Intent?): String? {
        val data = intent?.data ?: return null
        val host = data.host?.lowercase(Locale.US) ?: return null
        return if (host == PODCASTS_HOST) {
            enforceUsStorefront(data.toString())
        } else {
            null
        }
    }

    private fun enforceUsStorefront(rawUrl: String): String {
        val uri = try {
            Uri.parse(rawUrl)
        } catch (_: Exception) {
            return HOME_URL
        }

        val host = uri.host?.lowercase(Locale.US) ?: return rawUrl
        if (host != PODCASTS_HOST) return rawUrl

        val path = uri.encodedPath.orEmpty()
        if (path.isEmpty() || path == "/") {
            return HOME_URL
        }

        val match = STOREFRONT_PATH_REGEX.matchEntire(path)
        if (match != null) {
            val countryCode = match.groupValues[1].lowercase(Locale.US)
            if (countryCode != "us") {
                val remainder = match.groupValues[2].ifEmpty { "/new" }
                return uri.buildUpon()
                    .encodedPath("/us$remainder")
                    .build()
                    .toString()
            }
        }

        return rawUrl
    }

    private fun isAppleInternalDomain(host: String): Boolean {
        if (host.isEmpty()) return false
        return APPLE_EXACT_DOMAINS.contains(host) ||
            host.endsWith(".apple.com") ||
            host.endsWith(".icloud.com")
    }

    private fun wasAuthDomainTransition(previousHost: String?, currentHost: String?): Boolean {
        val prevIsAuth = previousHost != null && APPLE_AUTH_DOMAINS.contains(previousHost)
        val currIsAuth = currentHost != null && APPLE_AUTH_DOMAINS.contains(currentHost)
        return prevIsAuth && !currIsAuth
    }

    private fun openInCustomTab(uri: Uri) {
        try {
            val toolbarColor = ContextCompat.getColor(this, R.color.podcasts_purple)
            val colorParams = CustomTabColorSchemeParams.Builder()
                .setToolbarColor(toolbarColor)
                .build()

            val customTabsIntent = CustomTabsIntent.Builder()
                .setDefaultColorSchemeParams(colorParams)
                .setShowTitle(true)
                .setShareState(CustomTabsIntent.SHARE_STATE_ON)
                .build()

            customTabsIntent.launchUrl(this, uri)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: Exception) {
                // No handler available
            }
        }
    }

    // -------------------------------------------------------------------------
    // Back Navigation (Fullscreen Video -> Popup -> WebView History -> Exit)
    // -------------------------------------------------------------------------

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    hideCustomView()
                    return
                }

                val popup = authPopupWebView
                if (authPopupDialog?.isShowing == true && popup != null) {
                    if (popup.canGoBack()) {
                        popup.goBack()
                    } else {
                        flushCookies()
                        dismissAuthPopup()
                    }
                    return
                }

                if (binding.webView.canGoBack()) {
                    binding.webView.goBack()
                    return
                }

                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    // -------------------------------------------------------------------------
    // JavaScript Bridge & MediaSession Sync
    // -------------------------------------------------------------------------

    inner class PodcastJsBridge {
        @JavascriptInterface
        fun onPlaybackStateChanged(
            playing: Boolean,
            title: String?,
            artist: String?,
            artworkUrl: String?,
            positionMs: Double,
            durationMs: Double
        ) {
            runOnUiThread {
                isMediaPlaying = playing
                PodcastPlaybackService.updatePlaybackState(
                    context = applicationContext,
                    isPlaying = playing,
                    title = title.orEmpty(),
                    artist = artist.orEmpty(),
                    artworkUrl = artworkUrl.orEmpty(),
                    positionMs = positionMs.toLong().coerceAtLeast(0L),
                    durationMs = durationMs.toLong().coerceAtLeast(0L)
                )
            }
        }
    }

    override fun onCommandPlay() {
        runOnUiThread {
            binding.webView.evaluateJavascript(
                "window.__applePodcastsControl && window.__applePodcastsControl.play();",
                null
            )
        }
    }

    override fun onCommandPause() {
        runOnUiThread {
            binding.webView.evaluateJavascript(
                "window.__applePodcastsControl && window.__applePodcastsControl.pause();",
                null
            )
        }
    }

    override fun onCommandRewind15() {
        runOnUiThread {
            binding.webView.evaluateJavascript(
                "window.__applePodcastsControl && window.__applePodcastsControl.rewind(15);",
                null
            )
        }
    }

    override fun onCommandForward30() {
        runOnUiThread {
            binding.webView.evaluateJavascript(
                "window.__applePodcastsControl && window.__applePodcastsControl.forward(30);",
                null
            )
        }
    }

    override fun onCommandSeekTo(positionMs: Long) {
        runOnUiThread {
            binding.webView.evaluateJavascript(
                "window.__applePodcastsControl && window.__applePodcastsControl.seekTo(${positionMs / 1000.0});",
                null
            )
        }
    }

    override fun onCommandStop() {
        runOnUiThread {
            isMediaPlaying = false
            binding.webView.evaluateJavascript(
                "window.__applePodcastsControl && window.__applePodcastsControl.pause();",
                null
            )
        }
    }

    private fun injectStorefrontGuardJs(webView: WebView) {
        val script = """
            (function() {
                if (window.__usStorefrontGuardInstalled) return;
                window.__usStorefrontGuardInstalled = true;
                function rewriteIfNeeded(url) {
                    try {
                        var u = new URL(url, window.location.href);
                        if (u.hostname === 'podcasts.apple.com') {
                            var m = u.pathname.match(/^\/([a-zA-Z]{2})(\/.*)?$/);
                            if (m && m[1].toLowerCase() !== 'us') {
                                u.pathname = '/us' + (m[2] || '/new');
                                return u.toString();
                            }
                        }
                    } catch (e) {}
                    return url;
                }
                var origPush = history.pushState;
                history.pushState = function(state, title, url) {
                    return origPush.call(history, state, title, url ? rewriteIfNeeded(url) : url);
                };
                var origReplace = history.replaceState;
                history.replaceState = function(state, title, url) {
                    return origReplace.call(history, state, title, url ? rewriteIfNeeded(url) : url);
                };
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
    }

    private fun injectPodcastAudioBridgeJs(webView: WebView) {
        val script = """
            (function() {
                if (window.__applePodcastsBridgeInstalled) return;
                window.__applePodcastsBridgeInstalled = true;

                var activeMedia = null;
                var trackedElements = new Set();
                var boundElements = new WeakSet();
                var lastSentState = '';

                function findActiveMedia() {
                    if (activeMedia && (!activeMedia.ended)) {
                        return activeMedia;
                    }
                    var list = Array.from(trackedElements).concat(
                        Array.from(document.querySelectorAll('audio, video'))
                    );
                    var playing = list.find(function(el) { return el && !el.paused && !el.ended; });
                    return playing || list[0] || null;
                }

                function getMetadata() {
                    var title = '';
                    var artist = '';
                    var artwork = '';
                    try {
                        var ms = navigator.mediaSession && navigator.mediaSession.metadata;
                        if (ms) {
                            title = ms.title || '';
                            artist = ms.artist || ms.album || '';
                            if (ms.artwork && ms.artwork.length > 0) {
                                var best = ms.artwork[ms.artwork.length - 1];
                                artwork = (best && best.src) ? best.src : '';
                            }
                        }
                    } catch (e) {}
                    if (!title) {
                        title = document.title.replace(/\s*[-–|]\s*Apple Podcasts.*$/i, '').trim()
                            || 'Apple Podcasts';
                    }
                    if (!artist) {
                        artist = 'Apple Podcasts';
                    }
                    return { title: title, artist: artist, artwork: artwork };
                }

                function notifyNative(el) {
                    if (!window.$JS_BRIDGE_NAME) return;
                    var media = el || findActiveMedia();
                    if (!media) return;
                    var meta = getMetadata();
                    var playing = !media.paused && !media.ended && media.readyState > 0;
                    var posMs = isFinite(media.currentTime) ? media.currentTime * 1000 : 0;
                    var durMs = isFinite(media.duration) ? media.duration * 1000 : 0;
                    var key = [playing, meta.title, meta.artist, meta.artwork, Math.floor(posMs / 5000)].join('|');
                    if (key === lastSentState && playing) return;
                    lastSentState = key;
                    try {
                        window.$JS_BRIDGE_NAME.onPlaybackStateChanged(
                            playing, meta.title, meta.artist, meta.artwork, posMs, durMs
                        );
                    } catch (e) {}
                }

                function bindMediaElement(el) {
                    if (!el || boundElements.has(el)) return;
                    boundElements.add(el);
                    trackedElements.add(el);
                    ['play', 'playing', 'pause', 'ended', 'loadedmetadata', 'seeked'].forEach(function(evt) {
                        el.addEventListener(evt, function() {
                            if (evt === 'play' || evt === 'playing') activeMedia = el;
                            lastSentState = '';
                            notifyNative(el);
                        }, true);
                    });
                    el.addEventListener('timeupdate', function() {
                        if (!el.paused) notifyNative(el);
                    }, true);
                }

                // Non-intrusively hook HTMLMediaElement.prototype.play so detached
                // new Audio() players created by Apple's web player are also tracked.
                try {
                    var origPlay = HTMLMediaElement.prototype.play;
                    HTMLMediaElement.prototype.play = function() {
                        activeMedia = this;
                        bindMediaElement(this);
                        return origPlay.apply(this, arguments);
                    };
                } catch (e) {}

                function scanMedia() {
                    document.querySelectorAll('audio, video').forEach(bindMediaElement);
                }

                var observer = new MutationObserver(function() { scanMedia(); });
                observer.observe(document.documentElement || document.body, {
                    childList: true,
                    subtree: true
                });
                scanMedia();

                window.__applePodcastsControl = {
                    play: function() {
                        var el = findActiveMedia();
                        if (el) el.play().catch(function() {});
                    },
                    pause: function() {
                        var el = findActiveMedia();
                        if (el) el.pause();
                    },
                    rewind: function(sec) {
                        var el = findActiveMedia();
                        if (el && isFinite(el.currentTime)) {
                            el.currentTime = Math.max(0, el.currentTime - (sec || 15));
                            lastSentState = '';
                            notifyNative(el);
                        }
                    },
                    forward: function(sec) {
                        var el = findActiveMedia();
                        if (el && isFinite(el.currentTime)) {
                            var target = el.currentTime + (sec || 30);
                            el.currentTime = isFinite(el.duration) ? Math.min(el.duration, target) : target;
                            lastSentState = '';
                            notifyNative(el);
                        }
                    },
                    seekTo: function(sec) {
                        var el = findActiveMedia();
                        if (el && isFinite(sec)) {
                            el.currentTime = Math.max(0, sec);
                            lastSentState = '';
                            notifyNative(el);
                        }
                    }
                };
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
