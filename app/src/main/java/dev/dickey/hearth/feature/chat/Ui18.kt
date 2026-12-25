package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** One node of a `ui` tree. [p] holds the props as the model wrote them (JSON values). Containers keep [kids]; tabs keep one list per tab in [tabs]. */
class UiNode(val type: String, val p: JsonObject, val kids: List<UiNode> = emptyList(), val tabs: List<Pair<String, List<UiNode>>> = emptyList()) {
    fun s(k: String): String? = (p[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    fun b(k: String): Boolean = (p[k] as? JsonPrimitive)?.let { it.booleanOrNull ?: (it.content == "true") } ?: false
    fun n(k: String): Double? = (p[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }
    fun arr(k: String): JsonArray? = p[k] as? JsonArray
}

/** The `ui` block: a validated tree. [index] counts `ui` blocks in the message (the block id, with the entry id). */
data class UiBlock(val title: String?, val root: UiNode, val index: Int = 0, val partial: Boolean = false) : MdBlock

/** A `ui` block that could not be drawn at all: a small card, with the source behind "Source". */
data class UiFailed(val source: String) : MdBlock

/** What became of a `ui` block: the drawing (null: nothing could be drawn), what was cut and which parts fell back to words, each as `type:reason`. */
class UiRead(val block: UiBlock?, val trims: List<String>, val broken: List<String>)

/**
 * The `ui` block (see the server's primitives spec): JSON or tag syntax. Too long, too many or too deep is cut back
 * first ([UiTrim]); a part that breaks a rule is shown as its words while the rest is drawn. Null only when nothing
 * of it can be read.
 */
object Ui18 {
    private const val MAX_CHARS = UiTrim.CHARS; private const val MAX_NODES = UiTrim.NODES; private const val MAX_DEPTH = UiTrim.DEPTH; private const val MAX_KIDS = UiTrim.CHILDREN
    private fun bad(): Nothing = throw UiPieces.Bad()

    private val containers = setOf("stack", "grid", "card", "section", "tabs")
    private val alias = mapOf("metric" to "stat", "gauge" to "meter", "progress" to "meter")
    private val known = containers + setOf("text", "stat", "meter", "notice", "tags", "pairs", "list", "sources", "image", "chart", "table", "timeline", "map", "weather", "audio", "device", "choices", "button", "form", "field", "board", "slider", "pick", "toggle", "timer", "draw", "lanes")
    private val levels = setOf("info", "success", "warning", "error")
    private val colour = Regex("^#[0-9a-fA-F]{3,8}$")

    /**
     * The text as written, or mended by [LenientJson] when it is not quite JSON; then trimmed; then every part that is
     * sound, with words in place of one that is not. Null only when nothing at all can be drawn: the caller shows [UiFailed].
     */
    fun parse(info: String, src: String): UiBlock? = read(info, src).block

    /** [parse], with what was cut and what fell back to words (for the tests the three apps share). */
    fun read(info: String, src: String): UiRead {
        val body = src.trim()
        if (body.isEmpty() || body.length > MAX_CHARS) return UiRead(null, emptyList(), emptyList())
        val raw: JsonElement = try {
            if (body.startsWith("<")) Tags(body).parseRoot()
            else runCatching { HJson.parseToJsonElement(body) }.getOrNull() ?: LenientJson.parse(body)
        } catch (_: Exception) { null } ?: return UiRead(null, emptyList(), emptyList())
        if (raw !is JsonObject) return UiRead(null, emptyList(), emptyList())
        val trimmed = UiTrim.trim(UiPieces.braces(raw))   // a formula's forgotten closing brace is put back first
        val trims = ArrayList(trimmed.trims)
        val title = info.trim().let { t -> UiTrim.cut(t, UiTrim.TITLE).also { if (it != t) trims.add(0, "layout:length") } }
        val broken = ArrayList<String>()
        val tree = trimmed.tree as? JsonObject ?: return UiRead(null, trims, broken)
        return UiRead(build(title, tree, broken), trims, broken)
    }

    /** What the chat shows for a `ui` block: the drawing, or a compact card when none can be made. */
    fun block(info: String, src: String): MdBlock = parse(info, src) ?: UiFailed(src.trim())

    private fun build(info: String, tree: JsonObject, broken: MutableList<String>): UiBlock? {
        return try {
            var count = 0
            val x = UiPieces.Ctx.of(tree)   // the block's values as first shown, for every formula in it
            fun node(e: JsonElement, depth: Int, inForm: Boolean): UiNode {
                if (e is JsonPrimitive && e.isString) { if (++count > MAX_NODES || depth > MAX_DEPTH + 1) bad(); return UiNode("text", JsonObject(mapOf("text" to e))) }
                val o0 = e as? JsonObject ?: bad()
                // Words may lie one level below the last: that is where a part that lay too deep ends up (UiTrim).
                if (depth > MAX_DEPTH && !(depth == MAX_DEPTH + 1 && (o0["type"] as? JsonPrimitive)?.content == "text")) bad()
                if (++count > MAX_NODES) bad()
                checkColours(o0)
                val o = UiPieces.normPart(o0)   // other spellings of the newer parts, under their own names
                var t = (o["type"] as? JsonPrimitive)?.content ?: bad()
                t = alias[t] ?: t
                if (t !in known) bad()                                                                            // unknown: its words, where it stands
                /** The parts of a container. One that breaks a rule becomes its words, or is left out when it has none. */
                fun parts(a: JsonArray, max: Int, form: Boolean): List<UiNode> {
                    if (a.size > max) bad()
                    val out = ArrayList<UiNode>()
                    for (c in a) {
                        try { out += node(c, depth + 1, form) } catch (_: UiPieces.Bad) {
                            broken += UiTrim.kind(c) + ":broken"
                            UiTrim.fallbackNode(c)?.let { out += UiNode("text", it) }
                        }
                    }
                    if (a.isNotEmpty() && out.isEmpty()) bad()                                                    // nothing in it can be drawn
                    return out
                }
                val lv = o["level"]; if (lv != null && !(lv is JsonPrimitive && lv.content in levels)) { /* unknown level word: ignored */ }
                fun kids(key: String, form: Boolean = inForm, max: Int = MAX_KIDS): List<UiNode> {
                    val a = o[key] as? JsonArray ?: if (o[key] == null) JsonArray(emptyList()) else bad()
                    return parts(a, max, form)
                }
                fun req(vararg k: String) { k.forEach { if ((o[it] as? JsonPrimitive)?.content.isNullOrEmpty()) bad() } }
                fun items(min: Int, max: Int): JsonArray { val a = o["items"] as? JsonArray ?: bad(); if (a.size !in min..max) bad(); return a }
                return when (t) {
                    "stack", "grid", "card" -> UiNode(t, o, kids("children"))
                    "section" -> { req("title"); UiNode(t, o, kids("children")) }
                    "tabs" -> {
                        val ts = o["tabs"] as? JsonArray ?: bad(); if (ts.size !in 2..UiTrim.TABS) bad()
                        UiNode(t, o, tabs = ts.map { tab ->
                            val to = tab as? JsonObject ?: bad(); checkColours(to)
                            val title = (to["title"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() && it.length <= UiTrim.TAB_TITLE } ?: bad()
                            val ch = to["children"] as? JsonArray ?: bad()
                            title to parts(ch, MAX_KIDS, inForm)
                        })
                    }
                    "slider", "pick", "toggle", "timer", "draw", "lanes" -> UiNode(t, UiPieces.check(t, o, x, broken) ?: bad())
                    "text" -> { req("text"); UiPieces.formulas(o["text"], x); UiNode(t, o) }
                    "stat" -> { req("label", "value"); UiPieces.name(o, false, x); UiPieces.formulas(o["value"], x); UiNode(t, o) }
                    "meter" -> { UiPieces.name(o, false, x); if (o["value"] == null || (UiNode(t, o).n("value") == null && UiPieces.value(o["value"], x.vars) == null)) bad(); UiNode(t, o) }
                    "notice" -> { req("level", "text"); if ((o["level"] as JsonPrimitive).content !in levels) bad(); UiPieces.formulas(o["text"], x); UiNode(t, o) }
                    "tags" -> { items(1, 40); UiNode(t, o) }
                    "list" -> { items(1, 40).forEach { if (it is JsonObject) UiPieces.mark(it, x) }; UiNode(t, o) }
                    "pairs" -> { items(1, 40).forEach { val po = it as? JsonObject ?: bad(); if (po["label"] == null || po["value"] == null) bad(); UiPieces.mark(po, x); UiPieces.formulas(po["value"], x) }; UiNode(t, o) }
                    "sources" -> {
                        val sc = Blocks18.sources(items(1, 8).joinToString("\n") { i ->
                            val so = i as? JsonObject ?: bad(); val title = (so["title"] as? JsonPrimitive)?.content ?: bad()
                            val url = (so["url"] as? JsonPrimitive)?.content; val file = (so["file"] as? JsonPrimitive)?.content
                            if ((url == null) == (file == null)) bad()
                            title.replace("|", "/") + " | " + (url ?: file) + (so["note"]?.let { n -> " | " + (n as JsonPrimitive).content.replace("|", "/") } ?: "")
                        })
                        if (sc == null) bad(); UiNode(t, o)
                    }
                    "image" -> { req("src", "alt"); val s = (o["src"] as JsonPrimitive).content; if (Markdown.safePath(s) == null || !s.startsWith("files/") || s.substringAfterLast('.', "").lowercase() !in setOf("png", "jpg", "jpeg", "gif", "webp")) bad(); UiNode(t, o) }
                    "chart" -> { if (chartOf(UiNode(t, o), x.vars) == null) bad(); UiNode(t, o) }
                    "table" -> {
                        if (tableOf(UiNode(t, o)) == null) bad()
                        (o["rows"] as JsonArray).forEach { r -> (r as JsonArray).forEach { c ->
                            if (c is JsonObject) { val words = c["text"]; if (words != null && words !is JsonNull && ((words as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.length ?: 0) !in 1..80) bad(); UiPieces.mark(c, x); if (listOf("text", "bar", "ring", "dots", "icon").none { it in c }) bad() }
                            UiPieces.formulas(c, x)
                        } }
                        UiNode(t, o)
                    }
                    "timeline" -> { val a = o["events"] as? JsonArray ?: bad(); if (a.size !in 2..20) bad(); if (timelineOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "board" -> { val a = o["rows"] as? JsonArray ?: bad(); if (a.size !in 1..12) bad(); if (boardOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "map" -> { if (mapOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "weather" -> { if (weatherOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "audio" -> { if (audioOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "device" -> { if (deviceOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "choices" -> {
                        if (inForm) bad()
                        val a = o["options"] as? JsonArray ?: bad(); val multi = UiNode(t, o).b("multi")
                        if (a.size !in 2..(if (multi) 8 else 4) || a.any { (it as? JsonPrimitive)?.content.isNullOrEmpty() || (it as JsonPrimitive).content.length > 60 }) bad()
                        if (a.map { (it as JsonPrimitive).content.lowercase() }.toSet().size != a.size) bad()
                        UiNode(t, o)
                    }
                    "button" -> { req("label"); UiNode(t, o) }
                    "form" -> {
                        if (inForm) bad()
                        val ch = kids("children", true, UiTrim.FORM_CHILDREN); if (ch.isEmpty() || ch.any { it.type != "field" && it.type != "button" && it.type !in containers && it.type != "text" && it.type != "notice" }) bad()
                        fun hasField(l: List<UiNode>): Boolean = l.any { it.type == "field" || hasField(it.kids) }
                        if (!hasField(ch)) bad()                                                                  // a form with nothing to fill in is its words
                        UiNode(t, o, ch)
                    }
                    "field" -> { if (!inForm) bad(); if (fieldOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    else -> bad()
                }
            }
            val root = node(tree, 1, false)
            var forms = 0
            fun walk(n: UiNode) { if (n.type == "form" && ++forms > UiTrim.FORMS) bad(); n.kids.forEach(::walk); n.tabs.forEach { it.second.forEach(::walk) } }
            walk(root)
            UiBlock(info.ifEmpty { null }, root, partial = broken.isNotEmpty())
        } catch (_: UiPieces.Bad) { null } catch (_: Exception) { null }
    }

    private fun checkColours(o: JsonObject) { o.forEach { (k, v) -> if (v is JsonPrimitive && v.isString && colour.matches(v.content)) bad(); if (k == "color" || k == "colour") bad() } }

    // ---- leaves reuse the standalone parsers ----

    private fun lines(n: UiNode, keys: List<Pair<String, String>>): String = n.s("body") ?: keys.mapNotNull { (k, label) -> n.s(k)?.let { "$label: $it" } }.joinToString("\n")
    fun mapOf(n: UiNode) = Blocks18.map(lines(n, listOf("place" to "Place", "address" to "Address", "lat" to "Lat", "lng" to "Lng", "note" to "Note", "from" to "From", "to" to "To", "distance" to "Distance", "duration" to "Duration", "mode" to "Mode", "fromLat" to "FromLat", "fromLng" to "FromLng", "toLat" to "ToLat", "toLng" to "ToLng")))
    fun weatherOf(n: UiNode): WeatherBlock? = Blocks18.weather(n.s("body") ?: return null)
    fun audioOf(n: UiNode) = Blocks18.audio(lines(n, listOf("title" to "Title", "src" to "Src", "duration" to "Duration")))
    fun deviceOf(n: UiNode) = Blocks18.device(lines(n, listOf("entity" to "Entity", "name" to "Name")))
    fun timelineOf(n: UiNode): TimelineBlock? {
        val ev = n.arr("events") ?: return null
        val text = ev.map { e ->
            val o = e as? JsonObject ?: return null
            listOfNotNull(o["when"]?.let { (it as? JsonPrimitive)?.content }, o["title"]?.let { (it as? JsonPrimitive)?.content }, o["detail"]?.let { (it as? JsonPrimitive)?.content }).joinToString(" | ")
        }.joinToString("\n")
        return Blocks18.timeline(n.s("title").orEmpty(), text)
    }

    /** The work board node: rows carry title, detail, status; `send` is only honoured on ready rows, `version` only on deployed. */
    fun boardOf(n: UiNode): BoardBlock? {
        val rows = n.arr("rows") ?: return null
        if (rows.size !in 1..12) return null
        val out = rows.map { e ->
            val o = e as? JsonObject ?: return null
            val title = (o["title"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() && it.length <= 80 } ?: return null
            val status = when ((o["status"] as? JsonPrimitive)?.content?.lowercase()) {
                "deployed" -> BoardStatus.Deployed; "ready" -> BoardStatus.Ready; "next" -> BoardStatus.Next; else -> return null
            }
            fun str(k: String, max: Int) = (o[k] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() && it.length <= max }
            val detail = str("detail", 200)
            BoardRow(title, detail, status,
                if (status == BoardStatus.Deployed) str("version", 40) else null,
                if (status == BoardStatus.Ready) str("send", 120) else null)
        }
        return BoardBlock(n.s("title")?.takeIf { it.length <= 80 }, out, n.s("footer")?.takeIf { it.length <= 160 })
    }

    /** A value of a series may be a formula over the block's values ([vars]). */
    fun chartOf(n: UiNode, vars: Map<String, Double> = emptyMap()): MdBlock.Chart? {
        val kind = when (n.s("kind")) { "bar" -> ChartKind.Bar; "line" -> ChartKind.Line; else -> return null }
        val labels = n.arr("labels")?.map { UiPieces.moneyFront((it as? JsonPrimitive)?.content ?: return null) } ?: return null
        val series = n.arr("series")?.map { s ->
            val so = s as? JsonObject ?: return null; val vals = (so["values"] as? JsonArray)?.map { v -> ((v as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { if (it.isString) (UiPieces.value(it, vars) ?: return null) else it.doubleOrNull } ?: Double.NaN) } ?: return null
            if (vals.size != labels.size) return null
            ChartSeries((so["name"] as? JsonPrimitive)?.content.orEmpty(), vals)
        } ?: return null
        if (series.size !in 1..6 || labels.size !in 1..40) return null
        val ref = when (val r = n.p["ref"]) {
            null, is JsonNull -> null
            is JsonPrimitive -> ChartRef(r.doubleOrNull ?: return null)
            is JsonObject -> ChartRef((r["value"] as? JsonPrimitive)?.doubleOrNull ?: return null, ((r["label"] as? JsonPrimitive)?.content ?: "").trim().take(24))
            else -> return null
        }
        return MdBlock.Chart(kind, labels, series, n.s("unit").orEmpty(), n.b("stacked") && kind == ChartKind.Bar, ref)
    }

    /** A cell may be an object (its words under `text`, with a mark beside them: [cellsOf]); words that follow a value are filled from [vars]. */
    /** The table. A column of only numbers stands right, heading and all; any other column stands left as one, as on the desktop. */
    fun tableOf(n: UiNode, vars: Map<String, Double> = emptyMap()): MdBlock.Table? {
        val cols = n.arr("columns")?.map { (it as? JsonPrimitive)?.content ?: return null } ?: return null
        val rows = n.arr("rows")?.map { r -> (r as? JsonArray)?.map { c -> UiPieces.moneyFront(UiPieces.fill(if (c is JsonObject) (c["text"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty() else (c as? JsonPrimitive)?.content ?: return null, vars)) } ?: return null } ?: return null
        if (cols.isEmpty() || cols.size > 8 || rows.size > 60 || rows.any { it.size != cols.size }) return null
        fun cell(t: String) = listOf(Span(t))
        return MdBlock.Table(cols.map(::cell), rows.map { r -> r.map(::cell) }, cols.indices.map { c -> rows.isNotEmpty() && rows.all { Markdown.number(it[c]) != null } })
    }

    /** The marks of a table's cells, row by row (null: a cell of words only). Null when no cell carries one. */
    fun cellsOf(n: UiNode): List<List<JsonObject?>>? {
        val rows = n.arr("rows")?.map { r -> (r as? JsonArray)?.map { c -> (c as? JsonObject)?.takeIf { o -> listOf("bar", "ring", "dots", "spark", "icon", "tone").any { it in o } } } ?: return null } ?: return null
        return rows.takeIf { rs -> rs.any { r -> r.any { it != null } } }
    }

    fun fieldOf(n: UiNode): FormField? {
        val name = n.s("name") ?: return null; val label = n.s("label") ?: return null
        val kind = n.s("kind") ?: return null
        val spec = StringBuilder("$name | ").append(if (kind == "slider") "number" else kind).append(" | ").append(label.replace("|", "/"))
        if (n.b("required")) spec.append(" | required")
        n.arr("options")?.let { o -> spec.append(" | options=").append(o.joinToString(", ") { (it as? JsonPrimitive)?.content.orEmpty().replace(",", " ") }) }
        n.n("min")?.let { spec.append(" | min=").append(Blocks18.plain(it)) }; n.n("max")?.let { spec.append(" | max=").append(Blocks18.plain(it)) }; n.n("step")?.let { spec.append(" | step=").append(Blocks18.plain(it)) }
        n.s("default")?.let { spec.append(" | default=").append(it.replace("|", "/")) }
        n.s("placeholder")?.let { spec.append(" | placeholder=").append(it.replace("|", "/")) }
        return Blocks18.form("x", spec.toString())?.fields?.singleOrNull()
    }

    /** The fields (in order) of the nth form in the tree, as a form block the 1.8 form renderer can show. */
    fun formOf(n: UiNode): FormBlock? {
        val fields = ArrayList<FormField>()
        fun walk(x: UiNode) { if (x.type == "field") fieldOf(x)?.let(fields::add); x.kids.forEach(::walk) }
        walk(n)
        return if (fields.isEmpty()) null else FormBlock(n.s("title") ?: "Form", fields, n.s("submit") ?: "Submit")
    }

    /** The answer to a choices node: the labels, a blank line, then the one-line json fence (1-based, ascending). */
    fun choiceAnswer(id: String, options: List<String>, picked: Set<Int>): String {
        val idx = picked.sorted(); val labels = idx.map { options[it] }
        fun js(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        return labels.joinToString(", ") + "\n\n```json\n{\"hearth\":\"choice\",\"id\":" + js(id) + ",\"choice\":[" + idx.joinToString(",") { (it + 1).toString() } + "],\"labels\":[" + labels.joinToString(",") { js(it) } + "]}\n```"
    }

    private val choiceJson = Regex("(?s)^(.*?)\\n*```json\\n(\\{\"hearth\":\"choice\".*?\\})\\n```\\s*$")
    /** The readable part and the id of a message that ends in a choice answer. */
    fun splitChoiceAnswer(text: String): Triple<String, String, List<Int>>? {
        val m = choiceJson.matchEntire(text.trimEnd()) ?: return null
        val o = runCatching { HJson.parseToJsonElement(m.groupValues[2]) as JsonObject }.getOrNull() ?: return null
        val id = (o["id"] as? JsonPrimitive)?.content ?: return null
        val idx = (o["choice"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull()?.minus(1) } ?: return null
        return Triple(m.groupValues[1].trimEnd(), id, idx)
    }

    // ---- tag syntax -> the same tree ----

    private class Tags(val s: String) {
        var i = 0
        private val listKeys = setOf("items", "options", "labels", "columns")
        private val boolKeys = setOf("row", "multi", "collapsed", "collapsible", "ordered", "stacked", "required", "sortable")
        fun parseRoot(): JsonElement { val e = element() ?: bad(); ws(); if (i < s.length) bad(); return e }
        private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        private fun ent(t: String) = t.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")
        private fun element(): JsonObject? {
            ws(); if (s.getOrNull(i) != '<') return null; i++
            val name = Regex("^[a-z]+").find(s.substring(i))?.value ?: bad(); i += name.length
            val props = LinkedHashMap<String, JsonElement>(); props["type"] = JsonPrimitive(name)
            while (true) {
                ws(); if (i >= s.length) bad()
                if (s.startsWith("/>", i)) { i += 2; return JsonObject(props) }
                if (s[i] == '>') { i++; break }
                val k = Regex("^[A-Za-z_]+").find(s.substring(i))?.value ?: bad(); i += k.length; ws()
                if (s.getOrNull(i) != '=') { props[k] = JsonPrimitive(true); continue }
                i++; ws(); if (s.getOrNull(i) != '"') bad(); val e = s.indexOf('"', i + 1); if (e < 0) bad()
                val raw = ent(s.substring(i + 1, e)); i = e + 1
                props[k] = when {
                    k in listKeys -> JsonArray(raw.split('|').map { JsonPrimitive(it.trim()) })
                    k in boolKeys -> JsonPrimitive(raw == "true")
                    else -> JsonPrimitive(raw)
                }
            }
            val kids = ArrayList<JsonElement>(); val text = StringBuilder()
            while (true) {
                if (i >= s.length) bad()
                if (s.startsWith("</", i)) { val e = s.indexOf('>', i); if (e < 0 || s.substring(i + 2, e).trim() != name) bad(); i = e + 1; break }
                if (s[i] == '<') kids += element() ?: bad() else { text.append(s[i]); i++ }
            }
            val t = ent(text.toString()).trim()
            if (t.isNotEmpty() && "text" !in props) props["text"] = JsonPrimitive(t)
            if (kids.isNotEmpty()) props["children"] = JsonArray(kids)
            return JsonObject(props)
        }
    }
}
