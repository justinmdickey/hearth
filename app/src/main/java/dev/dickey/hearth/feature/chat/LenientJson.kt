package dev.dickey.hearth.feature.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A forgiving JSON reader for what a model writes by hand. Mends the usual slips: smart quotes, single quotes, unquoted keys,
 * a missing colon after a key (`"file" "x"`), a colon written inside the key's quotes (`"file:"x"`), trailing commas and missing commas.
 * Returns null when it still cannot make sense of the text.
 */
object LenientJson {
    fun parse(src: String): JsonElement? = try { Reader(src).root() } catch (_: Exception) { null }

    private class Fail : Exception()
    private fun fail(): Nothing = throw Fail()

    private class Reader(raw: String) {
        private val s = raw.replace('\u201C', '"').replace('\u201D', '"').replace('\u201E', '"').replace('\u2018', '\'').replace('\u2019', '\'')
        private var i = 0
        private var depth = 0

        fun root(): JsonElement { val v = value(); ws(); if (i < s.length) fail(); return v }

        private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        private fun peek(): Char = if (i < s.length) s[i] else fail()

        private fun value(): JsonElement {
            if (++depth > 40) fail()
            ws()
            val v = when (val c = peek()) {
                '{' -> obj()
                '[' -> arr()
                '"', '\'' -> JsonPrimitive(str(c))
                else -> bare()
            }
            depth--; return v
        }

        private fun obj(): JsonObject {
            i++; val m = LinkedHashMap<String, JsonElement>()
            while (true) {
                ws()
                if (peek() == '}') { i++; return JsonObject(m) }
                if (peek() == ',') { i++; continue }                                   // stray or doubled comma
                val (key, colonDone) = key()
                if (!colonDone) { ws(); if (peek() == ':') i++ }                       // a missing colon is fine
                m[key] = value()
                ws()
                if (i < s.length && s[i] == ',') i++
            }
        }

        /** The key and whether its colon was already read (written inside the quotes). */
        private fun key(): Pair<String, Boolean> {
            val c = peek()
            if (c == '"' || c == '\'') {
                val k = str(c)
                // `"file:"x"`: the key lost its closing quote, so the quote that ended it is really the opening quote of the value.
                if (k.endsWith(":") && k.length > 1 && k.dropLast(1).none { it == '"' }) { val t = k.dropLast(1).trim(); if (t.isNotEmpty()) { i--; return t to true } }
                return k to false
            }
            val st = i
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '-' || s[i] == '$')) i++
            if (i == st) fail()
            return s.substring(st, i) to false
        }

        private fun arr(): JsonArray {
            i++; val l = ArrayList<JsonElement>()
            while (true) {
                ws()
                if (peek() == ']') { i++; return JsonArray(l) }
                if (peek() == ',') { i++; continue }
                l += value()
                ws()
                if (i < s.length && s[i] == ',') i++
            }
        }

        private fun str(q: Char): String {
            i++; val b = StringBuilder()
            while (true) {
                if (i >= s.length) fail()
                val c = s[i++]
                when {
                    c == q -> return b.toString()
                    c == '\\' -> {
                        if (i >= s.length) fail()
                        when (val e = s[i++]) {
                            'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000C')
                            'u' -> { if (i + 4 > s.length) fail(); b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> b.append(e)
                        }
                    }
                    else -> b.append(c)
                }
            }
        }

        private fun bare(): JsonElement {
            val st = i
            while (i < s.length && s[i] !in ",]} \t\r\n") i++
            val t = s.substring(st, i)
            return when {
                t == "true" -> JsonPrimitive(true)
                t == "false" -> JsonPrimitive(false)
                t == "null" -> JsonNull
                t.toDoubleOrNull() != null -> JsonPrimitive(t.toDouble().let { d -> if (d == Math.rint(d) && !t.contains('.') && !t.contains('e', true)) d.toLong() as Number else d })
                else -> fail()
            }
        }
    }
}
