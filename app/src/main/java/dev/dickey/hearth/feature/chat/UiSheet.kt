package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** One line of a [UiSheet] as it is now: which proposed line it was (from 0; -1: the person added it) and its cells. */
data class SheetRow(val from: Int, val cells: List<String>)

/**
 * A list, label and value lines or a table that the person may put in order ([arrange]) or change ([edit]: these columns),
 * and send back with one tap. It is what was proposed; what it is now is a list of [SheetRow]s. Pure; the desktop's is
 * `rich_sheet.rs`, and both are tested against `ui-answers.json`.
 */
class UiSheet(val kind: String, val title: String, val heads: List<String>, val rows: List<List<String>>, val total: List<String>?, val arrange: Boolean, val edit: Set<Int>) {
    /** Lines can be added and removed. */
    val grows get() = kind == "list" && edit.isNotEmpty()

    fun start(): List<SheetRow> = rows.mapIndexed { i, r -> SheetRow(i, r) }

    fun set(now: List<SheetRow>, at: Int, col: Int, typed: String): List<SheetRow> {
        val r = now.getOrNull(at) ?: return now
        // What was proposed decides the sign and the unit; a line of the person's own has none.
        val was = rows.getOrNull(r.from)?.getOrNull(col) ?: r.cells.getOrNull(col).orEmpty()
        val text = like(was, clean(typed)).ifEmpty { return now }
        return now.toMutableList().also { it[at] = r.copy(cells = r.cells.mapIndexed { c, t -> if (c == col) text else t }) }
    }

    fun move(now: List<SheetRow>, from: Int, to: Int): List<SheetRow> =
        if (from !in now.indices || to !in now.indices || from == to) now else now.toMutableList().also { it.add(to, it.removeAt(from)) }

    fun add(now: List<SheetRow>, typed: String): List<SheetRow> = clean(typed).let { if (it.isEmpty() || now.size >= MOST) now else now + SheetRow(-1, listOf(it)) }
    fun drop(now: List<SheetRow>, at: Int): List<SheetRow> = if (at !in now.indices || now.size < 2) now else now.filterIndexed { i, _ -> i != at }

    fun changed(now: List<SheetRow>): Boolean = now != start()
    private fun moved(now: List<SheetRow>): Boolean = now.map { it.from }.filter { it >= 0 }.let { it != it.sorted() }

    /**
     * The line under the others that sums them up. Where the proposed one was the sum of its column it is added up again;
     * where it cannot be, it becomes a dash once something in the column changed: a sum that is no longer true is never shown.
     */
    fun totalNow(now: List<SheetRow>): List<String>? = total?.mapIndexed { c, t ->
        if (c == 0 || c !in edit || now.map { it.cells[c] } == rows.map { it[c] } || t.isBlank()) return@mapIndexed t
        val was = rows.map { TableLogic.amount(it[c]) }; val said = TableLogic.amount(t)
        val are = now.map { TableLogic.amount(it.cells[c]) }
        val sums = said != null && was.all { it != null && it.second == said.second } && kotlin.math.abs(was.sumOf { it!!.first } - said.first) < 0.011
        if (sums && are.all { it != null && it.second == said.second }) like(t.trim().trimStart('+', '-', '\u2212'), UiPieces.number(are.sumOf { it?.first ?: 0.0 })) else "–"
    }

    // ---- what is sent ----

    private fun name(r: SheetRow, c: Int): String = (rows.getOrNull(r.from) ?: r.cells).first().let { if (kind == "table" && heads[c].isNotBlank()) "$it, ${heads[c]}" else it }

    /** The changes as lines a person would write. */
    private fun lines(now: List<SheetRow>): List<String> {
        val out = ArrayList<String>()
        for (r in now) if (r.from >= 0) for (c in edit.sorted()) { val was = rows[r.from][c]; val is_ = r.cells[c]; if (was != is_) out += if (kind == "list") "- $was → $is_" else "- ${name(r, c)}: ${was.ifBlank { "(blank)" }} → $is_" }
        rows.indices.filter { i -> now.none { it.from == i } }.forEach { out += "- Removed: ${rows[it].first()}" }
        now.filter { it.from < 0 }.forEach { out += "- Added: ${it.cells.first()}" }
        val sum = totalNow(now)
        if (sum != null) for (c in edit.sorted()) if (sum[c] != total!![c] && sum[c] != "–") out += "- ${name(SheetRow(-1, total), c)}: ${sum[c]}"
        return out
    }

    /** The message with everything the person changed: readable lines first, then one line of JSON in a fence. */
    fun answer(id: String, now: List<SheetRow>): String {
        val sb = StringBuilder(); val lines = lines(now); val named = title.isNotBlank()
        if (lines.isNotEmpty()) { sb.append(if (named) "Changes to $title:\n" else "Changes:\n"); lines.forEach { sb.append(it).append('\n') } }
        if (lines.isEmpty() || moved(now)) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(if (named && lines.isEmpty()) "Order of $title:\n" else "Order:\n"); now.forEachIndexed { i, r -> sb.append(i + 1).append(". ").append(r.cells.first()).append('\n') }
        }
        val js = StringBuilder("{")
        if (kind == "list") {
            js.append("\"items\":").append(now.joinToString(",", "[", "]") { UiAnswers.quoted(it.cells.first()) })
            js.append(",\"was\":").append(now.joinToString(",", "[", "]") { (it.from + 1).toString() })
        } else {
            val all = now.flatMap { r -> edit.sorted().filter { rows[r.from][it] != r.cells[it] }.map { r to it } }
            js.append("\"changes\":").append(all.joinToString(",", "[", "]") { (r, c) ->
                "{\"row\":${UiAnswers.quoted(rows[r.from].first())},\"n\":${r.from + 1},\"column\":${UiAnswers.quoted(heads[c])},\"c\":${c + 1},\"from\":${UiAnswers.quoted(rows[r.from][c])},\"to\":${UiAnswers.quoted(r.cells[c])}}"
            })
        }
        return UiAnswers.message(sb.toString().trimEnd(), id, title, js.append('}').toString())
    }

    /** The lines as an answer left them; null when it is not one that fits this sheet. */
    fun read(values: JsonObject): List<SheetRow>? {
        fun int(e: Any?): Int? = (e as? JsonPrimitive)?.intOrNull
        if (kind == "list") {
            val items = (values["items"] as? JsonArray)?.map { UiPieces.str(it) ?: return null } ?: return null
            val was = (values["was"] as? JsonArray)?.map { (int(it) ?: return null) - 1 } ?: return null
            if (items.isEmpty() || items.size != was.size || was.any { it !in -1..rows.lastIndex }) return null
            return items.mapIndexed { i, t -> SheetRow(was[i], listOf(t)) }
        }
        var now = start()
        for (e in values["changes"] as? JsonArray ?: return null) {
            val o = e as? JsonObject ?: return null; val r = (int(o["n"]) ?: return null) - 1; val c = (int(o["c"]) ?: return null) - 1; val to = UiPieces.str(o["to"]) ?: return null
            if (r !in rows.indices || c !in heads.indices) return null
            now = now.map { x -> if (x.from == r) x.copy(cells = x.cells.mapIndexed { k, t -> if (k == c) to else t }) else x }
        }
        return now
    }

    // ---- what is kept while it is not sent ----

    fun write(now: List<SheetRow>): String = now.joinToString(",", "[", "]") { r -> "[${r.from + 1}" + r.cells.joinToString("") { "," + UiAnswers.quoted(it) } + "]" }
    /** What [write] kept. Null when it is not of this sheet: the reply was changed since. */
    fun restore(text: String?): List<SheetRow>? {
        val all = runCatching { HJson.parseToJsonElement(text ?: return null) as JsonArray }.getOrNull() ?: return null
        return all.map { e ->
            val a = e as? JsonArray ?: return null; val from = ((a.firstOrNull() as? JsonPrimitive)?.intOrNull ?: return null) - 1
            val cells = a.drop(1).map { UiPieces.str(it) ?: return null }
            if (from !in -1..rows.lastIndex || cells.size != heads.size) return null
            // Only what can be changed is taken from it.
            SheetRow(from, if (from < 0) cells else cells.mapIndexed { c, t -> if (c in edit) t else rows[from][c] })
        }.takeIf { it.isNotEmpty() }
    }

    companion object {
        /** The most lines a list may grow to, and the most a cell may hold. */
        const val MOST = 40; const val LONG = 200
        private val bare = Regex("^-?\\d[\\d,]*(\\.\\d+)?$")
        private val amountParts = Regex("^([^\\d-]*)(-?\\d[\\d,]*(?:\\.\\d+)?)(\\D*)$")
        private val money = Regex("^[+\u2212-]?([$€£])-?(\\d[\\d,]*(?:\\.\\d+)?)(\\D*)$")
        private val sum = setOf("total", "sum", "subtotal", "overall")

        fun clean(typed: String): String = typed.split('\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ").take(LONG).trim()

        /** [typed], with the sign and the unit of [was] when only a number was typed: 950 over "$900 a month" is "$950 a month". */
        fun like(was: String, typed: String): String {
            if (!bare.matches(typed)) return typed
            // The minus stands before the money: "-$30".
            if (typed.startsWith("-")) money.matchEntire(was.trim())?.let { return "-" + it.groupValues[1] + typed.drop(1) + it.groupValues[3] }
            val m = amountParts.matchEntire(was.trim()) ?: return typed
            return m.groupValues[1] + typed + m.groupValues[3]
        }

        private fun sumsUp(label: String) = label.lowercase().takeWhile { it in 'a'..'z' } in sum
        private fun said(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.content.orEmpty()

        /** What of [n] can be changed, as its words are now. Null: it is only read, as every list and table was before. */
        fun of(n: UiNode, vars: Map<String, Double>, title: String? = null): UiSheet? {
            val on = n.b("edit"); val name = UiPieces.fill(n.s("title") ?: title.orEmpty(), vars)
            when (n.type) {
                "list" -> {
                    if (!on && !n.b("arrange")) return null
                    val rows = n.arr("items").orEmpty().map { listOf(UiPieces.fill(if (it is JsonObject) said(it, "text") else (it as? JsonPrimitive)?.content.orEmpty(), vars)) }
                    return UiSheet("list", name, listOf(""), rows, null, n.b("arrange"), if (on) setOf(0) else emptySet())
                }
                "pairs" -> {
                    if (!on) return null
                    val items = n.arr("items").orEmpty().filterIsInstance<JsonObject>()
                    // A value that is worked out follows the others: it is not typed over.
                    if (items.any { '{' in said(it, "value") }) return null
                    fun line(o: JsonObject) = listOf(said(o, "label"), UiPieces.figure(said(o, "value"), vars))
                    return UiSheet("pairs", name, listOf("", ""), items.map(::line), (n.p["total"] as? JsonObject)?.let(::line), false, setOf(1))
                }
                "table" -> {
                    val t = Ui18.tableOf(n, vars) ?: return null
                    fun words(spans: List<Span>) = spans.joinToString("") { it.text }
                    val heads = t.header.map(::words); val all = t.rows.map { r -> r.map(::words) }
                    // `true`, the headings of the columns, or the heading of the only one.
                    val named = (n.arr("edit")?.mapNotNull(UiPieces::str) ?: n.s("edit")?.takeIf { it != "true" && it != "false" }?.let(::listOf))?.map { it.trim().lowercase() }
                    var cols = heads.indices.filter { i -> if (named != null) heads[i].trim().lowercase() in named else on && i > 0 }.toSet()
                    // Worked out, or a mark that would no longer say the same as its number.
                    val rows = n.arr("rows").orEmpty()
                    cols = cols.filter { c -> rows.none { r -> (r as? JsonArray)?.getOrNull(c)?.let { x -> x is JsonObject && listOf("bar", "ring", "dots", "spark").any { it in x } || '{' in (UiPieces.str(x) ?: (x as? JsonObject)?.let { said(it, "text") }.orEmpty()) } == true } }.toSet()
                    if (cols.isEmpty() || all.isEmpty()) return null
                    val last = all.last().takeIf { all.size > 1 && sumsUp(it.first()) }
                    return UiSheet("table", name, heads, if (last != null) all.dropLast(1) else all, last, false, cols)
                }
                else -> return null
            }
        }
    }
}

/** A value a person sets in a layout: a slider, a pick or a switch. */
class UiSetter(val type: String, val name: String, val label: String, val unit: String?, val options: List<String>, val numbers: List<Double>, val first: Double)

/**
 * What goes to the assistant when something in a layout is answered. Each is one message of the person's: lines anybody can read, then
 * one line of JSON in a fence that the chat hides, so that the reply still shows what was chosen after a restart and on another device.
 */
object UiAnswers {
    fun quoted(s: String): String = Blocks18.jstr(s)

    /** Every answer is told apart as a form's: apps from before this one hide the JSON of those too. */
    fun message(text: String, id: String, title: String, values: String): String =
        "$text\n\n```json\n{\"hearth\":\"form\",\"id\":${quoted(id)},\"title\":${quoted(title)},\"values\":$values}\n```"

    /** The values of the answer to [id] among the person's later messages, the newest one. */
    fun find(later: List<String>, id: String): JsonObject? = later.asReversed().firstNotNullOfOrNull { t ->
        if (Blocks18.splitFormAnswer(t) == null) return@firstNotNullOfOrNull null
        val o = runCatching { HJson.parseToJsonElement(t.trimEnd().removeSuffix("```").trimEnd().substringAfterLast("```json\n")) as JsonObject }.getOrNull()
        o?.takeIf { UiPieces.str(it["id"]) == id }?.get("values") as? JsonObject
    }

    private fun all(root: UiNode, type: (UiNode) -> Boolean): List<UiNode> {
        val out = ArrayList<UiNode>()
        fun walk(n: UiNode) { if (type(n)) out += n; n.kids.forEach(::walk); n.tabs.forEach { it.second.forEach(::walk) } }
        walk(root); return out
    }

    /** The name of a part within its layout: its own, or its kind and place. */
    fun partName(root: UiNode, n: UiNode): String = n.s("id") ?: (n.type + all(root) { it.type == n.type }.indexOf(n))

    // ---- several questions in one layout ----

    fun questions(root: UiNode): List<UiNode> = all(root) { it.type == "choices" }
    /** With more than one question a tap only picks: one button sends all the answers together. */
    fun together(root: UiNode): Boolean = questions(root).size > 1
    fun questionName(i: Int, n: UiNode): String = n.s("id") ?: "c$i"
    private fun options(n: UiNode) = n.arr("options").orEmpty().map { (it as? JsonPrimitive)?.content.orEmpty() }

    /** The answers that were given, in the order of the questions; one that was left out is not in it. */
    fun picks(root: UiNode, id: String, title: String, picked: Map<String, Set<Int>>): String {
        val text = StringBuilder(if (title.isBlank()) "Answers:" else "$title:"); val js = ArrayList<String>()
        questions(root).forEachIndexed { i, n ->
            val name = questionName(i, n); val opts = options(n); val on = picked[name].orEmpty().filter { it in opts.indices }.sorted().map { opts[it] }
            if (on.isEmpty()) return@forEachIndexed
            val asked = n.s("prompt")?.trim().orEmpty().removeSuffix(":")
            text.append("\n- ").append(if (asked.isEmpty()) "" else if (asked.last() in "?.!") "$asked " else "$asked: ").append(on.joinToString(", "))
            js += quoted(name) + ":" + if (n.b("multi")) on.joinToString(",", "[", "]") { quoted(it) } else quoted(on.first())
        }
        return message(text.toString(), id, title, js.joinToString(",", "{", "}"))
    }

    fun readPicks(root: UiNode, values: JsonObject): Map<String, Set<Int>> = questions(root).mapIndexed { i, n ->
        val opts = options(n); val v = values[questionName(i, n)]
        val said = if (v is JsonArray) v.mapNotNull(UiPieces::str) else listOfNotNull(UiPieces.str(v))
        questionName(i, n) to said.map { opts.indexOf(it) }.filter { it >= 0 }.toSet()
    }.toMap()

    // ---- a button that sends the values that were set ----

    fun setters(root: UiNode): List<UiSetter> = all(root) { it.type in setOf("slider", "pick", "toggle") && it.s("name") != null }.map { n ->
        val opts = n.arr("options").orEmpty(); val name = n.s("name").orEmpty()
        val words = opts.map { o -> UiPieces.num(o)?.let { UiPieces.withUnit(UiPieces.number(it), n.s("unit")) } ?: UiPieces.str(o).orEmpty() }
        val first = when (n.type) {
            "slider" -> n.n("value") ?: n.n("min") ?: 0.0
            "toggle" -> if (n.b("value")) 1.0 else 0.0
            else -> maxOf(0, opts.indexOfFirst { it == n.p["value"] }).toDouble()
        }
        UiSetter(n.type, name, n.s("label") ?: name, n.s("unit"), words, opts.mapIndexed { i, o -> UiPieces.option(o, i) }, first)
    }

    /** What a setter stands at, in words. [at]: the value of a slider or a switch (0 or 1), the place of a pick's option. */
    fun words(s: UiSetter, at: Double): String = when (s.type) {
        "pick" -> s.options.getOrNull(at.toInt()).orEmpty()
        "toggle" -> if (at != 0.0) "yes" else "no"
        else -> UiPieces.withUnit(UiPieces.number(at), s.unit)
    }

    private val single = Regex("\\{\\s*([A-Za-z][A-Za-z0-9_]*)\\s*\\}")

    /** The words of a button with the values as they are now: an option by its name, a switch as yes or no, the rest worked out. */
    fun filled(text: String, setters: List<UiSetter>, at: Map<String, Double>, vars: Map<String, Double>): String =
        UiPieces.fill(single.replace(text) { m -> setters.firstOrNull { it.name == m.groupValues[1] && it.type != "slider" }?.let { words(it, at[it.name] ?: it.first) } ?: m.value }, vars)

    /**
     * What a button sends. With nothing to set, or nothing set and no value in its words, it is only its words, as ever.
     * Otherwise the values go with it; those its words do not say are written under them, so that nothing is sent unseen.
     */
    fun pressed(send: String, id: String, title: String, setters: List<UiSetter>, at: Map<String, Double>, vars: Map<String, Double>): String {
        val text = filled(send, setters, at, vars)
        val used = UiPieces.namesUsed(JsonPrimitive(send)); val said = setters.map { it.name }.filter { it in used }
        if (setters.isEmpty() || said.isEmpty() && setters.all { (at[it.name] ?: it.first) == it.first }) return text
        val rest = setters.filter { it.name !in said }.joinToString("") { "\n- ${it.label}: ${words(it, at[it.name] ?: it.first)}" }
        val js = setters.joinToString(",", "{", "}") { s ->
            val v = at[s.name] ?: s.first
            quoted(s.name) + ":" + when (s.type) { "toggle" -> (v != 0.0).toString(); "pick" -> quoted(words(s, v)); else -> Blocks18.plain(v) }
        }
        return message(text + rest, id, title, js)
    }

    /** Where the setters stood when it was sent, as [words] takes them. */
    fun readSet(setters: List<UiSetter>, values: JsonObject): Map<String, Double> = setters.mapNotNull { s ->
        val v = values[s.name] as? JsonPrimitive ?: return@mapNotNull null
        val at = when (s.type) {
            "toggle" -> v.booleanOrNull?.let { if (it) 1.0 else 0.0 }
            "pick" -> s.options.indexOf(v.content).takeIf { it >= 0 }?.toDouble()
            else -> UiPieces.num(v)
        }
        at?.let { s.name to it }
    }.toMap()
}
