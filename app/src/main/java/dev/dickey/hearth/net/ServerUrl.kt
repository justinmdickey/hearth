package dev.dickey.hearth.net

import java.net.URI

/** Pure address handling for the Server screen. */
object ServerUrl {
    /** "box.local:8787" -> "https://box.local:8787". A missing scheme gets https. ws/wss are accepted. Null when it is not an address. */
    fun normalize(input: String): String? {
        var s = input.trim()
        if (s.isEmpty() || s.any { it.isWhitespace() }) return null
        s = when {
            s.startsWith("wss://", true) -> "https://" + s.substring(6)
            s.startsWith("ws://", true) -> "http://" + s.substring(5)
            s.startsWith("https://", true) || s.startsWith("http://", true) -> s
            s.contains("://") -> return null
            else -> "https://$s"
        }
        val uri = try { URI(s) } catch (_: Exception) { return null }
        val host = uri.host ?: return null
        if (host.isBlank()) return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "${uri.scheme.lowercase()}://$host$port"
    }

    /** The websocket endpoint for a normalised address. */
    fun wsUrl(address: String): String =
        address.trimEnd('/').let { if (it.startsWith("https://")) "wss://" + it.substring(8) else "ws://" + it.substring(7) } + "/ws"

    /** Host without scheme, for the second line of a row. */
    fun host(address: String): String = address.substringAfter("://").trimEnd('/')

    fun isPlainHttp(address: String) = address.startsWith("http://")
}
