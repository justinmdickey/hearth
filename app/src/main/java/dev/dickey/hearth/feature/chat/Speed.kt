package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.asObj
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.floor

/** What one turn wrote, thinking included: tokens per second while the model was writing, the tokens, and the tenths of a second it wrote for. */
data class LastRun(val tokPerSec: Int, val tokens: Long, val tenths: Long)

/**
 * How fast the model writes, from a chat's events and when they arrived. The desktop has the same in `linux/core/src/speed.rs`, and both
 * are held to `docs/fixtures/speed.json`.
 *
 * Tokens are only counted by the server, when a message ends ([last] is made of those counts). In between [live] estimates them from how
 * much was written, by how much text a token was in this chat so far. A server with `liveSpeed` says how much, thinking and tool arguments
 * included, and how long each message took; otherwise it is the text that arrived. What cannot be measured is null, never a guess.
 */
class SpeedMeter {
    private class Turn { var tokens = 0L; var measured = 0.0; var ms = 0L; var broken = false }

    /** A message being written. [first]: when the first of it was seen, [firstSize] what was there then. */
    private class Step(val stamp: String?, val model: String?, val claude: Boolean) {
        var first: Long? = null; var firstSize = 0
        var size = 0; var thought = 0; var thinks = false; var argued = false
        /** The most that arrived within [AT_ONCE]. */
        var burst = 0; var burstAt = 0L; var burstSize = 0
        /** The server counts, so what arrives is not counted here. */
        var counted = false
        /** How much there was when, and when the last of it was heard of. */
        var key = ""; val points = ArrayDeque<Pair<Long, Int>>(); var heard = 0L

        fun point(t: Long, n: Int, at: Long) {
            heard = at
            if (points.lastOrNull()?.first == t) points.removeAt(points.lastIndex)
            points.addLast(t to n)
            while (points.size > 2 && points[1].first <= t - WINDOW) points.removeAt(0)
        }
    }

    private var turn: Turn? = null
    private var step: Step? = null
    /** Until then, what arrives may be the beginning of an answer sent again to somebody who joined in the middle of it. */
    private var quietUntil = Long.MIN_VALUE
    /** The timestamp of the message that ended last. */
    private var ended: String? = null
    private var model: String? = null
    private var size = 0.0
    private var tokens = 0.0

    /** The last turn, from its end until the next one begins. */
    @get:Synchronized var last: LastRun? = null
        private set

    /**
     * The chat was attached at [at]. What happened before went by unseen, so a turn that goes on ([running]) has no average. [missed]: the
     * entries that came with it, [all]: the chat's.
     */
    @Synchronized fun joined(at: Long, running: Boolean, missed: List<JsonObject>, all: List<JsonObject> = missed) {
        turn = null; step = null; quietUntil = at + SETTLES
        val answers = { entries: List<JsonObject> -> entries.mapNotNull { e -> e.obj("message")?.takeIf { it.str("role") == "assistant" } } }
        // The last turn is still the last one when nothing was answered after it.
        if (running || answers(missed).lastOrNull()?.let { it.str("timestamp") != ended } == true) last = null
        if (tokens == 0.0) answers(all.takeLast(HISTORY)).forEach { if (!claude(it)) learn(it, sizeOf(it["content"]), false) }
    }

    /** One `pi.event`, which arrived at [at] (milliseconds of a clock that only goes forward). */
    @Synchronized fun event(e: JsonObject, at: Long) {
        when (e.str("type")) {
            "agent_start" -> { turn = Turn(); step = null; last = null; quietUntil = Long.MIN_VALUE }
            "agent_settled" -> { last = turn?.let(::result); turn = null; step = null }
            "message_start" -> e.obj("message")?.takeIf { it.str("role") == "assistant" }?.let { start(it, at) }
            "message_update" -> e.obj("assistantMessageEvent")?.let { update(it, at) }
            "message_progress" -> progress(e.long("chars") ?: return, e.long("ms") ?: return, at)
            "message_end" -> e.obj("message")?.takeIf { it.str("role") == "assistant" }?.let { end(it, e.long("generatingMs") ?: 0L, at) }
        }
    }

    /** Tokens per second right now, about; null when nothing is being written or it cannot be said yet. */
    @Synchronized fun live(at: Long): Int? {
        val s = step ?: return null
        val (t, n) = s.points.lastOrNull() ?: return null
        if (at - s.heard > STALE || s.points.size < 3) return null
        val (t0, n0) = s.points.lastOrNull { it.first <= t - WINDOW } ?: s.points.first()
        val per = perToken(s.model) ?: if (s.claude) return null else GUESS
        if (t - t0 < ENOUGH) return null
        return round((n - n0) / per * 1000 / (t - t0)).toInt().takeIf { it > 0 }
    }

    private fun start(m: JsonObject, at: Long) {
        val stamp = m.str("timestamp")
        // Hearth's own engine says once more that a message starts, right before it ends.
        if (stamp != null && step?.stamp == stamp) return
        // The server's own words: no model wrote them.
        if (m.str("provider") == "hearth") { step = null; return }
        val s = Step(stamp, m.str("model"), claude(m)).also { step = it }
        val content = m["content"]
        if (content !is JsonArray || content.isEmpty()) return
        val texts = content.count { it.asObj()?.str("type") == "text" }
        s.first = at; s.firstSize = sizeOf(content)
        arrived(s, if (texts > 0) "text${texts - 1}" else "", s.firstSize, at)
    }

    private fun update(e: JsonObject, at: Long) {
        val type = e.str("type").orEmpty()
        if (type == "start") return
        val s = step ?: Step(null, null, true).also { step = it }
        if (s.first == null) s.first = at
        if (type.startsWith("thinking")) s.thinks = true
        val n = when {
            type.endsWith("_delta") -> sizeOf(e.str("delta").orEmpty())
            // A call that came whole.
            type == "toolcall_end" && !s.argued -> e.obj("toolCall")?.get("arguments")?.let { sizeOf(it.toString()) } ?: 0
            else -> 0
        }
        if (type == "toolcall_delta") s.argued = true
        if (type.startsWith("thinking")) s.thought += n
        if (n > 0) arrived(s, type.substringBefore('_') + (e.long("contentIndex") ?: 0), n, at)
    }

    /** The server's count: all there is of the message, and for how long it is being written. */
    private fun progress(chars: Long, ms: Long, at: Long) {
        val s = step ?: Step(null, null, false).also { step = it }
        // The first count, or another attempt at the message.
        if (!s.counted || chars < s.size || s.points.lastOrNull()?.let { ms < it.first } == true) s.points.clear()
        s.counted = true; s.size = chars.toInt()
        s.point(ms, s.size, at)
    }

    private fun arrived(s: Step, key: String, n: Int, at: Long) {
        if (s.counted) return
        // Something else was written meanwhile that is not sent as it is written (thinking, or a tool's input).
        if (key != s.key && s.points.lastOrNull()?.let { at - it.first > GAP } == true) s.points.clear()
        s.key = key; s.size += n
        if (at - s.burstAt > AT_ONCE || s.burstSize == 0) { s.burstAt = at; s.burstSize = 0 }
        s.burstSize += n; s.burst = maxOf(s.burst, s.burstSize)
        if (at >= quietUntil) s.point(at, s.size, at)
    }

    /** [took]: how long the server says the model wrote, 0 when it does not. */
    private fun end(m: JsonObject, took: Long, at: Long) {
        val s = step.also { step = null }
        ended = m.str("timestamp")
        if (m.str("provider") == "hearth") return
        val made = m.obj("usage")?.long("output") ?: 0L
        val shown = sizeOf(m["content"])
        // A message that was cut off carries the count it began with, and so does one whose count is far too small for its text.
        val counted = made > 0 && m.str("stopReason").let { it != "aborted" && it != "error" } && shown <= made * MOST
        val t = turn
        if (!counted) { if (shown > 0 || (s?.size ?: 0) > 0) t?.broken = true; return }
        val first = s?.first
        if (t != null) {
            t.tokens += made
            val per = perToken(m.str("model")) ?: GUESS
            if (took > 0) {
                t.measured += made; t.ms += took
            } else if (s != null && !s.counted && first != null && at - first >= SHORTEST && maxOf(s.firstSize, s.burst) / per <= made / 2.0) {
                // What was there at the first sight was written before the clock ran.
                t.measured += made - s.firstSize / per; t.ms += at - first
            }
        }
        learn(m, shown, s != null && s.thinks && s.thought == 0)
    }

    private fun result(t: Turn): LastRun? {
        // A step too short to time counts as written at the speed of the others; when too much is like that, nothing is said.
        if (t.broken || t.ms < 1000 || t.measured < t.tokens * 0.7) return null
        val rate = t.measured * 1000 / t.ms
        return if (rate < 1) null else LastRun(round(rate).toInt(), t.tokens, round(t.tokens / rate * 10))
    }

    /** [hidden]: the model thought and did not show it, so its tokens say nothing about the text. */
    private fun learn(m: JsonObject, shown: Int, hidden: Boolean) {
        val usage = m.obj("usage") ?: return
        val made = usage.long("output") ?: return
        val unseen = (usage.long("reasoning") ?: 0L) > 0 && m.arr("content")?.none { it.asObj()?.str("type") == "thinking" } == true
        if (hidden || unseen || made < 10 || shown < made * LEAST || shown > made * MOST) return
        if (m.str("model") != model) { model = m.str("model"); size = 0.0; tokens = 0.0 }
        size += shown; tokens += made
        if (tokens > REMEMBERS) { size /= 2; tokens /= 2 }
    }

    private fun perToken(of: String?): Double? = if (tokens > 0 && (of == null || of == model)) size / tokens else null
    private fun claude(m: JsonObject) = m.str("api") == "claude-code"
    private fun round(x: Double): Long = floor(x + 0.5).toLong()

    /** How much text there is, in letters. One of Chinese, Japanese or Korean counts for three: a token is about one of those, and four of ours. */
    private fun sizeOf(text: String): Int = text.sumOf { (if (it < '\u2e80') 1 else 3).toInt() }
    private fun sizeOf(content: JsonElement?): Int = when (content) {
        is JsonPrimitive -> sizeOf(content.content)
        is JsonArray -> content.sumOf { b ->
            val o = b.asObj()
            when (o?.str("type")) {
                "text" -> sizeOf(o.str("text").orEmpty())
                "thinking" -> sizeOf(o.str("thinking").orEmpty())
                "toolCall" -> o["arguments"]?.let { sizeOf(it.toString()) } ?: 0
                else -> 0
            }
        }
        else -> 0
    }

    private companion object {
        /** The live number covers this much time, and says nothing before [ENOUGH] of it or once nothing came for [STALE]. In milliseconds. */
        const val WINDOW = 2_500L; const val ENOUGH = 500L; const val STALE = 2_000L
        const val GAP = 1_000L; const val AT_ONCE = 50L; const val SHORTEST = 100L; const val SETTLES = 2_000L
        /** Letters in a token before the chat has shown it, and what is believed of a count. */
        const val GUESS = 4.0; const val LEAST = 1.5; const val MOST = 12
        const val REMEMBERS = 8_000; const val HISTORY = 60
    }
}
