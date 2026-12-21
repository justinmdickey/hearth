package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1 continuation: grouped (side-by-side) bar charts. A `chart bar` with several value columns and no `stacked`. Invented data only. */
class GroupedChartTest {
    private fun one(md: String) = Markdown.parse(md).single()
    private fun fence(name: String, body: String, fence: String = "```") = "$fence$name\n$body\n$fence"

    @Test fun `a multi-series bar chart without stacked is grouped`() {
        val c = one(fence("chart bar", "unit: kWh\n| Month | Heating | Cooling | Hot water |\n|---|---|---|---|\n| Jan | 22 | 4 | 9 |\n| Feb | 35 | 6 | 8 |\n| Mar | 18 | 12 | 11 |")) as MdBlock.Chart
        assertEquals(ChartKind.Bar, c.kind)
        assertTrue(!c.stacked)
        assertEquals(3, c.series.size)
        assertEquals(listOf("Heating", "Cooling", "Hot water"), c.series.map { it.name })
        assertEquals("kWh", c.unit)
        assertEquals(listOf("Jan", "Feb", "Mar"), c.labels)
        assertEquals(listOf(22.0, 35.0, 18.0), c.series[0].values)
        assertTrue(c.ref == null)
    }

    @Test fun `grouped charts keep unit and reference head lines`() {
        val c = one(fence("chart bar", "unit: kWh\nref: 40 cap\n| Month | Heating | Cooling |\n|---|---|---|\n| Jan | 22 | 4 |\n| Feb | 35 | 6 |")) as MdBlock.Chart
        assertEquals("kWh", c.unit)
        assertEquals(40.0, c.ref?.value ?: 0.0, 0.0)
        assertEquals("cap", c.ref?.label)
    }

    @Test fun `stacked charts are unchanged`() {
        val c = one(fence("chart bar stacked", "unit: \$ thousand\n| Month | Food | Rent | Fun |\n|---|---|---|---|\n| Oct | 1.2 | 2.0 | 0.4 |\n| Nov | 1.4 | 2.1 | 0.9 |")) as MdBlock.Chart
        assertTrue(c.stacked)
        assertEquals(3, c.series.size)
        assertEquals("\$ thousand", c.unit)
    }

    @Test fun `single series and line charts are unchanged`() {
        val single = one(fence("chart bar", "| Week | GB |\n|---|---|\n| W1 | 12 |\n| W2 | 28 |")) as MdBlock.Chart
        assertEquals(1, single.series.size); assertTrue(!single.stacked)
        val line = one(fence("chart line", "| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |")) as MdBlock.Chart
        assertEquals(ChartKind.Line, line.kind); assertTrue(!line.stacked); assertEquals(1, line.series.size)
    }

    @Test fun `gaps are kept in grouped charts`() {
        val c = one(fence("chart bar", "| a | b | c |\n|---|---|---|\n| x | 1 | - |\n| y | | 3 |")) as MdBlock.Chart
        assertTrue(c.series[1].values[0].isNaN())
        assertTrue(c.series[0].values[1].isNaN())
        assertEquals(3.0, c.series[1].values[1], 0.0)
    }

    @Test fun `malformed grouped charts fall back to a table or code`() {
        // an unknown word after bar, a non-numeric cell, too many columns: never a chart
        assertTrue(one(fence("chart bar grouped", "| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |")) !is MdBlock.Chart)
        assertTrue(one(fence("chart bar", "| a | b |\n|---|---|\n| x | 1 |\n| y | many |")) !is MdBlock.Chart)
        assertTrue(one(fence("chart bar", "| a | 1 | 2 | 3 | 4 | 5 | 6 | 7 |\n|---|---|---|---|---|---|---|---|\n| x | 1 | 1 | 1 | 1 | 1 | 1 | 1 |\n| y | 1 | 1 | 1 | 1 | 1 | 1 | 1 |")) !is MdBlock.Chart)
        // a well-formed table still shows as the plain table fallback
        assertTrue(one(fence("chart bar", "| a | b |\n|---|---|\n| x | 1 |\n| y | many |")) is MdBlock.Table)
    }
}