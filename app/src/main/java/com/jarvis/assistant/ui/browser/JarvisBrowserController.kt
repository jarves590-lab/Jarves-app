package com.jarvis.assistant.ui.browser

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

enum class BrowserHudStatus {
    IDLE,
    NAVIGATING,
    CLICKING,
    TYPING,
    SCROLLING,
    PAUSED,
    DONE
}

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
)

data class BrowserUiState(
    val status: BrowserHudStatus = BrowserHudStatus.IDLE,
    val active: Boolean = false,
    val expanded: Boolean = false,
    val userHasControl: Boolean = false,
    val currentUrl: String = "",
    val displayDomain: String = "browser.local",
    val loadProgress: Int = 0,
    val tickerText: String = "Internal Browser Ready — Waiting for command",
    val stepIndex: Int = 0,
    val stepTotal: Int = 0,
    val errorMessage: String? = null,
    val cursorX: Float = 0.5f,          // normalized 0..1 of WebView width
    val cursorY: Float = 0.4f,          // normalized 0..1 of WebView height
    val cursorVisible: Boolean = false,
    val highlightRect: NormalizedRect? = null,
    val lastRippleId: Long = 0L,
    val rippleX: Float = 0.5f,
    val rippleY: Float = 0.4f
)

sealed class BrowserActionEvent {
    data class CursorMoved(val xNorm: Float, val yNorm: Float) : BrowserActionEvent()
    data class ElementHighlighted(val rect: NormalizedRect?, val label: String = "") : BrowserActionEvent()
    data class ClickRippled(val xNorm: Float, val yNorm: Float) : BrowserActionEvent()
    data class TypingStarted(val target: String) : BrowserActionEvent()
    data class UrlChanged(val url: String) : BrowserActionEvent()
    data class ActionStatusUpdated(val status: BrowserHudStatus, val message: String) : BrowserActionEvent()
    data class PageLoadProgress(val progress: Int) : BrowserActionEvent()
}

/**
 * Decoupled controller & JS coordinate-reporting bridge for the embedded JARVIS internal browser.
 * All DOM coordinates are normalized (0..1) inside JS via getBoundingClientRect() / innerWidth,
 * so overlay cursor/ripples/highlights map accurately regardless of DPR, zoom, or scroll offset.
 */
class JarvisBrowserController {

    companion object {
        /** Shared instance so HomeScreen and voice/tool executors can drive the same embedded browser. */
        val shared: JarvisBrowserController by lazy { JarvisBrowserController() }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(BrowserUiState())
    val state: StateFlow<BrowserUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<BrowserActionEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<BrowserActionEvent> = _events.asSharedFlow()

    @Volatile
    private var attachedWebView: WebView? = null
    @Volatile
    private var lastSnapshotJson: String = "{}"

    @SuppressLint("JavascriptInterface")
    fun attach(webView: WebView) {
        attachedWebView = webView
        runCatching {
            webView.addJavascriptInterface(JarvisJsBridge(), "JarvisBridge")
        }
    }

    fun detach() {
        attachedWebView = null
    }

    fun setExpanded(expanded: Boolean) {
        _state.update { it.copy(expanded = expanded) }
    }

    fun toggleTakeControl() {
        _state.update { current ->
            val nextControl = !current.userHasControl
            val nextStatus = when {
                nextControl -> BrowserHudStatus.PAUSED
                current.active -> BrowserHudStatus.DONE
                else -> BrowserHudStatus.IDLE
            }
            current.copy(
                userHasControl = nextControl,
                status = nextStatus,
                tickerText = if (nextControl) "Manual control active" else "JARVIS control resumed"
            )
        }
    }

    fun navigate(url: String, stepLabel: String? = null) {
        val normalized = normalizeUrl(url)
        val domain = extractDomain(normalized)
        _state.update {
            it.copy(
                active = true,
                errorMessage = null,
                status = BrowserHudStatus.NAVIGATING,
                currentUrl = normalized,
                displayDomain = domain,
                loadProgress = 10,
                tickerText = stepLabel ?: "Opening $domain...",
                highlightRect = null
            )
        }
        _events.tryEmit(BrowserActionEvent.UrlChanged(normalized))
        _events.tryEmit(BrowserActionEvent.ActionStatusUpdated(BrowserHudStatus.NAVIGATING, "Opening $domain..."))
        mainHandler.post {
            attachedWebView?.loadUrl(normalized)
        }
    }

    fun click(selector: String, label: String = selector) {
        if (_state.value.userHasControl) return
        val escaped = escapeJs(selector)
        val js = """
            (function() {
                var el = document.querySelector('$escaped');
                if (!el) { JarvisBridge.onError('Element not found: $escaped'); return; }
                el.scrollIntoView({ behavior: 'smooth', block: 'center' });
                setTimeout(function() {
                    var r = el.getBoundingClientRect();
                    var vw = Math.max(window.innerWidth, 1);
                    var vh = Math.max(window.innerHeight, 1);
                    var cx = (r.left + r.width / 2) / vw;
                    var cy = (r.top + r.height / 2) / vh;
                    JarvisBridge.onHighlight(r.left / vw, r.top / vh, r.width / vw, r.height / vh, '${escapeJs(label)}');
                    JarvisBridge.onCursor(cx, cy);
                    setTimeout(function() {
                        JarvisBridge.onClick(cx, cy);
                        el.click();
                    }, 360);
                }, 260);
            })();
        """.trimIndent()
        _state.update {
            it.copy(
                active = true,
                status = BrowserHudStatus.CLICKING,
                tickerText = "Clicking \"$label\""
            )
        }
        _events.tryEmit(BrowserActionEvent.ActionStatusUpdated(BrowserHudStatus.CLICKING, "Clicking \"$label\""))
        evalJs(js)
    }

    fun type(selector: String, text: String, label: String = "input") {
        if (_state.value.userHasControl) return
        val escapedSel = escapeJs(selector)
        val escapedTxt = escapeJs(text)
        val js = """
            (function() {
                var el = document.querySelector('$escapedSel');
                if (!el) { JarvisBridge.onError('Input not found: $escapedSel'); return; }
                el.scrollIntoView({ behavior: 'smooth', block: 'center' });
                setTimeout(function() {
                    var r = el.getBoundingClientRect();
                    var vw = Math.max(window.innerWidth, 1);
                    var vh = Math.max(window.innerHeight, 1);
                    var cx = (r.left + r.width / 2) / vw;
                    var cy = (r.top + r.height / 2) / vh;
                    JarvisBridge.onHighlight(r.left / vw, r.top / vh, r.width / vw, r.height / vh, '${escapeJs(label)}');
                    JarvisBridge.onCursor(cx, cy);
                    el.focus();
                    el.value = '$escapedTxt';
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                    JarvisBridge.onClick(cx, cy);
                }, 260);
            })();
        """.trimIndent()
        _state.update {
            it.copy(
                active = true,
                status = BrowserHudStatus.TYPING,
                tickerText = "Typing into $label..."
            )
        }
        _events.tryEmit(BrowserActionEvent.TypingStarted(label))
        evalJs(js)
    }

    fun scroll(direction: String = "down", amountPx: Int = 380) {
        if (_state.value.userHasControl) return
        val dy = if (direction.equals("up", ignoreCase = true)) -amountPx else amountPx
        val js = "window.scrollBy({ top: $dy, behavior: 'smooth' });"
        _state.update {
            it.copy(
                active = true,
                status = BrowserHudStatus.SCROLLING,
                tickerText = "Scrolling ${direction.lowercase()}..."
            )
        }
        _events.tryEmit(BrowserActionEvent.ActionStatusUpdated(BrowserHudStatus.SCROLLING, "Scrolling ${direction.lowercase()}..."))
        evalJs(js)
    }

    fun goBack() {
        mainHandler.post {
            val wv = attachedWebView
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
            }
        }
    }

    fun reload() {
        mainHandler.post {
            attachedWebView?.reload()
        }
    }

    fun getPageSnapshot(onResult: (String) -> Unit) {
        val js = """
            (function() {
                var items = Array.from(document.querySelectorAll('a, button, input, textarea, select'))
                    .slice(0, 25)
                    .map(function(el) {
                        return {
                            tag: el.tagName.toLowerCase(),
                            text: (el.innerText || el.placeholder || el.value || '').trim().slice(0, 60)
                        };
                    });
                return JSON.stringify({
                    title: document.title,
                    url: location.href,
                    preview: (document.body ? document.body.innerText : '').trim().slice(0, 500),
                    elements: items
                });
            })();
        """.trimIndent()
        mainHandler.post {
            attachedWebView?.evaluateJavascript(js) { res ->
                val clean = res ?: "{}"
                lastSnapshotJson = clean
                onResult(clean)
            } ?: onResult(lastSnapshotJson)
        }
    }

    fun onPageStarted(url: String) {
        val domain = extractDomain(url)
        _state.update {
            it.copy(
                active = true,
                errorMessage = null,
                currentUrl = url,
                displayDomain = domain,
                status = if (it.userHasControl) BrowserHudStatus.PAUSED else BrowserHudStatus.NAVIGATING,
                tickerText = "Loading $domain..."
            )
        }
        _events.tryEmit(BrowserActionEvent.UrlChanged(url))
    }

    fun onPageFinished(url: String) {
        val domain = extractDomain(url)
        _state.update {
            it.copy(
                currentUrl = url,
                displayDomain = domain,
                loadProgress = 100,
                status = if (it.userHasControl) BrowserHudStatus.PAUSED else BrowserHudStatus.DONE,
                tickerText = if (it.userHasControl) "Manual control • $domain" else "Ready • $domain"
            )
        }
    }

    fun onProgressChanged(progress: Int) {
        _state.update { it.copy(loadProgress = progress.coerceIn(0, 100)) }
        _events.tryEmit(BrowserActionEvent.PageLoadProgress(progress))
    }

    fun onLoadError(description: String) {
        _state.update {
            it.copy(
                status = BrowserHudStatus.IDLE,
                errorMessage = description.ifBlank { "Unable to load page safely." },
                tickerText = "Connection issue"
            )
        }
    }

    /**
     * Streams live JARVIS tool activity into the middle Home card status pill & ticker
     * so the user can always see exactly what JARVIS is doing in real time.
     */
    fun reportLiveAction(status: BrowserHudStatus, message: String) {
        _state.update {
            it.copy(
                status = status,
                tickerText = message.take(80)
            )
        }
        _events.tryEmit(BrowserActionEvent.ActionStatusUpdated(status, message))
    }

    private fun evalJs(script: String) {
        mainHandler.post {
            attachedWebView?.evaluateJavascript(script, null)
        }
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "https://www.google.com"
        return when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            else -> "https://$trimmed"
        }
    }

    private fun extractDomain(url: String): String {
        return runCatching {
            val host = android.net.Uri.parse(url).host.orEmpty()
            host.removePrefix("www.").ifBlank { url.take(28) }
        }.getOrDefault(url.take(28))
    }

    private fun escapeJs(s: String): String =
        s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ").replace("\r", "")

    private inner class JarvisJsBridge {
        @JavascriptInterface
        fun onCursor(xNorm: Float, yNorm: Float) {
            val cx = xNorm.coerceIn(0f, 1f)
            val cy = yNorm.coerceIn(0f, 1f)
            _state.update { it.copy(cursorX = cx, cursorY = cy, cursorVisible = true) }
            _events.tryEmit(BrowserActionEvent.CursorMoved(cx, cy))
        }

        @JavascriptInterface
        fun onHighlight(l: Float, t: Float, w: Float, h: Float, label: String) {
            val rect = NormalizedRect(
                left = l.coerceIn(0f, 1f),
                top = t.coerceIn(0f, 1f),
                width = w.coerceIn(0.02f, 1f),
                height = h.coerceIn(0.02f, 1f)
            )
            _state.update { it.copy(highlightRect = rect) }
            _events.tryEmit(BrowserActionEvent.ElementHighlighted(rect, label))
        }

        @JavascriptInterface
        fun onClick(xNorm: Float, yNorm: Float) {
            val cx = xNorm.coerceIn(0f, 1f)
            val cy = yNorm.coerceIn(0f, 1f)
            _state.update {
                it.copy(
                    rippleX = cx,
                    rippleY = cy,
                    lastRippleId = System.currentTimeMillis()
                )
            }
            _events.tryEmit(BrowserActionEvent.ClickRippled(cx, cy))
        }

        @JavascriptInterface
        fun onError(msg: String) {
            _state.update { it.copy(errorMessage = msg, tickerText = msg) }
        }
    }
}
