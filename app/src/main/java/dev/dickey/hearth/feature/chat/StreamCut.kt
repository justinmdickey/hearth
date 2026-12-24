package dev.dickey.hearth.feature.chat

/**
 * What of a half-arrived reply may be drawn. Text streams and code comes line by line; what is drawn from its whole text (our blocks, a
 * formula, a table) is held back while it is being written and appears whole, once.
 */
object StreamCut {
    /** [half] = the text was cut at one of our places already, so half a line of code at its end is meant. [pages] as in [SoftCuts.find]. */
    fun visible(text: String, half: Boolean = false, pages: Boolean = false): String {
        val s = text.replace("\r\n", "\n")
        val at = SoftCuts.find(s, 0, live = true, pages = pages).openAt
        if (at >= 0) return s.substring(0, (at - 1).coerceAtLeast(0))
        // Code that is still being written: its whole lines, without an empty one at the end.
        var open: Fence? = null
        for (l in s.split('\n')) { val t = l.trim(); val f = open; open = if (f == null) Markdown.fenceOpen(t) else if (Markdown.isFenceClose(t, f)) null else f }
        return if (open != null && half) s.removeSuffix("\n") else if (open != null) s.substring(0, s.lastIndexOf('\n').coerceAtLeast(0)) else s
    }
}
