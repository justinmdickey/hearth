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
}

object CalcExpr {
    private val fns = mapOf("round" to 1..2, "ceil" to 1..1, "floor" to 1..1, "min" to 2..8, "max" to 2..8, "abs" to 1..1)

    /** The parsed expression, or null if it is not plain arithmetic (or uses a name not in [known]). */
    fun parse(src: String, known: Set<String>): Expr? {
        // Input names may be several words and are matched without regard to case or extra spaces: swap each for a one-word stand-in first.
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
        is Expr.Num -> e
    }

    /** The value, or null when it is not a number (divide by zero, overflow). */
    fun eval(e: Expr, vars: Map<String, Double>): Double? = try { ev(e, vars).takeIf { it.isFinite() } } catch (_: Bad) { null }

    private class Bad : Exception()

    private fun ev(e: Expr, v: Map<String, Double>): Double = when (e) {
        is Expr.Num -> e.v
        is Expr.Name -> v[e.n] ?: throw Bad()
        is Expr.Neg -> -ev(e.e, v)
        is Expr.Bin -> {
            val a = ev(e.l, v); val b = ev(e.r, v)
            when (e.op) { '+' -> a + b; '-' -> a - b; '*' -> a * b; '/' -> if (b == 0.0) throw Bad() else a / b; '^' -> a.pow(b); else -> throw Bad() }
        }
        is Expr.Fn -> {
            val a = e.args.map { ev(it, v) }
            when (e.name) {
                "round" -> if (a.size == 2) { val k = 10.0.pow(a[1].coerceIn(0.0, 9.0).toInt()); (a[0] * k).roundToLong() / k } else a[0].roundToLong().toDouble()
                "ceil" -> ceil(a[0]); "floor" -> floor(a[0]); "abs" -> abs(a[0])
                "min" -> a.reduce { x, y -> min(x, y) }; "max" -> a.reduce { x, y -> max(x, y) }
                else -> throw Bad()
            }
        }
    }

    private class P(val s: String, val known: Set<String>) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun top(): Expr { val e = sum(); ws(); if (i != s.length) throw Bad(); return e }
        fun sum(): Expr {
            var l = prod()
            while (true) { ws(); val c = s.getOrNull(i); if (c == '+' || c == '-') { i++; l = Expr.Bin(c, l, prod()) } else return l }
        }
        fun prod(): Expr {
            var l = unary()
            while (true) { ws(); val c = s.getOrNull(i); if (c == '*' || c == '/') { i++; l = Expr.Bin(c, l, unary()) } else return l }
        }
        fun unary(): Expr { ws(); return if (s.getOrNull(i) == '-') { i++; Expr.Neg(unary()) } else if (s.getOrNull(i) == '+') { i++; unary() } else power() }
        fun power(): Expr { val b = atom(); ws(); return if (s.getOrNull(i) == '^') { i++; Expr.Bin('^', b, unary()) } else b }
        fun atom(): Expr {
            ws()
            val c = s.getOrNull(i) ?: throw Bad()
            if (c == '(') { i++; val e = sum(); ws(); if (s.getOrNull(i) != ')') throw Bad(); i++; return e }
            if (c.isDigit() || c == '.') {
                val st = i
                while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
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
                if (name !in known) throw Bad()
                return Expr.Name(name)
            }
            throw Bad()
        }
    }

    /** 1234.5 -> "1,234.5", 3.0 -> "3", at most two decimals. */
    fun format(v: Double): String {
        val r = (v * 100).roundToLong() / 100.0
        val whole = r == floor(r) && abs(r) < 1e15
        val s = if (whole) r.toLong().toString() else "%.2f".format(java.util.Locale.US, r).trimEnd('0').trimEnd('.')
        val neg = s.startsWith("-"); val body = s.removePrefix("-")
        val int = body.substringBefore('.'); val frac = body.substringAfter('.', "")
        val grouped = int.reversed().chunked(3).joinToString(",").reversed()
        return (if (neg) "-" else "") + grouped + if (frac.isNotEmpty()) ".$frac" else ""
    }
}
