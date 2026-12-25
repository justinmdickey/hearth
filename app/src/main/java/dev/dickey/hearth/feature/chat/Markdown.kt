package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.reply.CalcExpr
import dev.dickey.hearth.reply.Expr
import dev.dickey.hearth.reply.TexNode
import dev.dickey.hearth.reply.TexParser

/**
 * What an assistant reply is made of. Plain Markdown the model already writes (code, tables, checklists, callouts, math, diagrams,
 * pictures, files) plus four fenced blocks of ours (chart, card, calc, artifact). A block that does not parse is shown as [Code]:
 * the reply is never hidden and never turns into an error.
 */
sealed interface MdBlock {
    data class Para(val spans: List<Span>) : MdBlock
    data class Heading(val level: Int, val spans: List<Span>) : MdBlock
    data class Item(val marker: String, val spans: List<Span>, val indent: Int) : MdBlock
    data class Quote(val spans: List<Span>) : MdBlock
    data class Code(val lang: String, val text: String) : MdBlock
    data object Rule : MdBlock

    data class Table(val header: List<List<Span>>, val rows: List<List<List<Span>>>, val right: List<Boolean>) : MdBlock
    /** [index] counts the checklists of one reply from 0; with the entry id it names the list on the server. */
    data class Checklist(val index: Int, val items: List<CheckItem>) : MdBlock
    data class Callout(val kind: CalloutKind, val spans: List<Span>) : MdBlock
    data class MathBlock(val tex: String, val nodes: List<TexNode>) : MdBlock
    data class Mermaid(val source: String) : MdBlock
    /** [path] is relative to the server's files folder ("files/x.png" without the prefix). */
    data class Picture(val alt: String, val path: String) : MdBlock
    data class FileLink(val name: String, val path: String) : MdBlock
    data class Chart(val kind: ChartKind, val labels: List<String>, val series: List<ChartSeries>, val unit: String = "", val stacked: Boolean = false, val ref: ChartRef? = null) : MdBlock
    data class Card(val rows: List<Pair<String, String>>) : MdBlock
    data class Calc(val inputs: List<CalcInput>, val lines: List<CalcLine>) : MdBlock
    data class Artifact(val title: String, val html: String, val index: Int = 0) : MdBlock
}

data class CheckItem(val spans: List<Span>, val checked: Boolean)
enum class CalloutKind(val label: String) { Note("Note"), Tip("Tip"), Important("Important"), Warning("Warning"), Caution("Caution") }
enum class ChartKind { Bar, Line }

/** A chart value with its unit: "16 GB", "34%". */
fun chartValue(v: Double, unit: String): String = chartText(dev.dickey.hearth.reply.CalcExpr.format(v), if (v.isNaN()) "" else unit)
/** The same for a number that is written already. */
fun chartText(v: String, unit: String): String = if (UiPieces.money(unit) || UiPieces.moneyParts(unit) != null) UiPieces.withUnit(v, unit) else v + if (unit.isEmpty()) "" else if (unit == "%" || unit == "°" || unit.length == 1 && !unit[0].isLetter()) unit else " $unit"
data class ChartSeries(val name: String, val values: List<Double>)
/** A reference value a chart is measured against, e.g. a memory limit: shown as a dashed line, a caption and part of the scale. */
data class ChartRef(val value: Double, val label: String = "")
data class CalcInput(val name: String, val stepper: Boolean, val min: Double, val max: Double, val start: Double, val step: Double)
/** One output line: text pieces and expressions alternate, starting with text ("Flour: ", {expr}, " g"). */
data class CalcLine(val label: String, val parts: List<CalcPart>)
sealed interface CalcPart { data class Text(val s: String) : CalcPart; data class Value(val expr: Expr) : CalcPart }

data class Span(val text: String, val bold: Boolean = false, val italic: Boolean = false, val code: Boolean = false, val link: String? = null, val math: List<TexNode>? = null)

object Markdown {
    /** An opening fence: three or more backticks or tildes, then the block name and its title. */
    fun fenceOpen(t: String): Fence? {
        val c = t.firstOrNull() ?: return null
        if (c != '`' && c != '~') return null
        val n = t.takeWhile { it == c }.length
        if (n < 3) return null
        val info = t.drop(n).trim()
        if (c == '`' && '`' in info) return null
        return Fence(c, n, info)
    }

    /** A closing fence: the same character, at least as long, nothing else on the line. */
    fun isFenceClose(t: String, f: Fence) = t.length >= f.len && t.all { it == f.char }

    fun parse(src: String, listBase: Int = 0, inDetails: Boolean = false): List<MdBlock> {
        val out = ArrayList<MdBlock>()
        val lines = src.replace("\r\n", "\n").split('\n')
        var i = 0
        var lists = listBase
        val para = StringBuilder()
        fun flush() { if (para.isNotEmpty()) { out += MdBlock.Para(inline(para.toString().trimEnd())); para.setLength(0) } }
        while (i < lines.size) {
            val line = lines[i]
            val t = line.trim()
            when {
                fenceOpen(t) != null -> {
                    flush()
                    val f = fenceOpen(t)!!
                    val body = ArrayList<String>(); i++
                    var closed = false
                    while (i < lines.size) { if (isFenceClose(lines[i].trim(), f)) { closed = true; break }; body += lines[i]; i++ }
                    out += fenced(f.info, body.joinToString("\n"), closed, inDetails)
                }
                t.startsWith("$$") -> {
                    flush()
                    val first = t.removePrefix("$$")
                    val tex: String?
                    if (first.endsWith("$$") && first.length >= 2) tex = first.removeSuffix("$$")
                    else {
                        val body = StringBuilder(first); var j = i + 1; var found: String? = null
                        while (j < lines.size && j - i < 40) { val l = lines[j].trim(); if (l.endsWith("$$")) { body.append('\n').append(l.removeSuffix("$$")); found = body.toString(); break }; body.append('\n').append(l); j++ }
                        tex = found; if (found != null) i = j
                    }
                    if (tex == null) para.append(if (para.isNotEmpty()) " " else "").append(t) else out += math(tex.trim())
                }
                t.isEmpty() -> flush()
                Regex("^(-{3,}|\\*{3,}|_{3,})$").matches(t) -> { flush(); out += MdBlock.Rule }
                t.startsWith("#") && Regex("^#{1,6} .*").matches(t) -> {
                    flush(); val lvl = t.takeWhile { it == '#' }.length; out += MdBlock.Heading(lvl, inline(t.drop(lvl).trim()))
                }
                t.startsWith(">") -> {
                    flush()
                    val body = ArrayList<String>()
                    while (i < lines.size && lines[i].trim().startsWith(">")) { body += lines[i].trim().removePrefix(">").trim(); i++ }
                    i--
                    out += quote(body)
                }
                isTableStart(lines, i) -> { flush(); val (tb, next) = table(lines, i); out += tb; i = next - 1 }
                Regex("^[-*+] \\[[ xX]] .*").matches(t) -> {
                    flush()
                    val items = ArrayList<CheckItem>()
                    while (i < lines.size && Regex("^[-*+] \\[[ xX]] .*").matches(lines[i].trim())) {
                        val l = lines[i].trim(); items += CheckItem(inline(l.drop(6).trim()), l[3] != ' '); i++
                    }
                    i--
                    out += MdBlock.Checklist(lists++, items)
                }
                Regex("^[-*+] .*").matches(t) -> { flush(); out += MdBlock.Item("•", inline(t.drop(2).trim()), (line.length - line.trimStart().length) / 2) }
                Regex("^\\d+[.)] .*").matches(t) -> {
                    flush(); val n = t.takeWhile { it.isDigit() }; out += MdBlock.Item("$n.", inline(t.substringAfter(' ').trim()), (line.length - line.trimStart().length) / 2)
                }
                para.isEmpty() && standalone(t) != null -> out += standalone(t)!!
                else -> { if (para.isNotEmpty()) para.append(' '); para.append(t) }
            }
            i++
        }
        flush()
        // The server names a page by its position among the artifact blocks of the message: number them the same way.
        var n = 0; var ch = 0; var fm = 0; var st = 0; var ui = 0
        for (k in out.indices) {
            when (val b = out[k]) {
                is MdBlock.Artifact -> out[k] = b.copy(index = n++)
                is ChoicesBlock -> out[k] = b.copy(index = ch++)
                is FormBlock -> out[k] = b.copy(index = fm++)
                is StepsBlock -> out[k] = b.copy(index = st++)
                is UiBlock -> out[k] = b.copy(index = ui++)
                else -> {}
            }
        }
        return out
    }

    // ---- fenced blocks ----

    private fun fenced(info: String, body: String, closed: Boolean, inDetails: Boolean = false): MdBlock {
        val tag = info.substringBefore(' ').lowercase()
        val rest = info.substringAfter(' ', "").trim()
        val code = MdBlock.Code(info.substringBefore(' '), body)
        if (!closed) return code                      // a fence still open (streaming, or the model forgot): code, as it is
        val parsed: MdBlock? = when (tag) {
            "mermaid" -> if (body.isBlank()) null else MdBlock.Mermaid(body.trim())
            "chart" -> chart(rest.lowercase(), body)
            "card" -> card(body)
            "calc" -> calc(body)
            "artifact" -> if (body.isBlank()) null else MdBlock.Artifact(rest.ifBlank { "Page" }, body)
            "choices" -> Blocks18.choices(body)
            "form" -> Blocks18.form(rest, body)
            "map" -> Blocks18.map(body)
            "weather" -> Blocks18.weather(body)
            "audio" -> Blocks18.audio(body)
            "device" -> Blocks18.device(body)
            "details" -> if (inDetails) null else Blocks18.details(rest, body)
            "diff" -> Blocks18.diff(rest, body)
            "timeline" -> Blocks18.timeline(rest, body)
            "compare" -> Blocks18.compare(rest, body)
            "steps" -> Blocks18.steps(rest, body)
            "gauge" -> Blocks18.gauge(rest, body)
            "board" -> Blocks18.board(rest, body)
            "sources" -> Blocks18.sources(body)
            "ui" -> Ui18.block(rest, body)
            else -> return code
        }
        return parsed ?: if (tag == "chart") (tableOf(body) ?: code) else code
    }

    private fun tableOf(body: String): MdBlock? { val l = body.lines().filter { it.isNotBlank() }; return if (l.size >= 2 && isTableStart(l, 0)) table(l, 0).first else null }

    private fun chart(kind: String, body: String): MdBlock? {
        val words = kind.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val k = when (words.firstOrNull()) { "bar" -> ChartKind.Bar; "line" -> ChartKind.Line; else -> return null }
        val extra = words.drop(1)
        if (extra.size > 1 || extra.any { it != "stacked" }) return null
        val stacked = extra.isNotEmpty() && k == ChartKind.Bar
        // Optional head lines before the table: `unit: GB` gives the unit shown after every value ("16 GB"),
        // `ref: 32 limit` marks a reference value ("limit 32 GB"). At most one of each, in either order.
        val unitLine = Regex("^\\s*unit\\s*:\\s*(.{1,12}?)\\s*$", RegexOption.IGNORE_CASE)
        val refLine = Regex("^\\s*ref\\s*:\\s*(-?\\d+(?:\\.\\d+)?)\\s*(.{0,24}?)\\s*$", RegexOption.IGNORE_CASE)
        val lines = body.lines()
        var unit = ""; var ref: ChartRef? = null; var head = 0; var i = lines.indexOfFirst { it.isNotBlank() }
        while (i >= 0 && head < 2) {
            val l = lines[i]
            val u = unitLine.matchEntire(l); val r = refLine.matchEntire(l)
            when {
                u != null && unit.isEmpty() -> { unit = u.groupValues[1]; head++; i++ }
                r != null && ref == null -> { ref = ChartRef(r.groupValues[1].toDouble(), r.groupValues[2].trim()); head++; i++ }
                l.trimStart().lowercase().startsWith("unit") || l.trimStart().lowercase().startsWith("ref") -> return null   // a head line, malformed
                else -> i = -1
            }
        }
        val t = tableOf(if (head > 0) lines.drop(lines.indexOfFirst { it.isNotBlank() } + head).joinToString("\n") else body) as? MdBlock.Table ?: return null
        if (t.header.size !in 2..7 || t.rows.size !in 2..40) return null
        // A row with a cell too many: which value is which label's is not known. The table shows them all.
        if (t.header.size > 2 && t.header.last().isEmpty()) return null
        val cols = t.header.size
        // An empty cell or a lone "-" is a gap (NaN): a line breaks there, a bar is missing.
        val series = (1 until cols).map { c ->
            val vs = t.rows.map { r -> val cell = r.getOrNull(c)?.joinToString("") { it.text }.orEmpty().trim(); if (cell.isEmpty() || cell == "-") Double.NaN else number(cell) ?: return null }
            ChartSeries(t.header[c].joinToString("") { it.text }, vs)
        }
        return MdBlock.Chart(k, t.rows.map { it.firstOrNull()?.joinToString("") { s -> s.text }.orEmpty() }, series, unit, stacked, ref)
    }

    /** "1,145", "$12.50", "34%" -> number. Anything else is not plain. */
    fun number(s: String): Double? {
        val t = s.trim().removePrefix("$").removePrefix("€").removePrefix("£").removeSuffix("%").replace(",", "").trim()
        return if (Regex("^-?\\d+(\\.\\d+)?$|^-?\\.\\d+$").matches(t)) t.toDoubleOrNull() else null
    }

    private fun card(body: String): MdBlock? {
        val rows = body.lines().filter { it.isNotBlank() }.map { l ->
            val k = l.indexOf(':'); if (k <= 0) return null
            l.substring(0, k).trim() to l.substring(k + 1).trim()
        }
        return if (rows.isEmpty() || rows.any { it.first.isEmpty() }) null else MdBlock.Card(rows)
    }

    private val inputLine = Regex("^([\\p{L}_][\\p{L}\\p{N}_ ]*?)\\s*=\\s*(slider|stepper)\\s+(-?[\\d.]+)\\s+to\\s+(-?[\\d.]+)(?:\\s*,\\s*start\\s+(-?[\\d.]+))?(?:\\s*,\\s*step\\s+([\\d.]+))?\\s*$")

    private fun calc(body: String): MdBlock? {
        val inputs = ArrayList<CalcInput>(); val outs = ArrayList<String>()
        for (raw in body.lines()) {
            val l = raw.trim(); if (l.isEmpty()) continue
            val m = inputLine.matchEntire(l)
            if (m != null) {
                val g = m.groupValues
                val a = g[3].toDoubleOrNull() ?: return null; val b = g[4].toDoubleOrNull() ?: return null
                val name = g[1].trim().replace(Regex("\\s+"), " ")
                if (b < a || inputs.any { it.name.equals(name, ignoreCase = true) }) return null
                val start = (g[5].ifEmpty { g[3] }).toDoubleOrNull() ?: return null
                if (start < a || start > b) return null
                val step = g[6].toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0
                inputs += CalcInput(name, g[2] == "stepper", a, b, start, step)
            } else if ('{' in l && '}' in l) outs += l                          // anything else is ignored
        }
        if (inputs.isEmpty() || outs.isEmpty() || inputs.size > 8) return null
        val names = inputs.map { it.name }.toSet()
        val lines = outs.map { l ->
            val parts = ArrayList<CalcPart>(); var i = 0; var label = ""
            while (i < l.length) {
                val o = l.indexOf('{', i)
                if (o < 0) { parts += CalcPart.Text(l.substring(i)); break }
                val c = l.indexOf('}', o); if (c < 0) { parts += CalcPart.Text(l.substring(i)); break }
                if (o > i) parts += CalcPart.Text(l.substring(i, o))
                parts += CalcPart.Value(CalcExpr.parse(l.substring(o + 1, c), names) ?: Expr.Invalid)
                i = c + 1
            }
            if (parts.none { it is CalcPart.Value }) return null
            label = (parts.first() as? CalcPart.Text)?.s?.substringBefore(':', "").orEmpty()
            CalcLine(label, parts)
        }
        return MdBlock.Calc(inputs, lines)
    }

    private fun math(tex: String): MdBlock = TexParser.parse(tex)?.let { MdBlock.MathBlock(tex, it) } ?: MdBlock.Code("latex", tex)

    // ---- quotes and callouts ----

    private val calloutHead = Regex("^\\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)]\\s*(.*)$", RegexOption.IGNORE_CASE)

    private fun quote(body: List<String>): MdBlock {
        val m = calloutHead.matchEntire(body.firstOrNull().orEmpty())
        if (m != null) {
            val kind = CalloutKind.valueOf(m.groupValues[1].lowercase().replaceFirstChar { it.uppercase() })
            val text = (listOf(m.groupValues[2]) + body.drop(1)).filter { it.isNotBlank() }.joinToString(" ")
            return MdBlock.Callout(kind, inline(text))
        }
        // Who said it, behind a dash, has a line of its own.
        return MdBlock.Quote(inline(body.map { it.trim() }.filter { it.isNotEmpty() }.reduceOrNull { all, l -> all + (if (l.startsWith("— ")) "\n" else " ") + l }.orEmpty()))
    }

    // ---- tables ----

    private val sepCell = Regex("^:?-{1,}:?$")

    /** A heading and the line under it. A line with edges of its own may have another count of cells: it is still nothing else. */
    private fun isTableStart(lines: List<String>, i: Int): Boolean {
        if (i + 1 >= lines.size || !lines[i].contains('|')) return false
        val sep = TableLogic.split(lines[i + 1])
        return lines[i + 1].contains('-') && sep.all { sepCell.matches(it) } && ('|' in lines[i + 1] || TableLogic.cells(lines[i], sep.size).size == sep.size)
    }

    /** The table and the line after it. Rows with too many or too few cells: [TableLogic.fit]. */
    private fun table(lines: List<String>, start: Int): Pair<MdBlock.Table, Int> {
        val sep = TableLogic.split(lines[start + 1]); val head = TableLogic.cells(lines[start], sep.size)
        var j = start + 2
        val all = ArrayList<List<String>>()
        while (j < lines.size && lines[j].isNotBlank() && lines[j].contains('|')) all += TableLogic.cells(lines[j++], head.size)
        val (cols, fitted) = TableLogic.fit(all, head.size)
        val rows = fitted.map { r -> r.map { inline(it) } }
        val right = TableLogic.rights(rows.map { r -> r.map { it.joinToString("") { s -> s.text } } }, cols, sep.map { it.endsWith(":") && !it.startsWith(":") })
        return MdBlock.Table((0 until cols).map { inline(head.getOrElse(it) { "" }) }, rows, right) to j
    }

    // ---- a picture or a file alone on a line ----

    private val pictureLine = Regex("^!\\[([^\\]]*)]\\((files/[^)\\s]+)\\)$")
    private val fileLine = Regex("^\\[([^\\]]+)]\\((files/[^)\\s]+)\\)$")

    /** The path under files/, if it stays inside the folder. */
    fun safePath(p: String): String? { val r = p.removePrefix("files/"); return if (r.isEmpty() || r.startsWith("/") || r.split('/').any { it == ".." || it.isEmpty() } || '\\' in r || ':' in r) null else r }

    private fun standalone(t: String): MdBlock? {
        pictureLine.matchEntire(t)?.let { m -> return safePath(m.groupValues[2])?.let { MdBlock.Picture(m.groupValues[1], it) } }
        fileLine.matchEntire(t)?.let { m -> return safePath(m.groupValues[2])?.let { MdBlock.FileLink(m.groupValues[1], it) } }
        return null
    }

    // ---- inline ----

    fun inline(s: String): List<Span> {
        val out = ArrayList<Span>()
        var i = 0
        val buf = StringBuilder()
        fun flush() { if (buf.isNotEmpty()) { out += Span(buf.toString()); buf.setLength(0) } }
        while (i < s.length) {
            val ch = s[i]
            when {
                // An address in inline code can still be tapped; one in a code block is only copied.
                ch == '`' -> { val e = s.indexOf('`', i + 1); if (e > i) { flush(); val t = s.substring(i + 1, e); out += Span(t, code = true, link = t.trim().takeIf { Links.bareAt(it, 0) == it }?.let { Links.safe(it) }); i = e + 1; continue } else buf.append(ch) }
                // A bare address, before emphasis: the underscores and stars inside it are part of it.
                Links.bareAt(s, i) != null -> { val u = Links.bareAt(s, i)!!; flush(); out += Span(u, link = Links.safe(u)); i += u.length; continue }
                Links.angledAt(s, i) != null -> { val u = Links.angledAt(s, i)!!; flush(); out += Span(u, link = Links.safe(u)); i += u.length + 2; continue }
                ch == '$' -> {
                    val e = mathEnd(s, i)
                    val nodes = if (e > 0) TexParser.parse(s.substring(i + 1, e)) else null
                    if (nodes != null) { flush(); out += Span(s.substring(i + 1, e), math = nodes); i = e + 1; continue } else buf.append(ch)
                }
                s.startsWith("**", i) -> { val e = s.indexOf("**", i + 2); if (e > i + 2) { flush(); inline(s.substring(i + 2, e)).forEach { out += it.copy(bold = true) }; i = e + 2; continue } else buf.append(ch) }
                (ch == '*' || ch == '_') && i + 1 < s.length && !s[i + 1].isWhitespace() -> {
                    val e = s.indexOf(ch, i + 1)
                    if (e > i + 1 && (ch == '*' || (i == 0 || !s[i - 1].isLetterOrDigit()))) { flush(); inline(s.substring(i + 1, e)).forEach { out += it.copy(italic = true) }; i = e + 1; continue } else buf.append(ch)
                }
                ch == '[' -> {
                    val close = s.indexOf("](", i)
                    val t = if (close > i) Links.target(s, close) else null
                    if (t != null) {
                        // Only an address that may open is a link (see Links.safe); anything else keeps its words as plain text.
                        flush(); val url = Links.safe(t.first)
                        inline(s.substring(i + 1, close)).forEach { out += if (url != null) it.copy(link = url) else it }
                        i = t.second; continue
                    } else buf.append(ch)
                }
                else -> buf.append(ch)
            }
            i++
        }
        flush()
        return out
    }

    /** Index of the `$` that closes a formula opened at [i], or -1. Money ("$5 and $10") is not a formula. */
    internal fun mathEnd(s: String, i: Int): Int {
        if (i + 1 >= s.length || s[i + 1].isWhitespace() || s[i + 1] == '$') return -1
        var e = i + 1
        while (e < s.length) {
            if (s[e] == '\\') { e += 2; continue }
            if (s[e] == '$') break
            e++
        }
        if (e >= s.length || s[e - 1].isWhitespace() || (e + 1 < s.length && s[e + 1].isDigit())) return -1
        return e
    }
}
