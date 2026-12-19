package dev.dickey.hearth.net

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetLogicTest {
    @Test fun `address gets https when no scheme`() = assertEquals("https://box.local:8787", ServerUrl.normalize(" box.local:8787 "))
    @Test fun `http and ws schemes map to http`() {
        assertEquals("http://box.local:8787", ServerUrl.normalize("ws://box.local:8787/ws"))
        assertEquals("https://box.example", ServerUrl.normalize("wss://box.example/"))
    }
    @Test fun `garbage is rejected`() { assertNull(ServerUrl.normalize("")); assertNull(ServerUrl.normalize("a b")); assertNull(ServerUrl.normalize("ftp://x")) }
    @Test fun `ws url`() { assertEquals("wss://a.b/ws", ServerUrl.wsUrl("https://a.b")); assertEquals("ws://a.b:1/ws", ServerUrl.wsUrl("http://a.b:1")) }
    @Test fun `host drops the scheme`() = assertEquals("a.b:1", ServerUrl.host("http://a.b:1"))

    @Test fun `backoff doubles to the cap and resets`() {
        val b = Backoff(1000, 8000, Random(1))
        val d = List(6) { b.next() }
        assertTrue(d[0] in 1000..1200); assertTrue(d[1] in 2000..2400); assertTrue(d[2] in 4000..4800)
        assertTrue(d[3] in 8000..9600); assertTrue(d[5] in 8000..9600)
        b.reset(); assertEquals(0, b.attempts); assertTrue(b.next() in 1000..1200)
    }
}
