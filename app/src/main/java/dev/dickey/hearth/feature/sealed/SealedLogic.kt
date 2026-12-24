package dev.dickey.hearth.feature.sealed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs

/**
 * The rules of the sealed view, without Android: which pages are drawn, what a page may tell the app, how often, how tall it stands.
 * A page is written by a model that may have read a hostile mail or web page, so everything that comes out of it is checked here.
 */
object Sealed {
    /** Off: every chat looks as it did. The one switch for pages inside replies. */
    const val ON = false

    /** A larger block is not drawn in the chat: it keeps its card. */
    const val MAX_BLOCK = 256 * 1024
    private const val LOOK = 300
    /** So many pages run inside one reply; later ones keep their card. */
    const val PER_REPLY = 3
    /** While a reply is still being written: too little to tell a piece from a whole page. */
    private const val ENOUGH = 16

    /** A piece of a page, not a whole one. A whole page keeps the card it has. */
    fun isPiece(html: String): Boolean {
        val start = html.trim().take(LOOK).lowercase()
        return start.isNotEmpty() && "<!doctype" !in start && "<html" !in start
    }

    fun draws(html: String) = isPiece(html) && html.toByteArray().size <= MAX_BLOCK
    /** True when what [s] holds from [from] to [to] is enough to be drawn as a piece. Looks at its beginning only. */
    fun beginsPiece(s: String, from: Int, to: Int) = drawsDraft(s.substring(from, minOf(to, from + LOOK * 2)))
    fun drawsDraft(html: String) = html.trim().length >= ENOUGH && isPiece(html) && html.length <= MAX_BLOCK
}

/** What a page may tell the app. Nothing else is understood. */
sealed interface PageMsg {
    /** The height of its content in CSS pixels, which are dp here. */
    data class Height(val h: Int) : PageMsg
    /** What it wants back the next time it is shown: JSON the app never reads. */
    data class State(val json: String) : PageMsg
    /** Words for the message box. Never sent by the app. */
    data class Say(val text: String) : PageMsg
    /** A link to offer. The app asks. */
    data class Link(val url: String) : PageMsg
    /** The finger is on something that slides sideways. */
    data object Hold : PageMsg
    /** The frame saw a script fail, or a number that did not come out. Only counted. */
    data class Fault(val kind: String, val at: String, val what: String) : PageMsg
    /** One of ours, but more than it may hold: left out. */
    data object TooMuch : PageMsg
}

object PageWire {
    /** A longer message ends the page: the frame never sends one. */
    const val MAX = 16 * 1024
    const val MAX_STATE = 8 * 1024
    const val MAX_SAY = 2_000
    const val MAX_LINK = 2_048
    const val MAX_HEIGHT = 100_000
    private const val DEPTH = 32

    /** The message, or null for anything that is not one of ours. The frame never sends such a thing, so it ends the page. */
    fun read(text: String): PageMsg? {
        if (text.length > MAX || !shallow(text)) return null
        val o = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return null
        if (o.whole("v") != 1L) return null
        fun only(vararg names: String) = o.size == names.size + 2 && names.all { it in o }
        fun PageMsg?.orLeft(): PageMsg = this ?: PageMsg.TooMuch
        return when (o.word("t")) {
            "height" -> o.whole("h")?.takeIf { only("h") && it in 1..MAX_HEIGHT }?.let { PageMsg.Height(it.toInt()) }
            "state" -> if (only("s")) o.getValue("s").toString().takeIf { it.length <= MAX_STATE }?.let { PageMsg.State(it) }.orLeft() else null
            "say" -> o.word("text")?.takeIf { only("text") }?.let { t -> t.takeIf { it.length <= MAX_SAY }?.let(::clean)?.takeIf { it.isNotEmpty() }?.let { PageMsg.Say(it) }.orLeft() }
            "link" -> o.word("url")?.takeIf { only("url") }?.let { u -> (if (link(u)) PageMsg.Link(u) else null).orLeft() }
            "hold" -> if (only()) PageMsg.Hold else null
            "fault" -> {
                val kind = o.word("kind"); val at = o.word("when"); val what = o.word("what")
                if (only("kind", "when", "what") && (kind == "script" || kind == "text") && (at == "load" || at == "use") && what != null && what.length <= 200) PageMsg.Fault(kind, at, clean(what)) else null
            }
            else -> null
        }
    }

    fun link(url: String) = url.length <= MAX_LINK && url.startsWith("https://", ignoreCase = true) && url.none { it <= ' ' || it == '\u007f' }

    /**
     * Words as a person reads them. Characters that draw as nothing or turn the text around are left out: what lands in the message
     * box is what the person sees there, with nothing hidden in it for the assistant.
     */
    fun clean(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i); i += Character.charCount(cp)
            when {
                Character.isWhitespace(cp) || Character.getType(cp) == Character.SPACE_SEPARATOR.toInt() -> if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
                cp == 0x200d || cp == 0xfe0f -> out.appendCodePoint(cp)                                       // parts of an emoji
                cp in 0xfe00..0xfe0e || cp in 0xe0100..0xe01ef || cp in BLANK -> {}
                Character.getType(cp).toByte() in HIDDEN -> {}
                else -> out.appendCodePoint(cp)
            }
        }
        return out.toString().trim()
    }

    private val BLANK = setOf(0x2800, 0x3164, 0x115f, 0x1160, 0xffa0, 0x034f, 0x17b4, 0x17b5)
    private val HIDDEN = setOf(Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED)

    /** False for brackets inside brackets beyond any real message: reading such a one could use up the stack. */
    private fun shallow(text: String): Boolean {
        var depth = 0; var quoted = false; var i = 0
        while (i < text.length) {
            when (val ch = text[i]) {
                '\\' -> if (quoted) i++
                '"' -> quoted = !quoted
                else -> if (!quoted) { if (ch == '{' || ch == '[') { if (++depth > DEPTH) return false } else if (ch == '}' || ch == ']') depth-- }
            }
            i++
        }
        return true
    }

    private fun JsonObject.word(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.whole(k: String) = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
}

/** How much a page may say: about ten messages a second, bursts of thirty. The rest is dropped unread, and a flood ends the page. */
class MsgBudget(private val now: () -> Long) {
    enum class Verdict { Read, Drop, End }
    private var left = BURST.toDouble()
    private var at = now()
    private var spanAt = at
    private var inSpan = 0

    fun take(length: Int): Verdict {
        if (length > PageWire.MAX) return Verdict.End
        val t = now()
        if (t - spanAt >= SPAN_MS) { spanAt = t; inSpan = 0 }
        if (++inSpan > FLOOD) return Verdict.End
        left = minOf(BURST.toDouble(), left + (t - at) * EACH_SECOND / 1000.0); at = t
        if (left < 1) return Verdict.Drop
        left -= 1
        return Verdict.Read
    }

    companion object { const val EACH_SECOND = 10; const val BURST = 30; const val FLOOD = 300; const val SPAN_MS = 10_000L }
}

/** One wish for each real tap: the app saw the finger go down and up on the page itself, or a key press on it. */
class TapGate(private val slop: Float, private val now: () -> Long) {
    private var x = 0f; private var y = 0f; private var downAt = 0L; private var clean = false
    private var tapAt: Long? = null

    fun down(px: Float, py: Float) { x = px; y = py; downAt = now(); clean = true; tapAt = null }
    fun move(px: Float, py: Float) { if (abs(px - x) > slop || abs(py - y) > slop) clean = false }
    fun up() { if (clean && now() - downAt <= PRESS_MS) tapAt = now(); clean = false }
    /** A second finger, or the chat took the gesture over. */
    fun cancel() { clean = false }
    /** Enter, Space or the middle of a D-pad. */
    fun key() { tapAt = now() }

    /** True once after a tap, and only shortly after it. */
    fun take(): Boolean { val ok = tapAt?.let { now() - it <= FRESH_MS } == true; if (ok) tapAt = null; return ok }

    companion object { const val PRESS_MS = 700L; const val FRESH_MS = 1_000L }
}

/** Whether a drag that began on a slider belongs to the slider. Up and down is always the chat's. */
class SideDrag(private val least: Float) {
    private var held = false; private var settled = false
    fun down() { held = false; settled = false }
    fun hold() { held = true }
    /** [dx], [dy]: the way since the finger went down. True once, at the moment the page takes the gesture. */
    fun move(dx: Float, dy: Float): Boolean {
        if (settled || (abs(dx) < least && abs(dy) < least)) return false
        // Not known yet to be a slider: a sideways drag stays open until the page says so, an up or down one is the chat's.
        val side = abs(dx) > abs(dy) * 1.2f
        if (!side) { settled = true; return false }
        if (!held) return false
        settled = true
        return true
    }
}

/**
 * The height a page stands at. It follows the content; a page whose height depends on the height it is given would grow for ever, so
 * one that keeps changing without a touch is held where it is until the next touch.
 */
class HeightKeeper(private val max: Int = MAX_INLINE, start: Int? = null, private val now: () -> Long) {
    var shown: Int? = start; private set
    /** There is more than the chat shows. */
    var cut = false; private set
    private val changes = ArrayDeque<Long>()
    private var frozen = false

    fun touched() { changes.clear(); frozen = false }

    /** True when the shown height or the cut changed. */
    fun report(h: Int, draft: Boolean = false): Boolean {
        val to = h.coerceIn(1, max); val wasCut = cut; val was = shown
        val t = now()
        if (!draft && was != null && to != was && !frozen) {
            changes.addLast(t)
            while (changes.isNotEmpty() && t - changes.first() > SPAN_MS) changes.removeAt(0)
            if (changes.size > TIMES) frozen = true
        }
        if (!frozen && (was == null || abs(to - was) > 1)) shown = to
        cut = h > (shown ?: to) + 1
        return shown != was || cut != wasCut
    }

    companion object { const val MAX_INLINE = 1_600; const val SPAN_MS = 4_000L; const val TIMES = 24 }
}

/** Whether a page still answers. Only time in which it could have answered counts: not while it is off screen. */
class Pulse(private val now: () -> Long) {
    private var awake = false; private var quiet = 0L; private var quietFrom = 0L
    private var spoke = false; private var silent = 0L; private var silentFrom = 0L

    fun awake(on: Boolean) {
        val t = now()
        if (on && !awake) { quietFrom = t; silentFrom = t } else if (!on && awake) { quiet += t - quietFrom; silent += t - silentFrom }
        awake = on
    }
    /** It answered a question of the app. */
    fun beat() { quiet = 0; quietFrom = now() }
    /** Its document began: its first words are due. */
    fun began() { beat(); silent = 0; silentFrom = now() }
    fun spoke() { spoke = true; beat() }

    val hung: Boolean get() {
        val t = now()
        return quiet + (if (awake) t - quietFrom else 0) > HUNG_MS || (!spoke && silent + (if (awake) t - silentFrom else 0) > FIRST_MS)
    }

    companion object { const val EVERY_MS = 1_500L; const val HUNG_MS = 9_000L; const val FIRST_MS = 6_000L }
}

/**
 * All pages may share one process, so when it ends every page is gone. The one that did it gets the card; the others are loaded again
 * without a word, but no page more than [QUIET] times a minute.
 */
class Blame(private val now: () -> Long) {
    private var hung: String? = null
    private val busy = HashMap<String, Long>()
    private val quiet = HashMap<String, List<Long>>()
    private var lastEnd: Long? = null
    private var guilty: String? = null

    /** The page was loaded or touched. */
    fun busy(key: String) { busy[key] = now() }
    fun hung(key: String) { hung = key }
    fun forget(key: String) { busy.remove(key); quiet.remove(key) }

    /** The process of [key] ended. True = show the card, false = load it again quietly. Called once for each page of that process. */
    fun ended(key: String): Boolean {
        val t = now()
        if (lastEnd?.let { t - it > ONE_MS } != false) {            // the first call of this end: settle who did it
            guilty = hung ?: busy.filterValues { t - it <= RECENT_MS }.maxByOrNull { it.value }?.key
            hung = null
            lastEnd = t
        }
        if (key == guilty) return true
        val before = quiet[key].orEmpty().filter { t - it < SOON_MS }
        if (before.size >= QUIET) return true
        quiet[key] = before + t
        return false
    }

    companion object { const val ONE_MS = 1_000L; const val RECENT_MS = 10_000L; const val SOON_MS = 60_000L; const val QUIET = 2 }
}

/** Which pages are alive. The others show a picture of themselves. */
object LivePlan {
    /** [away]: pixels between the page and the middle of the screen, 0 when it covers it. [live]: running now. */
    data class Spot(val key: String, val onScreen: Boolean, val away: Int = 0, val live: Boolean = false, val pictured: Boolean = false, val touchedAt: Long? = null)

    /** Pages that run at once. They share one process (about 60 MB for the first, a few more for each next one), and a tall one draws up to about 20 MB of tiles. */
    const val CAP = 3
    const val IN_USE_MS = 15_000L

    /**
     * Pages on the screen come first: one the person is using, then those that were never drawn, then those that run already (nothing
     * is swapped without a reason), then the nearest. A page off the screen may stay as it is while there is room, but is never started.
     */
    fun pick(spots: List<Spot>, now: Long, cap: Int = CAP): Set<String> = spots.filter { it.onScreen || it.live }.sortedWith(
        compareBy<Spot>({ !it.onScreen }, { !(it.touchedAt != null && now - it.touchedAt <= IN_USE_MS) }, { it.pictured && !it.live }, { it.pictured }, { !it.live }, { it.away }, { it.key }),
    ).take(cap).mapTo(LinkedHashSet()) { it.key }
}

/** The words of a page, for when the page itself cannot be shown. */
object PageWords {
    private val SKIP = listOf("script", "style", "svg", "template", "head", "title")
    private val BREAK = setOf("p", "div", "br", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6", "section", "article", "header", "footer", "ul", "ol", "table", "details", "summary", "label", "button", "hr", "pre", "fieldset", "legend", "option", "dt", "dd", "figure", "figcaption")
    private val NAMED = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "middot" to "·", "times" to "×", "minus" to "−", "ndash" to "–", "mdash" to "—", "hellip" to "…", "deg" to "°", "euro" to "€", "bull" to "•", "rarr" to "→", "larr" to "←", "frac12" to "½")

    fun of(html: String, max: Int = 4_000): String {
        val out = StringBuilder()
        var i = 0
        while (i < html.length && out.length < max * 2) {
            val ch = html[i]
            if (ch == '<') {
                if (html.startsWith("<!--", i)) { i = html.indexOf("-->", i + 4).let { if (it < 0) html.length else it + 3 }; continue }
                val end = tagEnd(html, i)
                val name = html.substring(i + 1, minOf(html.length, i + 20)).trimStart('/').takeWhile { it.isLetterOrDigit() }.lowercase()
                if (name.isEmpty() && html.getOrNull(i + 1) != '/' && html.getOrNull(i + 1) != '!') { out.append('<'); i++; continue }
                if (name in SKIP && html.getOrNull(i + 1) != '/' && html.getOrNull(end - 2) != '/') {
                    val close = html.indexOf("</$name", end, ignoreCase = true)
                    i = if (close < 0) html.length else tagEnd(html, close)
                    continue
                }
                if (name in BREAK) out.append('\n') else if (name == "td" || name == "th") out.append("  ")
                i = end
            } else if (ch == '&') {
                val semi = html.indexOf(';', i).takeIf { it in i + 2..i + 10 }
                val word = semi?.let { entity(html.substring(i + 1, it)) }
                if (word != null) { out.append(word); i = semi + 1 } else { out.append('&'); i++ }
            } else { out.append(if (ch == '\n' || ch == '\r' || ch == '\t') ' ' else ch); i++ }
        }
        val lines = out.split('\n').map { l -> l.trim().split(Regex(" {2,}")).joinToString(" · ") }.filter { it.isNotBlank() }
        val text = lines.joinToString("\n")
        return if (text.length > max) text.take(max).trimEnd() + "…" else text
    }

    private fun tagEnd(s: String, from: Int): Int {
        var i = from + 1; var quote = ' '
        while (i < s.length) {
            val c = s[i]
            if (quote != ' ') { if (c == quote) quote = ' ' } else if (c == '"' || c == '\'') { if (s[i - 1] == '=') quote = c } else if (c == '>') return i + 1
            i++
        }
        return s.length
    }

    private fun entity(name: String): String? {
        if (!name.startsWith("#")) return NAMED[name]
        val n = if (name.getOrNull(1) in listOf('x', 'X')) name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
        return n?.takeIf { it in 0x20..0x10ffff && it !in 0xd800..0xdfff }?.let { String(Character.toChars(it)) }
    }
}

/** JSON with room for nothing but itself: what goes into a page. */
internal fun Json.short(e: JsonElement): String = encodeToString(JsonElement.serializer(), e)
