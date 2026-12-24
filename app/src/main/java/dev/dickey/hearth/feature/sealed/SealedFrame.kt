package dev.dickey.hearth.feature.sealed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The colors a page is given, as `#rrggbb`. */
data class PageTheme(val dark: Boolean, val colors: Map<String, String>) {
    fun json() = buildJsonObject { put("dark", dark); NAMES.forEach { put(it, colors[it] ?: "#808080") } }
    companion object { val NAMES = listOf("bg", "surface", "raised", "text", "muted", "accent", "good", "warn", "bad", "line") }
}

/** What a page is told when it starts. [state]: what it asked to keep, as it sent it. */
data class PageStart(val theme: PageTheme, val calm: Boolean, val draft: Boolean, val state: String?, val title: String)

/**
 * The document around a block: three pieces made for the server and the clients together, kept in the app (assets/sealed/frame.json).
 * document = part 0 + the start, as an attribute + part 1 + the block + part 2.
 */
class PageFrame(val number: Int, private val parts: List<String>, val policy: String, val draftPolicy: String) {
    fun document(start: PageStart, block: String): String = parts[0] + attr(start) + parts[1] + (if (start.draft) "" else block) + parts[2]

    private fun attr(s: PageStart): String {
        val state: JsonElement = s.state?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } ?: JsonNull
        val o = buildJsonObject {
            put("v", 1); put("draft", s.draft); put("theme", s.theme.json()); put("calm", s.calm); put("state", state); put("title", s.title.take(80))
        }
        return Json.short(o).replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    }

    companion object {
        /** The frame this app knows how to talk to. */
        const val KNOWN = 1
        private const val REST = "style-src 'unsafe-inline'; img-src data: blob:; font-src data:; media-src data: blob:; connect-src 'none'; form-action 'none'; base-uri 'none'; frame-src 'none'; child-src 'none'; worker-src 'none'; object-src 'none'; manifest-src 'none'"
        /** Written out here on purpose: a frame that comes with any other policy is not used. */
        const val POLICY = "default-src 'none'; script-src 'unsafe-inline'; $REST"
        private val DRAFT = Regex(Regex.escape("default-src 'none'; script-src ") + "'sha256-[A-Za-z0-9+/]{43}='( 'sha256-[A-Za-z0-9+/]{43}=')*" + Regex.escape("; $REST"))

        /** The frame, or null when it is not one this app can trust to be what it knows. */
        fun read(text: String): PageFrame? {
            val o = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return null
            fun word(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val parts = (o["parts"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return null } ?: return null
            val number = (o["frame"] as? JsonPrimitive)?.content?.toIntOrNull()
            val policy = word("policy"); val draft = word("draftPolicy")
            if (number != KNOWN || parts.size != 3 || policy != POLICY || draft == null || !DRAFT.matches(draft)) return null
            return PageFrame(number, parts, policy, draft)
        }
    }
}

/** What the app itself puts around every page, whatever the frame says. */
object Walls {
    /** Runs before anything else in the page and in every frame inside it. WebRTC has no switch in Android's web view: this takes it away. */
    const val GUARD = """(function () {
"use strict";
var off = function (o, k) {
try { delete o[k]; } catch (e) {}
try { Object.defineProperty(o, k, { value: undefined, writable: false, configurable: false }); } catch (e) {}
};
["RTCPeerConnection", "webkitRTCPeerConnection", "RTCDataChannel", "RTCIceTransport", "RTCDtlsTransport", "WebTransport", "WebSocket", "WebSocketStream", "EventSource", "Worker", "SharedWorker", "TCPSocket", "UDPSocket"].forEach(function (k) { off(window, k); });
if (window.Navigator) ["sendBeacon", "serviceWorker"].forEach(function (k) { off(window.Navigator.prototype, k); });
})();"""

    private const val NO_DEVICES = "accelerometer=(), ambient-light-sensor=(), autoplay=(), bluetooth=(), camera=(), clipboard-read=(), display-capture=(), encrypted-media=(), fullscreen=(), geolocation=(), gyroscope=(), hid=(), magnetometer=(), microphone=(), midi=(), payment=(), publickey-credentials-get=(), screen-wake-lock=(), serial=(), usb=(), web-share=(), xr-spatial-tracking=()"

    /** Sent with the one document the page is. The sandbox gives it an origin of its own that nothing else has. */
    fun headers(policy: String): Map<String, String> = linkedMapOf(
        "Content-Security-Policy" to "sandbox allow-scripts; $policy; webrtc 'block'",
        "Connection-Allowlist" to "()",
        "X-DNS-Prefetch-Control" to "off",
        "Permissions-Policy" to NO_DEVICES,
        "Referrer-Policy" to "no-referrer",
        "X-Content-Type-Options" to "nosniff",
        "Cache-Control" to "no-store",
    )

    /** A new address for every load. `.invalid` never exists, and nothing is ever asked for it. */
    fun address(random: java.security.SecureRandom = java.security.SecureRandom()): String {
        val b = ByteArray(16).also(random::nextBytes)
        return "https://" + b.joinToString("") { "%02x".format(it) } + ".invalid/"
    }

    enum class Answer { Page, Local, Nothing }

    /** What a request gets: the page itself once, data and blobs of the page's own, and nothing for everything else. Never the network. */
    fun answer(url: String, address: String, mainFrame: Boolean, get: Boolean, served: Boolean): Answer = when {
        mainFrame && get && !served && url == address -> Answer.Page
        !mainFrame && (url.startsWith("data:") || url.startsWith("blob:")) -> Answer.Local
        else -> Answer.Nothing
    }
}
