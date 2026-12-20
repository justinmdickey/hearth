package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1: a chart reference line — `ref: 32 limit` in the fence, `"ref"` on the ui chart node. */
class ChartRefTest {
    private fun one(md: String) = Markdown.parse(md).single()
    private fun fence(name: String, body: String) = "```$name\n$body\n```"
    private fun ui(json: String) = one(fence("ui", json))

    @Test fun `a chart fence takes a ref line with and without a label`() {
        val c = one(fence("chart line", "ref: 32 limit\n| Day | GB |\n|---|---|\n| Mon | 12 |\n| Tue | 30 |\n| Wed | 41 |")) as MdBlock.Chart
        assertEquals(32.0, c.ref!!.value, 0.0001); assertEquals("limit", c.ref!!.label)
        val d = one(fence("chart bar", "unit: GB\nref: 16\n| Model | Size |\n|---|---|\n| A | 12 |\n| B | 18 |")) as MdBlock.Chart
        assertEquals("GB", d.unit); assertEquals(16.0, d.ref!!.value, 0.0001); assertEquals("", d.ref!!.label)
        val e = one(fence("chart bar", "ref: 16\nunit: GB\n| Model | Size |\n|---|---|\n| A | 12 |\n| B | 18 |")) as MdBlock.Chart
        assertEquals("GB", e.unit); assertEquals(16.0, e.ref!!.value, 0.0001)
        val f = one(fence("chart line", "ref: -2 low\n| Day | GB |\n|---|---|\n| Mon | 1 |\n| Tue | 3 |")) as MdBlock.Chart
        assertEquals(-2.0, f.ref!!.value, 0.0001); assertEquals("low", f.ref!!.label)
    }

    @Test fun `charts without a ref line are unchanged and a malformed ref is code`() {
        val c = one(fence("chart bar", "| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |")) as MdBlock.Chart
        assertNull(c.ref)
        assertTrue(one(fence("chart bar", "ref: lots\n| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |")) is MdBlock.Code)
        assertTrue(one(fence("chart bar", "ref\n| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |")) is MdBlock.Code)
        assertTrue(one(fence("chart bar", "ref: 32 limit extra words that run long past the label limit here\n| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |")) is MdBlock.Code)
    }

    @Test fun `a ui chart node takes ref as a number or an object`() {
        fun node(ref: String) = ui("""{"type":"chart","kind":"line","labels":["a","b"],"series":[{"name":"s","values":[1,2]}],"ref":$ref}""")
        val a = node("32") as UiBlock
        assertEquals(32.0, Ui18.chartOf(a.root)!!.ref!!.value, 0.0001); assertEquals("", Ui18.chartOf(a.root)!!.ref!!.label)
        val b = node("""{"value":32,"label":"limit"}""") as UiBlock
        assertEquals(32.0, Ui18.chartOf(b.root)!!.ref!!.value, 0.0001); assertEquals("limit", Ui18.chartOf(b.root)!!.ref!!.label)
        assertTrue(node("null").let { Ui18.chartOf((it as UiBlock).root)!!.ref } == null)
    }

    @Test fun `a wrong ref on a ui chart node makes the block malformed`() {
        fun node(ref: String) = """{"type":"chart","kind":"line","labels":["a","b"],"series":[{"name":"s","values":[1,2]}],"ref":$ref}"""
        listOf("\"32 GB\"", """{"value":"lots"}""", "[32]", "true").forEach { assertTrue(it, ui(node(it)) is UiFailed) }
    }
}