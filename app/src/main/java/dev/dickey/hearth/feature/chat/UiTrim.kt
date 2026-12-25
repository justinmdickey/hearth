package dev.dickey.hearth.feature.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/**
 * A `ui` block is trimmed, never refused, for length, count and depth. This pass runs on the tree as the model wrote
 * it, before [Ui18] checks it. The server and the desktop app run the same pass (`hearth-ui-trim.ts`, `rich_trim.rs`);
 * `src/test/resources/fixtures/ui-parity.json` holds the limits and the cases all three must read alike, and
 * `UiParityTest` fails when a limit here differs from that file.
 *
 * Cut: words that are shown (titles, labels, cells). Never cut: what an answer is made of (choice options, form
 * fields), addresses, file paths and what a button sends. A part that breaks a rule there falls back to its words
 * ([fallbackText]) while the rest is drawn.
 */
object UiTrim {
    const val VERSION = 2
    /** Said in `hello` (`capabilities.features`): this app reads version 2 of the block (formulas, drawings, lanes, marks, timers). */
    const val FEATURE = "ui2"
    const val CHARS = 12000
    const val TITLE = 80
    const val NODES = 80
    const val DEPTH = 6
    const val CHILDREN = 12
    const val FORM_CHILDREN = 16
    const val FORMS = 3
    const val TABS = 8
    const val TAB_TITLE = 24
    const val FALLBACK = 600
    const val MORE = "More"

    /** Per node type: where shown words are, and how long they may be. `a[]` is every item of the list `a`. */
    val words: Map<String, List<Pair<String, Int>>> = linkedMapOf(
        "card" to listOf("title" to 100),
        "section" to listOf("title" to 100),
        "text" to listOf("text" to 600),
        "stat" to listOf("label" to 40, "value" to 30, "unit" to 40, "delta" to 30),
        "meter" to listOf("label" to 80, "unit" to 40),
        "notice" to listOf("title" to 100, "text" to 300),
        "tags" to listOf("items[]" to 40),
        "pairs" to listOf("items[].label" to 40, "items[].value" to 120, "total.label" to 40, "total.value" to 120),
        "list" to listOf("items[]" to 160, "items[].text" to 160, "items[].detail" to 200),
        "sources" to listOf("items[].title" to 100, "items[].note" to 160),
        "image" to listOf("alt" to 120, "caption" to 120),
        "chart" to listOf("title" to 100, "unit" to 40, "labels[]" to 30, "series[].name" to 60),
        "table" to listOf("title" to 100, "columns[]" to 60, "rows[][]" to 80, "rows[][].text" to 80),
        "timeline" to listOf("title" to 80, "events[].when" to 30, "events[].title" to 80, "events[].detail" to 200),
        "board" to listOf("title" to 80, "footer" to 160, "rows[].title" to 80, "rows[].detail" to 200, "rows[].version" to 40),
        "choices" to listOf("prompt" to 200),
        "button" to listOf("label" to 40),
        "form" to listOf("title" to 80, "submit" to 30),
        "field" to listOf("label" to 60, "placeholder" to 60),
        "slider" to listOf("label" to 60, "unit" to 40),
        "pick" to listOf("label" to 60, "unit" to 40),
        "toggle" to listOf("label" to 60),
        "timer" to listOf("label" to 60),
        "draw" to listOf("caption" to 120, "alt" to 200, "shapes[].text" to 60, "shapes[].label" to 60),
        "lanes" to listOf("title" to 80, "labels[]" to 20, "rows[].label" to 30, "rows[].items[].label" to 40),
    )

    /** Per node type: lists that are shown, and how many items of each are kept. */
    val lists: Map<String, List<Pair<String, Int>>> = linkedMapOf(
        "tags" to listOf("items" to 40),
        "pairs" to listOf("items" to 40),
        "list" to listOf("items" to 40),
        "sources" to listOf("items" to 8),
        "chart" to listOf("labels" to 40, "series" to 6),
        "table" to listOf("columns" to 8, "rows" to 60),
        "timeline" to listOf("events" to 20),
        "board" to listOf("rows" to 12),
        "pick" to listOf("options" to 8),
        "draw" to listOf("shapes" to 60),
        "lanes" to listOf("labels" to 31, "rows" to 12),
    )

    /** The words of a part that cannot be drawn, in this order: its own, then those of what it holds. */
    val fallbackWords = listOf("when", "title", "label", "prompt", "text", "value", "unit", "detail", "note", "caption", "alt", "footer")
    val fallbackLists = listOf("items", "options", "columns", "rows", "events", "total", "children", "tabs", "content", "shapes")

    val known = setOf("stack", "grid", "card", "section", "tabs", "text", "stat", "meter", "notice", "tags", "pairs", "list", "sources", "image", "chart", "table", "timeline", "board", "map", "weather", "audio", "device", "choices", "field", "button", "form", "slider", "pick", "toggle", "timer", "draw", "lanes")
    private val alias = mapOf("gauge" to "meter", "progress" to "meter", "metric" to "stat")
    private val hasFormula = Regex("\\{[^{}]+\\}")
    private val boxes = setOf("stack", "grid", "card", "section", "form")

    /** The limits as the shared file writes them, for the test that compares the two. */
    fun spec(): JsonObject = buildJsonObject {
        fun table(m: Map<String, List<Pair<String, Int>>>) = buildJsonObject { m.forEach { (k, v) -> put(k, buildJsonArray { v.forEach { (p, n) -> add(buildJsonArray { add(JsonPrimitive(p)); add(JsonPrimitive(n)) }) } }) } }
        put("version", JsonPrimitive(VERSION)); put("chars", JsonPrimitive(CHARS)); put("title", JsonPrimitive(TITLE)); put("nodes", JsonPrimitive(NODES))
        put("depth", JsonPrimitive(DEPTH)); put("children", JsonPrimitive(CHILDREN)); put("formChildren", JsonPrimitive(FORM_CHILDREN)); put("forms", JsonPrimitive(FORMS))
        put("tabs", JsonPrimitive(TABS)); put("tabTitle", JsonPrimitive(TAB_TITLE)); put("fallback", JsonPrimitive(FALLBACK)); put("more", JsonPrimitive(MORE))
        put("words", table(words)); put("lists", table(lists))
        put("fallbackWords", JsonArray(fallbackWords.map { JsonPrimitive(it) })); put("fallbackLists", JsonArray(fallbackLists.map { JsonPrimitive(it) }))
    }

    private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun num(e: JsonElement?): Double? = (e as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull && it.booleanOrNull == null }?.doubleOrNull
    private fun scalar(e: JsonElement?) = str(e) != null || num(e) != null

    /** The name a part is counted under: its type when the app knows it, else `unknown` (never what the model wrote). */
    fun kind(e: JsonElement?): String {
        if (str(e) != null) return "text"
        val t = str((e as? JsonObject)?.get("type")) ?: return "unknown"
        val k = alias[t] ?: t
        return if (k in known) k else "unknown"
    }

    /** At most [max] UTF-16 units: the first `max - 1`, never half of a pair, then an ellipsis. Short enough: as it was. */
    fun cut(s: String, max: Int): String {
        val t = s.trim()
        if (t.length <= max) return s
        var end = max - 1
        if (t[end - 1].isHighSurrogate()) end--
        return t.substring(0, end).trimEnd() + "…"
    }

    /** A number as every app writes it: whole numbers plainly, others with up to six places. */
    internal fun numberWords(d: Double): String {
        if (d.isNaN() || d.isInfinite()) return ""
        if (d == floor(d) && abs(d) < 1e15) return d.toLong().toString()
        val s = String.format(Locale.ROOT, "%.6f", d).trimEnd('0').trimEnd('.')
        return if (s == "-0") "0" else s
    }
    private fun scalarWords(e: JsonElement?): String = str(e)?.trim() ?: num(e)?.let(::numberWords) ?: ""

    private fun gather(v: JsonElement?, out: MutableList<String>, depth: Int) {
        if (depth > 12 || out.size > 200) return
        if (scalar(v)) { val t = scalarWords(v); if (t.isNotEmpty()) out += t; return }
        if (v is JsonArray) {
            if (v.isNotEmpty() && v.all { it is JsonPrimitive }) {
                val line = v.map(::scalarWords).filter { it.isNotEmpty() }.joinToString(" · ")
                if (line.isNotEmpty()) out += line
                return
            }
            v.forEach { gather(it, out, depth + 1) }
            return
        }
        if (v !is JsonObject) return
        // A figure that counts down is the moment it counts to.
        val own = fallbackWords.map { k -> scalarWords(v[k]).ifEmpty { if (k == "value") UiTime.words(str(v["until"])).orEmpty() else "" } }.filter { it.isNotEmpty() }
        if (own.isNotEmpty()) out += own.joinToString(" · ")
        for (k in fallbackLists) { val x = v[k]; if (x is JsonArray || x is JsonObject) gather(x, out, depth + 1) }
    }

    /** The words of a part that cannot be drawn, one paragraph for each thing in it; empty when it has none. */
    fun fallbackText(v: JsonElement?): String { val out = ArrayList<String>(); gather(v, out, 0); return cut(out.joinToString("\n\n"), FALLBACK) }

    /** The part as words, or null when it has none. */
    fun fallbackNode(v: JsonElement?): JsonObject? = fallbackText(v).takeIf { it.isNotEmpty() }?.let { JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive(it))) }

    private fun segments(path: String): List<String> = path.split('.').flatMap { p -> var k = p; var n = 0; while (k.endsWith("[]")) { n++; k = k.dropLast(2) }; listOf(k) + List(n) { "[]" } }

    /** [f] on every string at [path] (`a`, `a[]`, `a[][]`, `a[].b`, `a.b`); everything else stays as it was. */
    private fun mapPath(v: JsonElement, path: List<String>, f: (String) -> String): JsonElement {
        if (path.isEmpty()) return str(v)?.let { JsonPrimitive(f(it)) } ?: v
        val head = path[0]; val rest = path.subList(1, path.size)
        if (head == "[]") return if (v is JsonArray) JsonArray(v.map { mapPath(it, rest, f) }) else v
        if (v !is JsonObject || head !in v) return v
        return replaced(v, head, mapPath(v.getValue(head), rest, f))
    }
    private fun replaced(o: JsonObject, key: String, value: JsonElement): JsonObject = JsonObject(LinkedHashMap(o).also { it[key] = value })

    class Result(val tree: JsonElement?, val trims: List<String>)

    /**
     * The tree with everything over a limit cut back. `trims` names each cut as `type:reason` (reasons: `length`,
     * `count`, `tabs`, `depth`, `nodes`, `forms`), never what was written. What it does not understand it leaves alone.
     */
    fun trim(tree: JsonElement): Result {
        val trims = ArrayList<String>()
        var nodes = 0; var forms = 0; var full = false
        lateinit var node: (JsonElement, Int) -> JsonElement?   // null: left out

        fun kids(list: JsonArray, max: Int, kind: String, depth: Int): JsonArray {
            var all: List<JsonElement> = list
            if (all.size > max) { all = all.subList(0, max); trims += "$kind:count" }
            val out = ArrayList<JsonElement>()
            for (c in all) { if (full) break; node(c, depth + 1)?.let { out += it } }
            return JsonArray(out)
        }

        node = fun(v: JsonElement, depth: Int): JsonElement? {
            if (++nodes > NODES) { if (!full) trims += "layout:nodes"; full = true; return null }
            str(v)?.let { s -> val c = cut(s, 600); if (c != s) trims += "text:length"; return JsonPrimitive(c) }
            if (v !is JsonObject) return v
            val kind = kind(v)
            if (depth > DEPTH) {
                if (kind == "text") return v                     // words may lie one level below the last
                trims += "$kind:depth"
                return fallbackNode(v)
            }
            if (kind == "form" && ++forms > FORMS) { trims += "form:forms"; return fallbackNode(v) }
            if (kind == "unknown") return v
            var o: JsonObject = v
            var shorter = false
            for ((path, max) in words[kind].orEmpty()) o = mapPath(o, segments(path)) { s -> val c = cut(s, if (hasFormula.containsMatchIn(s)) maxOf(max, 460) else max); if (c != s) shorter = true; c } as JsonObject   // words that follow a value keep their formula whole
            if (shorter) trims += "$kind:length"
            var fewer = false
            for ((key, max) in lists[kind].orEmpty()) { val a = o[key]; if (a is JsonArray && a.size > max) { o = replaced(o, key, JsonArray(a.subList(0, max))); fewer = true } }
            val labels = o["labels"]; val series = o["series"]
            if (kind == "chart" && labels is JsonArray && series is JsonArray) {
                // A series keeps one value for each label that is left.
                val n = labels.size
                o = replaced(o, "series", JsonArray(series.map { s -> val vals = (s as? JsonObject)?.get("values"); if (s is JsonObject && vals is JsonArray && fewer && vals.size > n) replaced(s, "values", JsonArray(vals.subList(0, n))) else s }))
            }
            val columns = o["columns"]; val rows = o["rows"]
            if (kind == "table" && columns is JsonArray && rows is JsonArray && columns.size < ((v["columns"] as? JsonArray)?.size ?: 0)) {
                // Only when columns were cut: a row that is longer than an uncut heading is read by the reader, not cut here.
                val n = columns.size
                o = replaced(o, "rows", JsonArray(rows.map { r -> if (r is JsonArray && r.size > n) JsonArray(r.subList(0, n)) else r }))
            }
            if (fewer) trims += "$kind:count"
            if (kind in boxes) {
                val before = o["children"]
                if (before is JsonArray) {
                    val after = kids(before, if (kind == "form") FORM_CHILDREN else CHILDREN, kind, depth)
                    if (before.isNotEmpty() && after.isEmpty()) return null
                    o = replaced(o, "children", after)
                }
            }
            val tabsRaw = o["tabs"]
            if (kind == "tabs" && tabsRaw is JsonArray) {
                var tabs: List<JsonElement> = tabsRaw
                if (tabs.size > TABS) {
                    // The tabs past the limit become sections of one last tab.
                    val rest = tabs.subList(TABS - 1, tabs.size).filterIsInstance<JsonObject>().filter { it["children"] is JsonArray }
                    val more = JsonObject(linkedMapOf("title" to JsonPrimitive(MORE), "children" to JsonArray(rest.map { t ->
                        JsonObject(linkedMapOf("type" to JsonPrimitive("section"), "title" to JsonPrimitive(str(t["title"])?.takeIf { it.trim().isNotEmpty() } ?: MORE), "children" to t.getValue("children")))
                    })))
                    tabs = tabs.subList(0, TABS - 1) + more
                    trims += "tabs:tabs"
                }
                val out = ArrayList<JsonElement>()
                for (t in tabs) {
                    if (t !is JsonObject) { out += t; continue }
                    var tab: JsonObject = t
                    str(tab["title"])?.let { title -> val c = cut(title, TAB_TITLE); if (c != title) { tab = replaced(tab, "title", JsonPrimitive(c)); trims += "tabs:length" } }
                    val before = tab["children"]
                    if (before is JsonArray) {
                        if (full) continue
                        val after = kids(before, CHILDREN, "tabs", depth)
                        if (before.isNotEmpty() && after.isEmpty()) continue
                        tab = replaced(tab, "children", after)
                    }
                    out += tab
                }
                if (out.isEmpty()) return null
                o = replaced(o, "tabs", JsonArray(out))
            }
            return o
        }

        return Result(node(tree, 1), trims)
    }
}
