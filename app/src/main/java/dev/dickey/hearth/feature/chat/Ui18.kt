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

/** A `ui` block that could not be drawn at all: a small card, with the source behind "Show source". */
data class UiFailed(val source: String) : MdBlock

/** The `ui` block (see the server's primitives spec): JSON or tag syntax, validated as a whole; anything wrong returns null (shown as code). */
object Ui18 {
    private const val MAX_CHARS = 12000; private const val MAX_NODES = 80; private const val MAX_DEPTH = 6; private const val MAX_KIDS = 12
    private class Bad : Exception()
    private fun bad(): Nothing = throw Bad()

    private val containers = setOf("stack", "grid", "card", "section", "tabs")
    private val alias = mapOf("metric" to "stat", "gauge" to "meter", "progress" to "meter")
    private val known = containers + setOf("text", "stat", "meter", "notice", "tags", "pairs", "list", "sources", "image", "chart", "table", "timeline", "map", "weather", "audio", "device", "choices", "button", "form", "field", "board", "overlap")
    private val levels = setOf("info", "success", "warning", "error")
    private val colour = Regex("^#[0-9a-fA-F]{3,8}$")

    /**
     * Strict first; then the same text mended by [LenientJson]; then whatever part of the tree is sound (a bad child is dropped).
     * Null only when nothing at all can be drawn: the caller shows [UiFailed].
     */
    fun parse(info: String, src: String): UiBlock? {
        val body = src.trim()
        if (body.isEmpty() || body.length > MAX_CHARS) return null
        build(info, body, false, strictJson = true)?.let { return it }
        if (body.startsWith("<")) return build(info, body, true, strictJson = true)
        build(info, body, false, strictJson = false)?.let { return it }
        return build(info, body, true, strictJson = false)?.takeIf { it.root.kids.isNotEmpty() || it.root.tabs.isNotEmpty() }
    }

    /** What the chat shows for a `ui` block: the drawing, or a compact card when none can be made. */
    fun block(info: String, src: String): MdBlock = parse(info, src) ?: UiFailed(src.trim())

    private fun build(info: String, body: String, partial: Boolean, strictJson: Boolean): UiBlock? {
        return try {
            val tree = if (body.startsWith("<")) Tags(body).parseRoot() else if (strictJson) HJson.parseToJsonElement(body) else LenientJson.parse(body) ?: return null
            var count = 0
            fun node(e: JsonElement, depth: Int, inForm: Boolean): UiNode? {
                if (++count > MAX_NODES || depth > MAX_DEPTH) bad()
                if (e is JsonPrimitive && e.isString) return UiNode("text", JsonObject(mapOf("text" to e)))
                val o = e as? JsonObject ?: bad()
                checkColours(o)
                var t = (o["type"] as? JsonPrimitive)?.content ?: bad()
                t = alias[t] ?: t
                if (t !in known) return o["text"]?.let { UiNode("text", JsonObject(mapOf("text" to it))) }           // unknown: its text, children dropped
                val lv = o["level"]; if (lv != null && !(lv is JsonPrimitive && lv.content in levels)) { /* unknown level word: ignored */ }
                fun kids(key: String, form: Boolean = inForm): List<UiNode> {
                    val a = o[key] as? JsonArray ?: if (o[key] == null) JsonArray(emptyList()) else bad()
                    if (a.size > MAX_KIDS) bad()
                    return a.mapNotNull { if (partial) try { node(it, depth + 1, form) } catch (_: Bad) { null } else node(it, depth + 1, form) }
                }
                fun req(vararg k: String) { k.forEach { if ((o[it] as? JsonPrimitive)?.content.isNullOrEmpty()) bad() } }
                fun items(min: Int, max: Int): JsonArray { val a = o["items"] as? JsonArray ?: bad(); if (a.size !in min..max) bad(); return a }
                return when (t) {
                    "stack", "grid", "card" -> UiNode(t, o, kids("children"))
                    "section" -> { req("title"); UiNode(t, o, kids("children")) }
                    "tabs" -> {
                        val ts = o["tabs"] as? JsonArray ?: bad(); if (ts.size !in 2..5) bad()
                        UiNode(t, o, tabs = ts.map { tab ->
                            val to = tab as? JsonObject ?: bad(); checkColours(to)
                            val title = (to["title"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() } ?: bad()
                            val ch = to["children"] as? JsonArray ?: bad(); if (ch.size > MAX_KIDS) bad()
                            title to ch.mapNotNull { if (partial) try { node(it, depth + 1, inForm) } catch (_: Bad) { null } else node(it, depth + 1, inForm) }
                        })
                    }
                    "text" -> { req("text"); UiNode(t, o) }
                    "stat" -> { req("label", "value"); UiNode(t, o) }
                    "meter" -> { if (o["value"] == null || UiNode(t, o).n("value") == null) bad(); UiNode(t, o) }
                    "notice" -> { req("level", "text"); if ((o["level"] as JsonPrimitive).content !in levels) bad(); UiNode(t, o) }
                    "tags" -> { items(1, 40); UiNode(t, o) }
                    "list" -> { items(1, 40); UiNode(t, o) }
                    "pairs" -> { items(1, 40).forEach { val po = it as? JsonObject ?: bad(); if (po["label"] == null || po["value"] == null) bad() }; UiNode(t, o) }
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
                    "chart" -> { if (chartOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "table" -> { if (tableOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "timeline" -> { val a = o["events"] as? JsonArray ?: bad(); if (a.size !in 2..20) bad(); if (timelineOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "board" -> { val a = o["rows"] as? JsonArray ?: bad(); if (a.size !in 1..12) bad(); if (boardOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    "overlap" -> { if (overlapOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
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
                        val ch = kids("children", true); if (ch.isEmpty() || ch.any { it.type != "field" && it.type != "button" && it.type !in containers && it.type != "text" && it.type != "notice" }) bad()
                        UiNode(t, o, ch)
                    }
                    "field" -> { if (!inForm) bad(); if (fieldOf(UiNode(t, o)) == null) bad(); UiNode(t, o) }
                    else -> bad()
                }
            }
            val root = node(tree, 1, false) ?: return null
            var forms = 0
            fun walk(n: UiNode) { if (n.type == "form" && ++forms > 3) bad(); n.kids.forEach(::walk); n.tabs.forEach { it.second.forEach(::walk) } }
            walk(root)
            UiBlock(info.trim().ifEmpty { null }, root, partial = partial)
        } catch (_: Bad) { null } catch (_: Exception) { null }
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

    data class OverlapPerson(val name: String, val free: List<Pair<Int, Int>>)
    data class OverlapData(val title: String?, val start: Int, val end: Int, val people: List<OverlapPerson>)

    private val hhmmRx = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$")
    private fun hhmmMinutes(v: JsonElement?): Int? {
        val s = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val m = hhmmRx.matchEntire(s) ?: return null
        return m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
    }

    /** The overlap node: a window and 1..6 people, each with 0..6 free [start, end] HH:MM pairs inside the window. Times are minutes from midnight. */
    fun overlapOf(n: UiNode): OverlapData? {
        val rawTitle = n.s("title")
        if (rawTitle != null && (rawTitle.isBlank() || rawTitle.length > 80)) return null
        val title = rawTitle
        val win = n.p["window"] as? JsonObject ?: return null
        val start = hhmmMinutes(win["start"]) ?: return null
        val end = hhmmMinutes(win["end"]) ?: return null
        if (start >= end) return null
        val arr = n.arr("people") ?: return null
        if (arr.size !in 1..6) return null
        val people = arr.map { e ->
            val o = e as? JsonObject ?: return null
            val name = (o["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= 60 } ?: return null
            val freeArr = o["free"] as? JsonArray ?: return null
            if (freeArr.size > 6) return null
            val free = freeArr.map { pair ->
                val p = pair as? JsonArray ?: return null
                if (p.size != 2) return null
                val s = hhmmMinutes(p[0]) ?: return null
                val en = hhmmMinutes(p[1]) ?: return null
                if (s >= en || s < start || en > end) return null
                s to en
            }
            OverlapPerson(name, free)
        }
        return OverlapData(title, start, end, people)
    }

    fun chartOf(n: UiNode): MdBlock.Chart? {
        val kind = when (n.s("kind")) { "bar" -> ChartKind.Bar; "line" -> ChartKind.Line; else -> return null }
        val labels = n.arr("labels")?.map { (it as? JsonPrimitive)?.content ?: return null } ?: return null
        val series = n.arr("series")?.map { s ->
            val so = s as? JsonObject ?: return null; val vals = (so["values"] as? JsonArray)?.map { v -> ((v as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.doubleOrNull } ?: Double.NaN) } ?: return null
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

    fun tableOf(n: UiNode): MdBlock.Table? {
        val cols = n.arr("columns")?.map { (it as? JsonPrimitive)?.content ?: return null } ?: return null
        val rows = n.arr("rows")?.map { r -> (r as? JsonArray)?.map { (it as? JsonPrimitive)?.content ?: return null } ?: return null } ?: return null
        if (cols.isEmpty() || cols.size > 8 || rows.size > 60 || rows.any { it.size != cols.size }) return null
        fun cell(t: String) = listOf(Span(t))
        return MdBlock.Table(cols.map(::cell), rows.map { r -> r.map(::cell) }, cols.indices.map { c -> rows.isNotEmpty() && rows.all { Markdown.number(it[c]) != null } })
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
