package acr.browser.lightning.browser.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Draws a clearly visible highlight (filled tint + thick outline in the theme's
 * primary color) around a control while it holds input focus.
 *
 * This exists for TV / D-pad use: Material 3 controls such as [androidx.compose.material3.IconButton]
 * and `clickable` rows show no reliable focus indication on a television, so a
 * remote user cannot tell where they are. On touch devices the highlight only
 * appears while a control is actually focused (e.g. via keyboard), so normal
 * phone behavior is unchanged.
 */
fun Modifier.tvFocusHighlight(shape: Shape): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val highlight = MaterialTheme.colorScheme.primary
    var modifier = this.onFocusChanged { focused = it.isFocused }
    if (focused) {
        modifier = modifier
            .background(highlight.copy(alpha = 0.18f), shape)
            .border(2.dp, highlight, shape)
    }
    modifier
}

/**
 * Lets non-Compose code (the WebView key handler in WebViewFactory) ask the
 * address bar to take focus.
 *
 * The address bar is a Compose focusable; the page is a classic WebView inside
 * an AndroidView. Once the WebView holds focus, its built-in spatial
 * navigation consumes every D-pad key inside the page, and at the topmost page
 * element D-pad Up neither moves nor propagates - so without this channel a
 * remote user who has moved into the page has no way back to the address bar.
 * The WebView key handler emits here when D-pad Up is pressed at the top of
 * the page, and the address bar composable collects and calls
 * [androidx.compose.ui.focus.FocusRequester.requestFocus].
 */
object TvAddressBarFocus {

    private val _requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    val requests: SharedFlow<Unit> = _requests

    fun requestFocus() {
        _requests.tryEmit(Unit)
    }
}
