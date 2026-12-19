package dev.dickey.hearth.feature.chat

import kotlin.math.exp

/**
 * Paced reveal of streamed text, by characters, driven by the frame clock. The server sends bursts; this releases them as an even flow:
 * - the rate follows the backlog (about backlog / [drainSec]), kept inside [minCps]..[maxCps] and smoothed, so it never lurches;
 * - while the stream is live the last [holdChars] characters are held back, so a gap in the network does not freeze the text mid-word;
 * - when the stream ends the rest flows out in about [finishSec] seconds;
 * - [calm] (reduced motion) releases the backlog in whole words, a chunk every [calmMs] ms, with no ramp.
 * Pure (time is passed in), so it is tested without a screen.
 */
class Pacer(
    private val calm: Boolean = false,
    private val minCps: Double = 40.0,
    private val maxCps: Double = 600.0,
    private val drainSec: Double = 0.6,
    private val finishSec: Double = 0.5,
    private val holdChars: Int = 24,
    private val smoothMs: Double = 180.0,
    private val calmMs: Long = 300,
    /** A live stream that has said nothing for this long gets its held-back tail released. */
    private val idleReleaseMs: Long = 1200,
) {
    /** Characters of the text drawn so far. */
    var shown = 0
        private set
    /** The current reveal speed, characters a second. */
    var cps = minCps
        private set
    private var pos = 0.0
    private var lastLen = 0
    private var lastGrowth = 0L
    private var lastChunk = Long.MIN_VALUE / 2
    private var finishCps = 0.0

    /** Start from [n] characters already on screen (a reply that went from streaming to settled in the list). */
    fun seed(n: Int) { shown = n; pos = n.toDouble() }

    /** Advance by [dtMs] toward [full]. [live] = the stream is still open. Returns the count of characters to draw. */
    fun step(full: String, dtMs: Long, nowMs: Long, live: Boolean = true): Int {
        if (full.length < shown) { shown = full.length; pos = shown.toDouble() }                // the text got shorter (replaced): never run past it
        if (full.length != lastLen) { lastLen = full.length; lastGrowth = nowMs }
        val held = live && nowMs - lastGrowth < idleReleaseMs
        val limit = if (held) maxOf(shown, full.length - holdChars) else full.length
        val backlog = limit - pos
        if (backlog <= 0.0) { cps = minCps; return shown }
        if (calm) {
            if (nowMs - lastChunk < calmMs) return shown
            lastChunk = nowMs
            var to = limit
            // whole words: back up to the last space unless that would show nothing
            if (held) { val cut = full.lastIndexOf(' ', limit - 1); if (cut + 1 > shown) to = cut + 1 }
            pos = to.toDouble(); shown = safe(full, to).coerceAtLeast(shown)
            return shown
        }
        if (!live && finishCps == 0.0) finishCps = maxOf(minCps, backlog / finishSec)       // the end: one steady rate that clears the rest in ~finishSec
        if (live) finishCps = 0.0
        val target = if (live) (backlog / drainSec).coerceIn(minCps, maxCps) else finishCps
        val k = 1 - exp(-dtMs / (if (live) smoothMs else smoothMs / 2))
        cps += (target - cps) * k
        pos = minOf(limit.toDouble(), pos + cps * dtMs / 1000.0)
        val to = safe(full, pos.toInt())
        if (to > shown) shown = to
        return shown
    }

    /** True when there is nothing more to reveal right now (so the caller can stop polling every frame). */
    fun caughtUp(full: String, live: Boolean): Boolean = shown >= (if (live) maxOf(shown, full.length - holdChars) else full.length)

    /** Never cut between the two halves of a character made of a surrogate pair. */
    private fun safe(full: String, to: Int) = if (to in 1 until full.length && full[to - 1].isHighSurrogate()) to - 1 else to

    /** The reply was stopped or replaced: show everything now. */
    fun flush(full: String) { shown = full.length; pos = shown.toDouble(); cps = minCps }
}

/**
 * A streaming reply as blocks, built append-only: whatever ends at a blank line outside any fence is parsed once and kept; only the
 * open region after it (the paragraph or block still being written) is parsed again as more text is shown.
 */
class StreamModel {
    private var base = 0
    private var stable: List<MdBlock> = emptyList()
    private var checklists = 0

    class Snapshot(val stable: List<MdBlock>, val tail: List<MdBlock>)

    fun update(shown: String): Snapshot {
        if (shown.length < base) { base = 0; stable = emptyList(); checklists = 0 }
        val rest = shown.substring(base)
        val vis = StreamCut.visible(rest)
        val (done, open) = StreamSplit.split(vis)
        if (done.isNotEmpty()) {
            stable = stable + Markdown.parse(done, checklists)
            checklists = stable.count { it is MdBlock.Checklist }
            base += done.length
        }
        return Snapshot(stable, Markdown.parse(open, checklists))
    }
}

/** What was on screen when a streaming reply was replaced by its settled copy (a different list item): the settled one carries on from there. */
object StreamHandoff {
    private var head = ""
    private var shown = 0
    private var at = 0L
    @Synchronized fun put(text: String, shown: Int, now: Long = System.currentTimeMillis()) { head = text.take(48); this.shown = shown; at = now }
    /** The count already shown, if [text] is the reply that was just handed over. */
    @Synchronized fun take(text: String, now: Long = System.currentTimeMillis()): Int? {
        val ok = head.isNotEmpty() && now - at < 5000 && text.startsWith(head) && text.length > shown
        val n = shown
        if (ok) { head = ""; return n }
        return null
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
