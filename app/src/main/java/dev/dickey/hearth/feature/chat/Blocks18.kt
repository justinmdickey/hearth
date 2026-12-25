package dev.dickey.hearth.feature.chat

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** 1.8 blocks: the data each parser returns. A block that breaks a rule of the contract parses to null and is shown as code. */
data class ChoicesBlock(val question: String?, val options: List<String>, val index: Int = 0) : MdBlock
data class FormBlock(val title: String, val fields: List<FormField>, val submit: String, val index: Int = 0) : MdBlock
data class MapBlock(val kind: MapKind, val place: String?, val address: String?, val lat: Double?, val lng: Double?,
                    val from: String?, val to: String?, val fromLat: Double?, val fromLng: Double?, val toLat: Double?, val toLng: Double?,
                    val distance: String?, val duration: String?, val mode: String, val note: String?) : MdBlock
data class WeatherBlock(val place: String, val metric: Boolean, val updated: String?, val now: WeatherNow?, val hours: List<WeatherHour>, val days: List<WeatherDay>) : MdBlock
data class AudioBlock(val title: String, val src: String, val duration: String?) : MdBlock
data class DeviceBlock(val entity: String, val name: String?) : MdBlock
data class DetailsBlock(val summary: String, val body: String) : MdBlock
data class DiffBlock(val title: String?, val lines: List<DiffLine>) : MdBlock
data class TimelineBlock(val title: String?, val events: List<TimelineEvent>) : MdBlock
data class CompareBlock(val title: String?, val left: String, val right: String, val rows: List<Triple<String, String, String>>, val pick: Int?) : MdBlock
data class SourceItem(val title: String, val target: String, val note: String?) { val isFile get() = !target.startsWith("http") }
data class SourcesBlock(val items: List<SourceItem>) : MdBlock
data class StepsBlock(val title: String?, val steps: List<Pair<String, String?>>, val index: Int = 0) : MdBlock
data class GaugeBlock(val title: String?, val label: String, val value: Double, val unit: String, val min: Double, val max: Double, val threshold: Double?, val note: String?) : MdBlock
enum class BoardStatus { Deployed, Ready, Next }
data class BoardRow(val title: String, val detail: String?, val status: BoardStatus, val version: String?, val send: String?)
data class BoardBlock(val title: String?, val rows: List<BoardRow>, val footer: String?) : MdBlock

enum class MapKind { Place, Route }
enum class FormType { Text, Number, Date, Time, Choice, Multi, Toggle }
data class FormField(
    val name: String, val type: FormType, val label: String, val required: Boolean, val default: String?, val placeholder: String?,
    val min: Double?, val max: Double?, val step: Double?, val options: List<String>,
)
data class WeatherNow(val temp: Double, val cond: String, val feels: Double?, val wind: Double?, val humidity: Double?)
data class WeatherHour(val time: String, val temp: Double, val cond: String, val rain: Double?)
data class WeatherDay(val date: String, val min: Double, val max: Double, val cond: String, val amount: Double?)
enum class DiffKind { Add, Del, Hunk, Header, Context }
data class DiffLine(val kind: DiffKind, val text: String)
data class TimelineEvent(val whenText: String, val title: String, val detail: String?)

/** The pieces of one fenced block, as the contract's rule 0 reads them. */
data class Fence(val char: Char, val len: Int, val info: String)

object Blocks18 {
    private fun body(s: String) = s.lines().map { it.trim() }.filter { it.isNotEmpty() }

    // ---- choices ----

    fun choices(src: String): ChoicesBlock? {
        var question: String? = null; val options = ArrayList<String>()
        for (l in body(src)) {
            if (l == "-" || l.startsWith("- ")) {
                val label = l.removePrefix("-").trim()
                if (label.isEmpty() || label.length > 60 || options.any { it.equals(label, true) }) return null
                options += label
            } else {
                if (question != null || options.isNotEmpty() || l.length > 200) return null
                question = l
            }
        }
        return if (options.size in 2..4) ChoicesBlock(question, options) else null
    }

    /** Which option the person picked: the first user message after the block. null = no pick; [spoken] says whether they spoke at all. */
    sealed interface ChoiceState { data object Live : ChoiceState; data class Picked(val index: Int) : ChoiceState; data object Locked : ChoiceState }
    fun choiceState(options: List<String>, nextUser: String?): ChoiceState {
        if (nextUser == null) return ChoiceState.Live
        val i = options.indexOfFirst { it.equals(nextUser.trim(), true) }
        return if (i >= 0) ChoiceState.Picked(i) else ChoiceState.Locked
    }

    // ---- form ----

    private val fieldName = Regex("^[a-z][a-z0-9_]{0,31}$")
    private val dateRx = Regex("^\\d{4}-\\d{2}-\\d{2}$"); private val timeRx = Regex("^\\d{2}:\\d{2}$")
    private fun validDate(s: String) = dateRx.matches(s) && runCatching { LocalDate.parse(s) }.isSuccess
    private fun validTime(s: String) = timeRx.matches(s) && runCatching { LocalTime.parse(s) }.isSuccess
    private fun num(s: String): Double? = s.trim().takeIf { Regex("^-?\\d+(\\.\\d+)?$").matches(it) }?.toDoubleOrNull()
    private fun truthy(s: String): Boolean? = when (s.trim().lowercase()) { "on", "yes", "true" -> true; "off", "no", "false" -> false; else -> null }

    fun form(info: String, src: String): FormBlock? {
        val title = info.trim().ifEmpty { "Form" }; if (title.length > 80) return null
        val fields = ArrayList<FormField>(); var submit: String? = null
        for (l in body(src)) {
            if (submit != null) return null                                                   // submit: must be last
            if (l.startsWith("submit:", true)) { submit = l.substringAfter(':').trim(); if (submit.isEmpty() || submit.length > 30) return null; continue }
            fields += field(l) ?: return null
        }
        if (fields.isEmpty() || fields.size > 12 || fields.map { it.name }.toSet().size != fields.size) return null
        return FormBlock(title, fields, submit ?: "Submit")
    }

    private fun field(line: String): FormField? {
        val c = line.split('|').map { it.trim() }
        if (c.size < 3) return null
        val name = c[0]; if (!fieldName.matches(name)) return null
        val type = when (c[1].lowercase()) { "text" -> FormType.Text; "number" -> FormType.Number; "date" -> FormType.Date; "time" -> FormType.Time; "choice" -> FormType.Choice; "multi" -> FormType.Multi; "toggle" -> FormType.Toggle; else -> return null }
        val label = c[2]; if (label.isEmpty() || label.length > 60) return null
        var required = false; val kv = LinkedHashMap<String, String>()
        for (s in c.drop(3)) {
            if (s.equals("required", true)) { if (required || type == FormType.Toggle) return null; required = true; continue }
            val k = s.substringBefore('=', "").trim().lowercase(); if (k.isEmpty() || '=' !in s || k in kv) return null
            kv[k] = s.substringAfter('=').trim()
        }
        val allowed = when (type) {
            FormType.Text -> setOf("default", "placeholder"); FormType.Number -> setOf("default", "min", "max", "step")
            FormType.Date, FormType.Time -> setOf("default"); FormType.Choice, FormType.Multi -> setOf("default", "options"); FormType.Toggle -> setOf("default")
        }
        if (!kv.keys.all { it in allowed }) return null
        val options = kv["options"]?.split(',')?.map { it.trim() } ?: emptyList()
        if (type == FormType.Choice || type == FormType.Multi) {
            if (options.size !in 2..12 || options.any { it.isEmpty() || it.length > 40 } || options.map { it.lowercase() }.toSet().size != options.size) return null
        }
        val min = kv["min"]?.let { num(it) ?: return null }; val max = kv["max"]?.let { num(it) ?: return null }; val step = kv["step"]?.let { num(it)?.takeIf { s -> s > 0 } ?: return null }
        if (min != null && max != null && min > max) return null
        val placeholder = kv["placeholder"]?.also { if (it.length > 60) return null }
        var default = kv["default"]
        if (default != null) default = when (type) {
            FormType.Text -> default.takeIf { it.length <= 200 } ?: return null
            FormType.Number -> { val n = num(default) ?: return null; if ((min != null && n < min) || (max != null && n > max)) return null; default }
            FormType.Date -> default.takeIf { validDate(it) } ?: return null
            FormType.Time -> default.takeIf { validTime(it) } ?: return null
            FormType.Choice -> options.firstOrNull { it.equals(default, true) } ?: return null
            FormType.Multi -> default.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { d -> options.firstOrNull { it.equals(d, true) } ?: return null }.joinToString(",")
            FormType.Toggle -> (truthy(default) ?: return null).toString()
        }
        return FormField(name, type, label, required, default, placeholder, min, max, step, options)
    }

    /** What each field holds: text and number as typed, date, time, choice as its text, multi as its chosen labels, toggle as "true"/"false". */
    fun initialValues(b: FormBlock): Map<String, String> = b.fields.associate { f -> f.name to (f.default ?: if (f.type == FormType.Toggle) "false" else "") }

    fun multiOf(f: FormField, v: String): List<String> { val set = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet(); return f.options.filter { it in set } }

    /** Required fields all have a value. */
    fun canSubmit(b: FormBlock, v: Map<String, String>) = b.fields.all { f ->
        if (!f.required) true else when (f.type) {
            FormType.Multi -> multiOf(f, v[f.name].orEmpty()).isNotEmpty()
            FormType.Number -> numberValue(f, v[f.name].orEmpty()) != null
            else -> v[f.name].orEmpty().isNotBlank()
        }
    }

    /** A number as typed, if it is a number inside min and max. */
    fun numberValue(f: FormField, s: String): Double? {
        val n = s.trim().replace(',', '.').takeIf { it.isNotEmpty() }?.let { Regex("^-?\\d+(\\.\\d+)?$").takeIf { r -> r.matches(it) }?.let { _ -> it.toDoubleOrNull() } } ?: return null
        if ((f.min != null && n < f.min) || (f.max != null && n > f.max)) return null
        return n
    }

    fun plain(d: Double): String = java.math.BigDecimal(d.toString()).stripTrailingZeros().toPlainString().let { if (it == "-0") "0" else it }

    internal fun jstr(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) when {
            ch == '"' -> sb.append("\\\""); ch == '\\' -> sb.append("\\\\"); ch == '\n' -> sb.append("\\n"); ch == '\r' -> sb.append("\\r"); ch == '\t' -> sb.append("\\t")
            ch == '\b' -> sb.append("\\b"); ch == '\u000c' -> sb.append("\\f"); ch < ' ' -> sb.append("\\u%04x".format(ch.code)); else -> sb.append(ch)
        }
        return sb.append('"').toString()
    }

    /** The exact message the contract describes (readable lines, a blank line, one compact JSON fence). */
    fun formAnswer(b: FormBlock, id: String, v: Map<String, String>): String {
        val sb = StringBuilder(b.title).append(" submitted:\n")
        val json = StringBuilder("{\"hearth\":\"form\",\"id\":").append(jstr(id)).append(",\"title\":").append(jstr(b.title)).append(",\"values\":{")
        b.fields.forEachIndexed { i, f ->
            val raw = v[f.name].orEmpty()
            val display: String; val j: String
            when (f.type) {
                FormType.Text -> { val t = raw.trim(); display = t.replace(Regex("\\s*[\\r\\n]+\\s*"), " ").ifEmpty { "(blank)" }; j = jstr(t) }
                FormType.Number -> { val n = numberValue(f, raw); display = n?.let { plain(it) } ?: "(blank)"; j = n?.let { plain(it) } ?: "null" }
                FormType.Date, FormType.Time -> { val t = raw.trim(); display = t.ifEmpty { "(blank)" }; j = if (t.isEmpty()) "null" else jstr(t) }
                FormType.Choice -> { val t = f.options.firstOrNull { it == raw } ?: ""; display = t.ifEmpty { "(blank)" }; j = if (t.isEmpty()) "null" else jstr(t) }
                FormType.Multi -> { val l = multiOf(f, raw); display = if (l.isEmpty()) "none" else l.joinToString(", "); j = l.joinToString(",", "[", "]") { jstr(it) } }
                FormType.Toggle -> { val on = raw == "true"; display = if (on) "yes" else "no"; j = on.toString() }
            }
            sb.append("- ").append(f.label).append(": ").append(display).append('\n')
            if (i > 0) json.append(','); json.append(jstr(f.name)).append(':').append(j)
        }
        json.append("}}")
        return sb.append("\n```json\n").append(json).append("\n```").toString()
    }

    private val formJson = Regex("(?s)^(.*?)\\n*```json\\n(\\{\"hearth\":\"form\".*?\\})\\n```\\s*$")

    /** The readable part of a user message that ends in a form answer, and the block id inside it. null when it is not one. */
    fun splitFormAnswer(text: String): Pair<String, String>? {
        val m = formJson.matchEntire(text.trimEnd()) ?: return null
        val id = Regex("\"id\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(m.groupValues[2])?.groupValues?.get(1) ?: return null
        return m.groupValues[1].trimEnd() to id
    }

    /** The values a submitted form message carried, in the form's own value strings (see [initialValues]). */
    fun answerValues(b: FormBlock, text: String): Map<String, String>? {
        val m = formJson.matchEntire(text.trimEnd()) ?: return null
        val vals = (runCatching { dev.dickey.hearth.net.HJson.parseToJsonElement(m.groupValues[2]) }.getOrNull() as? kotlinx.serialization.json.JsonObject)?.get("values") as? kotlinx.serialization.json.JsonObject ?: return null
        return b.fields.associate { f ->
            val e = vals[f.name]
            f.name to when {
                e == null || e is kotlinx.serialization.json.JsonNull -> if (f.type == FormType.Toggle) "false" else ""
                e is kotlinx.serialization.json.JsonArray -> e.joinToString(",") { (it as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty() }
                else -> (e as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
            }
        }
    }

    // ---- map ----

    private val placeKeys = setOf("place", "address", "lat", "lng", "note")
    private val routeKeys = setOf("from", "to", "fromlat", "fromlng", "tolat", "tolng", "distance", "duration", "mode", "note")

    fun map(src: String): MapBlock? {
        val kv = LinkedHashMap<String, String>()
        for (l in body(src)) {
            val k = l.substringBefore(':', "").trim().lowercase(); if (':' !in l || k.isEmpty()) return null
            if (k !in placeKeys && k !in routeKeys || k in kv) return null
            kv[k] = l.substringAfter(':').trim()
        }
        val isPlace = "place" in kv; val isRoute = "from" in kv || "to" in kv
        if (isPlace == isRoute) return null
        if (isPlace && kv.keys.any { it !in placeKeys }) return null
        if (isRoute && (kv.keys.any { it !in routeKeys } || "from" !in kv || "to" !in kv)) return null
        for ((k, v) in kv) { val max = when (k) { "note" -> 200; "distance", "duration" -> 40; "lat", "lng", "fromlat", "fromlng", "tolat", "tolng", "mode" -> 40; else -> 120 }; if (v.isEmpty() || v.length > max) return null }
        fun coord(k: String, lim: Double): Double? = kv[k]?.let { s -> num(s)?.takeIf { abs(it) <= lim } ?: return@coord Double.NaN }
        fun pair(a: String, b: String): Pair<Double?, Double?>? {
            val x = coord(a, if (a.endsWith("lat")) 90.0 else 180.0); val y = coord(b, 180.0)
            if (x?.isNaN() == true || y?.isNaN() == true || (x == null) != (y == null)) return null
            return x to y
        }
        val pl = pair("lat", "lng") ?: return null; val pf = pair("fromlat", "fromlng") ?: return null; val pt = pair("tolat", "tolng") ?: return null
        val mode = kv["mode"]?.lowercase() ?: "drive"
        if (mode !in setOf("drive", "walk", "bike", "transit")) return null
        return MapBlock(if (isPlace) MapKind.Place else MapKind.Route, kv["place"], kv["address"], pl.first, pl.second, kv["from"], kv["to"], pf.first, pf.second, pt.first, pt.second, kv["distance"], kv["duration"], mode, kv["note"])
    }
    private fun abs(d: Double) = if (d < 0) -d else d

    /** The system intent target for a map card, as the contract spells it. */
    fun mapUri(b: MapBlock): String {
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        if (b.kind == MapKind.Place) {
            val name = b.place.orEmpty()
            return if (b.lat != null && b.lng != null) "geo:${plain(b.lat)},${plain(b.lng!!)}?q=${plain(b.lat)},${plain(b.lng)}(${enc(name)})"
            else "geo:0,0?q=" + enc(listOfNotNull(name, b.address).joinToString(", "))
        }
        val o = if (b.fromLat != null && b.fromLng != null) "${plain(b.fromLat)},${plain(b.fromLng!!)}" else b.from.orEmpty()
        val d = if (b.toLat != null && b.toLng != null) "${plain(b.toLat)},${plain(b.toLng)}" else b.to.orEmpty()
        val mode = when (b.mode) { "walk" -> "walking"; "bike" -> "bicycling"; "transit" -> "transit"; else -> "driving" }
        return "https://www.google.com/maps/dir/?api=1&origin=${enc(o)}&destination=${enc(d)}&travelmode=$mode"
    }

    // ---- weather ----

    val conditions = setOf("clear", "partly-cloudy", "cloudy", "fog", "drizzle", "rain", "snow", "showers", "thunderstorm")

    fun weather(src: String): WeatherBlock? {
        var place: String? = null; var metric: Boolean? = null; var updated: String? = null; var now: WeatherNow? = null
        val hours = ArrayList<WeatherHour>(); val days = ArrayList<WeatherDay>()
        for (l in body(src)) {
            val k = l.substringBefore(':', "").trim().lowercase(); val v = l.substringAfter(':', "").trim()
            when (k) {
                "place" -> { if (v.isEmpty() || v.length > 120) return null; place = v }
                "units" -> metric = when (v.replace(Regex("\\s+"), " ").lowercase()) { "f, mph, in" -> false; "c, km/h, mm" -> true; else -> return null }
                "updated" -> { runCatching { LocalDateTime.parse(v) }.getOrNull() ?: return null; updated = v }
                "now" -> if (now == null) {
                    val c = v.split('|').map { it.trim() }; if (c.size < 2) return null
                    var feels: Double? = null; var wind: Double? = null; var hum: Double? = null
                    for (x in c.drop(2)) {
                        val w = x.split(Regex("\\s+")); val n = w.getOrNull(1)?.let { num(it) } ?: return null
                        when (w[0].lowercase()) { "feels" -> feels = n; "wind" -> wind = n; "humidity" -> hum = n; else -> return null }
                    }
                    now = WeatherNow(num(c[0]) ?: return null, c[1].lowercase(), feels, wind, hum)
                }
                "hour" -> {
                    val c = v.split('|').map { it.trim() }; if (c.size !in 3..4) return null
                    runCatching { LocalDateTime.parse(c[0]) }.getOrNull() ?: return null
                    val rain = c.getOrNull(3)?.let { num(it)?.takeIf { r -> r in 0.0..100.0 } ?: return null }
                    hours += WeatherHour(c[0], num(c[1]) ?: return null, c[2].lowercase(), rain)
                }
                "day" -> {
                    val c = v.split('|').map { it.trim() }; if (c.size !in 4..5) return null
                    if (!validDate(c[0])) return null
                    val amt = c.getOrNull(4)?.let { num(it) ?: return null }
                    days += WeatherDay(c[0], num(c[1]) ?: return null, num(c[2]) ?: return null, c[3].lowercase(), amt)
                }
            }
        }
        if (place == null || metric == null || hours.size > 48 || days.size > 10) return null
        if (now == null && hours.size < 2 && days.isEmpty()) return null
        return WeatherBlock(place, metric, updated, now, hours, days)
    }

    // ---- audio ----

    private val audioExt = setOf("mp3", "wav", "ogg", "opus", "m4a", "aac", "flac")

    fun audio(src: String): AudioBlock? {
        val kv = LinkedHashMap<String, String>()
        for (l in body(src)) { val k = l.substringBefore(':', "").trim().lowercase(); if (':' !in l || k !in setOf("title", "src", "duration") || k in kv) return null; kv[k] = l.substringAfter(':').trim() }
        val s = kv["src"] ?: return null
        if (!s.startsWith("files/") || s.length <= 6 || '?' in s || '#' in s || ".." in s.split('/') || "://" in s || '\\' in s) return null
        if (s.substringAfterLast('.', "").lowercase() !in audioExt) return null
        val title = kv["title"]?.also { if (it.isEmpty() || it.length > 100) return null } ?: s.substringAfterLast('/')
        val dur = kv["duration"]?.also { if (!Regex("^(\\d+:)?[0-5]?\\d:[0-5]\\d$").matches(it)) return null }
        return AudioBlock(title, s, dur)
    }

    fun audioPath(src: String) = src.removePrefix("files/")

    // ---- device ----

    fun device(src: String): DeviceBlock? {
        val kv = LinkedHashMap<String, String>()
        for (l in body(src)) { val k = l.substringBefore(':', "").trim().lowercase(); if (':' !in l || k !in setOf("entity", "name") || k in kv) return null; kv[k] = l.substringAfter(':').trim() }
        val e = kv["entity"] ?: return null
        if (!Regex("^[a-z_]+\\.[a-z0-9_]+$").matches(e)) return null
        val name = kv["name"]?.also { if (it.isEmpty() || it.length > 60) return null }
        return DeviceBlock(e, name)
    }

    // ---- details, diff, timeline, compare, steps ----

    fun details(info: String, src: String): DetailsBlock? = if (src.isBlank()) null else DetailsBlock(info.trim().take(100).ifEmpty { "Details" }, src)

    fun diff(info: String, src: String): DiffBlock {
        val lines = src.lines().map { l ->
            val kind = when {
                l.startsWith("+++") || l.startsWith("---") || l.startsWith("diff ") || l.startsWith("index ") -> DiffKind.Header
                l.startsWith("@@") -> DiffKind.Hunk; l.startsWith("+") -> DiffKind.Add; l.startsWith("-") -> DiffKind.Del; else -> DiffKind.Context
            }
            DiffLine(kind, l)
        }
        return DiffBlock(info.trim().take(100).ifEmpty { null }, lines)
    }

    fun timeline(info: String, src: String): TimelineBlock? {
        val title = info.trim().ifEmpty { null }; if (title != null && title.length > 80) return null
        val ev = body(src).map { l ->
            val c = l.split('|').map { it.trim() }
            if (c.size !in 2..3 || c[0].isEmpty() || c[0].length > 30 || c[1].isEmpty() || c[1].length > 80 || (c.size == 3 && c[2].length > 200)) return null
            TimelineEvent(c[0], c[1], c.getOrNull(2)?.ifEmpty { null })
        }
        return if (ev.size in 2..20) TimelineBlock(title, ev) else null
    }

    fun compare(info: String, src: String): CompareBlock? {
        val title = info.trim().ifEmpty { null }; if (title != null && title.length > 80) return null
        val ls = body(src).toMutableList(); if (ls.isEmpty()) return null
        val h = ls.removeAt(0).split('|').map { it.trim() }
        if (h.size != 2 || h.any { it.isEmpty() || it.length > 40 }) return null
        var pickText: String? = null
        if (ls.lastOrNull()?.startsWith("pick:", true) == true) pickText = ls.removeAt(ls.lastIndex).substringAfter(':').trim()
        val rows = ls.map { l ->
            if (l.startsWith("pick:", true)) return null
            val c = l.split('|').map { it.trim() }
            if (c.size != 3 || c[0].isEmpty() || c[0].length > 40 || c[1].length > 80 || c[2].length > 80) return null
            Triple(c[0], c[1], c[2])
        }
        if (rows.size !in 2..15) return null
        val pick = pickText?.let { p -> when { p.equals(h[0], true) || p.equals("left", true) -> 0; p.equals(h[1], true) || p.equals("right", true) -> 1; else -> return null } }
        return CompareBlock(title, h[0], h[1], rows, pick)
    }

    /** `Title | https://link or files/path | optional note`, 1 to 12 lines. */
    fun sources(src: String): SourcesBlock? {
        val items = body(src).map { l ->
            val c = l.split('|').map { it.trim() }
            if (c.size !in 2..3 || c[0].isEmpty() || c[0].length > 100 || (c.getOrNull(2)?.length ?: 0) > 200) return null
            val t = c[1]
            val ok = (t.startsWith("https://") && t.length > 8 && ' ' !in t) || (t.startsWith("files/") && Markdown.safePath(t) != null)
            if (!ok) return null
            SourceItem(c[0], t, c.getOrNull(2)?.ifEmpty { null })
        }
        return if (items.size in 1..12) SourcesBlock(items) else null
    }

    // ---- work board ----

    /** One line per item: `title | detail | status [| extra]`. Deployed extra is the version, ready extra is what an older app sent on a tap (not drawn), next has none. */
    fun board(info: String, src: String): BoardBlock? {
        val title = info.trim().ifEmpty { null }; if (title != null && title.length > 80) return null
        val rows = ArrayList<BoardRow>(); var footer: String? = null
        for (l in body(src)) {
            if (l.startsWith("footer:", true)) {
                if (footer != null) return null
                val f = l.substringAfter(':').trim(); if (f.isEmpty() || f.length > 160) return null
                footer = f; continue
            }
            val c = l.split('|').map { it.trim() }
            if (c.size !in 3..4 || c[0].isEmpty() || c[0].length > 80 || c[1].length > 200 || (c.size == 4 && c[3].length > 120)) return null
            val status = when (c[2].lowercase()) { "deployed" -> BoardStatus.Deployed; "ready" -> BoardStatus.Ready; "next" -> BoardStatus.Next; else -> return null }
            if (status == BoardStatus.Next && c.size > 3) return null
            val extra = c.getOrNull(3)?.ifEmpty { null }
            rows += BoardRow(c[0], c[1].ifEmpty { null }, status, if (status == BoardStatus.Deployed) extra else null, if (status == BoardStatus.Ready) extra else null)
        }
        if (rows.isEmpty() || rows.size > 12) return null
        return BoardBlock(title, rows, footer)
    }

    // ---- gauge ----

    private val gaugeKeys = setOf("label", "value", "unit", "min", "max", "threshold", "note")

    /** A value against a limit, with an optional threshold tick. Anything off-shape returns null and shows as code. */
    fun gauge(info: String, src: String): GaugeBlock? {
        val title = info.trim().ifEmpty { null }; if (title != null && title.length > 80) return null
        val kv = LinkedHashMap<String, String>()
        for (l in body(src)) {
            val k = l.substringBefore(':', "").trim().lowercase()
            if (':' !in l || k.isEmpty() || k !in gaugeKeys || k in kv) return null
            kv[k] = l.substringAfter(':').trim()
        }
        val value = num(kv["value"] ?: return null) ?: return null
        val min = kv["min"]?.let { num(it) ?: return null } ?: 0.0
        val max = kv["max"]?.let { num(it) ?: return null } ?: 100.0
        if (max <= min) return null
        val threshold = kv["threshold"]?.let { num(it) ?: return null }
        val label = kv["label"]?.also { if (it.isEmpty() || it.length > 60) return null } ?: (title ?: "Value")
        val unit = kv["unit"]?.also { if (it.length > 12) return null } ?: ""
        val note = kv["note"]?.also { if (it.isEmpty() || it.length > 200) return null }
        return GaugeBlock(title, label, value, unit, min, max, threshold, note)
    }

    /** How full the bar is, 0 to 1, clamped. */
    fun gaugeFill(b: GaugeBlock): Float = (((b.value - b.min) / (b.max - b.min)).coerceIn(0.0, 1.0)).toFloat()

    /** Where the threshold tick sits on the bar, 0 to 1, clamped. null when no threshold is set. */
    fun gaugeMark(b: GaugeBlock): Float? = b.threshold?.let { (((it - b.min) / (b.max - b.min)).coerceIn(0.0, 1.0)).toFloat() }

    /** True when a threshold is set and the value passed it. */
    fun gaugeOver(b: GaugeBlock) = b.threshold != null && b.value > b.threshold

    fun steps(info: String, src: String): StepsBlock? {
        val title = info.trim().ifEmpty { null }; if (title != null && title.length > 80) return null
        // Written as a JSON object with items (the shape of a list part) instead of numbered lines: the same steps.
        if (src.trimStart().startsWith("{")) {
            val o = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(src) as? kotlinx.serialization.json.JsonObject }.getOrNull() ?: return null
            fun word(v: kotlinx.serialization.json.JsonElement?) = (v as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            val head = title ?: word(o["title"])?.ifEmpty { null }; if (head != null && head.length > 80) return null
            val items = (o["items"] as? kotlinx.serialization.json.JsonArray ?: return null).map { i ->
                val t = word(i) ?: word((i as? kotlinx.serialization.json.JsonObject)?.get("text")) ?: return null
                val d = word((i as? kotlinx.serialization.json.JsonObject)?.get("detail"))?.ifEmpty { null }
                if (t.isEmpty() || t.length > 80 || (d != null && d.length > 300)) return null
                t to d
            }
            return if (items.size in 2..20) StepsBlock(head, items) else null
        }
        var n = 0
        val steps = body(src).map { l ->
            val m = Regex("^(\\d+)[.)]\\s+(.*)$").matchEntire(l) ?: return null
            if (m.groupValues[1].toInt() != ++n) return null
            val c = m.groupValues[2].split('|').map { it.trim() }
            if (c.size > 2 || c[0].isEmpty() || c[0].length > 80 || (c.size == 2 && c[1].length > 300)) return null
            c[0] to c.getOrNull(1)?.ifEmpty { null }
        }
        return if (steps.size in 2..20) StepsBlock(title, steps) else null
    }
}
