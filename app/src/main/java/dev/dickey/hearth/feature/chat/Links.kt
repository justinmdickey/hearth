package dev.dickey.hearth.feature.chat

/** A chat, at one of its messages when [message] is known. */
data class ChatLink(val chat: String, val message: String? = null)

/**
 * Addresses in chat text: which ones may be opened, and where a bare address written in a sentence starts and ends.
 * Pure logic; the tapping is in [LinkText].
 */
object Links {
    /** Only these open. Everything else (javascript:, intent:, file:, content:, a relative path) stays plain text. */
    private val schemes = setOf("http", "https", "mailto", "tel")

    /** The address to open for [raw], or null when it must not open. `www.example.com` opens as https. */
    fun safe(raw: String): String? {
        val t = raw.trim().removeSurrounding("<", ">").trim()
        if (t.isEmpty() || t.length > 2048 || t.any { it.isWhitespace() || it.isISOControl() }) return null
        if (t.startsWith("www.", ignoreCase = true)) return if (t.length > 4 && '.' in t.drop(4).trimEnd('.')) "https://$t" else null
        val colon = t.indexOf(':')
        if (colon <= 0) return null
        val scheme = t.substring(0, colon).lowercase()
        // An older chat opens here in the app; any other hearth: address is only words.
        if (scheme == "hearth") return t.takeIf { chat(it) != null }
        if (scheme !in schemes) return null
        val rest = t.substring(colon + 1)
        return when (scheme) {
            "http", "https" -> if (rest.startsWith("//") && rest.length > 2 && rest[2] != '/') scheme + ":" + rest else null
            else -> if (rest.isNotEmpty()) scheme + ":" + rest else null
        }
    }

    private val chats = Regex("hearth://chat/([^/?#]+)(?:/([^/?#]*))?", RegexOption.IGNORE_CASE)

    /** The chat behind `hearth://chat/<chat>/<message>` (both URL-encoded, the message may be missing), or null for everything else. */
    fun chat(url: String): ChatLink? {
        val m = chats.matchEntire(url.trim()) ?: return null
        val chat = decoded(m.groupValues[1]) ?: return null
        val message = m.groupValues[2]
        return ChatLink(chat, if (message.isEmpty()) null else decoded(message) ?: return null)
    }
    private fun decoded(s: String): String? =
        runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrNull()?.takeIf { it.isNotBlank() && it.length <= 200 && it.none { c -> c.isISOControl() } }

    private val bare = Regex("(?:https?://|www\\.)[^\\s<>`\"]+", RegexOption.IGNORE_CASE)
    private val angled = Regex("<((?:https?://|mailto:|tel:)[^\\s<>]+)>", RegexOption.IGNORE_CASE)

    /** A bare address that starts exactly at [i] ("https://…" or "www.…"): its text without the punctuation that closes the sentence. */
    fun bareAt(s: String, i: Int): String? {
        if (i !in s.indices) return null
        val ch = s[i]
        if (ch != 'h' && ch != 'H' && ch != 'w' && ch != 'W') return null
        if (i > 0 && (s[i - 1].isLetterOrDigit() || s[i - 1] == '/' || s[i - 1] == '@' || s[i - 1] == '.')) return null
        val m = bare.matchAt(s, i) ?: return null
        val t = trimEnd(m.value)
        return if (safe(t) != null) t else null
    }

    /** `<https://…>` that starts exactly at [i]: the address inside. */
    fun angledAt(s: String, i: Int): String? {
        if (i !in s.indices || s[i] != '<') return null
        val m = angled.matchAt(s, i) ?: return null
        return m.groupValues[1].takeIf { safe(it) != null }
    }

    /**
     * Drops what belongs to the sentence, not the address: a closing full stop, comma, quote or emphasis mark, and a closing bracket
     * that was not opened inside the address ("(see https://example.com/a)" ends before the bracket, ".../Tea_(drink)" keeps its own).
     */
    fun trimEnd(url: String): String {
        var u = url
        while (u.isNotEmpty()) {
            val last = u.last()
            val open = when (last) { ')' -> '('; ']' -> '['; '}' -> '{'; else -> null }
            if (open != null) { if (u.count { it == last } > u.count { it == open }) u = u.dropLast(1) else break }
            else if (last in ".,;:!?'\"*_~|") u = u.dropLast(1)
            else break
        }
        return u
    }

    /** `[text](target)` whose `](` is at [close]: the target and the index after its closing bracket. Brackets inside the address are kept; a title after a space is dropped. */
    fun target(s: String, close: Int): Pair<String, Int>? {
        var depth = 0; var j = close + 2
        while (j < s.length) {
            when (s[j]) { '(' -> depth++; ')' -> { if (depth == 0) return s.substring(close + 2, j).trim().substringBefore(' ').removeSurrounding("<", ">") to j + 1; depth-- }; '\n' -> return null }
            j++
        }
        return null
    }

    /** Plain text (a person's own message): the pieces of it, addresses marked. */
    fun plain(s: String): List<Span> {
        val out = ArrayList<Span>(); val buf = StringBuilder(); var i = 0
        fun flush() { if (buf.isNotEmpty()) { out += Span(buf.toString()); buf.setLength(0) } }
        while (i < s.length) {
            val a = angledAt(s, i)
            if (a != null) { flush(); out += Span(a, link = safe(a)); i += a.length + 2; continue }
            val b = bareAt(s, i)
            if (b != null) { flush(); out += Span(b, link = safe(b)); i += b.length; continue }
            buf.append(s[i]); i++
        }
        flush()
        return out
    }
}
