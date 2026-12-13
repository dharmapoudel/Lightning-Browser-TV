package acr.browser.lightning.browser.tab

import acr.browser.lightning.browser.compose.TvAddressBarFocus
import acr.browser.lightning.browser.tab.settings.RenderingMode
import acr.browser.lightning.browser.tab.settings.TabSettings
import acr.browser.lightning.browser.tab.settings.TextSize
import acr.browser.lightning.browser.view.CompositeTouchListener
import acr.browser.lightning.di.IncognitoMode
import acr.browser.lightning.log.Logger
import acr.browser.lightning.preference.UserPreferencesDataStore
import android.annotation.SuppressLint
import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import java.util.Collections
import java.util.WeakHashMap
import javax.inject.Inject

/**
 * Constructs [WebView] instances configured for the browser based on user's preferences and create
 * the headers we will send with requests.
 */
class WebViewFactory @Inject constructor(
    private val activity: Activity,
    private val logger: Logger,
    private val userPreferencesDataStore: UserPreferencesDataStore,
    @IncognitoMode private val incognitoMode: Boolean,
) {

    /**
     * Whether this device is a television (Leanback feature or TV UI mode).
     * Gates the remote-only D-pad Up handling below so phone behavior is
     * untouched. Mirrors the check in BrowserActivity.
     */
    private val isTelevision: Boolean by lazy {
        activity.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            (activity.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)
                ?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    /**
     * WebViews currently re-dispatching a D-pad Up key to themselves after the
     * focus probe decided the page can still move focus up internally. Guards
     * the key listener against recursing into its own probe.
     */
    private val redispatching: MutableSet<WebView> =
        Collections.newSetFromMap(WeakHashMap())

    /**
     * Create the request headers that notify websites of various privacy and data preferences.
     */
    suspend fun createRequestHeaders(): Map<String, String> {
        val requestHeaders = mutableMapOf<String, String>()
        if (userPreferencesDataStore.doNotTrackEnabled.get()) {
            requestHeaders[HEADER_DNT] = "1"
        } else {
            requestHeaders.remove(HEADER_DNT)
        }

        if (userPreferencesDataStore.saveDataEnabled.get()) {
            requestHeaders[HEADER_SAVEDATA] = "on"
        } else {
            requestHeaders.remove(HEADER_SAVEDATA)
        }

        if (userPreferencesDataStore.removeIdentifyingHeadersEnabled.get()) {
            requestHeaders[HEADER_REQUESTED_WITH] = ""
            requestHeaders[HEADER_WAP_PROFILE] = ""
        } else {
            requestHeaders.remove(HEADER_REQUESTED_WITH)
            requestHeaders.remove(HEADER_WAP_PROFILE)
        }

        return requestHeaders
    }

    /**
     * Construct a [WebView] based on the user's preferences.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun createWebView(tabSettings: TabSettings): WebView = WebView(activity).apply {
        tag = CompositeTouchListener().also(::setOnTouchListener)
        isFocusableInTouchMode = true
        isFocusable = true
        // TV remote support: the WebView's own key handling already covers the
        // D-pad (arrows move within the page / between links, center or Enter
        // activates the focused link), and nothing else in the app intercepts
        // those keys. It does not consume Page Up/Down or Channel Up/Down, so
        // handle those here to let a remote jump a full page at a time.
        // Everything else returns false and falls through to the WebView.
        setOnKeyListener { view, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) {
                false
            } else {
                when (keyCode) {
                    KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                        pageUp(false)
                        true
                    }

                    KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                        pageDown(false)
                        true
                    }

                    KeyEvent.KEYCODE_DPAD_UP -> handleTvDpadUp(view as WebView, event)

                    else -> false
                }
            }
        }
        setBackgroundColor(Color.WHITE)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
        }

        isScrollbarFadingEnabled = true
        isSaveEnabled = true
        overScrollMode = View.OVER_SCROLL_NEVER
        setNetworkAvailable(true)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(
                settings,
                tabSettings.algorithmicDarkeningEnabled
            )
        } else if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            // Remove when minSdk >= 33
            @Suppress("DEPRECATION")
            WebSettingsCompat.setForceDark(settings, WebSettingsCompat.FORCE_DARK_ON)
        }
        settings.mediaPlaybackRequiresUserGesture = true

        settings.mixedContentMode = if (!incognitoMode) {
            WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        } else {
            WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }

        settings.domStorageEnabled = true
        // Remove when minSdk >= 35
        @Suppress("DEPRECATION")
        settings.databaseEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.allowContentAccess = true
        settings.allowFileAccess = true
        settings.offscreenPreRaster = true

        val modifiesHeaders = tabSettings.doNotTrackEnabled
            || tabSettings.saveDataEnabled
            || tabSettings.removeIdentifyingHeadersEnabled

        settings.defaultTextEncodingName = tabSettings.textEncoding
        setColorMode(Paint(), tabSettings.renderingMode)

        if (!incognitoMode) {
            settings.setGeolocationEnabled(tabSettings.locationEnabled)
        } else {
            settings.setGeolocationEnabled(false)
        }

        settings.userAgentString = tabSettings.userAgent

        if (tabSettings.javaScriptEnabled) {
            settings.javaScriptEnabled = true
            settings.javaScriptCanOpenWindowsAutomatically = true
        } else {
            settings.javaScriptEnabled = false
            settings.javaScriptCanOpenWindowsAutomatically = false
        }

        if (tabSettings.textReflowEnabled) {
            settings.layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
            try {
                settings.layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
            } catch (e: Exception) {
                // This shouldn't be necessary, but there are a number
                // of KitKat devices that crash trying to set this
                logger.log(TAG, "Problem setting LayoutAlgorithm to TEXT_AUTOSIZING")
            }
        } else {
            settings.layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
        }

        settings.blockNetworkImage = tabSettings.blockImagesEnabled
        // Modifying headers causes SEGFAULTS, so disallow multi window if headers are enabled.
        settings.setSupportMultipleWindows(tabSettings.popupsEnabled && !modifiesHeaders)

        settings.useWideViewPort = tabSettings.useWideViewPortEnabled
        settings.loadWithOverviewMode = tabSettings.overviewModeEnabled
        settings.textZoom = when (tabSettings.textSize) {
            TextSize.XX_LARGE -> 200
            TextSize.X_LARGE -> 150
            TextSize.LARGE -> 125
            TextSize.MEDIUM -> 100
            TextSize.SMALL -> 75
            TextSize.X_SMALL -> 50
        }

        CookieManager.getInstance().setAcceptCookie(tabSettings.cookiesEnabled)

        CookieManager.getInstance().setAcceptThirdPartyCookies(
            this,
            !tabSettings.blockThirdPartyCookiesEnabled
        )
    }

    /**
     * TV remote D-pad Up at the top of the page: hand focus back to the
     * address bar.
     *
     * The WebView's spatial navigation consumes D-pad keys inside the page,
     * and at the topmost page element Up neither moves focus nor propagates
     * to the Compose toolbar above the WebView, so the address bar is
     * unreachable once focus enters the page. This handler only engages on
     * TVs, only on D-pad Up, and only when the page is already scrolled to
     * the very top; in every other case the key falls through to the
     * WebView's own handling unchanged.
     *
     * At the top it probes the page (the same evaluateJavascript mechanism
     * TabWebViewClient uses for text reflow): if another focusable element
     * sits above the currently focused one, the key is re-dispatched so the
     * WebView moves focus to it as usual; only when nothing is above does
     * focus exit to the address bar. Returns true when the key was consumed
     * here (probe running or focus handed to the address bar).
     */
    private fun handleTvDpadUp(webView: WebView, event: KeyEvent): Boolean {
        if (!isTelevision || webView in redispatching) {
            return false
        }
        if (webView.scrollY > 0) {
            return false
        }
        if (!webView.settings.javaScriptEnabled) {
            // No probe possible; at the very top of the page, Up exits to
            // the address bar.
            TvAddressBarFocus.requestFocus()
            return true
        }
        // Consume the key now; the probe result decides what it meant.
        webView.evaluateJavascript(FOCUS_ABOVE_PROBE) { result ->
            if (result?.trim('"') == "top") {
                TvAddressBarFocus.requestFocus()
            } else {
                // Something above (or no element focused yet, or the probe
                // failed): replay the key so the WebView's own spatial
                // navigation handles it exactly as it would have.
                redispatching.add(webView)
                try {
                    webView.dispatchKeyEvent(KeyEvent(event))
                } finally {
                    redispatching.remove(webView)
                }
            }
        }
        return true
    }

    private fun WebView.setColorMode(paint: Paint, mode: RenderingMode) {
        when (mode) {
            RenderingMode.NORMAL -> {
                paint.colorFilter = null
                // setLayerType(View.LAYER_TYPE_SOFTWARE, null) // Some devices get segfaults
                // in the WebView with Hardware Acceleration enabled,
                // the only fix is to disable hardware rendering
                setLayerType(View.LAYER_TYPE_NONE, null)
            }

            RenderingMode.INVERTED -> {
                val filterInvert = ColorMatrixColorFilter(
                    negativeColorArray
                )
                paint.colorFilter = filterInvert
                setLayerType(View.LAYER_TYPE_HARDWARE, paint)
            }

            RenderingMode.GRAYSCALE -> {
                val cm = ColorMatrix()
                cm.setSaturation(0f)
                val filterGray = ColorMatrixColorFilter(cm)
                paint.colorFilter = filterGray
                setLayerType(View.LAYER_TYPE_HARDWARE, paint)
            }

            RenderingMode.INVERTED_GRAYSCALE -> {
                val matrix = ColorMatrix()
                matrix.set(negativeColorArray)
                val matrixGray = ColorMatrix()
                matrixGray.setSaturation(0f)
                val concat = ColorMatrix()
                concat.setConcat(matrix, matrixGray)
                val filterInvertGray = ColorMatrixColorFilter(concat)
                paint.colorFilter = filterInvertGray
                setLayerType(View.LAYER_TYPE_HARDWARE, paint)
            }

            RenderingMode.INCREASE_CONTRAST -> {
                val increaseHighContrast = ColorMatrixColorFilter(increaseContrastColorArray)
                paint.colorFilter = increaseHighContrast
                setLayerType(View.LAYER_TYPE_HARDWARE, paint)
            }
        }
    }

    companion object {
        private const val TAG = "WebViewFactory"

        /**
         * Reports "top" when the page's focused element has no focusable
         * element above it (with horizontal overlap), "up" when one does,
         * and "none" when no element is focused. Coordinates are CSS pixels
         * from getBoundingClientRect, matching how spatial navigation picks
         * candidates.
         */
        private const val FOCUS_ABOVE_PROBE = """
            (function(){var el=document.activeElement;
            if(!el||el===document.body||el===document.documentElement){return 'none';}
            var r=el.getBoundingClientRect();
            if(r.width===0&&r.height===0){return 'none';}
            var list=document.querySelectorAll(
              'a[href],button,input,select,textarea,summary,[tabindex],[contenteditable]');
            for(var i=0;i<list.length;i++){var n=list[i];if(n===el){continue;}
              if(n.getAttribute&&n.getAttribute('tabindex')==='-1'){continue;}
              var b=n.getBoundingClientRect();
              if(b.width===0||b.height===0){continue;}
              if(b.bottom<=r.top+2&&b.right>=r.left-2&&b.left<=r.right+2){return 'up';}}
            return 'top';})()
        """

        const val HEADER_REQUESTED_WITH = "X-Requested-With"
        const val HEADER_WAP_PROFILE = "X-Wap-Profile"
        private const val HEADER_DNT = "DNT"
        private const val HEADER_SAVEDATA = "Save-Data"

        private val negativeColorArray = floatArrayOf(
            -1.0f, 0f, 0f, 0f, 255f, // red
            0f, -1.0f, 0f, 0f, 255f, // green
            0f, 0f, -1.0f, 0f, 255f, // blue
            0f, 0f, 0f, 1.0f, 0f // alpha
        )
        private val increaseContrastColorArray = floatArrayOf(
            2.0f, 0f, 0f, 0f, -160f, // red
            0f, 2.0f, 0f, 0f, -160f, // green
            0f, 0f, 2.0f, 0f, -160f, // blue
            0f, 0f, 0f, 1.0f, 0f // alpha
        )
    }

}
