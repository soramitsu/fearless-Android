package jp.co.soramitsu.tonconnect.impl.presentation.dappscreen

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.util.AttributeSet
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import jp.co.soramitsu.feature_tonconnect_impl.R
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.util.LinkedList
import kotlin.coroutines.resume

@Suppress("MagicNumber")
open class WebViewFixed @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = android.R.attr.webViewStyle,
    private val observePageDetails: Boolean = true,
) : WebView(context, attrs, defStyle) {

    open class Callback {
        open fun onScroll(y: Int, x: Int) {}
        open fun onElementBlurred() {}
        open fun onElementFocused(rect: RectF) {}
        open fun onPageStarted(url: String, favicon: Bitmap?) {}
        open fun shouldOverrideUrlLoading(request: WebResourceRequest): Boolean {
            return false
        }

        open fun onRendererGone(view: WebViewFixed) {}
        open fun onPageFinished(url: String) {}
        open fun onReceivedTitle(title: String) {}
        open fun onProgressChanged(newProgress: Int) {}
        open fun onLoadResource(url: String): Boolean {
            return true
        }
    }

    protected var released = false
        private set

    private var isPageLoaded = false
        set(value) {
            field = value
            if (value) {
                executeJsQueue()
            }
        }

    private val androidWebViewBridgeJS: String by lazy {
        context.resources.openRawResource(R.raw.webview_ext).readBytes().decodeToString()
    }

    private val callbacks = mutableListOf<Callback>()

    private val jsExecuteQueue = LinkedList<String>()

    private var onScrollRunnable: Runnable? = null
    private var onElementFocusRunnable: Runnable? = null

    init {
        super.setLayerType(LAYER_TYPE_HARDWARE, null)
        isNestedScrollingEnabled = true
        overScrollMode = OVER_SCROLL_NEVER

        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.allowFileAccessFromFileURLs = false
        settings.allowUniversalAccessFromFileURLs = false
        settings.cacheMode = WebSettings.LOAD_NO_CACHE

        super.setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)
        super.setBackgroundColor(Color.TRANSPARENT)
        if (0 != context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) {
            setWebContentsDebuggingEnabled(true)
        }
        webViewClient = object : WebViewClient() {
            override fun onPageStarted(
                view: WebView?,
                url: String,
                favicon: Bitmap?
            ) {
                if (released) return
                super.onPageStarted(view, url, favicon)
                isPageLoaded = true
                callbacks.forEach { it.onPageStarted(url, favicon) }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                var isTrue: Boolean? = null
                for (callback in callbacks) {
                    if (callback.shouldOverrideUrlLoading(request)) {
                        isTrue = true
                    }
                }
                return isTrue ?: super.shouldOverrideUrlLoading(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String) {
                super.onPageFinished(view, url)
                callbacks.forEach { it.onPageFinished(url) }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // A dead renderer cannot be reused. The owner must never replay a request by reloading.
                if (view !== this@WebViewFixed) return false
                if (!released) {
                    val listeners = callbacks.toList()
                    destroy()
                    listeners.forEach { it.onRendererGone(this@WebViewFixed) }
                }
                return true
            }

            override fun onLoadResource(view: WebView?, url: String) {
                if (!observePageDetails || released) return
                var isStop = false
                for (callback in callbacks) {
                    if (!callback.onLoadResource(url)) {
                        isStop = true
                    }
                }
                if (!isStop) {
                    super.onLoadResource(view, url)
                }
            }
        }

        if (observePageDetails) {
            installPageObservers()
        }
    }

    private fun installPageObservers() {
        webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String) {
                super.onReceivedTitle(view, title)
                callbacks.forEach { it.onReceivedTitle(title) }
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                callbacks.forEach { it.onProgressChanged(newProgress) }
            }
        }

        applyAndroidWebViewBridge()
    }

    private fun applyAndroidWebViewBridge() {
        addJavascriptInterface(AndroidWebViewBridge(), "AndroidWebViewBridge")
        executeJS(androidWebViewBridgeJS)
    }

    fun addCallback(callback: Callback) {
        callbacks.add(callback)
    }

    fun removeCallback(callback: Callback) {
        callbacks.remove(callback)
    }

    fun loadUrl(uri: Uri) {
        loadUrl(uri.toString())
    }

    override fun hasOverlappingRendering(): Boolean {
        return false
    }

    fun executeJS(code: String) {
        if (released) return
        if (isPageLoaded) {
            evaluateJavascript(code)
        } else {
            jsExecuteQueue.add(code)
        }
    }

    private fun executeJsQueue() {
        while (jsExecuteQueue.isNotEmpty()) {
            jsExecuteQueue.poll()?.let { evaluateJavascript(it) }
        }
    }

    private fun evaluateJavascript(code: String) {
        evaluateJavascript(code, null)
    }

    suspend fun getInputBottom(): Float = suspendCancellableCoroutine { continuation ->
        val jsCode = "(function() {" +
                "var focusedElement = document.activeElement;" +
                "if (focusedElement && (focusedElement.tagName === 'INPUT' || focusedElement.tagName === 'TEXTAREA')) {" +
                "   var rect = focusedElement.getBoundingClientRect();" +
                "   return rect.bottom;" +
                "} else {" +
                "   return -1;" +
                "}" +
                "})()"
        evaluateJavascript(jsCode) { value ->
            val elementBottom = value.toFloatOrNull() ?: -1f
            continuation.resume(elementBottom)
        }
    }

    fun reset() {
        if (released) return
        super.clearHistory()
        (parent as? ViewGroup)?.removeView(this)
    }

    override fun destroy() {
        if (released) return
        released = true
        callbacks.clear()
        jsExecuteQueue.clear()
        removeCallbacks(onScrollRunnable)
        removeCallbacks(onElementFocusRunnable)
        // Detach first. Loading an empty document during teardown starts more Chromium work
        // and is invalid after renderer loss.
        (parent as? ViewGroup)?.removeView(this)
        super.destroy()
    }

    private fun onScroll(x: Int, y: Int) {
        removeCallbacks(onScrollRunnable)
        onScrollRunnable = Runnable {
            callbacks.forEach { it.onScroll(y, x) }
        }
        postOnAnimationDelayed(onScrollRunnable, 16)
    }

    private fun onElementBlurred() {
        removeCallbacks(onElementFocusRunnable)
        onElementFocusRunnable = Runnable {
            callbacks.forEach { it.onElementBlurred() }
        }
        postOnAnimationDelayed(onElementFocusRunnable, 16)
    }

    private fun onElementFocused(rect: RectF) {
        removeCallbacks(onElementFocusRunnable)
        onElementFocusRunnable = Runnable {
            callbacks.forEach { it.onElementFocused(rect) }
        }
        postOnAnimationDelayed(onElementFocusRunnable, 16)
    }

    inner class AndroidWebViewBridge {

        @JavascriptInterface
        fun onScroll(x: Int, y: Int) {
            this@WebViewFixed.onScroll(x, y)
        }

        @JavascriptInterface
        fun onElementBlurred() {
            this@WebViewFixed.onElementBlurred()
        }

        @JavascriptInterface
        fun onElementFocused(value: String) {
            val json = JSONObject(value)
            val rect = RectF(json.getDouble("left").toFloat(), json.getDouble("top").toFloat(), json.getDouble("right").toFloat(), json.getDouble("bottom").toFloat())
            this@WebViewFixed.onElementFocused(rect)
        }
    }
}
