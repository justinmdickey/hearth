package dev.dickey.hearth.feature.sealed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SealedLogicTest {
    private var t = 1_000L
    private val now = { t }

    @Test fun `the switch is off`() = assertFalse(Sealed.ON)

    @Test fun `a piece is drawn and a whole page or a huge one is not`() {
        assertTrue(Sealed.draws("  <p>Hello</p>"))
        assertFalse(Sealed.draws("\n<!DOCTYPE html><html><body>x</body></html>"))
        assertFalse(Sealed.draws("<!-- a page --><HTML lang=en>"))
        assertTrue(Sealed.draws("x".repeat(300) + "<html>"))
        assertFalse(Sealed.draws("   "))
        assertFalse(Sealed.draws("é".repeat(Sealed.MAX_BLOCK / 2 + 1)))
        assertFalse(Sealed.drawsDraft("<!doct")); assertFalse(Sealed.drawsDraft("<p>")); assertTrue(Sealed.drawsDraft("<label>Years <input>"))
    }

    @Test fun `a piece comes line by line only with the switch on`() {
        val head = "Here:\n\n```artifact Loan\n"; val body = "<div class=\"card\">\n<h2>Loan payment</h2>\n<p>So fa"
        fun cuts(text: String, pages: Boolean) = dev.dickey.hearth.feature.chat.SoftCuts.find(text, 0, true, pages = pages)
        val off = cuts(head + body, false)
        assertTrue(off.cuts.none { it > head.length }); assertTrue(off.openAt >= 0)
        val on = cuts(head + body, true)
        assertEquals(head.length + body.lastIndexOf('\n') + 1, on.cuts.last()); assertEquals(-1, on.openAt)
        assertTrue("a whole page waits for its card", cuts("$head<!doctype html>\n<html>\n<body>\n", true).cuts.none { it > head.length })
        assertTrue("other blocks wait", cuts("```chart\na: 1\nb: 2\n", true).cuts.isEmpty())
        val s = dev.dickey.hearth.feature.chat.SoftStream(pages = true); var at = 0L
        repeat(60) { at += 50; s.step(head + body, true, at) }
        val b = s.blocks.last().block as dev.dickey.hearth.feature.chat.MdBlock.Code
        assertEquals("artifact", b.lang); assertTrue(Sealed.drawsDraft(b.text))
    }

    @Test fun `each message is read exactly`() {
        assertEquals(PageMsg.Height(412), PageWire.read("""{"v":1,"t":"height","h":412}"""))
        assertEquals(PageMsg.State("""{"c":{"a":true}}"""), PageWire.read("""{"v":1,"t":"state","s":{"c":{"a":true}}}"""))
        assertEquals(PageMsg.State("null"), PageWire.read("""{"v":1,"t":"state","s":null}"""))
        assertEquals(PageMsg.Say("Make it 25 years"), PageWire.read("""{"v":1,"t":"say","text":" Make it\n25 years "}"""))
        assertEquals(PageMsg.Link("https://example.com/a"), PageWire.read("""{"v":1,"t":"link","url":"https://example.com/a"}"""))
        assertEquals(PageMsg.Hold, PageWire.read("""{"v":1,"t":"hold"}"""))
        assertEquals(PageMsg.Fault("text", "load", "NaN"), PageWire.read("""{"v":1,"t":"fault","kind":"text","when":"load","what":"NaN"}"""))
    }

    @Test fun `anything else is not a message`() {
        for (bad in listOf(
            "", "1", "[]", "{", """{"t":"hold"}""", """{"v":2,"t":"hold"}""", """{"v":"1","t":"hold"}""", """{"v":1,"t":"hold","x":1}""", """{"v":1,"t":"send","text":"x"}""",
            """{"v":1,"t":"height","h":0}""", """{"v":1,"t":"height","h":100001}""", """{"v":1,"t":"height","h":4.5}""", """{"v":1,"t":"height","h":"40"}""", """{"v":1,"t":"height","h":40,"send":true}""",
            """{"v":1,"t":"say","text":["x"]}""", """{"v":1,"t":"fault","kind":"other","when":"load","what":""}""", """{"v":1,"t":"state","s":""" + "[".repeat(3_000) + "]".repeat(3_000) + "}",
            """{"v":1,"t":"state","s":"""" + "x".repeat(PageWire.MAX) + "\"}",
        )) assertNull(bad.take(60), PageWire.read(bad))
    }

    @Test fun `one of ours that holds too much is left out but does not end the page`() {
        assertEquals(PageMsg.TooMuch, PageWire.read("""{"v":1,"t":"state","s":"""" + "x".repeat(PageWire.MAX_STATE) + "\"}"))
        assertEquals(PageMsg.TooMuch, PageWire.read("""{"v":1,"t":"say","text":"""" + "x".repeat(PageWire.MAX_SAY + 1) + "\"}"))
        assertEquals(PageMsg.TooMuch, PageWire.read("""{"v":1,"t":"say","text":" "}"""))
        for (url in listOf("http://example.com", "javascript:alert(1)", "intent://x", "https://a b", "https://e.com/" + "x".repeat(2_048))) assertEquals(PageMsg.TooMuch, PageWire.read("""{"v":1,"t":"link","url":"$url"}"""))
    }

    @Test fun `words for the message box hide nothing`() {
        assertEquals("Buy milk", PageWire.clean("Buy\u200b mi\u202elk\u2066"))
        assertEquals("ok", PageWire.clean("ok" + String(Character.toChars(0xE0041)) + String(Character.toChars(0xE0100)) + "\u3164"))
        assertEquals("a b", PageWire.clean("a\u00a0\r\n\u2028 b"))
        assertEquals("👨‍👩‍👧 ❤️", PageWire.clean("👨‍👩‍👧 ❤️"))
        assertEquals("x", PageWire.clean("x\ud83d"))
    }

    @Test fun `about ten messages a second are read and a flood ends the page`() {
        val b = MsgBudget(now)
        repeat(30) { assertEquals(MsgBudget.Verdict.Read, b.take(20)) }
        assertEquals(MsgBudget.Verdict.Drop, b.take(20))
        t += 500
        repeat(5) { assertEquals(MsgBudget.Verdict.Read, b.take(20)) }
        assertEquals(MsgBudget.Verdict.Drop, b.take(20))
        repeat(263) { assertEquals(MsgBudget.Verdict.Drop, b.take(20)) }
        assertEquals(MsgBudget.Verdict.End, b.take(20))
        assertEquals(MsgBudget.Verdict.End, MsgBudget(now).take(PageWire.MAX + 1))
        val steady = MsgBudget(now)
        repeat(3_000) { t += 100; assertEquals(MsgBudget.Verdict.Read, steady.take(20)) }
    }

    @Test fun `one wish for one real tap`() {
        val g = TapGate(8f, now)
        assertFalse(g.take())
        g.down(10f, 10f); assertFalse("not while the finger is down", g.take()); g.up()
        assertTrue(g.take()); assertFalse(g.take())
        g.down(10f, 10f); g.move(10f, 30f); g.up(); assertFalse("a scroll", g.take())
        g.down(10f, 10f); g.cancel(); g.up(); assertFalse(g.take())
        g.down(10f, 10f); t += 900; g.up(); assertFalse("a long press", g.take())
        g.down(10f, 10f); g.up(); t += 1_001; assertFalse("too late", g.take())
        g.key(); assertTrue(g.take())
    }

    @Test fun `only a sideways drag on a slider is the page's`() {
        val d = SideDrag(3f)
        d.down(); assertFalse(d.move(30f, 2f))
        d.hold(); assertTrue("known late, still in time", d.move(31f, 2f)); assertFalse("told once", d.move(60f, 2f))
        d.down(); assertFalse("the last gesture's hold is over", d.move(30f, 0f))
        d.down(); d.hold(); assertFalse(d.move(1f, 1f)); assertFalse(d.move(4f, 9f)); assertFalse("up and down stays the chat's", d.move(80f, 9f))
    }

    @Test fun `the height follows the content up to the limit`() {
        val k = HeightKeeper(now = now)
        assertTrue(k.report(200)); assertEquals(200, k.shown); assertFalse(k.report(200)); assertFalse("a pixel is nothing", k.report(201))
        assertTrue(k.report(5_000)); assertEquals(1_600, k.shown); assertTrue(k.cut)
        assertTrue(k.report(300)); assertFalse(k.cut)
    }

    @Test fun `a page that grows by being given room is held until it is touched`() {
        val k = HeightKeeper(now = now); var h = 100
        repeat(60) { t += 100; k.report(h); h = k.shown!! + 20 }
        val held = k.shown!!
        assertTrue("$held", held < 800); assertTrue(k.cut)
        t += 60_000; k.report(1_000); assertEquals(held, k.shown)
        k.touched(); k.report(1_000); assertEquals(1_000, k.shown)
        val draft = HeightKeeper(now = now)
        repeat(60) { t += 100; draft.report(20 * (it + 1), draft = true) }
        assertEquals("a reply being written may grow", 1_200, draft.shown)
    }

    @Test fun `a page that does not answer is hung but time off the screen does not count`() {
        val p = Pulse(now); p.awake(true); p.began(); p.spoke()
        t += 9_000; assertFalse(p.hung); t += 1; assertTrue(p.hung)
        p.beat(); assertFalse(p.hung)
        t += 5_000; p.awake(false); t += 60_000; assertFalse(p.hung)
        p.awake(true); t += 4_000; assertFalse(p.hung); t += 1; assertTrue(p.hung)
        val mute = Pulse(now); mute.awake(true); mute.began()
        repeat(6) { t += 1_000; mute.beat() }
        assertFalse(mute.hung); t += 1; assertTrue("it answers but never told its height", mute.hung)
    }

    @Test fun `the page that did it gets the card and the others come back`() {
        val b = Blame(now)
        b.busy("a"); t += 20_000; b.busy("b"); b.hung("a")
        assertFalse(b.ended("b")); assertTrue(b.ended("a")); assertFalse(b.ended("c"))
        t += 30_000; b.busy("b"); t += 100
        assertFalse(b.ended("a")); assertTrue("the last one that did something", b.ended("b"))
        t += 5_000; b.hung("x"); assertFalse(b.ended("c"))
        t += 5_000; b.hung("x"); assertTrue("not again and again", b.ended("c"))
        t += 120_000; assertFalse("the system took them all", b.ended("a"))
    }

    private fun spot(k: String, on: Boolean = true, away: Int = 0, live: Boolean = false, pic: Boolean = false, touched: Long? = null) = LivePlan.Spot(k, on, away, live, pic, touched)

    @Test fun `three pages run and nothing is swapped without a reason`() {
        val running = listOf(spot("a", live = true, pic = true, away = 3), spot("b", live = true, pic = true, away = 2), spot("c", live = true, pic = true, away = 1))
        assertEquals(setOf("a", "b", "c"), LivePlan.pick(running + spot("d", pic = true), t))
        assertEquals("one never drawn gets its turn", setOf("d", "c", "b"), LivePlan.pick(running + spot("d", away = 9), t))
        assertEquals("the one in use stays", setOf("a", "d", "c"), LivePlan.pick(listOf(running[0].copy(touchedAt = t - 5_000)) + running.drop(1) + spot("d", away = 9), t))
        assertEquals("touching a picture starts it", setOf("d", "c", "b"), LivePlan.pick(running + spot("d", pic = true, touched = t), t))
        assertEquals("never started off the screen", emptySet<String>(), LivePlan.pick(listOf(spot("a", on = false)), t))
        assertEquals("but left alone there while there is room", setOf("b", "a"), LivePlan.pick(listOf(spot("a", on = false, live = true, pic = true), spot("b")), t))
        val busy = (1..9).map { spot("$it", away = it) }
        assertEquals(setOf("1", "2", "3"), LivePlan.pick(busy, t))
    }

    @Test fun `the words of a page`() {
        val html = """<style>p{color:red}</style><h2>Loan &amp; rate</h2><!-- <p>no</p> --><label>Years <input title="a > b" value=20></label><table><tr><td>Rate</td><td>6.1&#37;</td></tr></table><script>if (a < b) x("<p>")</script><p>5 &lt; 6 &euro;</p>"""
        assertEquals("Loan & rate\nYears\nRate · 6.1%\n5 < 6 €", PageWords.of(html))
        assertEquals("", PageWords.of("<script>x"))
        assertEquals("a < b & c", PageWords.of("a < b & c"))
        assertTrue(PageWords.of("word ".repeat(5_000)).length <= 4_001)
    }
}
