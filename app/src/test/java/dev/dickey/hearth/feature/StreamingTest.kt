package dev.dickey.hearth.feature

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.*
import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class StreamingTest {
    // ---- the pace: a fake clock, whole words ----
    /** Feeds [chunks] (time, text) to a stream and steps it every [frame] ms; gives what was on screen at every frame. */
    private class Seen(val at: Long, val shown: Int, val arrived: Int, val blocks: List<SoftBlock>)
    private fun play(chunks: List<Pair<Long, String>>, end: Long, until: Long, s: SoftStream = SoftStream(), frame: Long = 16): List<Seen> {
        val out = ArrayList<Seen>(); var text = ""; var i = 0; var t = 1000L
        while (t <= 1000 + until) {
            while (i < chunks.size && chunks[i].first + 1000 <= t) text += chunks[i++].second
            s.step(text, t < 1000 + end, t); out += Seen(t - 1000, s.shown, text.length, s.blocks); t += frame
        }
        return out
    }
    private val words = "The quick brown fox jumps over the lazy dog and keeps running far away from here. "
    /** [perSec] words a second for [ms], in uneven bursts. */
    private fun bursts(text: String, perSec: Int, seed: Int = 7): List<Pair<Long, String>> {
        val w = Regex("\\S+\\s*").findAll(text).map { it.value }.toList(); val r = java.util.Random(seed.toLong())
        val out = ArrayList<Pair<Long, String>>(); var t = 0L; var i = 0
        while (i < w.size) { val gap = 40L + r.nextInt(260); val n = maxOf(1, (perSec * gap / 1000).toInt()); out += t to w.subList(i, minOf(w.size, i + n)).joinToString(""); i += n; t += gap }
        return out
    }

    @Test fun `whole words only, in even steps, although the text comes in bursts`() {
        val full = words.repeat(30); val c = bursts(full, 30)
        val seen = play(c, c.last().first, c.last().first)
        for (x in seen) assertTrue("half a word at ${x.shown}", x.shown == 0 || x.shown == full.length || full[x.shown - 1].isWhitespace() || full[x.shown].isWhitespace())
        val steps = seen.zipWithNext { a, b -> b.shown - a.shown }
        assertTrue("a step of ${steps.max()} letters", steps.max() <= 24)
        assertTrue("moves often", steps.count { it > 0 } > c.size * 2)
    }
    private companion object { val answers = java.util.concurrent.ConcurrentHashMap<Int, Triple<String, List<Pair<Long, String>>, List<Seen>>>() }
    /** One long answer at [rate] words a second, played once for all tests that only look at it. */
    private fun answer(rate: Int) = answers.getOrPut(rate) { val full = words.repeat(rate); val c = bursts(full, rate); Triple(full, c, play(c, c.last().first, c.last().first)) }
    @Test fun `never more than 400 ms behind, at 30, 200 and 600 words a second`() {
        for (rate in listOf(30, 200, 600)) {
            val (full, c, seen) = answer(rate)
            for (x in seen) {
                val due = c.filter { it.first <= x.at - 400 }.sumOf { it.second.length }
                assertTrue("$rate a second: ${due - x.shown} letters late at ${x.at}", x.shown >= full.take(due).trimEnd().length)
            }
        }
    }
    @Test fun `a long backlog and what came while away are there at once and still`() {
        val s = SoftStream(); s.step(words.repeat(40), true, 1000)
        assertTrue("d ${s.shown}", s.shown > words.length * 39); assertTrue("e", s.rested)
        val q = SoftStream(); q.step("Hello there ", true, 1000); for (t in 1016L..1600L step 16) q.step("Hello there ", true, t)
        q.step("Hello there " + words.repeat(4), true, 9000); assertTrue("a ${q.shown}", q.shown < words.length); q.step("Hello there " + words.repeat(4), true, 9000 + Soft.AWAY_MS + 1); assertTrue("b ${q.shown}", q.shown > words.length * 3); assertTrue("c", q.rested)
    }
    @Test fun `when the answer ends the rest is out within 300 ms and it is exactly the text`() {
        val full = words.repeat(4).trim() + "\n\n- one **bold** thing\n- two\n\n```kotlin\nval a = 1\n```\n\nDone, `really`."
        val s = SoftStream(); val seen = play(listOf(0L to full), 100, 1000, s)
        assertEquals(full.length, seen.first { it.at >= 100 + Soft.END_MS + 16 }.shown); assertTrue(seen.first { it.at >= 100 }.shown < full.length)
        assertEquals(Markdown.parse(full), s.blocks.map { it.block }); assertTrue(s.done && s.rested)
    }
    @Test fun `half a word waits for its other half, but not for long`() {
        val s = SoftStream(); for (t in 1000L..1300L step 16) s.step("one two thr", true, t)
        assertEquals("one two", "one two thr".take(s.shown).trim())
        assertTrue(s.pace.holding(1300)); for (t in 1300L..1800L step 16) s.step("one two thr", true, t)
        assertEquals(11, s.shown)
    }
    @Test fun `shorter text is never run past, and a pair of surrogates is never cut`() {
        val s = SoftStream(); s.step("one two three four", false, 1000); for (t in 1016L..1400L step 16) s.step("one two three four", false, t)
        s.step("one two", true, 1416); assertTrue(s.shown <= 7)
        val full = "ab\uD83D\uDE00cd \uD83D\uDE00 ".repeat(40); val p = SoftStream(); for (t in 1000L..3000L step 16) { p.step(full, true, t); assertFalse(p.shown in 1 until full.length && full[p.shown - 1].isHighSurrogate()) }
    }

    // ---- the fade ----
    @Test fun `a word fades for 250 ms from when it comes, and only the newest move`() {
        val c = bursts(words.repeat(10), 30); val s = SoftStream(); val seen = play(c, 100_000, c.last().first + 1000, s)
        assertTrue(s.rested)
        assertEquals(0f, BlockFade.progress(1000, 1000)); assertEquals(1f, BlockFade.progress(1000, 1000 + Soft.FADE_MS)); assertTrue(BlockFade.progress(1000, 1125) > 0.8f)
        val t = SoftStream(); play(c, 100_000, 3000, t); val f = t.blocks.last().fade
        assertTrue(f.runs.isNotEmpty() && f.runs.all { it.start > f.length - 200 }); assertEquals(f.length, f.runs.last().end)
        assertTrue(seen.size > 100)
    }
    @Test fun `what is there when a chat opens is still, and what comes after it is not`() {
        val s = SoftStream(); s.seed("It was already here. And th"); assertEquals("It was already here. And", s.blocks.single().let { Markdown.parse("It was already here. And") ; "It was already here. And th".take(s.shown).trim() })
        s.step("It was already here. And this is new ", true, 1000); assertTrue(s.blocks.single().fade.runs.isEmpty() || s.blocks.single().fade.runs.all { it.start >= 24 })
        for (t in 1016L..1200L step 16) s.step("It was already here. And this is new ", true, t)
        assertTrue(s.blocks.single().fade.runs.isNotEmpty())
    }
    @Test fun `with animations off the pace is the same and nothing fades`() {
        val c = bursts(words.repeat(10), 30)
        val a = play(c, 100_000, 5000).map { it.shown }; val s = SoftStream(calm = true); val b = ArrayList<Int>()
        play(c, 100_000, 5000, s).forEach { b += it.shown; assertTrue(it.blocks.all { x -> x.fade.runs.isEmpty() && x.fade.born == BlockFade.STILL }) }
        assertEquals(a, b)
    }

    // ---- never raw, never half ----
    private val rich = "# A **title** here\n\nSome **bold words here** and *slanted ones too*, `code with spaces`, a [link with words](https://example.com/a_b) and \$5 to \$10.\nSecond line of it.\n\n- one **bold item** x\n- two\n  1. inner item\n\n> quoted **words of** it\n> more\n\n- [ ] to do\n- [x] done\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n```kotlin\nval a = 1\n\nval b = 2\n```\n\n---\n\n\$x + y\$ is math.\n\n```chart bar\n| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |\n```\n\nAfter."
    private fun drawn(b: MdBlock): String = when (b) {
        is MdBlock.Para -> b.spans.joinToString("") { it.text }; is MdBlock.Heading -> b.spans.joinToString("") { it.text }; is MdBlock.Quote -> b.spans.joinToString("") { it.text }
        is MdBlock.Item -> b.marker + b.spans.joinToString("") { it.text }; is MdBlock.Code -> b.lang + "|" + b.text; is MdBlock.Checklist -> b.items.joinToString("\n") { it.spans.joinToString("") { s -> s.text } }
        else -> b.toString()
    }
    @Test fun `on every way to the end only pieces of the finished text are on screen`() {
        val end = Markdown.parse(rich)
        for (rate in listOf(5, 30, 200)) for (seed in 1..6) {
            // Cut anywhere, also inside marks and words.
            val r = java.util.Random(seed * 31L); val c = ArrayList<Pair<Long, String>>(); var i = 0; var t = 0L
            while (i < rich.length) { val n = 1 + r.nextInt(rate); c += t to rich.substring(i, minOf(rich.length, i + n)); i += n; t += 20 + r.nextInt(100) }
            for (x in play(c, t + 10, t + 700)) {
                assertTrue(x.blocks.size <= end.size)
                x.blocks.forEachIndexed { k, b ->
                    assertEquals("block $k at ${rich.take(x.shown).takeLast(30)}", end[k]::class, b.block::class)
                    assertTrue("drew <${drawn(b.block)}> at <${rich.take(x.shown).takeLast(40)}>", drawn(end[k]).startsWith(drawn(b.block).trimEnd()))
                }
            }
        }
    }
    /** The desktop's test: a block never turns into another, words are only added, and nothing above the last block changes. */
    @Test fun `what is on the page only ever grows`() {
        for (rate in listOf(10, 30, 200)) {
            val c = bursts(rich, rate); var before = emptyList<Pair<kotlin.reflect.KClass<*>, String>>()
            for (x in play(c, c.last().first, c.last().first + 600)) {
                val now = x.blocks.map { it.block::class to drawn(it.block).trimEnd() }
                assertTrue("a block went away", now.size >= before.size)
                before.forEachIndexed { i, (k, t) -> assertEquals(k, now[i].first); assertTrue("<$t> turned into <${now[i].second}>", now[i].second.startsWith(t)); if (i < before.size - 1) assertEquals(t, now[i].second) }
                before = now
            }
        }
    }
    @Test fun `nothing for long in the middle, and no frame brings much more than its share`() {
        for (rate in listOf(30, 200, 600)) {
            val (_, c, all) = answer(rate); val seen = all.filter { it.at <= c.last().first - 300 }.drop(40)
            val share = rate * 6.0 * 16 / 1000
            assertTrue("$rate: ${seen.zipWithNext { a, b -> b.shown - a.shown }.max()} in a frame, the share is $share", seen.zipWithNext { a, b -> b.shown - a.shown }.max() <= share * 4 + 14)
            val moves = seen.zipWithNext().filter { (a, b) -> b.shown > a.shown }.map { it.second.at }; assertTrue("$rate: still for ${moves.zipWithNext { a, b -> b - a }.max()} ms", moves.zipWithNext { a, b -> b - a }.max() <= 200)
        }
    }
    @Test fun `half a line of code and an open link wait a second, not for ever`() {
        val code = "```kotlin\nval a = 1\nval lo"; val s = SoftStream(); for (t in 1000L..1900L step 16) s.step(code, true, t)
        assertEquals("val a = 1", (s.blocks.single().block as MdBlock.Code).text); assertTrue(s.pace.holding(1900))
        for (t in 1916L..2200L step 16) s.step(code, true, t)
        assertEquals("val a = 1\nval lo", (s.blocks.single().block as MdBlock.Code).text)
        val l = SoftStream(); for (t in 1000L..1900L step 16) l.step("see [the gui", true, t)
        assertEquals("see", drawn(l.blocks.single().block).trim())
        for (t in 1916L..2200L step 16) l.step("see [the gui", true, t)
        assertEquals("see [the gui", drawn(l.blocks.single().block))
    }
    @Test fun `any place to cut is safe`() {
        val odd = listOf("```", "~~~\n", "\$\$", "| a |\n|--", "[", "[a](", "![x](files/", "> ", "> [!", "- ", "- [", "é**ü", "``\n``", "\\", "\\(", "\$x", "*", "#", "1.", "\n\n\n", "   ", "```ui\n{", "```rust\n", "a | b\n---|---\n1 | 2")
        for (t in odd) for (live in listOf(true, false)) {
            val s = SoftStream(); for (n in 0L until 90) s.step(t, live, 1000 + n * 16)
            if (!live) { assertTrue("<$t>", s.done); assertEquals(Markdown.parse(t), s.blocks.map { it.block }) } else assertFalse(s.done)
        }
    }
    @Test fun `code comes line by line`() {
        val s = SoftStream(); val text = "Here:\n\n```kotlin\nval a = 1\nval b = 2\nval c"
        for (t in 1000L..1450L step 16) s.step(text, true, t)
        assertEquals("val a = 1\nval b = 2", (s.blocks.last().block as MdBlock.Code).text)
    }
    @Test fun `gliding goes part of the way, reaches the end and does not pass it`() {
        var left = 72f; var n = 0; while (left > 0) { val d = Glide.step(left, 16, false); assertTrue(d <= left && d < 20); left -= d; n++ }
        assertTrue("frames $n", n in 15..45); assertEquals(72f, Glide.step(72f, 16, true))
    }

    @Test fun `the model parses finished blocks once and only the open paragraph again`() {
        val m = StreamModel(); val full = "First paragraph.\n\nSecond one is longer.\n\n- [ ] a\n\nThird being writ"
        var first: List<MdBlock>? = null
        for (n in 1..full.length) {
            val s = m.update(full, n)
            if (s.stable.size >= 2 && first == null) first = s.stable
            if (first != null) assertTrue("kept blocks are the same objects", s.stable.take(first.size).zip(first).all { (a, b) -> a === b })
        }
        val end = m.update(full)
        assertEquals(Markdown.parse(full).filterIsInstance<MdBlock.Checklist>().map { it.index }, (end.stable + end.tail).filterIsInstance<MdBlock.Checklist>().map { it.index })
        assertEquals(Markdown.parse(full).size, end.stable.size + end.tail.size)
        assertEquals(0, m.update("short").stable.size)        // text replaced by something shorter: starts over
    }
    @Test fun `the finished copy carries on with the stream of the live one`() {
        val live = SoftStream(); live.step("Night saver wins, by about ", true, 1000); StreamHandoff.put(live)
        assertNull(StreamHandoff.take("Different reply"))
        assertSame(live, StreamHandoff.take("Night saver wins, by about 165 dollars a year."))
        StreamHandoff.drop(live); assertNull(StreamHandoff.take("Night saver wins, by about 165 dollars a year."))
    }

    // ---- what may be drawn of a half-arrived reply ----
    @Test fun `an open fence or a table being written is held back`() {
        assertEquals("Hello", StreamCut.visible("Hello\n```python\nprint(1)"))
        assertEquals("Hello\n", StreamCut.visible("Hello\n\n| a | b |\n|---|---|\n| 1 |"))
        assertEquals("Hello\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\nDone", StreamCut.visible("Hello\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\nDone"))   // a blank line ended the table
        assertEquals("a\n```x\ny\n```\nb", StreamCut.visible("a\n```x\ny\n```\nb"))
        assertEquals("x", StreamCut.visible("x\n\$\$\na^2"))
        assertEquals("plain streaming text", StreamCut.visible("plain streaming text"))
    }
    @Test fun `a block appears whole when its fence closes, never half`() {
        val full = "Say it first.\n\n```chart bar\n| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |\n```\n\nAfter."
        for (n in 0..full.length) {
            val b = Markdown.parse(StreamCut.visible(full.take(n)))
            assertTrue("half chart at $n", b.none { it is MdBlock.Code && it.lang == "chart" })
            assertTrue("half table at $n", b.none { it is MdBlock.Table && it.rows.size < 2 })
        }
        assertTrue(Markdown.parse(StreamCut.visible(full)).any { it is MdBlock.Chart })
    }
    @Test fun `split keeps the stable part fixed as text grows`() {
        val a = StreamSplit.split("one\n\ntwo\n\nthr"); val b = StreamSplit.split("one\n\ntwo\n\nthree and more")
        assertEquals(a.first, b.first); assertEquals("one\n\ntwo", a.first)
        assertEquals("" to "no blank line yet", StreamSplit.split("no blank line yet"))
        assertEquals("" to "```\na\n\nb", StreamSplit.split("```\na\n\nb"))                      // a blank line inside a fence is not a boundary
    }
    @Test fun `checklists keep their numbers across the split`() {
        val whole = Markdown.parse("- [ ] a\n\nmid\n\n- [ ] b").filterIsInstance<MdBlock.Checklist>().map { it.index }
        val (s, t) = StreamSplit.split("- [ ] a\n\nmid\n\n- [ ] b")
        val parts = Markdown.parse(s) + Markdown.parse(t, Markdown.parse(s).count { it is MdBlock.Checklist })
        assertEquals(whole, parts.filterIsInstance<MdBlock.Checklist>().map { it.index })
    }

    // ---- irregular chunks from a (fake) server ----
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Before fun up() = host.start()
    @After fun down() { scope.cancel(); host.stop() }

    @Test fun `irregular chunks from the server are shown as a steady, never-ahead flow that ends exactly on the text`() = runBlocking {
        host.session("s1"); host.acceptNext()
        val client = dev.dickey.hearth.net.PiHostClient(OkHttpClient(), scope, dev.dickey.hearth.net.Backoff(10, 50))
        client.connect(ServerConfig(host.address, host.token))
        eventually { client.isConnected }
        val chunks = listOf("Night saver ", "wins, by about $165 a year, because the car charges overnight and the day rate hardly matters. ", "Here is", " the ", "table:\n\n| Plan | Year |\n|---|---|\n| Flex | 1240 |\n| Night | 1145 |\n\n", "Done.")
        val full = chunks.joinToString("")
        var t = TranscriptReducer.applyEvent(Transcript(), buildJsonObject { put("type", "message_update"); put("assistantMessageEvent", buildJsonObject { put("type", "text_start"); put("contentIndex", 0) }) })
        val pacer = SoftStream(); var now = 1000L; var arrived = ""
        val sizes = ArrayList<Int>()
        for ((i, c) in chunks.withIndex()) {
            arrived += c
            t = TranscriptReducer.applyEvent(t, buildJsonObject { put("type", "message_update"); put("assistantMessageEvent", buildJsonObject { put("type", "text_delta"); put("contentIndex", 0); put("delta", c) }) })
            val live = (t.items.last() as AssistantItem)
            assertTrue(live.streaming); assertEquals(arrived, live.text)
            // frames until the next burst (bursty: 0 ms, 300 ms, 40 ms, 600 ms ...)
            repeat(listOf(1, 19, 3, 38, 12, 0)[i]) { now += 16; pacer.step(live.text, true, now); val n = pacer.shown; assertTrue(n <= live.text.length); sizes += n }
        }
        // monotonic, never ahead, and once everything has arrived it catches up inside the lag bound
        assertEquals(sizes, sizes.sorted())
        val tEnd = now
        while (pacer.shown < full.length && now - tEnd < 1500) { now += 16; pacer.step(full, false, now) }
        assertEquals(full.length, pacer.shown)
        // settle flushes at once
        client.disconnect()
    }
}
