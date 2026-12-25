package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.ChartAxis
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.MdBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The scale of a chart; the desktop tests the same numbers in `rich_chart.rs`. */
class ChartAxisTest {
    private fun chart(md: String) = Markdown.parse("```chart $md\n```").single() as MdBlock.Chart

    @Test fun `round numbers over the whole range`() {
        assertEquals(listOf(0.0, 20.0, 40.0, 60.0), ChartAxis.ticks(0.0, 41.0))
        assertEquals(listOf(-10.0, 0.0, 10.0, 20.0, 30.0), ChartAxis.ticks(-1.0, 21.5))
        assertEquals(listOf(0.0, 0.1, 0.2, 0.3), ChartAxis.ticks(0.0, 0.3))
    }

    @Test fun `the reference and the unit are on the scale`() {
        val c = chart("line\nunit: GB\nref: 32 limit\n| Day | Used |\n|---|---|\n| Mon | 12 |\n| Tue | 21 |")
        assertEquals(listOf("0 GB", "10 GB", "20 GB", "30 GB", "40 GB"), ChartAxis.labels(c))
        assertEquals("Line chart. Mon 12 GB. Tue 21 GB. limit 32 GB", ChartAxis.spoken(c))
    }

    @Test fun `several series are said with their names first`() {
        val c = chart("bar stacked\nunit: %\n| M | A | B |\n|---|---|---|\n| Oct | 30 | 70 |\n| Nov | 40 | 60 |")
        assertEquals("Bar chart. A, B. Oct 30 · 70%. Nov 40 · 60%", ChartAxis.spoken(c))
    }

    @Test fun `labels are thinned and lone readings keep their dot`() {
        assertEquals(1, ChartAxis.every(30.0, 40.0)); assertEquals(2, ChartAxis.every(31.0, 40.0)); assertEquals(1, ChartAxis.every(31.0, 0.0))
        val many = List(20) { it.toDouble() }
        assertFalse(ChartAxis.dot(many, 5))
        assertTrue(ChartAxis.dot(many.mapIndexed { i, v -> if (i == 4 || i == 6) Double.NaN else v }, 5))
    }
}
