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
    // ---- the pacer ----
    private fun run(full: String, ms: Long, live: Boolean = true, p: Pacer = Pacer(), from: Long = 0L): Pair<Pacer, List<Int>> {
        var t = from; val steps = ArrayList<Int>(); var prev = p.shown
        while (t < from + ms) { t += 16; val n = p.step(full, 16, t, live); steps += n - prev; prev = n }
        return p to steps
    }
    @Test fun `a burst is released by characters, evenly, without lurching`() {
        val full = "The quick brown fox jumps over the lazy dog and keeps running far away. ".repeat(4)
        val (p, steps) = run(full, 1000)
        assertTrue("progress ${p.shown}", p.shown in 150..full.length - 24)             // the live buffer stays held back
        val moving = steps.filter { it > 0 }
        assertTrue("steps are small", moving.max() <= 20)
        assertTrue("never a jump from the previous step", steps.zipWithNext().all { (a, b) -> b - a <= 4 })
    }
    @Test fun `the rate follows the backlog and stays inside 40 to 600 characters a second`() {
        val big = "word ".repeat(2000)
        val (p, _) = run(big, 1500); assertTrue("cps ${p.cps}", p.cps in 40.0..600.0)
        val small = "hello there my friend how are you today, I hope well. "
        val (q, _) = run(small, 500); assertTrue("cps ${q.cps}", q.cps in 40.0..120.0)
    }
    @Test fun `a gap in the stream does not freeze the text mid-word`() {
        val full = "the stream stopped in the middle of a sentence and then"
        val (p, _) = run(full, 1000)
        assertEquals(full.length - 24, p.shown)
        run(full, 1500, p = p, from = 1000)                   // still nothing new after 1.2 s: the buffer is let go
        assertEquals(full.length, p.shown)
    }
    @Test fun `when the stream ends the rest flows out within about half a second`() {
        val full = "x".repeat(300) + " end"
        val (p, _) = run(full, 400); val before = p.shown
        val (_, steps) = run(full, 800, live = false, p = p, from = 400)
        assertEquals(full.length, p.shown); assertTrue(before < full.length)
        assertTrue("took too long", steps.indexOfFirst { false } == -1)
    }
    @Test fun `calm mode shows whole words in chunks, no ramp`() {
        val full = "calm words appear in little groups and not letter by letter on screen. ".repeat(3)
        val (p, steps) = run(full, 2000, p = Pacer(calm = true))
        val moves = steps.count { it > 0 }
        assertTrue("moves $moves", moves in 3..8)
        assertTrue(full[p.shown - 1] == ' ' || p.shown == full.length)
    }
    @Test fun `a pair of surrogates is never cut in half`() {
        val full = "ab\uD83D\uDE00cd".repeat(40)
        var t = 0L; val p = Pacer()
        repeat(200) { t += 16; val n = p.step(full, 16, t); assertFalse(n in 1 until full.length && full[n - 1].isHighSurrogate()) }
    }
    @Test fun `flush shows everything, shorter text never runs the pacer past it, seed starts mid-way`() {
        val p = Pacer(); p.step("hello there world ", 16, 16); p.flush("hello there world and more"); assertEquals(26, p.shown)
        val q = Pacer(); q.flush("abcdef"); q.step("abc", 16, 16); assertEquals(3, q.shown)
        val r = Pacer(); r.seed(10); assertEquals(10, r.shown)
    }
    @Test fun `the model parses finished blocks once and only the open paragraph again`() {
        val m = StreamModel(); val full = "First paragraph.\n\nSecond one is longer.\n\n- [ ] a\n\nThird being writ"
        var first: List<MdBlock>? = null
        for (n in 1..full.length) {
            val s = m.update(full.take(n))
            if (s.stable.size >= 2 && first == null) first = s.stable
            if (first != null) assertTrue("kept blocks are the same objects", s.stable.take(first.size).zip(first).all { (a, b) -> a === b })
        }
        val end = m.update(full)
        assertEquals(Markdown.parse(full).filterIsInstance<MdBlock.Checklist>().map { it.index }, (end.stable + end.tail).filterIsInstance<MdBlock.Checklist>().map { it.index })
        assertEquals(Markdown.parse(full).size, end.stable.size + end.tail.size)
        assertEquals(0, m.update("short").stable.size)        // text replaced by something shorter: starts over
    }
    @Test fun `a settled reply carries on from what the streaming one showed`() {
        StreamHandoff.put("Night saver wins, by about 165 dollars a year", 20, 1000)
        assertNull(StreamHandoff.take("Different reply", 1100))
        assertEquals(20, StreamHandoff.take("Night saver wins, by about 165 dollars a year, done.", 1200))
        assertNull(StreamHandoff.take("Night saver wins, by about 165 dollars a year, done.", 1300))
        StreamHandoff.put("Old", 1, 0); assertNull(StreamHandoff.take("Old and more words here", 9000))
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
        val pacer = Pacer(); var now = 0L; var arrived = ""
        val sizes = ArrayList<Int>()
        for ((i, c) in chunks.withIndex()) {
            arrived += c
            t = TranscriptReducer.applyEvent(t, buildJsonObject { put("type", "message_update"); put("assistantMessageEvent", buildJsonObject { put("type", "text_delta"); put("contentIndex", 0); put("delta", c) }) })
            val live = (t.items.last() as AssistantItem)
            assertTrue(live.streaming); assertEquals(arrived, live.text)
            // frames until the next burst (bursty: 0 ms, 300 ms, 40 ms, 600 ms ...)
            repeat(listOf(1, 19, 3, 38, 12, 0)[i]) { now += 16; val n = pacer.step(live.text, 16, now); assertTrue(n <= live.text.length); sizes += n }
        }
        // monotonic, never ahead, and once everything has arrived it catches up inside the lag bound
        assertEquals(sizes, sizes.sorted())
        val tEnd = now
        while (pacer.shown < full.length && now - tEnd < 1500) { now += 16; pacer.step(full, 16, now, live = false) }
        assertEquals(full.length, pacer.shown)
        // settle flushes at once
        client.disconnect()
    }
}
