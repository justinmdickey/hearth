package dev.dickey.hearth.reply

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Arithmetic only: numbers, names of the calc's own inputs, + - * / ^ ( ), and round, ceil, floor, min, max, abs.
 * It is a small recursive-descent parser over the text, so there is nothing to `eval` and no way to reach the app.
 */
sealed interface Expr {
    data class Num(val v: Double) : Expr
    data class Name(val n: String) : Expr
    data class Neg(val e: Expr) : Expr
    data class Bin(val op: Char, val l: Expr, val r: Expr) : Expr
    data class Fn(val name: String, val args: List<Expr>) : Expr
    /** A line the evaluator cannot read (unknown name, wrong arguments, too long): its result shows an em dash. */
    data object Invalid : Expr
}

object CalcExpr {
    private val fns: Map<String, IntRange> = (listOf("sqrt", "cbrt", "abs", "floor", "ceil", "trunc", "exp", "ln", "log2", "log10", "sin", "cos", "tan", "asin", "acos", "atan").associateWith { 1..1 }) +
        mapOf("round" to 1..2, "log" to 1..2, "pow" to 2..2, "min" to 1..8, "max" to 1..8)

    /** The parsed expression, or null if it is not plain arithmetic (or uses a name not in [known]). */
    fun parse(src: String, known: Set<String>): Expr? {
        // Input names may be several words and are matched without regard to case or extra spaces: swap each for a one-word stand-in first.
        if (src.length > 400) return null
        val order = known.sortedByDescending { it.length }
        var text = src.replace('×', '*').replace('÷', '/').replace('−', '-').replace('–', '-')
        order.forEachIndexed { i, n ->
            val words = n.trim().split(Regex("\\s+")).joinToString("\\s+") { Regex.escape(it) }
            text = Regex("(?<![\\p{L}\\p{N}_])$words(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE).replace(text) { "_v$i" }
        }
        val p = P(text, order.indices.map { "_v$it" }.toSet())
        return try { rename(p.top(), order) } catch (_: Bad) { null }
    }

    private fun rename(e: Expr, order: List<String>): Expr = when (e) {
        is Expr.Name -> Expr.Name(order[e.n.removePrefix("_v").toInt()])
        is Expr.Neg -> Expr.Neg(rename(e.e, order))
        is Expr.Bin -> Expr.Bin(e.op, rename(e.l, order), rename(e.r, order))
        is Expr.Fn -> Expr.Fn(e.name, e.args.map { rename(it, order) })
        is Expr.Num, Expr.Invalid -> e
    }

    /** The value, or null when it is not a number (divide by zero, overflow). */
    fun eval(e: Expr, vars: Map<String, Double>): Double? = try { ev(e, vars).takeIf { it.isFinite() } } catch (_: Bad) { null }

    private class Bad : Exception()

    private fun ev(e: Expr, v: Map<String, Double>): Double = when (e) {
        is Expr.Invalid -> throw Bad()
        is Expr.Num -> e.v
        is Expr.Name -> v[e.n] ?: throw Bad()
        is Expr.Neg -> -ev(e.e, v)
        is Expr.Bin -> {
            val a = ev(e.l, v); val b = ev(e.r, v)
            when (e.op) { '+' -> a + b; '-' -> a - b; '*' -> a * b; '/' -> if (b == 0.0) throw Bad() else a / b; '%' -> if (b == 0.0) throw Bad() else a % b; '^' -> a.pow(b); else -> throw Bad() }
        }
        is Expr.Fn -> {
            val a = e.args.map { ev(it, v) }
            when (e.name) {
                "round" -> { val d = if (a.size == 2) a[1].toInt() else 0; if (d !in 0..10 || !a[0].isFinite()) throw Bad(); java.math.BigDecimal(a[0].toString()).setScale(d, java.math.RoundingMode.HALF_UP).toDouble() }
                "ceil" -> ceil(a[0]); "floor" -> floor(a[0]); "abs" -> abs(a[0]); "trunc" -> kotlin.math.truncate(a[0])
                "sqrt" -> kotlin.math.sqrt(a[0]); "cbrt" -> Math.cbrt(a[0]); "exp" -> kotlin.math.exp(a[0]); "ln" -> kotlin.math.ln(a[0])
                "log" -> if (a.size == 2) kotlin.math.ln(a[0]) / kotlin.math.ln(a[1]) else kotlin.math.log10(a[0])
                "log2" -> kotlin.math.log2(a[0]); "log10" -> kotlin.math.log10(a[0]); "pow" -> a[0].pow(a[1])
                "sin" -> kotlin.math.sin(a[0]); "cos" -> kotlin.math.cos(a[0]); "tan" -> kotlin.math.tan(a[0])
                "asin" -> kotlin.math.asin(a[0]); "acos" -> kotlin.math.acos(a[0]); "atan" -> kotlin.math.atan(a[0])
                "min" -> a.reduce { x, y -> min(x, y) }; "max" -> a.reduce { x, y -> max(x, y) }
                else -> throw Bad()
            }
        }
    }

    private class P(val s: String, val known: Set<String>) {
        var i = 0
        var depth = 0
        fun deeper(): Boolean { if (++depth > 20) throw Bad(); return true }
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun top(): Expr { val e = sum(); ws(); if (i != s.length) throw Bad(); return e }
        fun sum(): Expr {
            var l = prod()
            while (true) { ws(); val c = s.getOrNull(i); if (c == '+' || c == '-') { i++; l = Expr.Bin(c, l, prod()) } else return l }
        }
        fun prod(): Expr {
            var l = unary()
            while (true) { ws(); val c = s.getOrNull(i); if (c == '*' || c == '/' || c == '%') { i++; l = Expr.Bin(c, l, unary()) } else return l }
        }
        fun unary(): Expr { ws(); deeper(); try { return if (s.getOrNull(i) == '-') { i++; Expr.Neg(unary()) } else if (s.getOrNull(i) == '+') { i++; unary() } else power() } finally { depth-- } }
        fun power(): Expr { val b = atom(); ws(); return if (s.getOrNull(i) == '^') { i++; Expr.Bin('^', b, unary()) } else b }
        fun atom(): Expr {
            ws()
            val c = s.getOrNull(i) ?: throw Bad()
            if (c == '(') { i++; deeper(); val e = try { sum() } finally { depth-- }; ws(); if (s.getOrNull(i) != ')') throw Bad(); i++; return e }
            if (c.isDigit() || c == '.') {
                val st = i
                while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                if (s.getOrNull(i) == 'e' || s.getOrNull(i) == 'E') {                                  // 1e3, 2.5e-2
                    var j = i + 1; if (s.getOrNull(j) == '+' || s.getOrNull(j) == '-') j++
                    if (s.getOrNull(j)?.isDigit() == true) { while (j < s.length && s[j].isDigit()) j++; i = j }
                }
                return Expr.Num(s.substring(st, i).toDoubleOrNull() ?: throw Bad())
            }
            if (c.isLetter() || c == '_') {
                val st = i
                while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
                val name = s.substring(st, i)
                ws()
                if (s.getOrNull(i) == '(') {
                    val range = fns[name] ?: throw Bad()
                    i++
                    val args = ArrayList<Expr>()
                    ws()
                    if (s.getOrNull(i) != ')') while (true) { args += sum(); ws(); if (s.getOrNull(i) == ',') i++ else break }
                    ws(); if (s.getOrNull(i) != ')') throw Bad(); i++
                    if (args.size !in range) throw Bad()
                    return Expr.Fn(name, args)
                }
                if (name in known) return Expr.Name(name)
                return when (name) { "pi" -> Expr.Num(Math.PI); "e" -> Expr.Num(Math.E); else -> throw Bad() }
            }
            throw Bad()
        }
    }

    /** 1234.5 -> "1,234.5", 3.0 -> "3", at most two decimals. */
    fun format(v: Double): String {
        if (v.isNaN()) return "\u2013"   // a gap in a chart
        val r = (v * 100).roundToLong() / 100.0
        val whole = r == floor(r) && abs(r) < 1e15
        val s = if (whole) r.toLong().toString() else "%.2f".format(java.util.Locale.US, r).trimEnd('0').trimEnd('.')
        val neg = s.startsWith("-"); val body = s.removePrefix("-")
        val int = body.substringBefore('.'); val frac = body.substringAfter('.', "")
        val grouped = int.reversed().chunked(3).joinToString(",").reversed()
        return (if (neg) "-" else "") + grouped + if (frac.isNotEmpty()) ".$frac" else ""
    }
}
