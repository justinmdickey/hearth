package dev.dickey.hearth.feature.sealed

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Why a page is no longer there. */
enum class PageEnd {
    /** It did not answer any more. */ Hung,
    /** Its process ended: its own doing, or another page's in the same process. */ Crashed,
    /** It tried to leave, or sent what no page of ours sends. */ Broke,
}

/** A page that runs. The tests have one without a web view. */
interface RunningPage {
    val view: View
    /** To the page, once it has told its height. False before that. */
    fun tell(text: String): Boolean
    /** On screen with the app in front: it may move, and it has to answer. */
    fun awake(on: Boolean)
    /** A still picture of what is drawn now, or null. */
    fun picture(background: Int): Bitmap?
    /** Takes the page down. [kill]: its process too, since a script that never ends would go on running in it. */
    fun end(kill: Boolean = false)
}

/**
 * One sealed page: a web view that shows one document, once, and can reach nothing. Everything runs on the main thread except the
 * answer to requests. After [end] the view is destroyed and nothing more is heard from it. The constructor throws when the page
 * cannot be sealed; nothing was loaded then.
 */
class SealedWeb(
    context: Context, private val document: String, policy: String, background: Int, fontScale: Float,
    private val onMessage: (PageMsg) -> Unit, private val onEnd: (PageEnd) -> Unit,
) : RunningPage {
    private val main = Handler(Looper.getMainLooper())
    private val now = SystemClock::elapsedRealtime
    private val budget = MsgBudget(now)
    private val pulse = Pulse(now)
    private val address = Walls.address()
    private val headers = Walls.headers(policy)
    private val served = AtomicBoolean(false)
    private var reply: SealKit.Reply? = null
    var ended = false; private set
    private var awake = false
    override val view = WebView(context)

    private val tick = object : Runnable {
        override fun run() {
            if (ended || !awake) return
            if (pulse.hung) { stop(PageEnd.Hung); return }
            view.evaluateJavascript("1") { if (!ended) pulse.beat() }
            main.postDelayed(this, Pulse.EVERY_MS)
        }
    }

    init {
        try {
            lock(background, fontScale)
            SealKit.seal(view, Walls.GUARD) { text, r -> heard(text, r) }
            view.loadUrl(address)
        } catch (t: Throwable) { ended = true; view.destroy(); throw t }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun lock(background: Int, fontScale: Float) = view.run {
        settings.apply {
            javaScriptEnabled = true                                    // the page is only drawn at all because the walls below stand
            blockNetworkLoads = true
            allowFileAccess = false; allowContentAccess = false
            @Suppress("DEPRECATION") run { allowFileAccessFromFileURLs = false; allowUniversalAccessFromFileURLs = false; databaseEnabled = false; saveFormData = false }
            domStorageEnabled = false; cacheMode = WebSettings.LOAD_NO_CACHE; setGeolocationEnabled(false)
            javaScriptCanOpenWindowsAutomatically = false; setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true; mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = false                                 // it would ask a server about addresses
            setSupportZoom(false); builtInZoomControls = false; useWideViewPort = true; loadWithOverviewMode = false
            textZoom = (fontScale * 100).toInt().coerceIn(50, 300)
        }
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        setBackgroundColor(background)
        overScrollMode = View.OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isSaveEnabled = false; isHapticFeedbackEnabled = false
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
        setDownloadListener { _, _, _, _, _ -> }
        webChromeClient = Refuse
        webViewClient = Client()
    }

    private inner class Client : WebViewClient() {
        /** Null (= the network's turn) only for data and blobs, which have none. Not on the main thread. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            return when (Walls.answer(url, address, request.isForMainFrame, request.method == "GET", served.get())) {
                Walls.Answer.Page -> if (served.compareAndSet(false, true)) WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, ByteArrayInputStream(document.toByteArray())) else nothing()
                Walls.Answer.Local -> null
                Walls.Answer.Nothing -> nothing()
            }
        }

        /** The page goes nowhere. Links come as messages. */
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (url == address) pulse.began() else stop(PageEnd.Broke)
        }

        /** Always true: false would end the whole app. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean { stop(PageEnd.Crashed); return true }

        override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) = handler.cancel()
        override fun onReceivedHttpAuthRequest(view: WebView, handler: android.webkit.HttpAuthHandler, host: String?, realm: String?) = handler.cancel()
        override fun onReceivedClientCertRequest(view: WebView, request: android.webkit.ClientCertRequest) = request.cancel()
    }

    /** No questions, windows, files or dialogs. */
    private object Refuse : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) = request.deny()
        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) = callback.invoke(origin, false, false)
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?) = false
        override fun onShowFileChooser(webView: WebView, cb: android.webkit.ValueCallback<Array<android.net.Uri>>, p: FileChooserParams): Boolean { cb.onReceiveValue(null); return true }
        override fun onShowCustomView(view: View, callback: CustomViewCallback) = callback.onCustomViewHidden()
        override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean { result.cancel(); return true }
        override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean { result.cancel(); return true }
        override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean { result.cancel(); return true }
        override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean { result.confirm(); return true }
        override fun onConsoleMessage(m: android.webkit.ConsoleMessage) = true
    }

    private fun heard(text: String, r: SealKit.Reply) {
        if (ended) return
        when (budget.take(text.length)) {
            MsgBudget.Verdict.End -> stop(PageEnd.Broke)
            MsgBudget.Verdict.Drop -> {}
            MsgBudget.Verdict.Read -> {
                val msg = PageWire.read(text) ?: return stop(PageEnd.Broke)
                if (msg is PageMsg.Height) { reply = r; pulse.spoke() }
                onMessage(msg)
            }
        }
    }

    override fun tell(text: String): Boolean { val r = reply ?: return false; if (!ended) r.post(text); return true }

    override fun awake(on: Boolean) {
        if (ended || on == awake) return
        awake = on; pulse.awake(on); main.removeCallbacks(tick)
        if (on) { view.onResume(); main.post(tick) } else view.onPause()
    }

    override fun picture(background: Int): Bitmap? {
        val w = view.width; val h = view.height
        if (ended || w <= 0 || h <= 0) return null
        return try {
            val scale = Pictures.scale(w, h)
            val b = Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            Canvas(b).run { drawColor(background); scale(scale, scale); view.draw(this) }
            b
        } catch (_: Throwable) { null }
    }

    private fun stop(why: PageEnd) { if (ended) return; end(kill = why != PageEnd.Crashed); onEnd(why) }

    override fun end(kill: Boolean) {
        if (ended) return
        ended = true; awake = false; reply = null; main.removeCallbacks(tick)
        if (kill) runCatching { view.webViewRenderProcess?.terminate() }
        (view.parent as? ViewGroup)?.removeView(view)
        // Not inside the view's own callback: Android asks for that.
        main.post { runCatching { view.destroy() } }
    }

    companion object {
        private fun nothing() = WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
    }
}

/** The still pictures of pages that are not running: small enough, and only so many. */
object Pictures {
    const val MAX_PIXELS = 1_500_000
    const val MAX_BYTES = 24 * 1024 * 1024
    fun scale(w: Int, h: Int): Float { val px = w.toLong() * h; return if (px <= MAX_PIXELS) 1f else kotlin.math.sqrt(MAX_PIXELS.toFloat() / px) }
}
