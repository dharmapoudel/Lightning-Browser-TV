package acr.browser.lightning.browser

import acr.browser.lightning.BrowserUiEvent
import acr.browser.lightning.IncognitoBrowserActivity
import acr.browser.lightning.ThemableActivity
import acr.browser.lightning.browser.compose.TvAddressBarFocus
import acr.browser.lightning.browser.keys.KeyEventAdapter
import acr.browser.lightning.browser.search.IntentExtractor
import acr.browser.lightning.browser.tab.TabPager
import acr.browser.lightning.browser.ui.TabConfiguration
import acr.browser.lightning.compose.BrowserTheme
import acr.browser.lightning.di.injector
import acr.browser.lightning.search.SuggestionsModel
import android.annotation.SuppressLint
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import javax.inject.Inject
import javax.inject.Named

/**
 * Reports "top" when the page's focused element has no focusable element
 * above it (with horizontal overlap), "up" when one does, and "none" when
 * no element is focused. Coordinates are CSS pixels from
 * getBoundingClientRect, matching how spatial navigation picks candidates.
 * Used by [BrowserActivity.dispatchKeyEvent] for the TV D-pad Up exit.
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

/**
 * The base browser activity that governs the browsing experience for both default and incognito
 * browsers.
 */
abstract class BrowserActivity : ThemableActivity(), BrowserContract.View {

    @Suppress("ConvertLambdaToReference")
    private val launcher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { presenter.onEvent(BrowserUiEvent.FileChooserResult(it)) }

    @Inject
    internal lateinit var keyEventAdapter: KeyEventAdapter

    @Inject
    internal lateinit var presenter: BrowserPresenter

    @Inject
    internal lateinit var tabPager: TabPager

    @Inject
    internal lateinit var intentExtractor: IntentExtractor

    @Named("tab")
    @Inject
    internal lateinit var tabConfigurationProvider: StateFlow<@JvmSuppressWildcards TabConfiguration?>

    @Inject
    internal lateinit var suggestionsModel: SuggestionsModel

    override fun onCreate(savedInstanceState: Bundle?) {

        val browserFrame = FrameLayout(this)
        val customFrame = FrameLayout(this)
        injector.browserComponentBuilder()
            .activity(this)
            .incognitoMode(this is IncognitoBrowserActivity)
            .browserFrame(browserFrame)
            .customFrame(customFrame)
            .initialIntent(intent.takeIf { savedInstanceState == null })
            .build()
            .inject(this)

        super.onCreate(savedInstanceState)

        setContent {
            val currentState = presenter.state.collectAsMutableState(
                produceState = { BrowserComposeState(it) },
                updateFrom = { updateFrom(it) }
            )

            BrowserTheme(appThemeStateFlow) {
                BrowserScreen(
                    tabConfigurationProvider,
                    useBlackStatusBarStateFlow,
                    currentState,
                    presenter,
                    browserFrame,
                    customFrame,
                    suggestionsModel
                )
                if (currentState.showCustomView) {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
                    setFullscreen(enabled = true, immersive = true)
                } else {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    setFullscreen(enabled = false, immersive = false)
                }
            }
        }

        presenter.onViewAttached(this)

        tabPager.longPressListener = { id, longPress ->
            presenter.onEvent(BrowserUiEvent.PageLongPress(id, longPress))
        }

        onBackPressedDispatcher.addCallback {
            presenter.onEvent(BrowserUiEvent.NavigateBack)
        }
    }

    @SuppressLint("StateFlowValueCalledInComposition")
    @Composable
    fun <T, R> StateFlow<T>.collectAsMutableState(
        produceState: (T) -> R,
        updateFrom: R.(T) -> Unit
    ): R {
        val state = remember { produceState(value) }
        LaunchedEffect(null) {
            collectLatest {
                state.updateFrom(it)
            }
        }
        return state
    }

    override fun onNewIntent(intent: Intent) {
        intentExtractor.extractUrlFromIntent(intent)?.let {
            presenter.onEvent(BrowserUiEvent.NewAction(it))
        }
        super.onNewIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        presenter.onViewDetached()
    }

    override fun onResume() {
        super.onResume()
        presenter.onViewShown()
    }

    override fun onPause() {
        super.onPause()
        presenter.onViewHidden()
    }

    /**
     * Whether this device is a television (Leanback feature or TV UI mode).
     * Used to gate remote-only key handling so phone behavior is untouched.
     */
    private val isTelevision: Boolean by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            (getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)
                ?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    /**
     * TV remote D-pad Up at the top of the page: hand focus back to the
     * address bar.
     *
     * The address bar is a Compose focusable whose only focus entry was a
     * one-shot request at launch. The page is a classic WebView inside an
     * AndroidView, and once it holds focus its spatial navigation consumes
     * D-pad keys inside the page; at the topmost page element Up neither
     * moves focus nor propagates to the Compose toolbar, so a remote user
     * who has moved into the page has no way back to the address bar. (The
     * WebView's own OnKeyListener cannot be used for this: key events for a
     * WebView hosted in an AndroidView never reach it on TV hardware.)
     *
     * This runs at activity dispatch, before the view hierarchy sees the
     * key, and engages only on TVs, only for D-pad Up, only while the
     * WebView holds focus and is scrolled to the very top. It probes the
     * page (the evaluateJavascript mechanism TabWebViewClient uses for text
     * reflow): if a focusable element sits above the focused one, the key
     * is dispatched normally so the WebView moves as usual; only when
     * nothing is above does focus exit to the address bar. Phones and all
     * other keys are untouched.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!isTelevision ||
            event.action != KeyEvent.ACTION_DOWN ||
            event.keyCode != KeyEvent.KEYCODE_DPAD_UP
        ) {
            return super.dispatchKeyEvent(event)
        }
        val webView = currentFocus as? WebView
            ?: return super.dispatchKeyEvent(event)
        if (webView.scrollY > 0) {
            return super.dispatchKeyEvent(event)
        }
        if (!webView.settings.javaScriptEnabled) {
            // No probe possible; at the very top of the page, Up exits to
            // the address bar.
            TvAddressBarFocus.requestFocus()
            return true
        }
        // Consume the key now; the probe result decides what it meant.
        val replay = KeyEvent(event)
        webView.evaluateJavascript(FOCUS_ABOVE_PROBE) { result ->
            if (result?.trim('"') == "top") {
                TvAddressBarFocus.requestFocus()
            } else {
                // Something above (or no element focused yet, or the probe
                // failed): dispatch the key normally so the WebView's own
                // spatial navigation handles it exactly as it would have.
                super.dispatchKeyEvent(replay)
            }
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // TV remote Menu key: open the tabs drawer / action panel, which holds
        // the browser's main actions (back, forward, home, tools, bookmarks,
        // new tab) and is fully D-pad navigable. Phones are unaffected.
        if (isTelevision && keyCode == KeyEvent.KEYCODE_MENU) {
            presenter.onEvent(BrowserUiEvent.TabCountClick)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        return keyEventAdapter.adaptKeyEvent(event)?.let {
            presenter.onEvent(BrowserUiEvent.KeyComboClick(it))
            true
        } ?: super.onKeyUp(keyCode, event)
    }

    /**
     * @see BrowserContract.View.showFileChooser
     */
    override fun showFileChooser(intent: Intent) {
        launcher.launch(intent)
    }

    private fun setFullscreen(enabled: Boolean, immersive: Boolean) {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            if (enabled) {
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (immersive) {
                    hide(WindowInsetsCompat.Type.systemBars())
                } else {
                    hide(WindowInsetsCompat.Type.statusBars())
                }
            } else {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
                show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // TODO: Animate color change
//    private fun animateColorChange(color: Int) {
//        if (!userPreferencesDataStore.colorModeEnabled.get() || userPreferencesDataStore.useTheme.get() != AppTheme.LIGHT || isIncognito()) {
//            return
//        }
//        val adapter = tabsAdapter as? DesktopTabRecyclerViewAdapter
//        val colorAnimator = ColorAnimator(defaultColor)
//        binding.toolbar.startAnimation(
//            colorAnimator.animateTo(
//                color
//            ) { mainColor, secondaryColor ->
//                if (userPreferencesDataStore.tabConfiguration.get() != TabConfiguration.DESKTOP) {
//                    backgroundDrawable.color = mainColor
//                    window.setBackgroundDrawable(backgroundDrawable)
//                } else {
//                    adapter?.updateForegroundTabColor(mainColor)
//                }
//                binding.toolbar.setBackgroundColor(mainColor)
//                binding.searchContainer.background?.tint(secondaryColor)
//            })
//    }
}
