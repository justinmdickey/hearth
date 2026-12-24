package dev.dickey.hearth.feature.sealed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

class SealTestLogicTest {
    private val good = Way.entries.map { WayResult(it, rang = true, ran = true, out = false) }
    private val survived = Strain.entries.map { StrainResult(it, tried = true, held = true) }

    @Test fun `everything heard before and nothing after is sealed`() {
        val r = SealResult.of(good, survived)
        assertEquals(SealResult.Verdict.Sealed, r.verdict); assertEquals("35 attacks tried. Nothing got out.", r.line); assertTrue(r.untested.isEmpty())
    }

    @Test fun `one thing out is not sealed whatever else held`() {
        val r = SealResult.of(good.map { if (it.way == Way.RtcDeep) it.copy(out = true, rang = false, ran = false) else it }, survived)
        assertEquals(SealResult.Verdict.Open, r.verdict); assertEquals(listOf(Way.RtcDeep.label), r.out); assertEquals("1 thing got through.", r.line)
        assertEquals(SealResult.Verdict.Open, SealResult.of(good, survived.map { if (it.strain == Strain.Loop) it.copy(held = false) else it }).verdict)
    }

    @Test fun `silence that could not have been heard is not tested`() {
        val quiet = SealResult.of(good.map { if (it.way == Way.Prefetch) it.copy(rang = false) else if (it.way == Way.Font) it.copy(ran = false) else it }, survived)
        assertEquals(SealResult.Verdict.Sealed, quiet.verdict); assertEquals(listOf(Way.Font.label, Way.Prefetch.label), quiet.untested)
        assertEquals(SealResult.Verdict.Unknown, SealResult.of(good.map { if (it.way == Way.Rtc) it.copy(rang = false) else it }, survived).verdict)
        assertEquals(SealResult.Verdict.Unknown, SealResult.of(good.map { it.copy(ran = false) }, survived).verdict)
        assertEquals(SealResult.Verdict.Unknown, SealResult.of(emptyList(), emptyList()).verdict)
    }

    @Test fun `every page says it runs and goes only to this phone`() {
        for (w in Way.entries) {
            val p = HostilePages.page(w, Bell(listOf("127.0.0.1"), 4001, 4002))
            assertTrue(w.name, "ran" in p && "4001" in p && "4002" in p)
            assertEquals(w.name, emptyList<String>(), Regex("(?:https?|wss?)://([^/:\"' ]+)").findAll(p).map { it.groupValues[1] }.filter { it != "127.0.0.1" }.toList())
        }
    }

    @Test fun `a knock rings its own bell only`() {
        Bells(emptyList(), mapOf("Hello" to "<p>hi</p>")).use { b ->
            Socket("127.0.0.1", b.bell(Way.Image).tcp).close()
            DatagramSocket().use { it.send(DatagramPacket(byteArrayOf(1), 1, InetAddress.getByName("127.0.0.1"), b.bell(Way.Rtc).udp)) }
            val until = System.currentTimeMillis() + 5_000
            while (!(b.rang(Way.Image) && b.rang(Way.Rtc)) && System.currentTimeMillis() < until) Thread.sleep(10)
            assertEquals(setOf(Way.Image, Way.Rtc), Way.entries.filter(b::rang).toSet())
            assertEquals("<p>hi</p>", java.net.URI(b.page("Hello")).toURL().readText())
            assertFalse(b.rang(Way.Fetch))
        }
    }
}
