package dev.dickey.hearth.feature.chat

import java.text.Normalizer

/**
 * Finding words inside one chat: what counts as the same words, which matches there are, and which one we are at. Pure, and the
 * same as the desktop's `find.rs` (both are tested on docs/fixtures/find-in-chat.json).
 */
object FindLogic {
    /** One line of the chat and the pieces of text in it (a paragraph, a cell, a caption), in reading order. */
    data class Line(val key: String, val pieces: List<String>)

    /** One match: the [nth] in piece [piece] of the line [key]. */
    data class Match(val key: String, val piece: Int, val nth: Int)

    /** Whether the whole chat was looked at. [Saved]: all of the copy on this device, while the server cannot be asked for more. */
    enum class Older { Done, Searching, Failed, Saved }

    /** The matches from the oldest to the newest, and the one we are at (-1: there is none). */
    data class Found(val matches: List<Match> = emptyList(), val at: Int = -1) {
        val current: Match? get() = matches.getOrNull(at)
        /** Counted from the newest, so it stays the same when older messages come in. */
        val number: Int get() = matches.size - at
        /** To the one before; from the oldest around to the newest. */
        fun up() = if (matches.isEmpty()) this else copy(at = if (at <= 0) matches.size - 1 else at - 1)
        fun down() = if (matches.isEmpty()) this else copy(at = if (at >= matches.size - 1) 0 else at + 1)
    }

    /** A text as it is compared: one entry per letter, with the part of the text it came from. */
    private class Folded(val letters: IntArray, val from: IntArray, val to: IntArray)

    private fun plain(cp: Int): Int = when (cp) {
        0x2018, 0x2019, 0x201A, 0x02BC -> '\''.code
        0x201C, 0x201D, 0x201E -> '"'.code
        in 0x2010..0x2015, 0x2212 -> '-'.code
        'ø'.code -> 'o'.code; 'ł'.code -> 'l'.code; 'đ'.code -> 'd'.code; 'ı'.code -> 'i'.code; 'ς'.code -> 'σ'.code
        else -> cp
    }

    private fun mark(cp: Int) = cp in 0x300..0x36F

    /** The letter without case and without its accents. */
    private fun letter(cp: Int): Int {
        val low = Character.toLowerCase(cp)
        if (low < 0xC0) return if (Character.isWhitespace(low) || low == 0xA0) ' '.code else low
        if (Character.isWhitespace(low) || low == 0x202F) return ' '.code
        val apart = Normalizer.normalize(String(Character.toChars(low)), Normalizer.Form.NFD)
        val first = apart.codePointAt(0); val rest = apart.substring(Character.charCount(first))
        return plain(if (rest.isNotEmpty() && rest.all { mark(it.code) }) first else low)
    }

    private fun fold(s: String): Folded {
        val letters = IntArray(s.length * 2); val from = IntArray(s.length * 2); val to = IntArray(s.length * 2)
        var n = 0; var i = 0
        fun add(l: Int, a: Int, b: Int) { letters[n] = l; from[n] = a; to[n] = b; n++ }
        while (i < s.length) {
            val cp = s.codePointAt(i); val end = i + Character.charCount(cp)
            when {
                // An accent written by itself belongs to the letter before it.
                mark(cp) -> if (n > 0) to[n - 1] = end
                cp == 'ß'.code || cp == 'ẞ'.code -> repeat(2) { add('s'.code, i, end) }
                cp == 'æ'.code || cp == 'Æ'.code -> { add('a'.code, i, end); add('e'.code, i, end) }
                cp == 'œ'.code || cp == 'Œ'.code -> { add('o'.code, i, end); add('e'.code, i, end) }
                else -> add(letter(cp), i, end)
            }
            i = end
        }
        return Folded(letters.copyOf(n), from.copyOf(n), to.copyOf(n))
    }

    private fun Folded.trimmed(): IntArray {
        var a = 0; var b = letters.size
        while (a < b && letters[a] == ' '.code) a++
        while (b > a && letters[b - 1] == ' '.code) b--
        return letters.copyOfRange(a, b)
    }

    private fun Folded.at(what: IntArray, i: Int): Boolean { for (k in what.indices) if (letters[i + k] != what[k]) return false; return true }

    /** Words made ready to be looked for. */
    class Query(text: String) {
        internal val letters = fold(text).trimmed()
        val isBlank get() = letters.isEmpty()
        /** Where they are in [text], each place once, from left to right. */
        fun ranges(text: String): List<IntRange> {
            if (isBlank || text.isEmpty()) return emptyList()
            val f = fold(text); val out = ArrayList<IntRange>(); var i = 0
            while (i + letters.size <= f.letters.size) {
                if (!f.at(letters, i)) { i++; continue }
                val end = f.to[i + letters.size - 1]
                out += f.from[i] until end
                i += letters.size
                while (i < f.letters.size && f.from[i] < end) i++
            }
            return out
        }
        override fun equals(other: Any?) = other is Query && other.letters.contentEquals(letters)
        override fun hashCode() = letters.contentHashCode()
    }

    /** All matches in [lines], at the place [was] was at; the newest when there was none. */
    fun search(lines: List<Line>, query: Query, was: Found = Found()): Found {
        val all = ArrayList<Match>()
        if (!query.isBlank) lines.forEach { l -> l.pieces.forEachIndexed { p, text -> repeat(query.ranges(text).size) { all += Match(l.key, p, it) } } }
        if (all.isEmpty()) return Found()
        val old = was.current ?: return Found(all, all.size - 1)
        val same = all.indexOf(old)
        return Found(all, if (same >= 0) same else (all.size - was.number).coerceIn(0, all.size - 1))
    }

    /** The one line of the bar. "No matches" only when everything was looked at. */
    fun line(query: Query, found: Found, older: Older): String {
        if (query.isBlank) return ""
        val more = when (older) { Older.Done, Older.Saved -> null; Older.Searching -> SEARCHING; Older.Failed -> FAILED }
        val count = if (found.current == null) null else "${found.number} of ${found.matches.size}"
        return listOfNotNull(count, more).joinToString(" · ").ifEmpty { if (older == Older.Saved) NONE_SAVED else NONE }
    }

    /** Where a match is drawn: which of the [drawn] texts of its line, and the letters in it. */
    data class Drawn(val index: Int, val range: IntRange)

    /**
     * The match [m] among the texts that are drawn; null when its piece is drawn as something else (a picture, a chart's own letters)
     * or is not to be seen now.
     */
    fun locate(pieces: List<String>, m: Match, query: Query, drawn: List<String>): Drawn? {
        val said = pieces.map { fold(it).trimmed().asList() }
        val want = said.getOrNull(m.piece)?.takeIf { it.isNotEmpty() } ?: return null
        val letters = drawn.map(::fold)
        val texts = letters.map { it.trimmed().asList() }
        val same = texts.indices.filter { texts[it] == want }
        // Fewer or more than were said: what stands around it tells which one it is.
        val i = when (same.size) { said.count { it == want } -> same[said.take(m.piece).count { it == want }]; 0 -> null; else -> beside(said, texts, m.piece) }
        if (i != null) return query.ranges(drawn[i]).getOrNull(m.nth)?.let { Drawn(i, it) }
        // With a sign or a mark beside it. A text that is another piece is not it.
        letters.forEachIndexed { n, t ->
            if (texts[n] in said) return@forEachIndexed
            val at = (0..t.letters.size - want.size).firstOrNull { t.at(want.toIntArray(), it) } ?: return@forEachIndexed
            return query.ranges(drawn[n]).filter { it.first >= t.from[at] }.getOrNull(m.nth)?.let { Drawn(n, it) }
        }
        return null
    }

    /** The text that belongs to the piece [at] when as many of both as can be are paired in their order. */
    private fun beside(said: List<List<Int>>, texts: List<List<Int>>, at: Int): Int? {
        // How many pairs there are from here on.
        val left = Array(said.size + 1) { IntArray(texts.size + 1) }
        for (i in said.indices.reversed()) for (j in texts.indices.reversed()) left[i][j] = if (said[i] == texts[j]) left[i + 1][j + 1] + 1 else maxOf(left[i + 1][j], left[i][j + 1])
        var i = 0; var j = 0
        while (i <= at && j < texts.size) when {
            said[i] == texts[j] -> { if (i == at) return j; i++; j++ }
            left[i + 1][j] >= left[i][j + 1] -> i++
            else -> j++
        }
        return null
    }

    /** Is [text] one of the [pieces], and not a word of the app beside them ("Copy")? */
    fun says(pieces: List<String>, text: String): Boolean {
        val t = fold(text)
        return pieces.any { p -> val want = fold(p).trimmed(); want.isNotEmpty() && (0..t.letters.size - want.size).any { t.at(want, it) } }
    }

    const val SEARCHING = "Searching older messages…"
    const val FAILED = "Older messages couldn’t be loaded"
    const val NONE = "No matches"
    const val NONE_SAVED = "No matches in the saved copy"
}
