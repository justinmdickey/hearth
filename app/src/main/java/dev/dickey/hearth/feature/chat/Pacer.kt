package dev.dickey.hearth.feature.chat

/**
 * Paced reveal of streamed text. The server sends bursts; this releases them as a steady flow: at least [minCps] characters a second,
 * faster as the backlog grows so the screen never lags more than [maxLagMs] behind what has arrived, and always in whole words.
 * Pure (time is passed in), so it is tested without a screen.
 */
class Pacer(private val minCps: Double = 45.0, private val maxLagMs: Long = 500, private val idleReleaseMs: Long = 250) {
    /** Characters of the text drawn so far. */
    var shown = 0
        private set
    private var carry = 0.0
    private var lastGrowth = 0L
    private var lastLen = 0
    /** When each batch of text arrived (end index, ms): every character must be on screen within [maxLagMs] of its arrival. */
    private val arrivals = ArrayDeque<Pair<Int, Long>>()

    /** Each step's newly drawn characters and when (ms), newest last. Only these fade; everything older is static. */
    class Slice(val length: Int, val atMs: Long)
    private val _slices = ArrayDeque<Slice>()
    val slices: List<Slice> get() = _slices

    /** Advance by [dtMs] toward [full]. Returns the new count of drawn characters. */
    fun step(full: String, dtMs: Long, nowMs: Long): Int {
        if (full.length < shown) { shown = full.length; carry = 0.0 }                      // the text got shorter (replaced): never run past it
        if (full.length != lastLen) { if (full.length > lastLen) arrivals.addLast(full.length to nowMs); lastLen = full.length; lastGrowth = nowMs }
        val backlog = full.length - shown
        while (arrivals.isNotEmpty() && arrivals.first().first <= shown) arrivals.removeFirst()
        if (backlog <= 0) return shown
        // fast enough that each batch is complete by its deadline (arrival + maxLag), never slower than the base rate
        var cps = minCps
        for ((end, at) in arrivals) { val left = (at + maxLagMs - nowMs).coerceAtLeast(1); cps = maxOf(cps, (end - shown) * 1000.0 / left) }
        carry += cps * dtMs / 1000.0
        val whole = carry.toInt()
        if (whole <= 0) return shown
        carry -= whole
        var to = minOf(full.length, shown + whole)
        // whole words: run on to the end of the word being revealed
        while (to < full.length && !full[to].isWhitespace() && !full[to - 1].isWhitespace()) to++
        // a word still arriving (no space after it yet) waits, unless nothing new has come for a moment
        if (to == full.length && !full[to - 1].isWhitespace() && nowMs - lastGrowth < idleReleaseMs) {
            val cut = full.lastIndexOfAny(charArrayOf(' ', '\n', '\t'))
            to = if (cut + 1 > shown) cut + 1 else shown
        }
        if (to > shown) { _slices.addLast(Slice(to - shown, nowMs)); shown = to }
        return shown
    }

    /** The reply settled or was stopped: show everything now, nothing left to fade. */
    fun flush(full: String) { shown = full.length; carry = 0.0; _slices.clear(); arrivals.clear() }

    /** (length, opacity) of the recent slices, oldest first; slices older than [fadeMs] are dropped. */
    fun fades(nowMs: Long, fadeMs: Long = 180): List<Pair<Int, Float>> {
        while (_slices.isNotEmpty() && nowMs - _slices.first().atMs >= fadeMs) _slices.removeFirst()
        return _slices.map { it.length to ((nowMs - it.atMs).toFloat() / fadeMs).coerceIn(0f, 1f) }
    }
}

/** A streaming reply split in two: [stable] ends at a blank line outside any fence and never changes again; [tail] is what is still growing. */
object StreamSplit {
    fun split(visible: String): Pair<String, String> {
        val lines = visible.split('\n')
        var fence = false; var math = false; var at = -1; var pos = 0
        for (i in lines.indices) {
            val t = lines[i].trim()
            if (fence) { if (t == "```") fence = false }
            else if (t.startsWith("```")) fence = true
            else if (math) { if (t.endsWith("$$")) math = false }
            else if (t.startsWith("$$") && !(t.length > 2 && t.endsWith("$$"))) math = true
            else if (t.isEmpty() && i > 0 && i < lines.size - 1) at = pos - 1
            pos += lines[i].length + 1
        }
        return if (at <= 0) "" to visible else visible.substring(0, at) to visible.substring(at)
    }
}
