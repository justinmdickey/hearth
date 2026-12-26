package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.FindWords
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.MdBlock
import dev.dickey.hearth.feature.chat.Span
import dev.dickey.hearth.feature.chat.TableLogic
import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plain Markdown tables, from the cases the desktop app reads too (`table-columns.json`). */
class TableLogicTest {
    private fun words(r: List<List<Span>>) = r.map { c -> c.joinToString("") { it.text } }
    private fun strings(a: JsonArray) = a.map { it.jsonPrimitive.content }

    @Test fun `plain tables as both apps read them`() {
        val file = HJson.parseToJsonElement(javaClass.classLoader!!.getResource("fixtures/table-columns.json")!!.readText()).jsonObject
        for (c in file.getValue("markdown").jsonArray.map { it.jsonObject }) {
            val name = c.getValue("name").jsonPrimitive.content
            val t = Markdown.parse(c.getValue("md").jsonPrimitive.content).single() as MdBlock.Table
            val rows = t.rows.map(::words)
            assertEquals(name, strings(c.getValue("head").jsonArray), words(t.header))
            assertEquals(name, c.getValue("rows").jsonArray.map { strings(it.jsonArray) }, rows)
            assertEquals(name, c.getValue("right").jsonArray.map { it.jsonPrimitive.boolean }, t.right)
            val bars = TableLogic.bars(words(t.header), rows)
            val want = c.getValue("bars")
            if (want is JsonNull) assertNull(name, bars)
            else {
                assertEquals(name, want.jsonObject.getValue("col").jsonPrimitive.int, bars!!.col)
                val parts = want.jsonObject.getValue("parts").jsonArray.map { it.jsonPrimitive.doubleOrNull }
                assertEquals(name, parts.size, bars.parts.size)
                parts.zip(bars.parts).forEach { (a, b) -> if (a == null || b == null) assertEquals(name, a, b) else assertEquals(name, a, b, 1e-9) }
            }
        }
    }

    @Test fun `a cell too many is found by Find in chat`() =
        assertTrue("extra" in FindWords.answer("| a | b |\n|---|---|\n| 1 | 2 | extra |"))

    @Test fun `amounts sort by their number and gaps stand last both ways`() {
        val cells = listOf("12 kg", "–", "8 kg", "100 kg")
        assertEquals(listOf(2, 0, 3, 1), TableLogic.order(cells, up = true))
        assertEquals(listOf(3, 0, 2, 1), TableLogic.order(cells, up = false))
        assertEquals(listOf(1, 2, 0), TableLogic.order(listOf("pear", "Apple", "fig"), up = true))
    }

    @Test fun `money in and out sorts by what it is worth`() {
        assertEquals(listOf(1, 3, 2, 0), TableLogic.order(listOf("+$75", "-$120", "$9", "\u2212$20"), up = true))
        assertNull(TableLogic.amount("- $5 off")); assertNull(TableLogic.amount("+")); assertEquals(0.0 to "$", TableLogic.amount("-$0"))
    }

    @Test fun `a chart whose row has a cell too many shows all of it as a table`() {
        val t = Markdown.parse("```chart bar\n| a | b |\n|---|---|\n| x | 1 |\n| y | 2 | 3 |\n```").single() as MdBlock.Table
        assertEquals(listOf("y", "2", "3"), words(t.rows[1]))
    }
}
