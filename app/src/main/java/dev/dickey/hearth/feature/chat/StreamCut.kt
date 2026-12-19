package dev.dickey.hearth.feature.chat

/**
 * What of a half-arrived reply may be drawn. Text streams; a block that is not whole yet is held back and appears whole, once:
 * a code or component fence that is still open, a `$$` formula that is still open, and a table that is still being written.
 */
object StreamCut {
    fun visible(text: String): String {
        val lines = text.replace("\r\n", "\n").split('\n')
        var open = -1                       // index of the line that opened a fence not closed yet
        var math = -1
        lines.forEachIndexed { i, l ->
            val t = l.trim()
            if (open >= 0) { if (t == "```") open = -1 }
            else if (t.startsWith("```")) open = i
            else if (math >= 0) { if (t.endsWith("$$")) math = -1 }
            else if (t.startsWith("$$") && !(t.length > 2 && t.endsWith("$$"))) math = i
        }
        var cut = listOf(open, math).filter { it >= 0 }.minOrNull() ?: lines.size
        // a table in progress: pipe rows at the very end (one trailing newline does not end it; a blank line or other text does)
        if (cut == lines.size) {
            val end = if (lines.size > 1 && lines.last().isEmpty()) lines.size - 1 else lines.size
            var k = end
            while (k > 0 && lines[k - 1].contains('|') && lines[k - 1].isNotBlank()) k--
            if (k < end) cut = k
        }
        return lines.take(cut).joinToString("\n")
    }
}
