package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.ArtifactPage
import dev.dickey.hearth.feature.chat.MdBlock
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.chartValue
import dev.dickey.hearth.ui.theme.hearthColors
import dev.dickey.hearth.ui.theme.AccentChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.6.1: chart units and artifact page edges. */
class Release161Test {
    @Test fun `a unit line gives every value its unit`() {
        val b = Markdown.parse("```chart bar\nunit: GB\n| Model | Size |\n|---|---|\n| Qwen3.8 27B Q4 | 16 |\n| Small | 4.5 |\n```").single() as MdBlock.Chart
        assertEquals("GB", b.unit); assertEquals(listOf("Qwen3.8 27B Q4", "Small"), b.labels); assertEquals(listOf(16.0, 4.5), b.series.single().values)
        assertEquals("16 GB", chartValue(16.0, b.unit)); assertEquals("4.5 GB", chartValue(4.5, "GB"))
        assertEquals("34%", chartValue(34.0, "%")); assertEquals("12 ms", chartValue(12.0, "ms")); assertEquals("16", chartValue(16.0, ""))
    }
    @Test fun `without a unit line a chart is as before, and a unit line in any case works`() {
        assertEquals("", (Markdown.parse("```chart line\n| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |\n```").single() as MdBlock.Chart).unit)
        assertEquals("ms", (Markdown.parse("```chart line\n\n  UNIT : ms\n| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |\n```").single() as MdBlock.Chart).unit)
    }
    @Test fun `the artifact page starts with a base sheet the page can override`() {
        val doc = ArtifactPage.build("<!doctype html><html><head><style>body{padding:0}</style></head><body><input type=range></body></html>", hearthColors(true, AccentChoice.Gold))
        listOf("width=device-width,initial-scale=1", "box-sizing:border-box", "overflow-x:hidden", "max-width:100%", "padding:12px 16px", "input[type=range],img,svg,canvas,table,pre{max-width:100%}").forEach { assertTrue(it, it in doc) }
        assertTrue("ours comes before the page's own", doc.indexOf("box-sizing") < doc.indexOf("body{padding:0}"))
    }
}
