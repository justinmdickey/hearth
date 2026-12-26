package dev.dickey.hearth.feature.chat

/**
 * What a table can work out by itself: rows that do not have as many cells as the heading, which columns stand right, and which
 * one column gets quiet bars beside its numbers. Pure; the desktop's is `rich_table.rs`, and both are tested against `table-columns.json`.
 */
object TableLogic {
    /** The most columns a row with too many cells can make. */
    private const val MOST = 8

    /** The cells of one line. [code]: a `|` between two backticks is a character, not an edge. */
    fun split(line: String, code: Boolean = false): List<String> {
        var s = line.trim(); if (s.startsWith("|")) s = s.drop(1); if (s.endsWith("|") && !s.endsWith("\\|")) s = s.dropLast(1)
        val out = ArrayList<String>(); val cur = StringBuilder(); var i = 0; var shut = -1
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length && s[i + 1] == '|') { cur.append('|'); i += 2; continue }
            if (code && s[i] == '`' && i > shut) shut = s.indexOf('`', i + 1)
            if (s[i] == '|' && i > shut) { out += cur.toString().trim(); cur.setLength(0) } else cur.append(s[i])
            i++
        }
        out += cur.toString().trim()
        return out
    }

    /** The cells of a row under [n] headings: with more than that, a `|` inside code may be why. */
    fun cells(line: String, n: Int): List<String> {
        val all = split(line); if (all.size <= n) return all
        val code = split(line, code = true); return if (code.size < all.size && code.size >= n) code else all
    }

    /**
     * Every row as wide as the table, and nothing lost: a missing cell is empty, one too many gets a column without a heading, and what
     * is over [MOST] columns stands together in the last. The first of the pair is how many columns there are.
     */
    fun fit(rows: List<List<String>>, n: Int): Pair<Int, List<List<String>>> {
        val cut = rows.map { r -> r.take(maxOf(n, r.indexOfLast { it.isNotEmpty() } + 1)) }
        val wide = maxOf(n, minOf(maxOf(n, MOST), cut.maxOfOrNull { it.size } ?: 0))
        return wide to cut.map { r ->
            if (r.size > wide) r.take(wide - 1) + r.drop(wide - 1).filter { it.isNotEmpty() }.joinToString(" · ") else r + List(wide - r.size) { "" }
        }
    }

    // ---- numbers ----

    /** Units whose amounts can be compared by length: twice the number is twice as much. Degrees, scores and years are not. The first name stands for all. */
    private val units: Map<String, String> = listOf(
        "%", "$", "€", "£", "mm", "cm", "m", "km", "in", "ft", "yd", "mi mile miles", "mg", "g", "kg", "t", "lb lbs", "oz", "ml mL", "cl", "dl", "l L",
        "B", "KB kB", "MB", "GB", "TB", "KiB", "MiB", "GiB", "TiB", "ms", "s sec secs second seconds", "min mins minute minutes", "h hr hrs hour hours",
        "day days", "week weeks", "month months", "year years", "W", "kW", "MW", "Wh", "kWh", "MWh", "kcal", "cal", "mAh", "km/h", "mph", "Mbps", "Gbps", "MB/s", "GB/s",
    ).flatMap { l -> val names = l.split(' '); names.map { it to names[0] } }.toMap()
    private val signs = listOf("$", "€", "£")

    /** "12.5 kg" is 12.5 of "kg", "$1,310" is 1310 of "$", "-$20" is -20 of "$", "$12/mo" is 12 of "$/mo", "4" is 4 of "". Null: not an amount. */
    fun amount(cell: String): Pair<Double, String>? {
        val t = cell.trim()
        // A plus or a minus stands before the money, not behind it.
        if (t.length > 1 && t[0] in "+-\u2212" && t[1] in ".0123456789$€£") return unsigned(t.drop(1))?.let { (v, u) -> (if (t[0] == '+') v else 0.0 - v) to u }
        return unsigned(t)
    }

    private fun unsigned(t: String): Pair<Double, String>? {
        val sign = signs.firstOrNull { t.startsWith(it) }.orEmpty()
        Markdown.number(t)?.let { return it to (if (t.endsWith("%")) "%" else sign) }
        if (sign.isNotEmpty()) {
            val at = t.indexOf('/'); if (at < 0) return null
            val per = t.substring(at + 1).trim(); if (per.length !in 1..8 || !per.all { it in 'a'..'z' || it in 'A'..'Z' }) return null
            return Markdown.number(t.substring(0, at))?.let { it to "$sign/${per.lowercase()}" }
        }
        val end = t.indexOfFirst { it !in "-.,0123456789" }; if (end <= 0) return null
        return units[t.substring(end).trim()]?.let { u -> Markdown.number(t.substring(0, end))?.let { it to u } }
    }

    private fun gap(cell: String) = cell.trim() in listOf("", "-", "–", "—")

    /** The numbers of a column (null: a gap) and their one unit. Null when a cell is something else, the units differ, or it is mostly gaps. */
    fun column(cells: List<String>): Pair<List<Double?>, String>? {
        val all = cells.map { if (gap(it)) null else amount(it) ?: return null }
        val said = all.filterNotNull(); val gaps = all.size - said.size
        if (said.isEmpty() || gaps > 0 && (said.size < 2 || said.size <= gaps) || said.any { it.second != said[0].second }) return null
        return all.map { it?.first } to said[0].second
    }

    /** What a column is sorted by when it holds numbers; null: by its words. */
    fun numbers(cells: List<String>): List<Double?>? = cells.map(Markdown::number).takeIf { all -> all.isNotEmpty() && all.all { it != null } } ?: column(cells)?.first

    /** The places of a column's cells sorted by number, else by letter. What is not there stands last both ways. */
    fun order(cells: List<String>, up: Boolean): List<Int> {
        val nums = numbers(cells)
        val by: Comparator<Int> = if (nums != null) compareBy { nums[it] ?: 0.0 } else compareBy(String.CASE_INSENSITIVE_ORDER) { cells[it] }
        val (said, gaps) = cells.indices.partition { nums == null || nums[it] != null }
        return said.sortedWith(if (up) by else by.reversed()) + gaps
    }

    /** Which columns stand right, heading and all: what is [marked] so, and every column of numbers but the first, which names the rows. */
    fun rights(rows: List<List<String>>, n: Int, marked: List<Boolean> = emptyList()): List<Boolean> =
        (0 until n).map { c -> marked.getOrNull(c) == true || c > 0 && numbers(rows.map { it.getOrNull(c).orEmpty() }) != null }

    // ---- finding a row ----

    /** From this many rows on a table has a field to filter it with. */
    const val FILTER_FROM = 12

    /** The rows that have every word of [typed] somewhere in them, whatever its case; all of them when nothing is typed. */
    fun matching(rows: List<List<String>>, typed: String): List<Int> {
        val words = typed.lowercase().split(' ', '\t').filter { it.isNotEmpty() }
        return rows.indices.filter { r -> words.all { w -> rows[r].any { w in it.lowercase() } } }
    }

    // ---- bars ----

    /** The column with bars, and how long each row's is, from 0 to 1; null: that row has none. */
    data class Bars(val col: Int, val parts: List<Double?>)

    private val sums = listOf("total", "sum", "subtotal", "average", "avg", "mean", "median", "overall", "all")

    /**
     * The one column whose amounts are worth seeing as lengths, or null, which is what most tables get: at least three amounts of one unit,
     * told by the cells or by the heading ("Weight (kg)"), none under zero, and different enough to see. Bare numbers may be years, ranks or
     * ids and never get any. With several such columns only a single one of percentages does. A row that sums up the others has no bar.
     */
    fun bars(head: List<String>, rows: List<List<String>>): Bars? {
        val found = (1 until head.size).mapNotNull { c -> bar(head, rows, c) }
        return (found.singleOrNull() ?: found.filter { it.second == "%" }.singleOrNull())?.first
    }

    private fun bar(head: List<String>, rows: List<List<String>>, c: Int): Pair<Bars, String>? {
        val (all, own) = column(rows.map { it.getOrNull(c).orEmpty() }) ?: return null
        val h = head[c].trim()
        val unit = own.ifEmpty { units[if (h.endsWith("%")) "%" else if (h.endsWith(")")) h.substringAfterLast('(').dropLast(1).trim() else ""] ?: return null }
        val last = all.lastOrNull(); val others = all.dropLast(1).filterNotNull()
        val sumsUp = last != null && last > 0 && others.size >= 3 && kotlin.math.abs(others.sum() - last) <= last * 0.005
        val shown = all.mapIndexed { r, v ->
            val name = rows[r].firstOrNull().orEmpty().lowercase().takeWhile { it in 'a'..'z' }
            if (name in sums || sumsUp && r == all.size - 1) null else v
        }
        val said = shown.filterNotNull(); if (said.size < 3 || said.any { it < 0 }) return null
        val top = said.max(); if (top <= 0 || said.min() > top * 0.7) return null
        return Bars(c, shown.map { it?.div(top) }) to unit
    }
}
