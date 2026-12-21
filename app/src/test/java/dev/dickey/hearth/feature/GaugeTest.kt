package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1: the gauge block — a value against a limit with an optional threshold tick. Invented data only. */
class GaugeTest {
    private fun one(md: String) = Markdown.parse(md).single()

    private val fenced = """
        ```gauge Memory use
        label: Memory used
        value: 22.4
        unit: GB
        max: 32
        threshold: 28
        note: cleanup ran last week; it helps for a few days
        ```
    """.trimIndent()

    @Test fun `a fenced gauge parses every field`() {
        val b = one(fenced) as GaugeBlock
        assertEquals("Memory use", b.title)
        assertEquals("Memory used", b.label)
        assertEquals(22.4, b.value, 0.0)
        assertEquals("GB", b.unit)
        assertEquals(0.0, b.min, 0.0)
        assertEquals(32.0, b.max, 0.0)
        assertEquals(28.0, requireNotNull(b.threshold), 0.0)
        assertEquals("cleanup ran last week; it helps for a few days", b.note)
    }

    @Test fun `min max label and unit fall back to sensible defaults`() {
        val b = one("```gauge Disk\nvalue: 61\n```") as GaugeBlock
        assertEquals("Disk", b.title)                                           // the title comes from the info string
        assertNull(b.note); assertNull(b.threshold)
        assertEquals(0.0, b.min, 0.0); assertEquals(100.0, b.max, 0.0); assertEquals("", b.unit)
        assertEquals("Disk", b.label)                                    // the title doubles as the label
        assertEquals(0.61f, Blocks18.gaugeFill(b), 0.0001f)
    }

    @Test fun `a gauge without a title or label reads Value`() {
        val b = one("```gauge\nvalue: 40\n```") as GaugeBlock
        assertEquals("Value", b.label)
    }

    @Test fun `a malformed gauge shows as code`() {
        assertTrue(one("```gauge\nlabel: Memory\nunit: GB\n```") is MdBlock.Code)                    // no value
        assertTrue(one("```gauge\nvalue: lots\n```") is MdBlock.Code)                                  // value not a number
        assertTrue(one("```gauge\nvalue: 5\nmin: 10\nmax: 4\n```") is MdBlock.Code)                   // max below min
        assertTrue(one("```gauge\nvalue: 5\nmin: 4\nmax: 4\n```") is MdBlock.Code)                    // min equals max
        assertTrue(one("```gauge\nvalue: 5\nlimit: 10\n```") is MdBlock.Code)                         // unknown key
        assertTrue(one("```gauge\nvalue: 5\nunit: kg\nunit: GB\n```") is MdBlock.Code)                // duplicate key
        assertTrue(one("```gauge ${"T".repeat(81)}\nvalue: 5\n```") is MdBlock.Code)                  // title too long
        assertTrue(one("```gauge\nlabel: ${"L".repeat(61)}\nvalue: 5\n```") is MdBlock.Code)          // label too long
        assertTrue(one("```gauge\nvalue: 5\nthreshold: high\n```") is MdBlock.Code)                   // threshold not a number
    }

    @Test fun `fill and mark clamp into 0 to 1`() {
        val b = Blocks18.gauge("x", "value: 120\nmax: 32\nthreshold: 64")!!
        assertEquals(1f, Blocks18.gaugeFill(b), 0f)
        assertEquals(1f, Blocks18.gaugeMark(b)!!, 0f)
        val low = Blocks18.gauge("x", "value: -5\nmin: 0\nmax: 32")!!
        assertEquals(0f, Blocks18.gaugeFill(low), 0f)
    }

    @Test fun `negative ranges work`() {
        val b = Blocks18.gauge("Temp", "value: -3.5\nmin: -10\nmax: 40\nthreshold: 30")!!
        assertEquals("Temp", b.label)
        assertEquals(0.13f, Blocks18.gaugeFill(b), 0.0001f)                       // (-3.5 - -10) / (40 - -10) = 6.5/50
        assertEquals(0.8f, Blocks18.gaugeMark(b)!!, 0.0001f)
        assertFalse(Blocks18.gaugeOver(b))
        assertTrue(Blocks18.gaugeOver(Blocks18.gauge("x", "value: 31\nmin: -10\nmax: 40\nthreshold: 30")!!))
    }

    @Test fun `over is only true past the threshold`() {
        assertTrue(Blocks18.gaugeOver(Blocks18.gauge("x", "value: 29\nmax: 32\nthreshold: 28")!!))
        assertFalse(Blocks18.gaugeOver(Blocks18.gauge("x", "value: 28\nmax: 32\nthreshold: 28")!!))   // exactly at the limit is not over
        assertFalse(Blocks18.gaugeOver(Blocks18.gauge("x", "value: 99\nmax: 32")!!))                  // no threshold, never over
    }
}