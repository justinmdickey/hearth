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
    @Test fun `a burst is released as a flow, in whole words`() {
        val p = Pacer(); val full = "The quick brown fox jumps over the lazy dog and keeps running far away. "
        var t = 0L; var prev = 0; val steps = ArrayList<Int>()
        while (p.shown < full.length && t < 5_000) { t += 16; val n = p.step(full, 16, t); if (n != prev) { steps += n - prev; prev = n; assertTrue("cut mid word at $n", n == full.length || full[n - 1] == ' ' || full[n] == ' ') } }
        assertEquals(full.length, p.shown)
        assertTrue("one jump would be a failure of pacing", steps.size > 5)
    }
    @Test fun `it never lags more than half a second behind what has arrived`() {
        val p = Pacer(); val sb = StringBuilder(); var t = 0L
        // 6000 characters arrive at once: the backlog drains within the lag bound, not at the slow base rate
        sb.append("word ".repeat(1200))
        val arrived = t
        while (p.shown < sb.length) { t += 16; p.step(sb.toString(), 16, t); assertTrue("too slow: ${t - arrived} ms", t - arrived < 600) }
    }
    @Test fun `steady slow text is paced at the base rate, not faster`() {
        val p = Pacer(); val full = "alpha beta gamma del"
        var t = 0L
        repeat(20) { t += 16; p.step(full, 16, t) }     // 320 ms at 45 characters a second
        assertTrue("revealed ${p.shown}", p.shown in 8..20)
    }
    @Test fun `flush shows everything at once and clears the fades`() {
        val p = Pacer(); p.step("hello there world ", 16, 16); p.flush("hello there world and more")
        assertEquals(26, p.shown); assertTrue(p.fades(20).isEmpty())
    }
    @Test fun `a word still arriving waits, then is released when nothing more comes`() {
        val p = Pacer(); val full = "hello wor"
        var t = 0L
        repeat(10) { t += 16; p.step(full, 16, t) }
        assertEquals("hello ", full.take(p.shown))
        repeat(30) { t += 16; p.step(full, 16, t) }
        assertEquals(full.length, p.shown)
    }
    @Test fun `new words fade over 180 ms and older ones are static`() {
        val p = Pacer(); p.step("one two three ", 100, 100)
        val first = p.fades(100); assertEquals(1, first.size); assertEquals(0f, first[0].second, 0.01f)
        val mid = p.fades(190); assertEquals(0.5f, mid[0].second, 0.01f)
        assertTrue(p.fades(300).isEmpty())
    }
    @Test fun `text that gets shorter never runs the pacer past it`() { val p = Pacer(); p.flush("abcdef"); p.step("abc", 16, 16); assertEquals(3, p.shown) }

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
        while (pacer.shown < full.length && now - tEnd < 700) { now += 16; pacer.step(full, 16, now) }
        assertEquals(full.length, pacer.shown)
        // settle flushes at once
        val p2 = Pacer(); p2.step(full, 16, 16); p2.flush(full); assertEquals(full.length, p2.shown)
        client.disconnect()
    }
}
