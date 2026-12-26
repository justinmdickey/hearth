package dev.dickey.hearth.feature.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow

/**
 * The newer parts of a `ui` block, as the server reads them (`hearth-blocks.ts`) and the desktop app too (`rich_pieces.rs`):
 * values a person sets (`slider`, `pick`, `toggle`) with `{formulas}` that follow them, lists to tick or reveal, a `timer`,
 * a described drawing (`draw`), items on a scale (`lanes`), small marks beside words and a big figure.
 *
 * Everything here is plain reading and arithmetic: other spellings are read as the part they mean, a formula is a small
 * recursive-descent calculation (nothing is ever run), and whatever cannot be read falls back to words in [Ui18].
 */
object UiPieces {
    val tones = listOf("plain", "muted", "accent", "good", "warn", "bad", "info")
    val shapes = listOf("rect", "circle", "line", "path", "label")
    val icons = listOf("check", "cross", "star", "heart", "warn", "info", "up", "down", "right", "left", "sun", "moon", "cloud", "rain", "snow", "bolt", "leaf", "clock", "flag", "home", "plane", "phone", "music", "tool", "cup", "mail", "gear", "ball")
    private val colorTones = mapOf("green" to "good", "red" to "bad", "yellow" to "warn", "orange" to "warn", "amber" to "warn", "blue" to "info", "cyan" to "info", "teal" to "info", "purple" to "accent", "violet" to "accent", "pink" to "accent", "gray" to "muted", "grey" to "muted", "brown" to "muted", "black" to "plain", "white" to "plain", "success" to "good", "warning" to "warn", "error" to "bad", "danger" to "bad", "neutral" to "plain", "primary" to "accent", "secondary" to "muted")
    private val partAliases: Map<String, String> = listOf("week", "schedule", "gantt", "calendar", "lane", "tracks", "swimlane", "swimlanes", "agenda").associateWith { "lanes" } +
        mapOf("gauge" to "meter", "progress" to "meter", "metric" to "stat", "range" to "slider", "select" to "pick", "dropdown" to "pick", "picker" to "pick", "segmented" to "pick", "switch" to "toggle", "checkbox" to "toggle", "countdown" to "timer", "canvas" to "draw", "drawing" to "draw", "diagram" to "draw", "svg" to "draw")
    private val iconAliases = mapOf("tick" to "check", "done" to "check", "yes" to "check", "ok" to "check", "x" to "cross", "no" to "cross", "close" to "cross", "warning" to "warn", "alert" to "warn", "caution" to "warn", "arrow_up" to "up", "arrow_down" to "down", "arrow_right" to "right", "arrow_left" to "left", "sunny" to "sun", "night" to "moon", "cloudy" to "cloud", "rainy" to "rain", "umbrella" to "rain", "lightning" to "bolt", "energy" to "bolt", "zap" to "bolt", "plant" to "leaf", "time" to "clock", "timer" to "clock", "pin" to "flag", "location" to "flag", "house" to "home", "flight" to "plane", "travel" to "plane", "call" to "phone", "note" to "music", "wrench" to "tool", "tools" to "tool", "coffee" to "cup", "drink" to "cup", "email" to "mail", "settings" to "gear", "sport" to "ball", "favorite" to "heart", "love" to "heart")
    private val shapeAliases = mapOf("curve" to "path", "spline" to "path", "rectangle" to "rect", "box" to "rect", "square" to "rect", "ellipse" to "circle", "dot" to "circle", "arc" to "circle", "arrow" to "line", "polyline" to "path", "polygon" to "path", "text" to "label")
    private val sides = mapOf("east" to "right", "west" to "left", "north" to "top", "south" to "bottom", "up" to "top", "down" to "bottom", "above" to "top", "below" to "bottom")
    private val markKeys = listOf("bar", "ring", "dots", "icon", "tone", "progress", "percent", "rating", "stars", "color", "colour", "level")
    private val varName = Regex("^[A-Za-z][A-Za-z0-9_]{0,31}$")
    private val formula = Regex("\\{([^{}]{1,400})\\}")
    private val word = Regex("[A-Za-z][A-Za-z0-9_]*")

    // ---- JSON as the server's language sees it

    fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
    fun num(e: JsonElement?): Double? = (e as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull && it.booleanOrNull == null }?.doubleOrNull?.takeIf { it.isFinite() }
    private fun bool(e: JsonElement?): Boolean? = (e as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.booleanOrNull
    private fun J(s: String): JsonElement = JsonPrimitive(s)
    private fun J(d: Double): JsonElement = JsonPrimitive(d)
    /** Two written values that are the same value: `5` and `5.0`, or the same words. */
    private fun same(a: JsonElement?, b: JsonElement?): Boolean {
        if (a == null || b == null) return false
        val x = num(a); val y = num(b)
        if (x != null || y != null) return x != null && y != null && x == y
        return a == b
    }
    /** A value as words: a whole number without a point. */
    private fun words(e: JsonElement?): String = when {
        e == null -> "undefined"
        num(e) != null -> plain(num(e)!!)
        e is JsonPrimitive -> e.content
        else -> ""
    }
    private fun plain(d: Double): String = if (d == floor(d) && abs(d) < 1e15) d.toLong().toString() else d.toString()

    // ---- formulas

    private val funcs: Map<String, IntRange> = listOf("sqrt", "cbrt", "abs", "floor", "ceil", "trunc", "exp", "ln", "log2", "log10", "sin", "cos", "tan", "asin", "acos", "atan").associateWith { 1..1 } +
        mapOf("log" to 1..2, "pow" to 2..2, "min" to 1..31, "max" to 1..31, "sum" to 1..31, "avg" to 1..31, "round" to 1..2, "mod" to 2..2)

    private class No : Exception()

    private fun roundHalfAway(x: Double, digits: Double): Double {
        if (digits != floor(digits) || digits < 0 || digits > 10) return Double.NaN
        if (!x.isFinite()) return x
        val r = java.math.BigDecimal(abs(x).toString()).setScale(digits.toInt(), java.math.RoundingMode.HALF_UP).toDouble()
        return if (x < 0) -r else r
    }

    private fun call(name: String, a: List<Double>): Double = when (name) {
        "sqrt" -> kotlin.math.sqrt(a[0]); "cbrt" -> Math.cbrt(a[0]); "abs" -> abs(a[0]); "floor" -> floor(a[0]); "ceil" -> kotlin.math.ceil(a[0]); "trunc" -> kotlin.math.truncate(a[0])
        "exp" -> kotlin.math.exp(a[0]); "ln" -> kotlin.math.ln(a[0]); "log2" -> kotlin.math.log2(a[0]); "log10" -> kotlin.math.log10(a[0])
        "sin" -> kotlin.math.sin(a[0]); "cos" -> kotlin.math.cos(a[0]); "tan" -> kotlin.math.tan(a[0]); "asin" -> kotlin.math.asin(a[0]); "acos" -> kotlin.math.acos(a[0]); "atan" -> kotlin.math.atan(a[0])
        "log" -> if (a.size == 1) kotlin.math.log10(a[0]) else kotlin.math.ln(a[0]) / kotlin.math.ln(a[1])
        "pow" -> a[0].pow(a[1])
        "min" -> a.fold(Double.POSITIVE_INFINITY) { x, y -> if (x.isNaN() || y.isNaN()) Double.NaN else minOf(x, y) }
        "max" -> a.fold(Double.NEGATIVE_INFINITY) { x, y -> if (x.isNaN() || y.isNaN()) Double.NaN else maxOf(x, y) }
        "sum" -> a.fold(0.0) { x, y -> x + y }
        "avg" -> a.fold(0.0) { x, y -> x + y } / a.size
        "round" -> roundHalfAway(a[0], if (a.size == 1) 0.0 else a[1])
        "mod" -> if (a[1] == 0.0) Double.NaN else a[0] - a[1] * floor(a[0] / a[1])
        else -> throw No()
    }

    private sealed interface Tok { data class N(val v: Double) : Tok; data class Id(val v: String) : Tok; data class Op(val v: Char) : Tok }

    private fun tokens(s: String): List<Tok>? {
        val out = ArrayList<Tok>(); var i = 0
        fun digit(k: Int) = k < s.length && s[k] in '0'..'9'
        while (i < s.length) {
            val ch = s[i]
            if (ch.isWhitespace()) { i++; continue }
            if (digit(i) || (ch == '.' && digit(i + 1))) {
                val st = i
                if (digit(i)) { while (digit(i)) i++; if (i < s.length && s[i] == '.') { i++; while (digit(i)) i++ } } else { i++; while (digit(i)) i++ }
                if (i < s.length && (s[i] == 'e' || s[i] == 'E')) { var j = i + 1; if (j < s.length && (s[j] == '+' || s[j] == '-')) j++; if (digit(j)) { while (digit(j)) j++; i = j } }
                out += Tok.N(s.substring(st, i).toDoubleOrNull() ?: return null); continue
            }
            if (ch in 'A'..'Z' || ch in 'a'..'z') { val st = i; while (i < s.length && (s[i] in 'A'..'Z' || s[i] in 'a'..'z' || s[i] in '0'..'9' || s[i] == '_')) i++; out += Tok.Id(s.substring(st, i)); continue }
            if (ch in "+-*/%^(),") { out += Tok.Op(ch); i++; continue }
            return null
        }
        return out
    }

    private fun eval(expr: String, vars: Map<String, Double>): Double? {
        if (expr.length > 400) return null
        val toks = tokens(expr) ?: return null
        var p = 0; var depth = 0
        fun isOp(c: Char): Boolean { val t = toks.getOrNull(p); return t is Tok.Op && t.v == c }
        fun enter() { if (++depth > 20) throw No() }
        lateinit var additive: () -> Double
        lateinit var unary: () -> Double
        fun primary(): Double {
            val t = toks.getOrNull(p++) ?: throw No()
            if (t is Tok.N) return t.v
            if (t is Tok.Op) { if (t.v != '(') throw No(); enter(); val v = additive(); depth--; if (!isOp(')')) throw No(); p++; return v }
            val name = (t as Tok.Id).v
            // A name followed by a bracket is the function, also when a control has that name.
            if (isOp('(') && name in funcs) {
                p++
                val args = ArrayList<Double>()
                enter()
                if (!isOp(')')) while (true) { args += additive(); if (isOp(',')) { p++; continue }; break }
                depth--
                if (!isOp(')')) throw No()
                p++
                if (args.size !in funcs.getValue(name)) throw No()
                return call(name, args)
            }
            vars[name]?.let { return it }
            return when (name) { "pi" -> Math.PI; "e" -> Math.E; else -> throw No() }
        }
        unary = {
            enter()
            try {
                if (isOp('-')) { p++; -unary() } else if (isOp('+')) { p++; unary() } else { val b = primary(); if (isOp('^')) { p++; b.pow(unary()) } else b }
            } finally { depth-- }
        }
        fun multiplicative(): Double {
            var v = unary()
            while (true) { if (isOp('*')) { p++; v *= unary() } else if (isOp('/')) { p++; v /= unary() } else if (isOp('%')) { p++; v %= unary() } else return v }
        }
        additive = {
            var v = multiplicative()
            while (true) { if (isOp('+')) { p++; v += multiplicative() } else if (isOp('-')) { p++; v -= multiplicative() } else break }
            v
        }
        return try { val v = additive(); if (p != toks.size || !v.isFinite()) null else v } catch (_: No) { null }
    }

    private val mathDot = Regex("\\bMath\\s*\\.\\s*")
    private val bigPi = Regex("\\bPI\\b")
    private val toLocale = Regex("\\.\\s*toLocaleString\\s*\\(\\s*\\)")
    private val toFixed = Regex("\\.\\s*toFixed\\s*\\(\\s*(\\d?)\\s*\\)")
    private fun wordChar(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_'

    /** A formula as the calc language reads it: `Math.pow(a, b)`, `a ** b`, `(x).toFixed(1)`, `Math.PI`, `x.toLocaleString()` each have one plain meaning. */
    fun expr(src: String): String {
        var e = src.replace(mathDot, "").replace("**", "^").replace(bigPi, "pi").replace(toLocale, "")
        repeat(8) {
            val m = toFixed.find(e) ?: return e
            val at = m.range.first
            var start = at
            if (start > 0 && e[start - 1] == ')') {
                var depth = 0
                start = at - 1
                while (start >= 0) { if (e[start] == ')') depth++ else if (e[start] == '(' && --depth == 0) break; start-- }
                if (start < 0) return e
                while (start > 0 && wordChar(e[start - 1])) start--
            } else { while (start > 0 && (wordChar(e[start - 1]) || e[start - 1] == '.')) start-- }
            if (start == at) return e
            e = e.substring(0, start) + "round(" + e.substring(start, at) + ", " + m.groupValues[1].ifEmpty { "0" } + ")" + e.substring(m.range.last + 1)
        }
        return e
    }

    /** What a formula comes to with these values; null when it cannot be worked out. */
    fun calc(src: String, vars: Map<String, Double>): Double? = eval(expr(src), vars)

    /** A formula whose closing brace was forgotten ("{round(a * b, 2)") gets it back, when it is the last thing in its text and its brackets are even. */
    fun braces(v: JsonElement, depth: Int = 0): JsonElement {
        if (depth > 14) return v
        str(v)?.let { s ->
            val i = s.lastIndexOf('{')
            if (i < 0 || s.indexOf('}', i) >= 0) return v
            val tail = s.substring(i + 1).trimEnd()
            if (tail.isEmpty() || tail.length > 400) return v
            var d = 0
            for (ch in tail) { if (ch == '(') d++ else if (ch == ')' && --d < 0) return v }
            val first = tail.first(); val last = tail.last()
            val ok = d == 0 && (wordChar(first) || first == '(' || first == '.' || first.isWhitespace() || first == '-') && (wordChar(last) || last == ')') && tail.any { it in "-+*/^(" }
            return if (ok) J(s.trimEnd() + "}") else v
        }
        if (v is JsonArray) return JsonArray(v.map { braces(it, depth + 1) })
        if (v is JsonObject) return JsonObject(v.mapValuesTo(LinkedHashMap()) { braces(it.value, depth + 1) })
        return v
    }

    /** 1234.5 -> "1,234.5", 3 -> "3": at most two decimals. */
    fun number(v: Double): String {
        val r = roundHalfAway(v, 2.0)
        val fixed = java.math.BigDecimal(abs(r).toString()).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
        val whole = fixed.substringBefore('.'); val frac = fixed.substringAfter('.', "").trimEnd('0')
        val grouped = whole.reversed().chunked(3).joinToString(",").reversed()
        return (if (r < 0) "-" else "") + grouped + if (frac.isEmpty()) "" else ".$frac"
    }

    private val thousands = Regex("(\\d),(?=\\d{3})")
    private val firstNumber = Regex("-?\\d+(?:\\.\\d+)?")
    /** The number an option of a pick stands for: itself, or the first number written in it ("15 years", "18%"), else its place in the list from 1. */
    fun option(v: JsonElement?, i: Int): Double {
        num(v)?.let { return it }
        val m = str(v)?.let { firstNumber.find(it.replace(thousands, "$1")) }
        return m?.value?.toDoubleOrNull() ?: (i + 1).toDouble()
    }

    private val oneFormula = Regex("^\\{[^{}]*\\}$")
    /** A number, or text that is one formula (`{rate / 12}`, braces optional). Null: cannot be worked out. */
    fun value(v: JsonElement?, vars: Map<String, Double>): Double? {
        if (v is JsonPrimitive && !v.isString) return num(v)
        val s = str(v) ?: return null
        val t = (str(braces(J(s))) ?: s).trim()
        return calc(if (oneFormula.matches(t)) t.substring(1, t.length - 1) else t, vars)
    }

    private val roundHead = Regex("^round\\s*\\(")
    private val oneToNine = Regex("^[1-9]$")
    /**
     * What a named figure hands on to the formulas that use it: its value before it was rounded for showing. A value
     * that is one `round(x, n)` with n of 1 or more is x; anything else (also a rounding to whole things) is itself.
     */
    fun exact(v: JsonElement?): JsonElement? {
        val s = str(v) ?: return v
        var t = (str(braces(J(s))) ?: s).trim()
        if (oneFormula.matches(t)) t = t.substring(1, t.length - 1).trim()
        val m = roundHead.find(t) ?: return v
        if (!t.endsWith(")")) return v
        var depth = 0; var comma = -1
        for (i in m.value.length - 1 until t.length) {
            when (t[i]) {
                '(' -> depth++
                ')' -> { depth--; if (depth == 0 && i != t.length - 1) return v }
                ',' -> if (depth == 1) comma = i
            }
        }
        if (depth != 0 || comma < 0 || !oneToNine.matches(t.substring(comma + 1, t.length - 1).trim())) return v
        return J("{" + t.substring(m.value.length, comma) + "}")
    }

    /**
     * Text with every `{formula}` replaced by its number. One that cannot be worked out becomes a dash, never a 0 or a blank.
     * Without set values braces are plain words, except a formula of numbers ("{2890 - 35}"), which is worked out all the same.
     */
    fun fill(text: String, vars: Map<String, Double>): String {
        if (!text.contains('{')) return text
        if (vars.isEmpty()) return formula.replace(text) { m -> m.groupValues[1].takeIf { f -> f.any(Char::isDigit) }?.let { calc(it, vars) }?.let(::number) ?: m.value }
        return formula.replace(text) { m -> calc(m.groupValues[1], vars)?.let(::number) ?: "\u2014" }
    }

    /** A figure (the value of a stat or of a pair): a formula in it is always worked out, or a dash; it is never shown as it was written. A money sign written behind the number goes in front ([moneyFront]). */
    fun figure(text: String, vars: Map<String, Double>): String {
        if (!text.contains('{')) return moneyFront(text)
        return moneyFront(formula.replace(text) { m -> calc(m.groupValues[1], vars)?.let(::number) ?: "\u2014" })
    }

    /** Every name used inside a `{formula}` anywhere in the block. */
    fun namesUsed(root: JsonElement): Set<String> {
        val out = HashSet<String>()
        fun walk(v: JsonElement, depth: Int) {
            if (depth > 12) return
            str(v)?.let { s -> formula.findAll(s).forEach { m -> word.findAll(m.groupValues[1]).forEach { out += it.value } }; return }
            if (v is JsonArray) v.forEach { walk(it, depth + 1) }
            if (v is JsonObject) v.values.forEach { walk(it, depth + 1) }
        }
        walk(root, 0)
        return out
    }

    /**
     * The values of a block by name, in reading order: controls, then any stat or meter that carries a name.
     * [set] holds what the person has set since; a name not in it has its first value.
     */
    fun vars(root: JsonElement, set: Map<String, Double> = emptyMap()): Map<String, Double> {
        val vars = LinkedHashMap<String, Double>()
        fun walk(v: JsonElement, d: Int) {
            if (v !is JsonObject || d > 12) return
            val o = normPart(v)
            val name = str(o["name"])?.takeIf { varName.matches(it) }
            if (name != null) when (str(o["type"])) {
                "slider" -> (set[name] ?: num(o["value"]) ?: num(o["min"]))?.let { vars[name] = it }
                "toggle" -> vars[name] = set[name] ?: if (bool(o["value"]) == true) 1.0 else 0.0
                "pick" -> (o["options"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { opts ->
                    val i = maxOf(0, opts.indexOfFirst { same(it, o["value"]) })
                    vars[name] = set[name] ?: option(opts[i], i)
                }
                // Money is handed on as shown (the rounded amount is what is paid); any other figure before its rounding.
                "stat", "meter" -> value(if (money(str(o["unit"]))) o["value"] else exact(o["value"]), vars)?.let { vars[name] = it }
            }
            (v["children"] as? JsonArray)?.forEach { walk(it, d + 1) }
            (v["tabs"] as? JsonArray)?.forEach { walk(it, d + 1) }
        }
        walk(root, 0)
        return vars
    }

    // ---- other spellings

    private fun toneWord(v: JsonElement?): String? {
        val s = str(v) ?: return null
        var w = s.lowercase()
        for (pre in listOf("light", "dark")) if (w.startsWith(pre)) { w = w.removePrefix(pre); if (w.startsWith(" ") || w.startsWith("-")) w = w.substring(1); break }
        return if (w in tones) w else colorTones[w] ?: "plain"
    }

    private fun pickKey(o: MutableMap<String, JsonElement>, to: String, from: List<String>) {
        if (to in o) return
        for (k in from) if (k in o) { o[to] = o.getValue(k); o.remove(k); return }
    }

    private val spaces = Regex("[ -]+")

    /** A mark beside words: `bar` or `ring` (0 to 100), `dots` filled `of` so many, an `icon` by name, in a `tone`. The same object back when it carries none. */
    fun normMark(raw: JsonObject): JsonObject {
        if (markKeys.none { it in raw }) return raw
        val o = LinkedHashMap(raw)
        pickKey(o, "bar", listOf("progress", "percent")); pickKey(o, "dots", listOf("rating", "stars")); pickKey(o, "of", listOf("outOf", "out_of", "max")); pickKey(o, "tone", listOf("color", "colour", "level"))
        if ("tone" in o) o["tone"] = J(toneWord(o["tone"]) ?: "plain")
        str(o["icon"])?.let { s -> val w = s.lowercase().replace(spaces, "_"); val k = if (w in icons) w else iconAliases[w]; if (k == null) o.remove("icon") else o["icon"] = J(k) }
        return JsonObject(o)
    }

    private fun cellOf(c: JsonObject): JsonObject {
        val out = LinkedHashMap(normMark(c))
        pickKey(out, "text", listOf("value", "label"))
        num(out["text"])?.let { out["text"] = J(plain(it)) }
        return withSpark(JsonObject(out), "text")
    }

    private const val SPARK = 60
    private val sparkCuts = Regex("[|,;\\s]+")

    /** The course of a value as a small line: 2 to 60 numbers, oldest first, null where one is missing. Null: that is no line. */
    private fun sparkOf(v: JsonElement?): JsonArray? {
        val list: List<JsonElement> = v as? JsonArray ?: str(v)?.split(sparkCuts)?.filter { it.isNotEmpty() }?.map(::J) ?: return null
        val all = list.map { x -> if (num(x) != null) x else str(x)?.trim()?.takeIf(numeric::matches)?.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: JsonNull }
        if (all.count { it !is JsonNull } < 2) return null
        // More than a small line can show are thinned out evenly; the first and the newest stay.
        return JsonArray(if (all.size <= SPARK) all else List(SPARK) { i -> all[(i.toLong() * (all.size - 1) / (SPARK - 1)).toInt()] })
    }

    /** A stat, pair, item or cell with its `spark` read: one that is no line is left out, and its newest number stands in [to] when no words do. */
    private fun withSpark(o: JsonObject, to: String?): JsonObject {
        if ("spark" !in o && "sparkline" !in o) return o
        val out = LinkedHashMap(o); val line = sparkOf(out["spark"]?.takeIf { it !is JsonNull } ?: out["sparkline"]); out.remove("sparkline"); out.remove("spark")
        if (line == null) return JsonObject(out)
        out["spark"] = line
        if (to != null && (out[to] == null || out[to] is JsonNull)) { val last = line.mapNotNull(::num).last(); out[to] = J(if (abs(last) < 1) UiTrim.numberWords(last) else number(last)) }
        return JsonObject(out)
    }

    /** The numbers of a small line, null where one is missing. */
    fun spark(o: JsonObject): List<Double?>? = (o["spark"] as? JsonArray)?.map(::num)

    /** The points of a small line in a box of 1 by 1, in runs without a gap: a level course lies in the middle. */
    fun sparkRuns(values: List<Double?>): List<List<Pair<Float, Float>>> {
        val seen = values.filterNotNull(); if (seen.size < 2) return emptyList()
        val lo = seen.min(); val span = seen.max() - lo
        val runs = ArrayList<MutableList<Pair<Float, Float>>>(); var open = false
        values.forEachIndexed { i, v ->
            if (v == null) { open = false; return@forEachIndexed }
            if (!open) { runs += ArrayList<Pair<Float, Float>>(); open = true }
            runs.last() += (i / (values.size - 1f)) to (if (span > 0) (1 - (v - lo) / span).toFloat() else 0.5f)
        }
        return runs
    }

    /** A stat that counts down: `until` is the moment, and `value` the same moment in words, for wherever nothing can count. */
    private fun withUntil(o: JsonObject): JsonObject {
        if ("until" !in o) return o
        val out = LinkedHashMap(o); val until = str(out.remove("until")); val words = UiTime.words(until) ?: return JsonObject(out)
        out.remove("unit"); out["until"] = J(until!!.trim()); out["value"] = J(words)
        return JsonObject(out)
    }

    /** A timer that names a moment instead of a length is a stat that counts down to it. */
    private fun countsDown(raw: JsonObject): JsonObject? {
        if (listOf("seconds", "minutes", "duration", "time", "length").any { it in raw }) return null
        val o = LinkedHashMap(raw); o["type"] = J("stat")
        pickKey(o, "until", listOf("to", "target", "date", "at", "deadline", "ends", "end")); pickKey(o, "label", listOf("title", "name", "text"))
        if (UiTime.words(str(o["until"])) == null) return null
        if (o["label"] == null) o["label"] = J("Time left")
        return withUntil(JsonObject(o))
    }

    private val numeric = Regex("^-?\\d+(\\.\\d+)?$")
    private val shareText = Regex("^\\s*\\d+(\\.\\d+)?\\s*%?\\s*$")
    private val leadingNumber = Regex("^\\s*\\d+(\\.\\d+)?")
    private val noFill = Regex("^(none|transparent)$", RegexOption.IGNORE_CASE)

    // What may stand behind the last column of a table row and still be a mark: a tone by its own name, or an icon that is plainly a mark.
    private val tailTones = tones + listOf("success", "warning", "error", "danger", "neutral", "primary", "secondary")
    private val tailIcons = mapOf("check" to "check", "tick" to "check", "cross" to "cross")
    private val tailPairs = Regex("^\\s*(?:(?:tone|icon)\\s*[=:]\\s*[A-Za-z_-]+[\\s,;]*)+$")
    private val tailCuts = Regex("[\\s,;=:]+")
    private fun blank(c: JsonElement?): Boolean = c == null || c is JsonNull || str(c)?.isBlank() == true
    /** A written value in words, as the server writes it: text, a number or yes/no. */
    private fun said(c: JsonElement): String = str(c)?.trim() ?: num(c)?.let(::plain) ?: (c as? JsonPrimitive)?.content ?: ""

    /**
     * Cells that are no values but a mark for the row: "good", "cross", "tone","good", "bar",35, "icon=check tone=good" or
     * { tone }. The mark (empty when there is nothing to it: blanks, or the word "text", the name of the key). Null: one of them is a value.
     */
    private fun tailMark(cells: List<JsonElement>): Map<String, JsonElement>? {
        val out = LinkedHashMap<String, JsonElement>()
        fun set(k: String, v: JsonElement) { if (k !in out) out[k] = v }
        val words = cells.flatMap { c -> val s = str(c); if (s != null && tailPairs.matches(s)) s.split(tailCuts).filter { it.isNotEmpty() }.map(::J) else listOf(c) }
        var i = -1
        while (++i < words.size) {
            val c = words[i]
            if (blank(c)) continue
            if (c is JsonObject) {
                if (c.isEmpty() || c.keys.any { it != "tone" && it != "icon" }) return null
                c.forEach { (k, v) -> set(k, v) }
                continue
            }
            val w = str(c)?.trim()?.lowercase() ?: return null
            val next = words.getOrNull(i + 1)
            val told = str(next)?.trim()?.lowercase().orEmpty()
            val part = num(next)
            when {
                w == "tone" && (told in tailTones || told in colorTones) -> { set("tone", J(toneWord(J(told)) ?: "plain")); i++ }
                w == "icon" && (told in icons || told in iconAliases) -> { set("icon", J(if (told in icons) told else iconAliases.getValue(told))); i++ }
                (w == "bar" || w == "ring") && part != null && part >= 0 && part <= 100 -> { set(w, next!!); i++ }
                w in tailTones -> set("tone", J(toneWord(J(w)) ?: "plain"))
                w in tailIcons -> set("icon", J(tailIcons.getValue(w)))
                w != "text" -> return null
            }
        }
        return out
    }

    /** A cell with a mark beside its words; what it carries already stays. */
    private fun markCell(c: JsonElement, mark: Map<String, JsonElement>): JsonElement {
        if (mark.isEmpty()) return c
        val o = LinkedHashMap<String, JsonElement>()
        if (c is JsonObject) o.putAll(c) else if (!blank(c)) o["text"] = J(said(c))
        if ((str(o["text"])?.length ?: 0) > 80) return c
        if (c !is JsonObject && blank(c) && listOf("icon", "bar", "ring").none { it in mark }) return c
        mark.forEach { (k, v) -> if (k !in o) o[k] = v }
        return JsonObject(o)
    }

    /** The cells of a table under their own names: one written as a list of one is that one, and one that is the text of such an object ("{\"text\": ...}") is the object. The same list back when nothing was read that way. */
    private fun tableCells(rows: List<JsonElement>): List<JsonElement> {
        fun inner(c: JsonElement): JsonElement { var x = c; while (x is JsonArray && x.size == 1) x = x[0]; return if (x is JsonArray) c else x }
        fun one(c: JsonElement): JsonElement {
            val s = (c as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return inner(c)
            if (!s.trimStart().startsWith("{") && !s.trimStart().startsWith("[")) return c
            val x = runCatching { inner(Json.parseToJsonElement(s)) }.getOrNull()
            return if (x is JsonObject && (x["text"] as? JsonPrimitive)?.isString == true) x else c
        }
        if (rows.none { r -> r is JsonArray && r.any { it is JsonObject || one(it) !== it } }) return rows
        return rows.map { r -> if (r is JsonArray) JsonArray(r.map { c -> one(c).let { x -> if (x is JsonObject) cellOf(x) else x } }) else r }
    }

    /**
     * The columns and rows of a table made to fit each other, so that a row with a cell too many or too few does not cost
     * the whole table, and no value is lost or put under a heading it does not belong to. Null: they fit, or nothing can be done.
     *  1. A cell written as a list ("Soft","cross","bad") is its words and their mark, or its words with commas between.
     *  2. Blank cells beyond the last column go. When all that is left there is marks, each colors the last filled cell of its row.
     *  3. Otherwise they are values: they keep a column of their own without a heading (up to 8 columns).
     *  4. Short rows are filled up with blanks. When every row (two or more) is short by the same, the last heading they
     *     reach names all the columns left ("Replace / Repair"): which of them a value belongs to is not known.
     */
    private fun squareTable(columns: JsonElement?, rowsRaw: List<JsonElement>): Pair<List<String>, List<List<JsonElement>>>? {
        val named = (columns as? JsonArray)?.map { str(it) ?: return null } ?: return null
        val n = named.size
        if (n !in 1..8 || rowsRaw.isEmpty() || rowsRaw.any { it !is JsonArray || it.isEmpty() }) return null
        var lists = false
        var rows: List<List<JsonElement>> = rowsRaw.map { r -> (r as JsonArray).map { c ->
            if (c !is JsonArray || c.size < 2 || c.any { str(it) == null && num(it) == null }) return@map c
            lists = true
            val mark = if (blank(c[0])) null else tailMark(c.drop(1))
            if (mark != null) markCell(c[0], mark) else J(c.filter { !blank(it) }.joinToString(", ") { said(it) })
        } }
        if (rows.all { it.size == n }) return if (lists) named to rows else null
        rows = rows.map { r -> var e = r.size; while (e > n && blank(r[e - 1])) e--; r.take(e) }
        var heads = named
        val long = rows.filter { it.size > n }
        if (long.isNotEmpty()) {
            val marks = rows.map { tailMark(it.drop(n)) }
            // Tones in the last column too: then these are the words of a table about good and bad, not marks.
            val spoken = n > 1 && long.all { r -> str(r[n - 1])?.trim()?.lowercase()?.let { it in tailTones } == true }
            if (!spoken && marks.all { it != null }) {
                rows = rows.mapIndexed { i, r ->
                    val cells = r.take(n).toMutableList()
                    var at = cells.size - 1
                    while (at > 0 && blank(cells[at])) at--
                    cells[at] = markCell(cells[at], marks[i].orEmpty())
                    cells
                }
            } else {
                val wide = rows.maxOf { it.size }
                if (wide > 8) return null
                heads = heads + List(wide - n) { "" }
            }
        }
        val len = rows[0].size
        if (long.isEmpty() && rows.size > 1 && len > 1 && len < n && rows.all { it.size == len }) {
            val joined = heads.drop(len - 1).filter { it.isNotBlank() }.joinToString(" / ")
            if (joined.length <= 60) return (heads.take(len - 1) + joined) to rows
        }
        return heads to rows.map { r -> r + List(heads.size - r.size) { J("") } }
    }

    private val pickLine = Regex("^pick:\\s*", RegexOption.IGNORE_CASE)
    private val pickRow = Regex("^\\s*pick:", RegexOption.IGNORE_CASE)
    private val versusWord = Regex("\\s+vs\\.?\\s+", RegexOption.IGNORE_CASE)
    private val saidKey = Regex("^(value ?\\d?|vs)$", RegexOption.IGNORE_CASE)
    private val compareSides = listOf(listOf("left", "a", "A"), listOf("right", "b", "B"))
    // What the keys of a compare row may be called besides the names of the sides.
    private val compareLabels = listOf("label", "name", "title", "aspect", "feature")
    private val compareNotes = listOf("note", "detail", "comment")
    private val compareOther = compareLabels + compareNotes + listOf("text", "type", "id", "values", "value", "icon", "tone", "color")
    /**
     * `compare` written as a part: the table it means. Two or more names (left and right, a and b, or columns) and rows of
     * a label with one value a name become a table with the labels in the first column. A row may be a list, a line with
     * bars between, or an object keyed by side or by name ({ label, left, right }, { label, "Tea": .., "Coffee": .. },
     * { label, values }); names that stand nowhere else are the keys of the rows. A row with one value for all sides
     * ({ text, value }) stands under all the names. Also written as lines of words ("A | B", then "label | a | b", perhaps
     * "Pick: A"). With other children it is those children one under the other. Anything else is left as it is.
     */
    private fun compare(raw: JsonObject): JsonObject {
        fun word(v: JsonElement?): String? = str(v)?.trim()?.takeIf { it.isNotEmpty() } ?: num(v)?.let(::plain)
        fun first(o: JsonObject, keys: List<String>): JsonElement? = keys.firstNotNullOfOrNull { o[it] }
        fun low(s: String) = s.trim().lowercase()
        fun part(vararg p: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*p))
        val title = word(first(raw, listOf("title", "name")))
        fun table(head: List<String>, rows: List<List<JsonElement>>): JsonObject = JsonObject(LinkedHashMap<String, JsonElement>().also {
            it["type"] = J("table"); if (title != null) it["title"] = J(title)
            it["columns"] = JsonArray(head.map(::J)); it["rows"] = JsonArray(rows.map(::JsonArray))
        })
        fun notice(pick: String) = part("type" to J("notice"), "level" to J("success"), "title" to J("Pick"), "text" to J(pick))
        val written = first(raw, listOf("rows", "items"))
        fun isPick(r: JsonElement) = str(r)?.let { pickRow.containsMatchIn(it) } == true
        val rowsRaw = if (written is JsonArray) JsonArray(written.filter { !isPick(it) }) else written
        val picked = word(first(raw, listOf("pick", "Pick"))) ?: (written as? JsonArray)?.firstOrNull(::isPick)?.let { str(it) }?.replace(pickRow, "")?.trim()?.takeIf { it.isNotEmpty() }
        val note = word(first(raw, listOf("note", "Note")))
        /** The table with what is said beside it: the pick, and a note. */
        fun told(t: JsonObject): JsonObject {
            val more = listOfNotNull(picked?.let(::notice), note?.let { part("type" to J("text"), "text" to J(it)) })
            return if (more.isEmpty()) t else part("type" to J("stack"), "children" to JsonArray(listOf(t) + more))
        }
        // Names or a row written as one line with bars between ("A | B | C") are those cells.
        fun bars(v: JsonElement?): JsonElement? = str(v)?.takeIf { it.contains('|') }?.let { l -> JsonArray(l.split("|").map { J(it.trim()) }) } ?: v
        // Names may also be one line with "vs" between.
        fun versus(v: JsonElement?): JsonElement? { val l = bars(v); val cut = (str(l) ?: return l).split(versusWord).map { it.trim() }; return if (cut.size > 1 && cut.all { it.isNotEmpty() }) JsonArray(cut.map(::J)) else l }
        val cols = versus(first(raw, listOf("columns", "names", "options", "headers", "header")))
        if (rowsRaw is JsonArray && rowsRaw.isNotEmpty()) {
            var names = if (cols is JsonArray) cols.map { word(it) ?: "" } else compareSides.map { word(first(raw, it)) ?: "" }
            var keyed = false
            fun rowKeys(r: JsonObject): List<String> = r.keys.filter { low(it) !in compareOther }.sorted()
            if (names.all { it.isEmpty() }) {
                // Nobody named the sides: they are the keys every row has, or the title says them ("Tea vs Coffee").
                val keys = if (rowsRaw.all { it is JsonObject }) rowKeys(rowsRaw[0] as JsonObject) else emptyList()
                if (keys.size >= 2 && keys.none { k -> compareSides.any { k in it } } && rowsRaw.all { rowKeys(it as JsonObject) == keys }) { names = keys.map { it.trim() }; keyed = true }
                else (title?.let { versus(J(it)) } as? JsonArray)?.let { t -> names = t.map { str(it).orEmpty() } }
            }
            if (names.size in 2..7) {
                val rows = ArrayList<List<JsonElement>>()
                var ones = 0; var objects = 0
                fun at(r: JsonObject, name: String): String? { val l = low(name); return if (l.isEmpty()) null else r.keys.sorted().firstOrNull { low(it) == l } }
                fun labelOf(r: JsonObject): String? = compareLabels.firstOrNull { it in r } ?: compareLabels.firstNotNullOfOrNull { at(r, it) } ?: (if (names.size > 2) at(r, names[0]) else null) ?: at(r, "text")
                // The first of three or more names is the heading of the labels when a row has its label under it.
                val headed = names.size > 2 && rowsRaw.any { r -> r is JsonObject && at(r, names[0]).let { it != null && it == labelOf(r) } }
                for (r0 in rowsRaw) {
                    val r = bars(r0)
                    var label: JsonElement? = null; var vals: List<JsonElement?>? = null
                    val own = LinkedHashMap<String, JsonElement>()
                    if (r is JsonArray) { label = r.firstOrNull(); vals = r.drop(1) }
                    else if (r is JsonObject) {
                        objects++
                        val labelKey = labelOf(r)
                        label = labelKey?.let { r[it] }
                        val keysOf = (if (headed) names.drop(1) else names).map { at(r, it) }
                        val named = keysOf.any { it != null && it != labelKey }
                        val vs = r["values"]
                        val said = r.keys.filter { saidKey.matches(it) }.sorted()
                        when {
                            vs is JsonArray -> vals = vs.toList()
                            compareSides.any { first(r, it) != null } -> vals = compareSides.map { first(r, it) }
                            named -> vals = keysOf.map { k -> k?.let { r[it] } }
                            said.size == names.size -> vals = said.map { r[it] }
                            said.size == 1 -> {
                                ones++
                                val v = r.getValue(said[0])
                                vals = listOf(if (v is JsonObject) v else JsonObject(LinkedHashMap<String, JsonElement>().also { m ->
                                    r.forEach { (k, x) -> if (k != labelKey && k != said[0] && k !in compareNotes) m[k] = x }
                                    m["text"] = J(word(v) ?: "")
                                }))
                            }
                            else -> {
                                // Keys that begin like the names ("Lease" for "Leasing") are the names, when each finds one of its own.
                                val keys = rowKeys(r).filter { it != labelKey }
                                val like = names.map { n -> keys.filter { low(it).take(3) == low(n).take(3) } }
                                if (low(names[0]).length >= 3 && keys.size == names.size && like.all { it.size == 1 } && like.map { it[0] }.toSet().size == names.size) vals = like.map { r[it[0]] }
                            }
                        }
                        val aside = word(first(r, compareNotes))
                        if (vals != null && aside != null) vals = vals + J(aside)
                        // A mark on the whole row stands with its label.
                        if (said.size != 1) listOf("icon", "tone", "color").forEach { k -> r[k]?.takeIf { str(it) != null }?.let { own[k] = it } }
                    }
                    val l = word(label)
                    if (vals == null || l == null) { rows.clear(); break }
                    val lead = if (own.isEmpty()) J(l) else JsonObject(LinkedHashMap<String, JsonElement>().also { it["text"] = J(l); it.putAll(own) })
                    rows += listOf(lead) + vals.map { x -> if (x is JsonObject || (x is JsonArray && x.isNotEmpty())) x else bool(x)?.let { J(if (it) "yes" else "no") } ?: J(word(x) ?: "") }
                }
                if (rows.isNotEmpty() && ones > 0 && names.all { it.isNotEmpty() } && names.joinToString(" / ").length <= 60) {
                    // One value for all sides: it stands under all the names. A mix of both kinds of rows cannot be told apart.
                    val head = listOf("", names.joinToString(" / "))
                    val fit = squareTable(JsonArray(head.map(::J)), tableCells(rows.map(::JsonArray))) ?: (head to rows)
                    if (ones == rowsRaw.size) return told(table(fit.first, fit.second))
                } else if (rows.isNotEmpty() && ones == 0) {
                    // Columns written with a name for the labels in front ("", "A", "B") name one cell more than the values.
                    val wide = rows[0].size
                    val head = if (!keyed && wide == names.size && (objects == 0 || cols is JsonArray)) names else listOf("") + names
                    // A single row with fewer values than sides does not say whose they are: they stand with its label ("In law: a vegetable").
                    val even = rows.size > 1 && rows.all { it.size == wide }
                    val full = if (even) rows else rows.map { r ->
                        if (r.size < 2 || r.size >= head.size || r.any { str(it) == null }) return@map r
                        val s = listOf(str(r[0]).orEmpty(), r.drop(1).mapNotNull { str(it) }.filter { it.isNotEmpty() }.joinToString(", ")).filter { it.isNotEmpty() }.joinToString(": ")
                        if (s.length <= 80) listOf(J(s)) + head.drop(1).map { J("") } else r
                    }
                    val fit = if (full.all { it.size == head.size }) head to full
                        else if (even || full.all { it.size >= head.size }) squareTable(JsonArray(head.map(::J)), tableCells(full.map(::JsonArray))) else null
                    if (head.drop(1).all { it.isNotEmpty() } && fit != null) return told(table(fit.first, fit.second))
                }
            }
        }
        val kids = (raw["children"] as? JsonArray).orEmpty()
        val lineWords = str(raw["text"]) ?: kids.takeIf { k -> k.isNotEmpty() && k.all { str(it) != null || (it is JsonObject && str(it["type"]) == "text" && str(it["text"]) != null) } }
            ?.joinToString("\n") { str(it) ?: str((it as JsonObject)["text"]).orEmpty() }
        if (lineWords != null) {
            val ls = lineWords.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            val pick = ls.filter { pickLine.containsMatchIn(it) }.map { it.replace(pickLine, "") }.firstOrNull()
            val cells = ls.filter { !pickLine.containsMatchIn(it) }.map { l -> l.split("|").map { it.trim() } }
            val head = cells.firstOrNull()
            if (head != null && head.size in 2..7 && cells.size >= 2 && cells.drop(1).all { it.size == head.size + 1 }) {
                val t = table(listOf("") + head, cells.drop(1).map { r -> r.map(::J) })
                if (pick.isNullOrEmpty()) return told(t)
                return part("type" to J("stack"), "children" to JsonArray(listOf(t, notice(pick))))
            }
        }
        if (kids.isNotEmpty()) return JsonObject(linkedMapOf("type" to J("stack"), "children" to JsonArray(kids)))
        return raw
    }

    /** A part with its type and keys under their own names. Only the new parts are touched: what drew before is read as before. */
    /**
     * `steps` used as a part is a numbered list: its `lines` (or `items`, `steps`) are the items, each a line as in the steps
     * block ("1. Title | detail") or an object with a title and a detail; a title stands above. Anything else is left as it is.
     */
    private val stepNumber = Regex("^\\s*\\d+[.)]\\s*")
    private fun steps(raw: JsonObject): JsonObject {
        fun words(v: JsonElement?): String? = str(v)?.trim()?.takeIf { it.isNotEmpty() }
        val src = (raw["lines"] ?: raw["items"] ?: raw["steps"]) as? JsonArray ?: return raw
        if (src.isEmpty()) return raw
        val items = ArrayList<JsonElement>()
        for (x in src) {
            var text: String? = null; var detail: String? = null
            if (x is JsonObject) { val title = words(x["title"]); text = title ?: words(x["text"]) ?: words(x["label"]); detail = words(x["detail"]) ?: if (title == null) null else words(x["text"]) }
            else str(x)?.let { l -> val cut = l.replace(stepNumber, ""); val k = cut.indexOf('|'); text = (if (k < 0) cut else cut.substring(0, k)).trim().takeIf { it.isNotEmpty() }; detail = if (k < 0) null else cut.substring(k + 1).trim().takeIf { it.isNotEmpty() } }
            val t = text ?: return raw
            items += JsonObject(LinkedHashMap<String, JsonElement>().also { it["text"] = J(t); detail?.let { d -> it["detail"] = J(d) } })
        }
        val list = JsonObject(linkedMapOf("type" to J("list"), "ordered" to JsonPrimitive(true), "items" to JsonArray(items)))
        val title = words(raw["title"]) ?: return list
        return JsonObject(linkedMapOf("type" to J("stack"), "children" to JsonArray(listOf(JsonObject(linkedMapOf("type" to J("text"), "text" to J(title))), list))))
    }

    fun normPart(raw: JsonObject): JsonObject {
        val t0 = str(raw["type"]) ?: ""
        val t = partAliases[t0.lowercase()] ?: t0
        fun typed(): LinkedHashMap<String, JsonElement> = LinkedHashMap(raw).also { it["type"] = J(t) }
        if (t == "compare") { val c = compare(raw); return if (c === raw) raw else normPart(c) }
        if (t == "steps") return steps(raw)
        if (t == "list" || t == "pairs") {
            val items = raw["items"] as? JsonArray ?: return raw
            fun read(x: JsonObject) = withSpark(normMark(x), if (t == "pairs") "value" else null)
            if (items.none { it is JsonObject && read(it) !== it }) return raw
            return JsonObject(LinkedHashMap(raw).also { it["items"] = JsonArray(items.map { x -> if (x is JsonObject) read(x) else x }) })
        }
        if (t == "stat") return withUntil(withSpark(if (t == t0) raw else JsonObject(typed()), "value"))
        if (t == "timer") countsDown(raw)?.let { return it }
        if (t == "table") {
            val rows = raw["rows"] as? JsonArray ?: return raw
            val read = tableCells(rows)
            val fit = squareTable(raw["columns"], read)
            if (fit == null && read === rows) return raw
            return JsonObject(LinkedHashMap(raw).also {
                if (fit != null) it["columns"] = JsonArray(fit.first.map(::J))
                it["rows"] = JsonArray(fit?.second?.map(::JsonArray) ?: read)
            })
        }
        // A chart whose kind says "stacked" is a stacked bar chart.
        if (t == "chart" && str(raw["kind"])?.contains("stacked", ignoreCase = true) == true && raw["kind"] is JsonPrimitive) return JsonObject(typed().also { it["kind"] = J("bar"); it["stacked"] = JsonPrimitive(true) })
        // The children of a form that have a name and no type are its fields; options written as one line are split at the commas.
        if (t == "form") {
            fun bare(k: JsonElement) = k is JsonObject && k["type"] == null && (k["name"] as? JsonPrimitive)?.isString == true
            val kids = raw["children"] as? JsonArray
            if (kids != null && kids.any { bare(it) }) return JsonObject(typed().also { it["children"] = JsonArray(kids.map { k -> if (bare(k)) JsonObject(linkedMapOf<String, JsonElement>("type" to J("field")).also { m -> m.putAll(k as JsonObject) }) else k }) })
        }
        if (t == "field" && (raw["options"] as? JsonPrimitive)?.isString == true) return JsonObject(typed().also { it["options"] = JsonArray(str(raw["options"]).orEmpty().split(",").map { x -> x.trim() }.filter { x -> x.isNotEmpty() }.map { x -> J(x) }) })
        if (t == "lanes") {
            val o = typed()
            pickKey(o, "labels", listOf("columns", "scale", "days", "hours", "stops")); pickKey(o, "rows", listOf("lanes", "tracks", "children"))
            val labels = (o["labels"] as? JsonArray)?.map { words(it).trim().lowercase() } ?: emptyList()
            fun place(v: JsonElement?, end: Boolean): JsonElement? {
                val s = str(v) ?: return v
                val i = labels.indexOf(s.trim().lowercase())
                return if (i < 0) (if (numeric.matches(s.trim())) J(s.trim().toDouble()) else v) else J((i + if (end) 1 else 0).toDouble())
            }
            (o["rows"] as? JsonArray)?.let { rows ->
                o["rows"] = JsonArray(rows.map { r ->
                    if (r !is JsonObject) return@map r
                    val row = LinkedHashMap(r)
                    pickKey(row, "label", listOf("title", "name")); pickKey(row, "items", listOf("bars", "events", "blocks", "spans", "children"))
                    (row["items"] as? JsonArray)?.let { items ->
                        row["items"] = JsonArray(items.map { it0 ->
                            if (it0 !is JsonObject) return@map it0
                            val b = LinkedHashMap(it0)
                            pickKey(b, "from", listOf("at", "start", "day", "col", "column")); pickKey(b, "to", listOf("end", "until")); pickKey(b, "label", listOf("title", "text", "name")); pickKey(b, "tone", listOf("color", "colour", "level"))
                            place(b["from"], false).let { if (it == null) b.remove("from") else b["from"] = it }
                            if ("to" in b) place(b["to"], true)?.let { b["to"] = it }
                            for (k in listOf("span", "length", "duration")) { val n = num(b[k]); val from = num(b["from"]); if (n != null && from != null && "to" !in b) { b["to"] = J(from + n); b.remove(k) } }
                            if ("tone" in b) b["tone"] = J(toneWord(b["tone"]) ?: "plain")
                            JsonObject(b)
                        })
                    }
                    JsonObject(row)
                })
            }
            return JsonObject(o)
        }
        if (t !in setOf("slider", "pick", "toggle", "timer", "draw")) return if (t == t0) raw else JsonObject(typed())
        val o = typed()
        str(o["name"])?.let { o["name"] = J(it.trim().replace(spaces, "_")) }
        when (t) {
            "slider" -> pickKey(o, "value", listOf("start", "default", "initial"))
            "pick" -> {
                pickKey(o, "options", listOf("choices", "items", "values")); pickKey(o, "value", listOf("start", "default", "selected", "initial"))
                (o["options"] as? JsonArray)?.let { opts -> o["options"] = JsonArray(opts.map { x -> if (x is JsonObject) (listOf("label", "text", "value").firstNotNullOfOrNull { k -> x[k]?.takeIf { it !is JsonNull } } ?: JsonNull) else x }) }
            }
            "toggle" -> pickKey(o, "value", listOf("on", "default", "checked", "start"))
            "timer" -> {
                pickKey(o, "seconds", listOf("duration", "time"))
                if ("seconds" !in o) num(o["minutes"])?.let { m -> o["seconds"] = J(floor(m * 60 + 0.5)); o.remove("minutes") }
                pickKey(o, "label", listOf("title", "name"))
            }
            "draw" -> {
                pickKey(o, "shapes", listOf("items", "elements", "children", "content")); pickKey(o, "caption", listOf("title", "label")); pickKey(o, "alt", listOf("description", "desc"))
                for (key in listOf("caption", "alt")) if (str(o[key])?.trim() == "") o.remove(key)
                (o["shapes"] as? JsonArray)?.let { list -> o["shapes"] = JsonArray(list.map { x -> if (x is JsonObject) normShape(x) else x }.filter { x -> !(x is JsonObject && str(x["shape"]) == "label" && "text" !in x) }) }
            }
        }
        return JsonObject(o)
    }

    private fun normShape(x: JsonObject): JsonObject {
        val sh = LinkedHashMap(x)
        pickKey(sh, "shape", listOf("type", "kind"))
        val k0 = str(sh["shape"])?.lowercase() ?: ""
        val k = shapeAliases[k0] ?: k0
        sh["shape"] = J(k)
        if (k0 == "arrow" && "arrow" !in sh) sh["arrow"] = JsonPrimitive(true)
        if (k0 == "polygon" && "closed" !in sh) sh["closed"] = JsonPrimitive(true)
        if ((k0 == "curve" || k0 == "spline") && "smooth" !in sh) sh["smooth"] = JsonPrimitive(true)
        for (key in listOf("label", "text")) str(sh[key])?.let { v -> val tr = v.trim(); if (tr.isEmpty()) sh.remove(key) else if (tr.length > 60) sh[key] = J(tr.substring(0, 59) + "\u2026") }
        pickKey(sh, "x", listOf("cx", "left")); pickKey(sh, "y", listOf("cy", "top"))
        pickKey(sh, "share", listOf("part", "lit", "filled", "percent")); pickKey(sh, "side", listOf("from_side", "edge"))
        str(sh["share"])?.let { s -> if (shareText.matches(s)) leadingNumber.find(s)?.value?.trim()?.toDoubleOrNull()?.let { sh["share"] = J(it) } }
        num(sh["share"])?.let { v0 -> val v = if (v0 > 1) v0 / 100 else v0; sh["share"] = J(v.coerceIn(0.0, 1.0)) }
        str(sh["side"])?.let { s -> val sd = s.trim().lowercase(); sh["side"] = J(sides[sd] ?: sd) }
        if ("share" !in sh) sh.remove("side")
        pickKey(sh, "w", listOf("width")); pickKey(sh, "h", listOf("height")); pickKey(sh, "r", listOf("radius", "rx"))
        pickKey(sh, "x1", listOf("fromX")); pickKey(sh, "y1", listOf("fromY")); pickKey(sh, "x2", listOf("toX")); pickKey(sh, "y2", listOf("toY"))
        val from = sh["from"]; val to = sh["to"]
        if (k == "line" && from is JsonArray && to is JsonArray) {
            from.getOrNull(0)?.let { sh["x1"] = it }; from.getOrNull(1)?.let { sh["y1"] = it }; to.getOrNull(0)?.let { sh["x2"] = it }; to.getOrNull(1)?.let { sh["y2"] = it }
            if (from.size < 2 || to.size < 2) { if (from.isEmpty()) sh.remove("x1"); if (from.size < 2) sh.remove("y1"); if (to.isEmpty()) sh.remove("x2"); if (to.size < 2) sh.remove("y2") }
            sh.remove("from"); sh.remove("to")
        }
        if (k == "label") pickKey(sh, "text", listOf("label", "content", "value")) else pickKey(sh, "label", listOf("text", "title", "name"))
        pickKey(sh, "tone", listOf("color", "colour", "level", "stroke"))
        str(sh["fill"])?.let { f -> if ("tone" !in sh) sh["tone"] = J(f); sh["fill"] = JsonPrimitive(!noFill.matches(f)) }
        if (str(sh["tone"]) != null) sh["tone"] = J(toneWord(sh["tone"]) ?: "plain")
        return JsonObject(sh)
    }

    // ---- the rules of each new part (a part that breaks one is shown as its words by Ui18)

    class Bad : Exception()
    private fun bad(): Nothing = throw Bad()

    private fun text(o: JsonObject, k: String, min: Int, max: Int, req: Boolean): String? {
        val v = o[k]
        if (v == null || v is JsonNull) { if (req) bad(); return null }
        val t = (str(v) ?: bad()).trim()
        if (t.length < min || t.length > max) bad()
        return t
    }
    private fun flag(o: JsonObject, k: String): Boolean? { val v = o[k] ?: return null; return bool(v) ?: bad() }
    private fun number(o: JsonObject, k: String): Double? { val v = o[k] ?: return null; return num(v) ?: bad() }
    private fun oneOf(o: JsonObject, k: String, allowed: List<String>): String? { val v = o[k] ?: return null; return str(v)?.takeIf { it in allowed } ?: bad() }
    private fun list(o: JsonObject, k: String, min: Int, max: Int): JsonArray { val v = o[k] as? JsonArray ?: bad(); if (v.size < min || v.size > max) bad(); return v }

    /** What a block's formulas are checked against: its values as first shown, and every name a formula uses. */
    class Ctx(val vars: Map<String, Double>, val used: Set<String>) {
        companion object { fun of(root: JsonElement) = Ctx(vars(root), namesUsed(root)) }
    }

    /** Every `{formula}` in shown words must work out with the block's values as first shown. */
    fun formulas(v: JsonElement?, x: Ctx) {
        val s = str(v) ?: return
        if (x.vars.isEmpty()) return
        for (m in formula.findAll(s)) if (calc(m.groupValues[1], x.vars) == null) bad()
    }
    private fun live(v: JsonElement?, x: Ctx): Double = value(v, x.vars) ?: bad()

    /** The name of a value: of a control (which at least one formula must use), or of a figure other formulas name. */
    fun name(o: JsonObject, req: Boolean, x: Ctx) {
        val n = text(o, "name", 1, 32, req) ?: return
        if (!varName.matches(n) || n == "pi" || n == "e") bad()
        if (req && n !in x.used) bad()   // a control that moves nothing is not drawn
    }

    /** The mark beside the words of a list item, a pair or a table cell. */
    fun mark(m: JsonObject, x: Ctx) {
        for (k in listOf("bar", "ring")) if (k in m) { val v = live(m[k], x); if (v < 0 || v > 100) bad() }
        if ("dots" in m) { val of = number(m, "of") ?: 5.0; val d = number(m, "dots")!!; if (of != floor(of) || of < 1 || of > 10 || d < 0 || d > of) bad() }
        oneOf(m, "icon", icons); oneOf(m, "tone", tones)
    }

    private fun shape(sh: JsonElement, x: Ctx) {
        if (sh !is JsonObject) bad()
        val k = oneOf(sh, "shape", shapes) ?: bad()
        oneOf(sh, "tone", tones); flag(sh, "fill")
        fun need(vararg keys: String) = keys.forEach { live(sh[it], x) }
        if (k == "rect" || k == "circle") {
            if ("share" in sh) {
                val v = sh["share"]
                if (v is JsonPrimitive && !v.isString && v !is JsonNull && v.booleanOrNull == null) { val n = num(v) ?: bad(); if (n < 0 || n > 1) bad() } else live(v, x)
                if ("side" in sh && str(sh["side"]) !in listOf("left", "right", "top", "bottom")) bad()
            }
        } else if ("share" in sh || "side" in sh) bad()
        when (k) {
            "rect" -> need("x", "y", "w", "h")
            "circle" -> { need("x", "y", "r"); if ("from" in sh || "to" in sh) need("from", "to") }
            "line" -> { need("x1", "y1", "x2", "y2"); flag(sh, "arrow") }
            "path" -> {
                for (pt in list(sh, "points", 2, 40)) { if (pt !is JsonArray || pt.size != 2) bad(); live(pt[0], x); live(pt[1], x) }
                flag(sh, "closed"); flag(sh, "smooth")
            }
        }
        if (k == "label") { need("x", "y"); text(sh, "text", 1, 60, true); formulas(sh["text"], x) } else { text(sh, "label", 1, 60, false); formulas(sh["label"], x) }
    }

    /**
     * One of the new parts, checked: its props as they are drawn (a drawing without the shapes that could not be read,
     * each counted in [broken]). Throws [Bad] when the part breaks a rule. Null: not one of the new parts.
     */
    fun check(t: String, o: JsonObject, x: Ctx, broken: MutableList<String>): JsonObject? {
        when (t) {
            "slider" -> {
                name(o, true, x); text(o, "label", 1, 60, false); text(o, "unit", 0, 40, false)
                val min = number(o, "min"); val max = number(o, "max"); val step = number(o, "step")
                if (min == null || max == null || min >= max) bad()
                val v = number(o, "value") ?: min
                if (v < min || v > max) bad()
                if (step != null && !(step > 0)) bad()
            }
            "pick" -> {
                name(o, true, x); text(o, "label", 1, 60, false); text(o, "unit", 0, 40, false)
                val opts = list(o, "options", 2, 8)
                if (!opts.all { e -> num(e) != null || (str(e)?.let { it.trim().isNotEmpty() && it.length <= 30 } == true) }) bad()
                if ("value" in o && opts.none { same(it, o["value"]) }) bad()
            }
            "toggle" -> { name(o, true, x); text(o, "label", 1, 60, true); flag(o, "value") }
            "timer" -> {
                val sec = number(o, "seconds")
                if (sec == null || sec != floor(sec) || sec < 1 || sec > 86400) bad()
                text(o, "label", 1, 60, false)
            }
            "draw" -> {
                val w = number(o, "width") ?: 100.0; val h = number(o, "height") ?: 60.0
                if (w < 1 || w > 1000 || h < 1 || h > 1000) bad()
                text(o, "caption", 1, 120, false); text(o, "alt", 1, 200, false)
                // A shape that cannot be read is left out and the rest of the drawing stays; a drawing with nothing left is its words.
                val kept = list(o, "shapes", 1, 60).filter { sh -> try { shape(sh, x); true } catch (_: Bad) { broken += "shape:broken"; false } }
                if (kept.isEmpty()) bad()
                return JsonObject(LinkedHashMap(o).also { it["shapes"] = JsonArray(kept) })
            }
            "lanes" -> {
                text(o, "title", 1, 80, false)
                val labels = list(o, "labels", 2, 31)
                if (!labels.all { l -> num(l) != null || (str(l)?.let { it.trim().isNotEmpty() && it.length <= 20 } == true) }) bad()
                for (r in list(o, "rows", 1, 12)) {
                    if (r !is JsonObject) bad()
                    text(r, "label", 1, 30, false)
                    for (it in list(r, "items", 0, 12)) {
                        if (it !is JsonObject) bad()
                        val from = number(it, "from"); val to = number(it, "to") ?: from?.plus(1)
                        if (from == null || to == null || from < 0 || to > labels.size || to <= from) bad()
                        text(it, "label", 1, 40, false); oneOf(it, "tone", tones)
                    }
                }
            }
            else -> return null
        }
        return o
    }

    // ---- how a figure is written (the same in every app)

    /** A unit that is really a note ("18% of income", "per person") is written under its figure; a short one ("kg", "%") stays beside it. */
    fun unitUnder(unit: String?): Boolean = unit != null && unit.trim().let { it.length > 6 || ' ' in it }

    /** A list whose rows carry a mark or a second line has no bullets: the words start at the left edge. A numbered list keeps its numbers. */
    fun listBare(ordered: Boolean, items: List<JsonElement>): Boolean = !ordered && items.any { it is JsonObject && (listOf("bar", "ring", "dots", "spark", "detail").any { k -> k in it && it[k] !is JsonNull }) }

    /** Whether any row has an icon in front of its words: then every row keeps that place, with a dot where it has none. */
    fun listIcons(items: List<JsonElement>): Boolean = items.any { it is JsonObject && it["icon"].let { i -> i != null && i !is JsonNull } && listOf("bar", "ring", "dots", "spark").none { k -> k in it } }

    /**
     * Which figures share a line in [width] (dp, at text scale [scale]): each line takes figures while their words fit whole, at
     * most three, so short figures stand side by side and a long one gets a line of its own. Returns the room each figure
     * needs, line by line. [figures]: for each the length of its label, the length of what is written large, and whether that
     * is a big figure. One figure is not left alone under a line of three: they stand two and two.
     */
    fun statRows(figures: List<Triple<Int, Int, Boolean>>, width: Double, scale: Double): List<List<Double>> {
        val rows = ArrayList<MutableList<Double>>()
        for ((label, value, big) in figures) {
            val need = maxOf(label * 8.5, value * (if (big) 24.0 else 13.5)) * scale + 34
            val last = rows.lastOrNull()
            if (last != null && last.size < 3 && last.sum() + last.size * 8 + need <= width) last += need else rows += mutableListOf(need)
        }
        val (over, last) = rows.getOrNull(rows.size - 2) to rows.lastOrNull()
        if (over?.size == 3 && last?.size == 1 && over.last() + last[0] + 8 <= width) last.add(0, over.removeAt(2))
        return rows
    }

    private val moneySign = setOf("$", "€", "£", "¥", "US$", "CA$", "A$")
    fun money(unit: String?): Boolean = unit != null && unit.trim() in moneySign

    /** A unit that is a money sign with words behind it ("$ per month", "$/h"): the sign and the words. Null for any other unit, a bare sign included. */
    fun moneyParts(unit: String?): Pair<String, String>? {
        val u = unit?.trim().orEmpty()
        val sign = moneySign.filter { u.startsWith(it) }.maxByOrNull { it.length } ?: return null
        if (u.length == sign.length || (u[sign.length] != ' ' && u[sign.length] != '/')) return null
        return sign to u.substring(sign.length).trim()
    }

    /**
     * The unit of a chart's scale: what stands at every tick, and what is said once above the plot. A money sign and a
     * short unit stand at the tick; words (see [unitUnder]) are said once, so that they do not take the plot's room.
     */
    fun axisUnit(unit: String?): Pair<String, String> {
        val u = unit?.trim().orEmpty()
        moneyParts(u)?.let { return it }
        return if (unitUnder(u)) "" to u else u to ""
    }

    /** The values of one label of a chart with several series, with a money unit: "$650 · $487 per month". */
    fun moneyValues(values: List<String>, unit: String?): String? {
        val (sign, rest) = moneyParts(unit) ?: (if (money(unit)) unit!!.trim() to "" else return null)
        return values.joinToString(" \u00b7 ") { withUnit(it, sign) } + (if (rest.isEmpty() || rest.startsWith("/")) rest else " $rest")
    }

    /**
     * Bars of several series stand upright only when every label fits under its group, uncut; otherwise they lie down,
     * one row a label, and the label is written in full. [labels]: the width of each label, [room]: the plot's width.
     */
    fun barsUpright(labels: List<Double>, room: Double): Boolean = labels.isNotEmpty() && labels.all { it + 6 <= room / labels.size }

    /** A money sign goes in front of the number ("$33.98"); % and ° follow without a space; any other unit follows after a space. A value that already carries the unit is left alone. */
    private val oneDecimal = Regex("-?[\\d,]+\\.\\d")
    fun withUnit(value: String, unit: String?): String {
        val u = unit?.trim().orEmpty()
        if (u.isEmpty() || value.contains(u)) return value
        if (money(u)) { val v = if (oneDecimal.matches(value)) value + "0" else value; return if (v.startsWith("-")) "-" + u + v.substring(1) else u + v }   // money has two decimals or none: $74.90
        // A money sign with words behind it ("$ per month", "$/month"): the sign in front, the words behind.
        moneyParts(u)?.let { (sign, rest) -> return withUnit(value, sign) + (if (rest.startsWith("/")) "" else " ") + rest }
        return if (u.startsWith("%") || u.startsWith("°")) value + u else "$value $u"
    }

    /**
     * A stat's figure and the unit written quieter beside or under it. A money sign goes in front of the figure, also when
     * words follow it in the unit ("$/mo": "$180" and "/mo"); a unit the value already carries is not said twice.
     */
    fun statParts(value: String, unit: String?): Pair<String, String?> {
        if (money(unit)) return withUnit(value, unit) to null
        moneyParts(unit)?.let { (sign, rest) -> return withUnit(value, sign) to rest }
        return value to unit?.takeIf { it.trim().isNotEmpty() && it.trim() !in value }
    }

    /** 90 -> "1:30", 3700 -> "1:01:40". */
    fun clock(seconds: Int): String {
        val s = maxOf(0, seconds)
        val tail = ":" + (s % 60).toString().padStart(2, '0')
        return if (s >= 3600) "${s / 3600}:" + ((s / 60) % 60).toString().padStart(2, '0') + tail else "${s / 60}" + tail
    }

    /** Whether every column of a table has room for a few words on a line (18 characters and its edges). */
    fun tableRoomy(cols: Int, width: Double, char: Double): Boolean = cols > 0 && width / cols >= 20 * char

    /**
     * A table is never cut off and never scrolls sideways. When its columns do not fit [width], the column with the
     * longest words leaves the grid and is written under each row with its heading in front; then the next, until what
     * is left fits. The first column always stays, and a column of short words (under 12) is never moved.
     * [lens] is the longest cell of each column in characters, [heads] the length of each heading, [char] the width of one.
     */
    fun tableUnder(lens: List<Int>, heads: List<Int>, width: Double, char: Double): List<Int> {
        val under = ArrayList<Int>()
        // Several columns of words that all have room to wrap stay side by side: they are there to be compared.
        if (lens.drop(1).count { it > 18 } > 1 && tableRoomy(lens.size, width, char)) return under
        fun need() = lens.indices.filter { it !in under }.sumOf { (maxOf(lens[it], heads[it]).coerceIn(4, 28) * char) + 2 * char }
        while (need() > width) {
            val rest = lens.indices.filter { it > 0 && it !in under }
            if (rest.size < 2) break
            var worst = rest[0]
            for (i in rest) if (lens[i] > lens[worst]) worst = i
            if (lens[worst] < 12) break
            under += worst
        }
        return under.sorted()
    }

    /**
     * Two things side by side stay so on a narrow screen: a table of three columns whose cells are short enough to wrap in
     * their column. The width of each column in dp, or null when it is no such table or a word would be broken.
     * [cells]: the words of each column, without the heading; [char] the width of one character.
     */
    fun tableSide(cells: List<List<String>>, width: Double, char: Double): List<Double>? {
        if (cells.size != 3 || cells.any { c -> c.any { it.length > 44 } }) return null
        fun word(c: List<String>) = c.maxOfOrNull { t -> t.split(' ', '/', '-', '–').maxOf { it.length } } ?: 0
        // One word alone is wider than the same letters in a sentence are on average.
        val first = (word(cells[0]) * char * 1.15 + 16).coerceAtLeast(width * 0.22)
        val each = (width - first) / 2
        return if (first > width * 0.36 || cells.drop(1).any { word(it) * char * 1.15 + 16 > each }) null else listOf(first, each, each)
    }

    /**
     * The columns of a table on a narrow screen whose first cells stand in a line above their row: the widths of the others
     * in dp, or null when they do not fit so. [least]: what the longest word of each column needs, [whole]: its longest cell
     * on one line. All are of one width unless a word needs more; a cell of more than about five lines is no comparison.
     */
    fun tableLift(least: List<Double>, whole: List<Double>, width: Double): List<Double>? {
        val even = width / least.size.coerceAtLeast(1)
        if (least.size !in 2..5 || least.sum() > width) return null
        // One that needs more than its share takes it from what the others have to spare.
        val out = least.map { maxOf(it, even) }.toMutableList()
        val over = out.sum() - width
        if (over > 0) { val spare = least.indices.sumOf { out[it] - least[it] }; for (i in out.indices) out[i] -= over * (out[i] - least[i]) / spare }
        return out.takeIf { least.indices.all { whole[it] <= (out[it] - 12) * 5 } }
    }

    /**
     * After [tableUnder]: the columns beside the first one keep their own width ([wide]), so more of them go under the
     * row until the first column has [least] left of [width]. A column without a mark goes first, the widest of those first.
     */
    fun tableRoom(under: List<Int>, wide: List<Double>, marked: List<Boolean>, width: Double, least: Double): List<Int> {
        val out = under.toMutableList()
        while (true) {
            val rest = wide.indices.filter { it > 0 && it !in out }
            if (rest.isEmpty() || width - rest.sumOf { wide[it] } >= least) break
            val plain = rest.filter { !marked.getOrElse(it) { false } }.ifEmpty { rest }
            var worst = plain[0]
            for (i in plain) if (wide[i] > wide[worst]) worst = i
            out += worst
        }
        return out.sorted()
    }

    /**
     * A heading row needs two names. When columns have left the grid and fewer than two columns with a heading are
     * left in it, the others leave as well: every row is then its first cell with each other cell under it, behind its
     * heading. A column that carries marks stays where it is (a mark needs the grid). [named]: whether a column has a heading.
     */
    fun tableAlone(under: List<Int>, named: List<Boolean>, marked: List<Boolean>): List<Int> {
        if (under.isEmpty()) return under
        val left = named.indices.filter { it !in under }
        if (left.count { named[it] } >= 2 || left.any { it > 0 && marked.getOrElse(it) { false } }) return under
        return named.indices.drop(1)
    }

    /** The longest bar of a chart, for its scale: the longest pile when the series stand one behind the other ([piled]), else the largest value. A missing value counts as nothing. */
    fun barsMost(series: List<List<Double>>, piled: Boolean): Double {
        val labels = (0 until (series.maxOfOrNull { it.size } ?: 0)).map { r -> series.mapNotNull { s -> s.getOrNull(r)?.takeIf { !it.isNaN() }?.let(::abs) } }
        return labels.maxOfOrNull { if (piled) it.sum() else it.maxOrNull() ?: 0.0 } ?: 0.0
    }

    /**
     * A money sign written behind a number ("2,078 $") is written in front of it ("$2,078"), as a unit of a figure is.
     * Only a sign that stands alone behind a plain number is moved; anything else is left as it was written.
     */
    fun moneyFront(text: String): String {
        var s = text
        var from = 0
        while (true) {
            val k = (from until s.length).firstOrNull { s[it] in moneyChars } ?: return s
            from = k + 1
            if (k + 1 < s.length && (s[k + 1].isLetterOrDigit() || s[k + 1] in moneyChars)) continue
            var e = k
            if (e > 0 && s[e - 1] == ' ') e--
            var b = e
            while (b > 0 && (s[b - 1] in '0'..'9' || s[b - 1] == ',' || s[b - 1] == '.')) b--
            if (b == e || s[b] !in '0'..'9' || s[e - 1] !in '0'..'9') continue
            if (b > 0 && (s[b - 1].isLetterOrDigit() || s[b - 1] in moneyChars || s[b - 1] == '_')) continue
            s = s.substring(0, b) + s[k] + s.substring(b, e) + s.substring(k + 1)
            from = b + 1
        }
    }
    private const val moneyChars = "\$\u20ac\u00a3\u00a5"

    /** The room a mark takes beside its words, in dp. */
    fun markRoom(m: JsonObject?): Float = when {
        m == null -> 0f
        "bar" in m -> 72f
        "dots" in m -> 8f + 11f * (num(m["of"]) ?: 5.0).toInt().coerceIn(1, 10)
        "ring" in m -> 28f
        "spark" in m -> 72f
        "icon" in m -> 28f
        else -> 0f
    }

    /** What a mark shows, in words (for a screen reader, and wherever the mark itself cannot be drawn). */
    fun markWords(m: JsonObject, vars: Map<String, Double>): String? = when {
        "bar" in m -> value(m["bar"], vars)?.let { number(it) + " of 100" }
        "ring" in m -> value(m["ring"], vars)?.let { number(it) + " of 100" }
        "dots" in m -> num(m["dots"])?.let { number(it) + " of " + number(num(m["of"]) ?: 5.0) }
        "spark" in m -> sparkWords(spark(m).orEmpty())
        "icon" in m -> str(m["icon"])
        else -> null
    }

    /** A small line in words: where it began and ended, and its ends in between. "50 to 60, lowest 48, highest 63". */
    fun sparkWords(values: List<Double?>): String? {
        val seen = values.filterNotNull(); if (seen.size < 2) return null
        fun n(v: Double) = if (abs(v) < 1) UiTrim.numberWords(v) else number(v)
        return "${n(seen.first())} to ${n(seen.last())}, lowest ${n(seen.min())}, highest ${n(seen.max())}"
    }

    /** Whether the columns left in the grid (all but [under]) fit [width]. */
    fun tableFits(lens: List<Int>, heads: List<Int>, under: List<Int>, width: Double, char: Double): Boolean =
        lens.indices.filter { it !in under }.sumOf { maxOf(lens[it], heads[it]).coerceIn(4, 28) * char + 2 * char } <= width

    /** Every how-many-th label of a scale is written, so that labels [widest] wide do not run into each other on a [track] of [count] cells. */
    fun laneStep(count: Int, widest: Double, track: Double): Int {
        if (count <= 0 || track <= 0) return 1
        var step = 1
        while (track / count * step < widest && step < count) step++
        return step
    }

    /**
     * The words under a set of lanes for the labels that did not fit their bars: one line a lane. [rows]: a lane's name and,
     * for each such bar, its place on the scale and its label. The same word on every bar of a lane is said once
     * ("Run: jog"); different ones are listed with their place ("Run: warm up (0) · tempo (10)").
     */
    fun laneNotes(rows: List<Pair<String, List<Pair<String, String>>>>): List<String> = rows.mapNotNull { (lane, bars) ->
        if (bars.isEmpty()) return@mapNotNull null
        val said = if (bars.all { it.second == bars[0].second }) bars[0].second
        else bars.joinToString(" · ") { (place, label) -> if (place.isEmpty()) label else "$label ($place)" }
        if (lane.isEmpty()) said else "$lane: $said"
    }

    /** A part of a whole in percent, to the nearest whole number. */
    fun share(part: Double, sum: Double): String = if (sum > 0) "${floor(part / sum * 100 + 0.5).toLong()}%" else "0%"

    /** Where a slider stops: on its step, or on whole numbers when it spans 20 or more, else on a hundredth of its span. */
    fun snap(v: Double, min: Double, max: Double, step: Double?): Double {
        val st = step?.takeIf { it > 0 } ?: if (max - min >= 20) 1.0 else (max - min) / 100
        val x = min + Math.floor((v - min) / st + 0.5) * st
        return (Math.floor(x * 1e6 + 0.5) / 1e6).coerceIn(min, max)
    }

    /**
     * A timer keeps one word of state: nothing (not started), `r:<when it ends, ms>` while it runs, `p:<seconds left>` when paused.
     * The seconds left at [now], and whether it is running.
     */
    fun timerLeft(state: String?, total: Int, now: Long): Int = when {
        state == null -> total
        state.startsWith("r:") -> state.substring(2).toLongOrNull()?.let { end -> ((end - now + 999) / 1000).toInt().coerceIn(0, total) } ?: total
        state.startsWith("p:") -> state.substring(2).toIntOrNull()?.coerceIn(0, total) ?: total
        else -> total
    }
    fun timerRuns(state: String?, total: Int, now: Long): Boolean = state?.startsWith("r:") == true && timerLeft(state, total, now) > 0
    /** Start or pause: the next state. A timer that ran out starts again from the top. */
    fun timerTap(state: String?, total: Int, now: Long): String {
        val left = timerLeft(state, total, now)
        return if (timerRuns(state, total, now)) "p:$left" else "r:" + (now + (if (left == 0) total else left) * 1000L)
    }

    /** The icons by name, as strokes on a 24 by 24 grid (`docs/fixtures/ui-icons.json` is the same table). */
    val iconPaths: Map<String, String> = linkedMapOf(
        "check" to "M5,12 L10,17 L19,7",
        "cross" to "M6,6 L18,18 M18,6 L6,18",
        "star" to "M12,3 L14.6,9.2 L21.3,9.8 L16.2,14.2 L17.8,20.7 L12,17.2 L6.2,20.7 L7.8,14.2 L2.7,9.8 L9.4,9.2 Z",
        "heart" to "M12,20 L4.5,12.5 Q2,10 3.5,7 Q6,3.5 9.5,5.5 L12,8 L14.5,5.5 Q18,3.5 20.5,7 Q22,10 19.5,12.5 Z",
        "warn" to "M12,3 L22,20 L2,20 Z M12,10 L12,14 M12,17 L12,17.2",
        "info" to "O12,12,9 M12,11 L12,17 M12,7.5 L12,7.7",
        "up" to "M12,20 L12,4 M6,10 L12,4 L18,10",
        "down" to "M12,4 L12,20 M6,14 L12,20 L18,14",
        "right" to "M4,12 L20,12 M14,6 L20,12 L14,18",
        "left" to "M20,12 L4,12 M10,6 L4,12 L10,18",
        "sun" to "O12,12,4 M12,2 L12,5 M12,19 L12,22 M2,12 L5,12 M19,12 L22,12 M5,5 L7,7 M17,17 L19,19 M5,19 L7,17 M17,7 L19,5",
        "moon" to "M20,14.5 Q16,16.5 12,14 Q7.5,10.5 9.5,4 Q3,6 3.5,13 Q4.5,20 12,20.5 Q18,20.5 20,14.5 Z",
        "cloud" to "M7,18 Q3,18 3,14.5 Q3,11 6.5,11 Q7,6 12,6 Q16.5,6 17.5,10.5 Q21,10.5 21,14 Q21,18 17,18 Z",
        "rain" to "M7,14 Q3,14 3,11 Q3,8 6.5,8 Q7,4 12,4 Q16.5,4 17.5,7.5 Q21,7.5 21,11 Q21,14 17,14 Z M8,17 L7,20 M12,17 L11,20 M16,17 L15,20",
        "snow" to "M12,3 L12,21 M4.2,7.5 L19.8,16.5 M4.2,16.5 L19.8,7.5 M12,3 L10,5 M12,3 L14,5 M12,21 L10,19 M12,21 L14,19",
        "bolt" to "M13,2 L5,13 L11,13 L10,22 L19,10 L13,10 Z",
        "leaf" to "M5,19 Q4,8 19,5 Q20,18 8,18 Z M5,19 L13,11",
        "clock" to "O12,12,9 M12,7 L12,12 L15.5,14",
        "flag" to "M6,21 L6,3 L18,7 L6,11",
        "home" to "M3,11 L12,3 L21,11 M5.5,9.5 L5.5,20 L18.5,20 L18.5,9.5 M10,20 L10,14 L14,14 L14,20",
        "plane" to "M2,13 L22,4 L15,21 L11.5,14 Z M11.5,14 L22,4",
        "phone" to "M8,2.5 L16,2.5 L16,21.5 L8,21.5 Z M11,18.5 L13,18.5",
        "music" to "M9,18 L9,5 L19,3 L19,16 O6.5,18,2.5 O16.5,16,2.5",
        "tool" to "M14.5,6 Q15,3 18,2.5 L16,5.5 L18.5,8 L21.5,6 Q21,9.5 17.5,9.5 L7,20 Q5,21.5 3.5,20 Q2.5,18.5 4,17 Z",
        "cup" to "M5,8 L17,8 L16,19 L6,19 Z M17,10 Q21,10 21,13 Q21,16 16.5,16 M8,2.5 L8,5 M12,2.5 L12,5",
        "mail" to "M3,6 L21,6 L21,18 L3,18 Z M3,6 L12,13 L21,6",
        "gear" to "O12,12,3.5 O12,12,8 M12,1.5 L12,4 M12,20 L12,22.5 M1.5,12 L4,12 M20,12 L22.5,12 M4.6,4.6 L6.3,6.3 M17.7,17.7 L19.4,19.4 M4.6,19.4 L6.3,17.7 M17.7,6.3 L19.4,4.6",
        "ball" to "O12,12,9 M12,7.5 L16.3,10.6 L14.6,15.6 L9.4,15.6 L7.7,10.6 Z M12,3 L12,7.5 M20.5,9.5 L16.3,10.6 M17.3,19.3 L14.6,15.6 M6.7,19.3 L9.4,15.6 M3.5,9.5 L7.7,10.6",
    )

    /** One stroke of an icon: M, L, Q, Z or O (a circle), with its numbers. */
    class Stroke(val op: Char, val n: List<Float>)
    fun strokes(icon: String): List<Stroke> = iconPaths[icon].orEmpty().split(' ').filter { it.isNotEmpty() }.let { parts ->
        val out = ArrayList<Stroke>(); var i = 0
        while (i < parts.size) {
            val p = parts[i]; val op = p[0]
            val nums = ArrayList(p.substring(1).split(',').filter { it.isNotEmpty() }.map { it.toFloat() })
            if (op == 'Q') { i++; nums += parts[i].split(',').map { it.toFloat() } }
            out += Stroke(op, nums); i++
        }
        out
    }
}
