package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.LiveCall
import dev.dickey.hearth.feature.chat.LiveHold
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveHoldTest {
    private class Call : LiveCall { var ended = 0; override fun end() { ended++ } }

    @Test fun `a second call ends the first`() = runTest {
        val h = LiveHold(this); val a = Call(); val b = Call()
        h.take(a); h.take(b)
        assertEquals(1, a.ended); assertEquals(0, b.ended); assertTrue(h.has(b))
        h.gone(a, turning = false)
        assertEquals("the first one's screen going leaves the second alone", 0, b.ended); assertTrue(h.has(b))
    }

    @Test fun `leaving the screen ends the call`() = runTest {
        var told = 0; val h = LiveHold(this) { told++ }; val a = Call()
        h.take(a); h.gone(a, turning = false)
        assertEquals(1, a.ended); assertEquals(1, told); assertFalse(h.has(a))
    }

    @Test fun `turning the phone keeps the call when its screen comes back, and ends it when not`() = runTest {
        val h = LiveHold(this); val a = Call()
        h.take(a); h.gone(a, turning = true); advanceTimeBy(500); h.shown(a); advanceTimeBy(10_000)
        assertEquals(0, a.ended); assertTrue(h.has(a))
        h.gone(a, turning = true); advanceTimeBy(10_000)
        assertEquals(1, a.ended); assertFalse(h.has(a))
    }
}
