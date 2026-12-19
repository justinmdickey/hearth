package dev.dickey.hearth.reply

import dev.dickey.hearth.feature.chat.CalloutKind
import dev.dickey.hearth.feature.chat.MdBlock
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.Span

/**
 * What a reply says out loud (Live) and in a notification. Only sentences are spoken; components are never read out as syntax.
 * A short checklist is read, a long one is counted; a picture is its description, a file and a page are named.
 */
object ReplySpeech {
    private fun plain(spans: List<Span>) = spans.joinToString("") { if (it.math != null) TexInline.of(it.math) else it.text }.trim()
    private val numbers = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve")
    private fun count(n: Int) = numbers.getOrNull(n) ?: n.toString()

    /** The sentences only (no checklist, picture, file or page lines). Empty if the reply has none. */
    fun sentences(md: String): String = blocks(md, extras = false)
    private fun body(md: String): String = blocks(md, extras = false, headings = false)

    /** The text to speak and to show while speaking. Falls back to "It's on your screen." when there is nothing to say. */
    fun speak(md: String): String = blocks(md, extras = true).ifBlank { "It's on your screen." }

    private fun blocks(md: String, extras: Boolean, headings: Boolean = true): String {
        val out = ArrayList<String>()
        fun add(s: String) { val t = s.trim(); if (t.isNotEmpty()) out += if (t.last() in ".!?:") t else "$t." }
        for (b in Markdown.parse(md)) when (b) {
            is MdBlock.Para -> add(plain(b.spans))
            is MdBlock.Heading -> if (headings) add(plain(b.spans))
            is MdBlock.Item -> add(plain(b.spans))
            is MdBlock.Quote -> add(plain(b.spans))
            is MdBlock.Callout -> add(plain(b.spans))
            is MdBlock.Checklist -> if (extras) { if (b.items.size <= 5) b.items.forEach { add(plain(it.spans)) } else add("${count(b.items.size).replaceFirstChar { it.uppercase() }} things, on your screen") }
            is MdBlock.Picture -> if (extras) add(b.alt.ifBlank { "A picture, on your screen" })
            is MdBlock.FileLink -> if (extras) add("I saved ${b.name}")
            is MdBlock.Artifact -> if (extras) add("I made ${b.title}")
            else -> {}
        }
        return out.joinToString(" ").replace(Regex("\\s+"), " ").trim()
    }

    /** The first sentence, markup removed, for a notification. A reply with no sentence names what it holds. */
    fun notification(md: String): String {
        val s = body(md).ifEmpty { sentences(md) }
        if (s.isNotEmpty()) return firstSentence(s)
        return holds(md)
    }

    fun firstSentence(s: String): String {
        val m = Regex("^(.+?[.!?])(\\s|$)").find(s)
        return (m?.groupValues?.get(1) ?: s).take(240)
    }

    /** A picture is shown in the notification; this is the path of the first one, if any. */
    fun firstPicture(md: String): String? = Markdown.parse(md).filterIsInstance<MdBlock.Picture>().firstOrNull()?.path

    /** Names what a reply without sentences holds: "Cabin cost splitter", "Table and chart", "guests.csv". */
    fun holds(md: String): String {
        val bs = Markdown.parse(md)
        bs.filterIsInstance<MdBlock.Artifact>().firstOrNull()?.let { return it.title }
        bs.filterIsInstance<MdBlock.FileLink>().firstOrNull()?.let { return it.name }
        return label(bs) ?: "Reply"
    }

    /** "Table and chart": the quiet row Live shows for what could not be spoken. Null when there is nothing but sentences. */
    fun label(md: String): String? = label(Markdown.parse(md))
    private fun label(bs: List<MdBlock>): String? {
        val names = LinkedHashSet<String>()
        for (b in bs) when (b) {
            is MdBlock.Table -> names += "table"; is MdBlock.Chart -> names += "chart"; is MdBlock.Code -> names += "code"
            is MdBlock.MathBlock -> names += "formula"; is MdBlock.Mermaid -> names += "diagram"; is MdBlock.Card -> names += "card"
            is MdBlock.Calc -> names += "calculator"; is MdBlock.Picture -> names += "picture"; is MdBlock.Artifact -> names += "page"
            is MdBlock.FileLink -> names += "file"
            is MdBlock.Checklist -> if (b.items.size > 5) names += "list"
            else -> {}
        }
        if (names.isEmpty()) return null
        val l = names.toList()
        val s = if (l.size == 1) l[0] else l.dropLast(1).joinToString(", ") + " and " + l.last()
        return s.replaceFirstChar { it.uppercase() }
    }
}
