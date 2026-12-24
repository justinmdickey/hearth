package dev.dickey.hearth.feature.library

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.dickey.hearth.feature.chat.ArtifactPage
import dev.dickey.hearth.model.ArtifactItem
import dev.dickey.hearth.net.LibraryApi
import dev.dickey.hearth.ui.theme.HearthColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * Preview pictures for the Artifacts grid. An HTML artifact is drawn once in an offscreen WebView (locked down like the viewer), the snapshot is kept
 * in memory and on disk (keyed by id, theme and a hash of the page), and one page is drawn at a time. A PNG artifact is decoded as it is.
 * Anything that fails returns null: the card shows its type tile instead.
 */
class ArtifactThumbs(private val context: Context, private val api: LibraryApi, private val dir: File = File(context.cacheDir, "artifact-thumbs"), private val w: Int = 360, private val h: Int = 270) {
    private val mem = object : android.util.LruCache<String, Bitmap>(40) {}
    private val failed = HashSet<String>()
    private val one = Mutex()

    suspend fun get(a: ArtifactItem, colors: HearthColors, dark: Boolean): Bitmap? {
        val base = "${a.id}|${a.created}|${if (dark) "d" else "l"}"
        mem.get(base)?.let { return it }
        if (base in failed) return null
        val file = File(dir, safeName(base) + ".png")
        if (file.exists()) withContext(Dispatchers.IO) { BitmapFactory.decodeFile(file.path) }?.let { mem.put(base, it); return it }
        val bytes = try { api.artifactHtml(a.id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { return null }
        val bmp = if (bytes.startsWith("\u0089PNG")) withContext(Dispatchers.Default) { Thumbs.decode(bytes.toByteArray(Charsets.ISO_8859_1), 480) } else one.withLock { snapshot(bytes, colors) }
        if (bmp == null) { failed.add(base); return null }
        mem.put(base, bmp)
        withContext(Dispatchers.IO) { runCatching { dir.mkdirs(); file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) } } }
        return bmp
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun snapshot(html: String, colors: HearthColors): Bitmap? = withContext(Dispatchers.Main) {
        val web = WebView(context)
        try {
            ArtifactPage.lockDown(web) { }
            val doc = ArtifactPage.build(html, colors)
            // Laid out like a phone page: 360 x 270 CSS px, so what the thumbnail shows is what the viewer shows at that width.
            val d = context.resources.displayMetrics.density
            val pw = (w * d).toInt(); val ph = (h * d).toInt()
            var gone = false
            val loaded = withTimeoutOrNull(6000) {
                suspendCancellableCoroutine { k ->
                    web.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(v: WebView?, url: String?) { if (k.isActive) k.resume(true) }
                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean { gone = true; if (k.isActive) k.resume(false); return true }   // false would end the app
                    }
                    web.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    web.measure(View.MeasureSpec.makeMeasureSpec(pw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(ph, View.MeasureSpec.EXACTLY))
                    web.layout(0, 0, pw, ph)
                    web.loadDataWithBaseURL(null, doc, "text/html", "utf-8", null)
                }
            }
            if (loaded != true) return@withContext null
            delay(350)                                                                    // let scripts and layout settle
            if (gone) return@withContext null
            val full = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(full); canvas.drawColor(android.graphics.Color.rgb((colors.background.red * 255).toInt(), (colors.background.green * 255).toInt(), (colors.background.blue * 255).toInt()))
            web.draw(canvas)
            val bmp = if (pw == w) full else Bitmap.createScaledBitmap(full, w, h, true).also { full.recycle() }
            bmp
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null } finally { web.destroy() }
    }

    private fun safeName(s: String) = java.security.MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
