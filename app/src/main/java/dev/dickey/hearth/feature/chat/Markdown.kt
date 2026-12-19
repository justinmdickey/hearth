package dev.dickey.hearth.feature.chat

/** A small Markdown subset for assistant text: paragraphs, headings, lists, quotes, fenced code, rules, and inline bold/italic/code/links. */
sealed interface MdBlock {
    data class Para(val spans: List<Span>) : MdBlock
    data class Heading(val level: Int, val spans: List<Span>) : MdBlock
    data class Item(val marker: String, val spans: List<Span>, val indent: Int) : MdBlock
    data class Quote(val spans: List<Span>) : MdBlock
    data class Code(val lang: String, val text: String) : MdBlock
    data object Rule : MdBlock
}

data class Span(val text: String, val bold: Boolean = false, val italic: Boolean = false, val code: Boolean = false, val link: String? = null)

object Markdown {
    fun parse(src: String): List<MdBlock> {
        val out = ArrayList<MdBlock>()
        val lines = src.replace("\r\n", "\n").split('\n')
        var i = 0
        val para = StringBuilder()
        fun flush() { if (para.isNotEmpty()) { out += MdBlock.Para(inline(para.toString().trimEnd())); para.setLength(0) } }
        while (i < lines.size) {
            val line = lines[i]
            val t = line.trim()
            when {
                t.startsWith("```") -> {
                    flush()
                    val lang = t.removePrefix("```").trim(); val body = ArrayList<String>(); i++
                    while (i < lines.size && !lines[i].trim().startsWith("```")) { body += lines[i]; i++ }
                    out += MdBlock.Code(lang, body.joinToString("\n"))
                }
                t.isEmpty() -> flush()
                Regex("^(-{3,}|\\*{3,}|_{3,})$").matches(t) -> { flush(); out += MdBlock.Rule }
                t.startsWith("#") && Regex("^#{1,6} .*").matches(t) -> {
                    flush(); val lvl = t.takeWhile { it == '#' }.length; out += MdBlock.Heading(lvl, inline(t.drop(lvl).trim()))
                }
                t.startsWith(">") -> { flush(); out += MdBlock.Quote(inline(t.removePrefix(">").trim())) }
                Regex("^[-*+] .*").matches(t) -> { flush(); out += MdBlock.Item("•", inline(t.drop(2).trim()), (line.length - line.trimStart().length) / 2) }
                Regex("^\\d+[.)] .*").matches(t) -> {
                    flush(); val n = t.takeWhile { it.isDigit() }; out += MdBlock.Item("$n.", inline(t.substringAfter(' ').trim()), (line.length - line.trimStart().length) / 2)
                }
                else -> { if (para.isNotEmpty()) para.append(' '); para.append(t) }
            }
            i++
        }
        flush()
        return out
    }

    fun inline(s: String): List<Span> {
        val out = ArrayList<Span>()
        var i = 0
        val buf = StringBuilder()
        fun flush() { if (buf.isNotEmpty()) { out += Span(buf.toString()); buf.setLength(0) } }
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '`' -> { val e = s.indexOf('`', i + 1); if (e > i) { flush(); out += Span(s.substring(i + 1, e), code = true); i = e + 1; continue } else buf.append(ch) }
                s.startsWith("**", i) -> { val e = s.indexOf("**", i + 2); if (e > i + 2) { flush(); inline(s.substring(i + 2, e)).forEach { out += it.copy(bold = true) }; i = e + 2; continue } else buf.append(ch) }
                (ch == '*' || ch == '_') && i + 1 < s.length && !s[i + 1].isWhitespace() -> {
                    val e = s.indexOf(ch, i + 1)
                    if (e > i + 1 && (ch == '*' || (i == 0 || !s[i - 1].isLetterOrDigit()))) { flush(); inline(s.substring(i + 1, e)).forEach { out += it.copy(italic = true) }; i = e + 1; continue } else buf.append(ch)
                }
                ch == '[' -> {
                    val close = s.indexOf("](", i)
                    val end = if (close > i) s.indexOf(')', close) else -1
                    if (close > i && end > close) { flush(); out += Span(s.substring(i + 1, close), link = s.substring(close + 2, end)); i = end + 1; continue } else buf.append(ch)
                }
                else -> buf.append(ch)
            }
            i++
        }
        flush()
        return out
    }
}
