package dev.dickey.hearth.feature.sealed

import android.annotation.SuppressLint
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * The two walls Android itself has no call for: a script that runs before the page's own in every frame, and a message channel that is
 * one function and nothing else. This is the only file that uses androidx.webkit. A phone whose web view lacks either never runs a
 * page: there is no weaker way in.
 */
object SealKit {
    /** One function in the page: `hearthHost.postMessage(text)`. */
    const val NAME = "hearthHost"
    private const val PROFILE = "sealed"

    /** Can this phone hold a page? A failure is a no. */
    val canSeal: Boolean by lazy {
        try { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) } catch (_: Throwable) { false }
    }

    /** Answers to one page. */
    fun interface Reply { fun post(text: String) }

    /**
     * Before the first load. Throws when a wall cannot be put up, and then nothing may be loaded. [onMessage]: a message of the page
     * itself; one from a frame inside it, or one that is not text, never gets here.
     */
    @SuppressLint("RequiresFeature")
    fun seal(web: WebView, guard: String, onMessage: (String, Reply) -> Unit) {
        check(canSeal) { "This web view cannot be sealed" }
        // Cookies and storage apart from the app's other pages. Only an extra: a page has no origin that could keep anything.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) runCatching {
            ProfileStore.getInstance().getOrCreateProfile(PROFILE).cookieManager.setAcceptCookie(false)
            WebViewCompat.setProfile(web, PROFILE)
        }
        noSpeculation(web)
        WebViewCompat.addDocumentStartJavaScript(web, guard, setOf("*"))
        WebViewCompat.addWebMessageListener(web, NAME, setOf("*")) { _, message, _, isMainFrame, reply ->
            val text = if (isMainFrame && message.type == WebMessageCompat.TYPE_STRING) message.data else null
            if (text != null) onMessage(text) { runCatching { reply.postMessage(it) } }
        }
    }

    /** No page is fetched ahead because another page says so. */
    @androidx.annotation.OptIn(WebSettingsCompat.ExperimentalSpeculativeLoading::class)
    @SuppressLint("RequiresFeature")
    private fun noSpeculation(web: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SPECULATIVE_LOADING)) runCatching { WebSettingsCompat.setSpeculativeLoadingStatus(web.settings, WebSettingsCompat.SPECULATIVE_LOADING_DISABLED) }
    }

    /** The version of the phone's web view, for the test page. */
    fun version(context: android.content.Context): String? = runCatching { WebViewCompat.getCurrentWebViewPackage(context)?.versionName }.getOrNull()
}
