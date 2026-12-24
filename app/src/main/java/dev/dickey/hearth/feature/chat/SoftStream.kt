package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.feature.sealed.Sealed
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.dickey.hearth.reply.TexInline
import kotlin.math.exp

/** How streamed text comes in. The one place for the numbers; the desktop app has the same names and values. */
object Soft {
    /** A new word goes from nothing to full strength in this time, easing out (cubic). */
    const val FADE_MS = 250L
    /** How soft a word is when it begins to show, in dp; sharp at the end. */
    const val BLUR_PX = 6f
    /** What arrives is let out over this time, so a burst becomes a flow. */
    const val SPREAD_MS = 320L
    /** A word whose end has not come is shown as it is after this time. */
    const val WORD_WAIT_MS = 400L
    /** The same for a line of code, and for a link that is not closed. */
    const val LINE_WAIT_MS = 1000L
    /** When the answer is complete, the rest is out in this time. */
    const val END_MS = 300L
    /** More than this many letters waiting are there at once and do not fade. */
    const val BACKLOG_CHARS = 2000
    /** After this long without a frame (the app was away) nothing is played back. */
    const val AWAY_MS = 700L
    /** An answer that has ended is there, whole and still, at the latest after this. */
    const val LATEST_MS = END_MS + FADE_MS + 500
    /** How fast the list follows a line that was added: most of the way in this time. */
    const val GLIDE_MS = 90L
}

/**
 * Where a reply that is still arriving may stop on screen: after whole words, never inside a half-written mark, link or formula, and never
 * inside a table or one of our blocks, which appear whole. A code block may stop after each line.
 */
object SoftCuts {
    /** Blocks that are drawn from their whole text. Any other fence is code and shows line by line. */
    private val whole = setOf("mermaid", "chart", "card", "calc", "artifact", "choices", "form", "map", "weather", "audio", "device", "details", "diff", "timeline", "compare", "steps", "gauge", "board", "sources", "ui")
    private val onlyMark = Regex("^\\s*(?:[-*+]|\\d{1,9}[.)]?|#{1,6}|>|[-*+] \\[.?]?|[-*_`~$]+)\\s*$")
    private val separator = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-*:?\\s*)*$")
    fun drawnWhole(f: Fence) = f.info.substringBefore(' ').lowercase() in whole

    /** [cuts] = the places, in order. [openAt] = where something begins that has to be whole first and is not, or -1. */
    class Result(val cuts: IntArray, val openAt: Int)

    /** The places after [from] (a boundary between blocks). [live] = more may come. [patience] = how long the end was waited for: 1 = half a word may go, 2 = also half a line of code and an open link, 3 = nothing came for that long: also half an address. [pages] = a piece of HTML is drawn while it is written (feature/sealed), so it comes line by line. */
    fun find(s: String, from: Int, live: Boolean, patience: Int = 0, pages: Boolean = false): Result {
        val out = ArrayList<Int>(); var openAt = -1
        var p = from
        while (p < s.length) {
            val nl = s.indexOf('\n', p); val end = if (nl < 0) s.length else nl; val next = if (nl < 0) s.length else nl + 1
            val line = s.substring(p, end); val t = line.trim()
            val f = Markdown.fenceOpen(t)
            if (f != null) {
                var q = next; var closed = -1; val lines = ArrayList<Int>()
                while (q < s.length) {
                    val e = s.indexOf('\n', q).let { if (it < 0) s.length else it }
                    if (Markdown.isFenceClose(s.substring(q, e).trim(), f)) { closed = e; break }
                    if (e < s.length) lines += e + 1
                    q = e + 1
                }
                if (nl < 0 && live) { openAt = p; break }                      // the name of the block may still be coming
                val drawn = if (pages && closed < 0 && f.info.substringBefore(' ').equals("artifact", ignoreCase = true)) lines.filter { Sealed.beginsPiece(s, next, it) } else emptyList()
                out += drawn
                if (!drawnWhole(f)) { out += lines; if (closed < 0 && live && patience >= 2 && lines.isNotEmpty() && s.last() != '\n' && !s.substring(lines.last()).trim().let { t -> t.isNotEmpty() && t.all { it == f.char } }) out += s.length }
                if (closed < 0) { if (live) { if (if (drawnWhole(f)) drawn.isEmpty() else lines.isEmpty()) openAt = p } else out += s.length; break }
                out += closed; p = minOf(closed + 1, s.length)
                continue
            }
            if (t.startsWith("$$") && !(t.length > 3 && t.endsWith("$$"))) {
                var q = next; var closed = -1
                while (q < s.length) { val e = s.indexOf('\n', q).let { if (it < 0) s.length else it }; if (s.substring(q, e).trim().endsWith("$$")) { closed = e; break }; q = e + 1 }
                if (closed < 0) { if (live) openAt = p else out += s.length; break }
                out += closed; p = minOf(closed + 1, s.length)
                continue
            }
            if (t.startsWith("|") || '|' in t && nl >= 0 && isSeparator(s, next)) {
                var q = p; var done = false
                while (q < s.length) {
                    val e = s.indexOf('\n', q).let { if (it < 0) s.length else it }
                    if ('|' !in s.substring(q, e)) { done = e < s.length || s.substring(q, e).isNotBlank(); break }
                    q = e + 1
                }
                if (!done && live) { openAt = p; break }
                p = minOf(q, s.length)                                       // it shows with what comes after it
                continue
            }
            line(s, p, end, next, nl < 0 && live, patience, out)
            p = next
        }
        if (!live && out.lastOrNull() != s.length) out += s.length
        return Result(out.toIntArray(), openAt)
    }

    /** Plain text: after every word. */
    fun words(s: String, from: Int, live: Boolean, patience: Int): Result {
        val out = ArrayList<Int>()
        for (k in from + 1 until s.length) if (!s[k - 1].isWhitespace() && s[k].isWhitespace() || wide(s[k - 1])) out += k
        if (!live || patience > 0) out += s.length
        return Result(out.toIntArray(), -1)
    }

    private fun isSeparator(s: String, at: Int): Boolean {
        val e = s.indexOf('\n', at).let { if (it < 0) s.length else it }
        val l = s.substring(at, e); return '|' in l && '-' in l && separator.matches(l)
    }

    /** One line of ordinary text from [p] to [end]. [growing] = its end has not come yet. */
    private fun line(s: String, p: Int, end: Int, next: Int, growing: Boolean, patience: Int, out: MutableList<Int>) {
        val l = s.substring(p, end)
        if (l.isBlank()) { if (!growing) out += next; return }
        // Pieces that show as one: a picture, a file on a line of its own, the address behind a link, a formula.
        val shut = ArrayList<IntRange>(); var hold = Int.MAX_VALUE
        val lead = l.length - l.trimStart().length
        if ((l.startsWith("![", lead) || l.startsWith("[", lead)) && "](files/" in l) { if (growing && patience < 2) return; shut += 0 until l.length }
        var i = 0
        while (i < l.length) {
            when (l[i]) {
                '`' -> { val e = l.indexOf('`', i + 1); if (e < 0) break; i = e }
                '[' -> {
                    val b = l.indexOf(']', i)
                    val t = if (b >= 0 && b + 1 < l.length && l[b + 1] == '(') Links.target(l, b) else null
                    if (t != null) { shut += (if (i > 0 && l[i - 1] == '!') i - 1 else b) until t.second; i = t.second - 1 }
                    else if (growing && patience < (if (b >= 0 && ' ' !in l.substring(b)) 3 else 2) && (b < 0 || b == l.length - 1 || l[b + 1] == '(')) { hold = if (i > 0 && l[i - 1] == '!') i - 1 else i; break }
                }
                '$' -> {
                    val e = Markdown.mathEnd(l, i)
                    if (e > 0) { shut += i until e + 1; i = e }
                    else if (growing && patience < 2 && i + 1 < l.length && !l[i + 1].isWhitespace() && !l[i + 1].isDigit() && l.length - i < 80) { hold = i; break }
                }
                else -> {}
            }
            i++
        }
        for (k in 1..l.length) {
            if (k > hold) return
            if (k == l.length) break
            val word = !l[k - 1].isWhitespace() && l[k].isWhitespace() || wide(l[k - 1])
            if (!word || shut.any { k > it.first && k <= it.last } || onlyMark.matches(l.substring(0, k))) continue
            out += p + k
        }
        if (!growing) out += next
        else if ((patience > 0 || wide(l.last())) && !onlyMark.matches(l)) {
            // Not the marks at its end: they may be half of what they will be.
            val e = l.trimEnd('*', '_', '~', '`').length
            if (e > 0 && (out.lastOrNull() ?: 0) < p + e) out += p + e
        }
    }

    /** Scripts without spaces: every character is a place to stop. */
    private fun wide(c: Char) = c in '\u3040'..'\u30ff' || c in '\u3400'..'\u9fff' || c in '\uac00'..'\ud7a3' || c in '\u3000'..'\u3002' || c in '\uff00'..'\uffef'
}

/** The marks a cut leaves open are closed for the drawing, so `**bold te` is bold from its first word and never shows its stars. */
object SoftMarks {
    private val marker = Regex("^\\s*(?:[-*+] |\\d+[.)] |#{1,6} |>|\\||```|~~~).*")

    /** What to put after `s.substring(from, at)`. [live] = the line may still get its closing mark. */
    fun closing(s: String, from: Int, at: Int, live: Boolean): String {
        if (at <= from) return ""
        // The piece the marks belong to: a list item or heading is its own line, a paragraph all of its lines.
        var a = s.lastIndexOf('\n', at - 1).let { if (it < from) from else it + 1 }
        if (a >= at) return ""
        var b = s.indexOf('\n', at).let { if (it < 0) s.length else it }
        val quote = s.startsWith(">", a)
        if (quote || !marker.matches(s.substring(a, b))) {
            while (a > from) { val q = if (a >= 2) s.lastIndexOf('\n', a - 2) + 1 else 0; val l = s.substring(maxOf(q, from), a - 1); if (l.isBlank() || l.startsWith(">") != quote || !quote && marker.matches(l)) break; a = maxOf(q, from) }
            while (b < s.length) { val e = s.indexOf('\n', b + 1).let { if (it < 0) s.length else it }; val l = s.substring(b + 1, e); if (l.isBlank() && e < s.length || l.startsWith(">") != quote || !quote && marker.matches(l)) break; b = e }
        }
        val u = s.substring(a, at); val all = s.substring(a, b); val open = live && b == s.length
        val stack = ArrayList<String>(); var i = 0
        fun assume(n: Int) = open && i + n < u.length && !u[i + n].isWhitespace() && (i == 0 || !u[i - 1].isLetterOrDigit())
        while (i < u.length) {
            val c = u[i]
            if (c == '`') {
                val e = u.indexOf('`', i + 1); if (e > i) { i = e + 1; continue }
                if (i + 1 < u.length && (all.indexOf('`', i + 1) > 0 || assume(1))) { stack += "`"; break }
            }
            val address = Links.bareAt(u, i); if (address != null) { i += address.length; continue }
            if (u[i] == '$') { val e = Markdown.mathEnd(u, i); if (e > 0) { i = e + 1; continue } }
            if (u.startsWith("**", i)) {
                val e = u.indexOf("**", i + 2); if (e > i + 2) { i = e + 2; continue }
                if (i + 2 < u.length && (all.indexOf("**", i + 2) > i + 2 || assume(2))) stack += "**"
                i += 2; continue
            }
            if ((u[i] == '*' || u[i] == '_') && i + 1 < u.length && !u[i + 1].isWhitespace() && (u[i] == '*' || i == 0 || !u[i - 1].isLetterOrDigit())) {
                val e = u.indexOf(u[i], i + 1); if (e > i + 1) { i = e + 1; continue }
                if (all.indexOf(u[i], i + 1) > i + 1 || assume(1)) stack += u[i].toString()
            }
            if (u[i] == '[') {
                val e = all.indexOf("](", i); val t = if (e > i) Links.target(all, e) else null
                if (t != null) { if (t.second <= u.length) { i = t.second; continue }; if (e >= u.length) stack += all.substring(e, t.second) }
            }
            i++
        }
        return stack.asReversed().joinToString("")
    }
}

/** Lets out what has arrived, a whole word at a time and evenly, each arrival within [Soft.SPREAD_MS]. Time is passed in. */
class WordPace(private val plain: Boolean = false, private val pages: Boolean = false) {
    private class Cut(val end: Int, val weight: Int, val at: Long)

    /** Characters of the text on screen. */
    var shown = 0
        private set
    /** The last step put a long backlog on screen at once. */
    var jumped = false
        private set
    /** Something is waiting to go out, so the next frame is wanted. */
    var moving = false
        private set
    /** Where something begins that has to be whole first and is not, or -1. */
    var openAt = -1
        private set
    /** Something has arrived but may not go out yet, and will after a while: half a word, half a line of code, a link that is not closed. */
    fun holding(now: Long) = shown < seen && now - maxOf(tailAt, cameAt) <= Soft.LINE_WAIT_MS + 60

    private var waiting = emptyList<Cut>()
    private var credit = 0.0
    private var seen = 0
    private var tailAt = 0L
    private var cameAt = 0L
    private var goal = 0
    private var endedAt = -1L
    private var last = -1L
    private var cutsFor = Triple(-1, false, -1)

    fun seed(n: Int) { shown = n; seen = n; goal = n; waiting = emptyList(); credit = 0.0 }

    /** [base] = a boundary between blocks at or before what is shown. [away] = the screen was not drawn for a while. */
    fun step(s: String, base: Int, live: Boolean, now: Long, away: Boolean = false): Int {
        val dt = if (last < 0 || waiting.isEmpty()) 0L else now - last; last = now
        jumped = false
        if (s.length < seen) { cutsFor = Triple(-1, false, -1); if (s.length < shown) seed(s.length) }
        if (s.length > seen && goal >= seen) tailAt = now
        if (s.length != seen) cameAt = now
        seen = s.length
        if (live) endedAt = -1 else if (endedAt < 0) endedAt = now
        scan(s, base, live, now)
        if (waiting.isEmpty()) { moving = false; credit = 0.0; return shown }
        if (away || dt > Soft.AWAY_MS || waiting.sumOf { it.weight } > Soft.BACKLOG_CHARS) { jumped = true; out(waiting.size); return shown }
        // Fast enough that everything is out in time: each arrival has its own deadline.
        var sum = 0; var rate = 0.0; var late = 0
        waiting.forEachIndexed { i, c ->
            sum += c.weight
            val left = (if (endedAt >= 0) minOf(c.at + Soft.SPREAD_MS, endedAt + Soft.END_MS) else c.at + Soft.SPREAD_MS) - now
            // The last bit before a deadline is no reason to hurry all that follows.
            if (left <= 0) late = i + 1 else rate = maxOf(rate, sum / maxOf(left.toDouble(), 2.0 * dt))
        }
        credit += rate * dt
        var n = 0; var spent = 0
        for (c in waiting) { if (n >= late && spent + c.weight > credit) break; spent += c.weight; n++ }
        credit = (credit - spent).coerceAtLeast(0.0)
        out(n)
        return shown
    }

    /** Finds the places to stop again when the text grew, ended, or was waited for long enough. */
    private fun scan(s: String, base: Int, live: Boolean, now: Long) {
        val patience = (now - tailAt).let { if (it >= Soft.LINE_WAIT_MS) (if (now - cameAt >= Soft.LINE_WAIT_MS) 3 else 2) else if (it >= Soft.WORD_WAIT_MS) 1 else 0 }
        val key = Triple(s.length, live, patience)
        if (key == cutsFor) return
        cutsFor = key
        val from = base.coerceAtMost(shown)
        val r = if (plain) SoftCuts.words(s, from, live, patience) else SoftCuts.find(s, from, live, patience, pages)
        openAt = r.openAt
        val old = waiting.associateBy { it.end }; var p = shown
        waiting = r.cuts.filter { it > shown }.map { e -> old[e] ?: Cut(e, (e - p).coerceIn(1, BIG), if (patience > 0) now - Soft.SPREAD_MS else now).also { p = e } }
        val g = waiting.lastOrNull()?.end ?: shown
        if (g != goal) { goal = g; if (patience == 0) tailAt = now }
    }

    private fun out(n: Int) { if (n > 0) { shown = waiting[n - 1].end; waiting = waiting.drop(n) }; moving = waiting.isNotEmpty() }
    /** A table, a line of code or a link counts as this many letters, however long it is. */
    private companion object { const val BIG = 20 }
}

/** What of one block is still coming in: runs of characters with the time they came, oldest first. Everything before them is still. */
class BlockFade(val born: Long) {
    class Run(val start: Int, val end: Int, val born: Long)
    var length = 0
        private set
    var runs: List<Run> = emptyList()
        private set
    fun grow(to: Int, now: Long, still: Boolean) {
        runs = runs.filter { !over(it.born, now) && it.start < to }
        if (to > length && !still) runs = runs + Run(length, to, now)
        length = to
    }
    fun busy(now: Long) = !over(born, now) || runs.any { !over(it.born, now) }

    companion object {
        /** Long before anything: a block that is simply there. */
        const val STILL = Long.MIN_VALUE / 2
        fun over(born: Long, now: Long) = now - born >= Soft.FADE_MS
        /** 0 = not there yet, 1 = there. Ease out. */
        fun progress(born: Long, now: Long): Float {
            val x = ((now - born).toFloat() / Soft.FADE_MS).coerceIn(0f, 1f); val y = 1 - x
            return 1 - y * y * y
        }
    }
}

/** What of a text is still coming in, for the view that draws it. */
class SoftRuns(val stream: SoftStream, val fade: BlockFade, val blur: Boolean = true)

class SoftBlock(val block: MdBlock, val fade: BlockFade, val runs: SoftRuns)

/**
 * One reply on its way in. [step] is called by the frame clock; the screen draws [blocks] and reads [now] only while something fades.
 * It outlives the list item that shows it: the finished copy of the reply, or the same one scrolled back, carries on with it.
 */
@Stable
class SoftStream(private val calm: Boolean = false, private val plain: Boolean = false, private val pages: Boolean = false) {
    var blocks by mutableStateOf<List<SoftBlock>>(emptyList())
        private set
    var now by mutableLongStateOf(0L)
        private set
    /** The same as [now], for whoever must not be drawn again when it changes. */
    var time = 0L
        private set
    /** The whole text is out and the answer has ended. */
    var done = false
        private set
    /** Every word is still. */
    var rested = true
        private set
    var text = ""
        private set
    var live = true
        private set
    /** The one row that calls [step]: the newest. It gives this back when it leaves, and a row still on screen takes it. */
    var owner by mutableStateOf<Any?>(null)
    val pace = WordPace(plain, pages)
    val shown get() = pace.shown
    private val model = StreamModel(pages)

    /** Start with [s] already there, still. */
    fun seed(s: String, live: Boolean = true) {
        text = s; this.live = live
        val at = if (live && !plain) SoftCuts.find(s, 0, true, pages = pages).cuts.lastOrNull() ?: 0 else s.length
        pace.seed(at); build(0, still = true)
    }

    /** True when neither a word waits for a frame nor one still fades. */
    fun resting(s: String, live: Boolean) = rested && !pace.moving && s == text && live == this.live && (live || done)

    fun step(s: String, live: Boolean, now: Long, away: Boolean = false) {
        val changed = live != this.live || s.length < text.length
        text = s; this.live = live
        val before = pace.shown
        val n = pace.step(s, if (plain) pace.shown else model.base, live, now, away)
        if (!live && n >= s.length) { if (!done) { done = true; build(now, calm || pace.jumped) } }
        else { done = false; if (n != before || changed) build(now, calm || pace.jumped) }
        time = now
        rested = blocks.none { it.fade.busy(now) }
        this.now = now
    }

    private fun build(now: Long, still: Boolean) {
        val list = when {
            plain -> listOf(MdBlock.Code("", text.substring(0, pace.shown)))
            done -> Markdown.parse(text)
            else -> model.update(text, pace.shown, live).let { it.stable + it.tail }
        }
        val old = blocks
        blocks = list.mapIndexed { i, b ->
            val o = old.getOrNull(i)?.takeIf { it.block::class == b::class }
            val f = o?.fade ?: BlockFade(if (still) BlockFade.STILL else now)
            val len = lengthOf(b)
            if (len != f.length) f.grow(len, now, still)
            if (o != null && (o.block === b || o.block == b)) o else SoftBlock(b, f, SoftRuns(this, f, blur = b !is MdBlock.Code))
        }
    }

    companion object {
        /** The length of what a block of text draws; blocks that come in as one have none. */
        fun lengthOf(b: MdBlock): Int = when (b) {
            is MdBlock.Para -> of(b.spans); is MdBlock.Heading -> of(b.spans); is MdBlock.Item -> of(b.spans); is MdBlock.Quote -> of(b.spans)
            is MdBlock.Checklist -> b.items.sumOf { of(it.spans) }; is MdBlock.Callout -> of(b.spans)
            is MdBlock.Code -> b.text.length
            else -> 0
        }
        fun of(s: List<Span>) = s.sumOf { if (it.math != null) TexInline.of(it.math).length else it.text.length }
    }
}

/**
 * A streaming reply as blocks, built append-only: whatever ends at a blank line outside any fence is parsed once and kept; only the
 * open region after it (the paragraph or block still being written) is parsed again as more text is shown.
 */
class StreamModel(private val pages: Boolean = false) {
    /** Everything before this is parsed for good. */
    var base = 0
        private set
    private var stable: List<MdBlock> = emptyList()
    private var checklists = 0

    class Snapshot(val stable: List<MdBlock>, val tail: List<MdBlock>)

    /** The blocks of the first [shown] characters of [full]. */
    fun update(full: String, shown: Int = full.length, live: Boolean = true): Snapshot {
        if (shown < base) { base = 0; stable = emptyList(); checklists = 0 }
        val vis = StreamCut.visible(full.substring(base, shown), half = true, pages = pages)
        val (done, open) = StreamSplit.split(vis)
        if (done.isNotEmpty()) {
            stable = stable + Markdown.parse(done, checklists)
            checklists = stable.count { it is MdBlock.Checklist }
            base += done.length
        }
        val marks = if (base + open.length == shown) SoftMarks.closing(full, base, shown, live) else ""
        return Snapshot(stable, Markdown.parse(open + marks, checklists))
    }
}

/** A reply that streams, for the list item that shows it next: its finished copy, or the same one after scrolling back. */
object StreamHandoff {
    private var current: SoftStream? = null
    @Synchronized fun put(s: SoftStream) { current = s }
    /** The stream that [text] carries on, if there is one. */
    @Synchronized fun take(text: String): SoftStream? {
        val s = current ?: return null
        val head = s.text.trimEnd()
        return if (head.isNotEmpty() && text.startsWith(head)) s else null
    }
    @Synchronized fun drop(s: SoftStream) { if (current === s) current = null }
}

/** A streaming reply split in two: the first part ends at a blank line outside any fence and never changes again; the second is still growing. */
object StreamSplit {
    fun split(visible: String): Pair<String, String> {
        val lines = visible.split('\n')
        var fence: Fence? = null; var math = false; var at = -1; var pos = 0
        for (i in lines.indices) {
            val t = lines[i].trim(); val f = fence
            if (f != null) { if (Markdown.isFenceClose(t, f)) fence = null }
            else if (Markdown.fenceOpen(t) != null) fence = Markdown.fenceOpen(t)
            else if (math) { if (t.endsWith("$$")) math = false }
            else if (t.startsWith("$$") && !(t.length > 2 && t.endsWith("$$"))) math = true
            else if (t.isEmpty() && i > 0 && i < lines.size - 1) at = pos - 1
            pos += lines[i].length + 1
        }
        return if (at <= 0) "" to visible else visible.substring(0, at) to visible.substring(at)
    }
}
