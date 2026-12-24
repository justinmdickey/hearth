package dev.dickey.hearth.feature.sealed

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import dev.dickey.hearth.reply.MemoryBlockStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/** The pool with pages that are not web views: what it starts, stops, swaps and keeps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SealedPoolTest {
    private val ctx: Context = RuntimeEnvironment.getApplication()

    private class FakePage(ctx: Context, val doc: String, val policy: String, val msg: (PageMsg) -> Unit, val end: (PageEnd) -> Unit) : RunningPage {
        override val view = View(ctx); val told = ArrayList<String>(); var spoke = false; var awake = false; var gone = false
        override fun tell(text: String): Boolean { if (spoke) told += text; return spoke }
        override fun awake(on: Boolean) { awake = on }
        override fun picture(background: Int): Bitmap? = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        override fun end(kill: Boolean) { gone = true; (view.parent as? android.view.ViewGroup)?.removeView(view) }
        fun tall(h: Int) { spoke = true; msg(PageMsg.Height(h)) }
        fun dies(why: PageEnd) { gone = true; end(why) }
    }

    private val pages = ArrayList<FakePage>()
    private val said = ArrayList<String>()
    private val blocks = MemoryBlockStore()
    private val frame = PageFrame.read(File("src/main/assets/sealed/frame.json").readText())!!
    private val look = PageLook(PageTheme(true, PageTheme.NAMES.associateWith { "#000000" }), 0, false, 1f)
    private fun pool(canSeal: Boolean = true) = SealedPool(ctx, frame, PageMemory(blocks), canSeal, run = { c, doc, policy, _, msg, end -> FakePage(c, doc, policy, msg, end).also { pages += it } }, say = { said += it })
    private val pool = pool()
    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun see(key: String, html: String = "<p>$key</p>", draft: Boolean = false, id: String = key, p: SealedPool = pool): PageSlot {
        val s = p.slot(key); p.place(s, true); p.show(s, "Title", html, draft, id, look); idle()
        if (s.host == null) { p.attach(s, PageHost(ctx).also { it.slot = s; it.pool = p }) }
        return s
    }
    private fun PageSlot.page() = web as FakePage
    private fun PageSlot.tap() {
        val h = host!!; val t = android.os.SystemClock.uptimeMillis()
        for (a in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) MotionEvent.obtain(t, t, a, 5f, 5f, 0).let { h.dispatchTouchEvent(it); it.recycle() }
    }

    @After fun close() = pool.close()

    @Test fun `a phone that cannot seal runs nothing`() {
        val p = pool(canSeal = false); val s = see("a", p = p)
        assertEquals(SlotPhase.Refused, s.phase); assertTrue(pages.isEmpty())
        p.again(s); idle(); assertTrue(pages.isEmpty())
    }

    @Test fun `a draft is replaced when the whole page has drawn itself`() {
        val s = see("a", "<h2>Loan</h2><p>So", draft = true)
        val draft = s.page()
        assertEquals(frame.draftPolicy, draft.policy); assertFalse("Loan" in draft.doc.substringAfter("</head>"))
        draft.tall(90); assertEquals(90, s.height)
        assertTrue(draft.told.single().contains("Loan"))
        pool.show(s, "", "<h2>Loan</h2><p>So far", true, "a", look); assertEquals("not faster than ten a second", 1, draft.told.size)
        idle(150); assertEquals(2, draft.told.size)
        pool.show(s, "Loan", "<h2>Loan</h2><p>So far</p><script>x</script>", false, "a", look); idle()
        val whole = s.next as FakePage
        assertEquals(frame.policy, whole.policy); assertFalse("the draft stays until then", draft.gone); assertEquals(SlotPhase.Ready, s.phase)
        whole.tall(300)
        assertTrue(draft.gone); assertEquals(300, s.height); assertTrue(s.page() === whole); assertEquals(1, s.host!!.childCount)
    }

    @Test fun `what a page kept comes back after a crash, off screen and after a restart`() {
        val s = see("a", id = "a_1"); s.page().tall(100)
        s.page().msg(PageMsg.State("""{"c":{"years":"25"}}"""))
        s.page().dies(PageEnd.Broke); assertEquals(SlotPhase.Stopped, s.phase)
        pool.again(s); idle(); assertTrue("&quot;years&quot;:&quot;25&quot;" in s.page().doc)
        s.page().tall(100); idle(1_500)
        val later = pool(); val s2 = see("a", id = "a_1", p = later)
        assertEquals("no jump", 100, s2.height); assertTrue("&quot;25&quot;" in s2.page().doc)
        later.close()
    }

    @Test fun `the state moves with the message when it gets its id`() {
        val s = see("a", id = "chat/a"); s.page().tall(50); s.page().msg(PageMsg.State("7")); idle(1_100)
        pool.show(s, "Title", "<p>a</p>", false, "a_1", look); idle(1_100)
        assertEquals("7", blocks.get("page:a_1"))
    }

    @Test fun `three run and the fourth gets a turn, with pictures for the rest`() {
        val s = listOf("a", "b", "c", "d").map { see(it) }
        assertEquals(listOf(true, true, true, false), s.map { it.live })
        s.take(3).forEach { it.page().tall(80) }; idle(700)
        assertTrue(s[3].live); assertEquals(3, s.count { it.live })
        val still = s.first { !it.live }; assertTrue(still.picture != null); assertEquals(80, still.height)
        s[3].page().tall(80); idle(5_000)
        assertFalse("nothing is swapped back and forth", still.live); assertEquals(4, pages.size)
        pool.touched(still); idle(); assertTrue(still.live); assertEquals(3, s.count { it.live })
    }

    @Test fun `when the shared process ends only the guilty page shows a card`() {
        val a = see("a"); val b = see("b"); a.page().tall(10); b.page().tall(10); idle(700)
        a.page().dies(PageEnd.Hung); b.page().dies(PageEnd.Crashed); idle()
        assertEquals(SlotPhase.Stopped, a.phase); assertTrue(b.live); assertEquals(SlotPhase.Waiting, b.phase); assertFalse(b.page().gone)
    }

    @Test fun `words and links need a tap and links are asked about`() {
        val s = see("a"); s.page().tall(100)
        s.page().msg(PageMsg.Say("hello")); s.page().msg(PageMsg.Link("https://example.com/")); assertTrue(said.isEmpty()); assertNull(s.wish)
        s.tap(); s.page().msg(PageMsg.Say("hello")); s.page().msg(PageMsg.Say("again")); assertEquals(listOf("hello"), said)
        s.tap(); s.page().msg(PageMsg.Link("https://example.com/")); assertEquals(Wish.Link("https://example.com/"), s.wish)
        pool.answer(s, false); s.page().msg(PageMsg.Link("https://example.com/")); assertNull(s.wish)
    }

    @Test fun `a page sleeps off the screen and while the app is away`() {
        val s = see("a"); assertTrue(s.page().awake)
        pool.place(s, false); assertFalse(s.page().awake); pool.place(s, true); assertTrue(s.page().awake)
        pool.resumed(false); assertFalse(s.page().awake); pool.resumed(true); assertTrue(s.page().awake)
        pool.detach(s, s.host!!); assertFalse(s.page().awake)
    }

    @Test fun `a late message of a page that is gone is not heard`() {
        val s = see("a"); val old = s.page(); old.tall(100); old.dies(PageEnd.Broke); pool.again(s); idle()
        old.msg(PageMsg.Height(900)); old.msg(PageMsg.State("1")); assertEquals(100, s.height)
        assertFalse(old === s.page())
    }

    @Test fun `a long page opens large and its small self waits`() {
        val s = see("a"); s.page().tall(4_000); assertEquals(1_600, s.height); assertTrue(s.cut)
        pool.enlarge(s); val big = pool.open!!; pool.place(big, true); idle()
        assertTrue(big.live); assertFalse(s.live)
        big.page().msg(PageMsg.State("3")); pool.shrink(); idle()
        assertNull(pool.open); assertTrue(s.live); assertTrue("&quot;state&quot;:3" in s.page().doc)
    }

    @Test fun `new colors are told and the page is not loaded again`() {
        val s = see("a"); s.page().tall(100)
        pool.show(s, "Title", "<p>a</p>", false, "a", look.copy(theme = look.theme.copy(dark = false), background = -1)); idle()
        assertEquals(1, pages.size); assertTrue(s.page().told.single().contains("\"dark\":false"))
    }
}
