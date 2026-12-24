package dev.dickey.hearth.reply

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Draws a diagram once to a picture. The tests and screenshots swap in a fake; null means "show the code". */
interface DiagramSource { suspend fun render(source: String, dark: Boolean, textColor: Int): Bitmap? }

/**
 * Mermaid runs in a hidden, offline WebView (the library is in the app's assets, network loads are blocked) and the result is kept
 * as a PNG-sized bitmap, so the chat scrolls like any other list. One diagram at a time; a diagram that fails or takes too long is null.
 */
class MermaidRenderer(private val context: Context) : DiagramSource {
    private val mutex = Mutex()
    private var web: WebView? = null
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val ids = AtomicInteger()
    private val cache = LruCache<String, Bitmap>(12)
    @Volatile private var ready: CompletableDeferred<Boolean>? = null

    inner class Bridge {
        @JavascriptInterface fun done(id: String, png: String) { waiting.remove(id)?.complete(png) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun page(): WebView = withContext(Dispatchers.Main) {
        web?.let { return@withContext it }
        val ok = CompletableDeferred<Boolean>().also { ready = it }
        val w = WebView(context.applicationContext)
        w.settings.apply {
            javaScriptEnabled = true; allowFileAccess = true; allowContentAccess = false; blockNetworkLoads = true
            domStorageEnabled = false; databaseEnabled = false; setSupportZoom(false)
        }
        w.addJavascriptInterface(Bridge(), "Hearth")
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (request.url.toString().startsWith("file:///android_asset/mermaid/")) null else WebResourceResponse("text/plain", "utf-8", null)
            override fun onPageFinished(view: WebView, url: String) { ok.complete(true) }
            /** Its process ended, perhaps because of another page in it: the next diagram gets a new one. false would end the app. */
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                if (web === view) release() else view.post { view.destroy() }
                waiting.values.toList().forEach { it.complete("") }
                ok.complete(false)
                return true
            }
        }
        w.layout(0, 0, 1200, 1200)
        w.loadUrl("file:///android_asset/mermaid/index.html")
        web = w
        w
    }

    override suspend fun render(source: String, dark: Boolean, textColor: Int): Bitmap? {
        val key = "${if (dark) "d" else "l"}:${source.hashCode()}:${source.length}"
        cache.get(key)?.let { return it }
        val png = mutex.withLock {
            val w = try { page() } catch (_: Throwable) { return null }
            if (withTimeoutOrNull(10_000) { ready?.await() } != true) return null
            val id = ids.incrementAndGet().toString()
            val d = CompletableDeferred<String>().also { waiting[id] = it }
            val fg = String.format("#%06X", textColor and 0xFFFFFF)
            withContext(Dispatchers.Main) { w.evaluateJavascript("renderDiagram(${JSONObject.quote(id)}, ${JSONObject.quote(source)}, $dark, ${JSONObject.quote(fg)})", null) }
            withTimeoutOrNull(15_000) { d.await() }.also { waiting.remove(id) }
        }
        if (png.isNullOrEmpty()) return null
        val bmp = withContext(Dispatchers.Default) { runCatching { Base64.decode(png, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) } }.getOrNull() } ?: return null
        cache.put(key, bmp)
        return bmp
    }

    fun release() { web?.let { w -> android.os.Handler(android.os.Looper.getMainLooper()).post { w.destroy() } }; web = null; ready = null }
}
