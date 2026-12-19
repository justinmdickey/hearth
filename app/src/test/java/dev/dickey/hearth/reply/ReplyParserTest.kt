package dev.dickey.hearth.reply

import dev.dickey.hearth.feature.chat.*
import org.junit.Assert.*
import org.junit.Test

class ReplyParserTest {
    private fun one(src: String) = Markdown.parse(src).single()

    // ---- code ----
    @Test fun `code fence keeps language and text`() { val c = one("```python\nprint(1)\n```") as MdBlock.Code; assertEquals("python", c.lang); assertEquals("print(1)", c.text) }
    @Test fun `open fence is code, never lost`() { assertTrue(one("```chart bar\n| a | b |") is MdBlock.Code); assertEquals("x", (one("```\nx") as MdBlock.Code).text) }
    @Test fun `highlighter finds keyword string comment number name`() {
        val src = "def taken(p):  # note\n    return \"x\" + 36867"
        val k = Highlighter.spans(src, "python").map { src.substring(it.start, it.end) to it.kind }
        assertTrue(k.contains("def" to Tok.Keyword)); assertTrue(k.contains("taken" to Tok.Name)); assertTrue(k.contains("# note" to Tok.Comment))
        assertTrue(k.contains("\"x\"" to Tok.Str)); assertTrue(k.contains("36867" to Tok.Number))
        assertTrue(Highlighter.spans("anything", "klingon").isEmpty())
        assertTrue(Highlighter.spans("\"unterminated\n/* open", "kotlin").isNotEmpty())    // never throws on broken input
    }

    // ---- table ----
    @Test fun `pipe table`() {
        val t = one("| Plan | Year |\n|---|--:|\n| Flex | \$1,240 |\n| Night | \$1,145 |") as MdBlock.Table
        assertEquals(2, t.header.size); assertEquals(2, t.rows.size); assertEquals(listOf(false, true), t.right)
        assertEquals("Night", t.rows[1][0].single().text)
    }
    @Test fun `ragged table rows are padded, a lone pipe line is text`() {
        val t = one("| a | b | c |\n|---|---|---|\n| 1 |") as MdBlock.Table; assertEquals(3, t.rows[0].size)
        assertTrue(one("a | b") is MdBlock.Para)
        assertTrue(one("| a | b |\n| x | y |") is MdBlock.Para)       // no separator row: not a table
    }

    // ---- checklist ----
    @Test fun `checklist counts lists per reply`() {
        val b = Markdown.parse("- [x] one\n- [ ] two\n\ntext\n\n- [ ] three")
        val l = b.filterIsInstance<MdBlock.Checklist>()
        assertEquals(listOf(0, 1), l.map { it.index }); assertEquals(listOf(true, false), l[0].items.map { it.checked })
    }
    @Test fun `plain bullets next to a checklist stay bullets`() { assertTrue(Markdown.parse("- a\n- b").all { it is MdBlock.Item }) }

    // ---- callout ----
    @Test fun `callout kinds`() {
        val c = one("> [!WARNING]\n> Passport expires in May.") as MdBlock.Callout
        assertEquals(CalloutKind.Warning, c.kind); assertEquals("Passport expires in May.", c.spans.joinToString("") { it.text })
        assertEquals(CalloutKind.Note, (one("> [!note] inline text") as MdBlock.Callout).kind)
        assertTrue(one("> [!BOGUS]\n> x") is MdBlock.Quote)
        assertTrue(one("> plain quote") is MdBlock.Quote)
    }

    // ---- math ----
    @Test fun `block math single and multi line`() {
        assertTrue(one("\$\$M = P \\frac{r}{1+r}\$\$") is MdBlock.MathBlock)
        assertTrue(one("\$\$\nx^2 + y^2\n\$\$") is MdBlock.MathBlock)
    }
    @Test fun `bad math becomes code, unclosed is text`() {
        assertTrue(one("\$\$\\bogus{x}\$\$") is MdBlock.Code)
        assertTrue(one("\$\$ never closed") is MdBlock.Para)
    }
    @Test fun `inline math and money`() {
        assertTrue(Markdown.inline("so \$x^2\$ here").any { it.math != null })
        assertTrue(Markdown.inline("costs \$5 and \$10 today").none { it.math != null })
        assertTrue(Markdown.inline("\$165 a year, \$1,145 total").none { it.math != null })
        assertEquals("a x", Markdown.inline("a x").joinToString("") { it.text })
    }
    @Test fun `tex shapes`() {
        val n = TexParser.parse("\\sqrt{a^2+b^2} = \\frac{1}{2}\\pi")!!
        assertTrue(n.any { it is TexNode.Root }); assertTrue(n.any { it is TexNode.Frac })
        assertNull(TexParser.parse("x^")); assertNull(TexParser.parse("{x")); assertNull(TexParser.parse("x}")); assertNull(TexParser.parse("")); assertNull(TexParser.parse("x^1^2"))
    }

    // ---- mermaid ----
    @Test fun `mermaid`() { assertEquals("flowchart TD\nA-->B", (one("```mermaid\nflowchart TD\nA-->B\n```") as MdBlock.Mermaid).source); assertTrue(one("```mermaid\n\n```") is MdBlock.Code) }

    // ---- images and files ----
    @Test fun `picture and file on their own line`() {
        val b = Markdown.parse("Here.\n\n![Birthday invite](files/invite.png)\n\n[guests.csv](files/guests.csv)")
        assertEquals("invite.png", (b[1] as MdBlock.Picture).path); assertEquals("guests.csv", (b[2] as MdBlock.FileLink).name)
    }
    @Test fun `only the files folder, never outside it`() {
        assertTrue(one("![x](https://evil.example/a.png)") is MdBlock.Para)
        assertTrue(one("![x](files/../secret.png)") is MdBlock.Para)
        assertTrue(one("[x](files//abs)") is MdBlock.Para)
        assertTrue(one("[x](http://a.b/c)") is MdBlock.Para)
        assertTrue(Markdown.parse("see [a](files/a.txt) now").single() is MdBlock.Para)      // inline link stays a link
    }

    // ---- chart ----
    @Test fun `chart bar and line`() {
        val c = one("```chart bar\n| Plan | Year |\n|---|---|\n| Fixed | 1310 |\n| Flex | \$1,240 |\n```") as MdBlock.Chart
        assertEquals(ChartKind.Bar, c.kind); assertEquals(listOf("Fixed", "Flex"), c.labels); assertEquals(listOf(1310.0, 1240.0), c.series[0].values)
        assertEquals(ChartKind.Line, (one("```chart line\n| m | a | b |\n|-|-|-|\n| 1 | 2 | 3 |\n| 2 | 4 | 5 |\n```") as MdBlock.Chart).kind)
    }
    @Test fun `chart with words for numbers shows the table it contains`() {
        assertTrue(one("```chart bar\n| a | b |\n|---|---|\n| x | lots |\n```") is MdBlock.Table)
        assertTrue(one("```chart pie\n| a | b |\n|---|---|\n| x | 1 |\n```") is MdBlock.Table)
        assertTrue(one("```chart bar\nnot a table\n```") is MdBlock.Code)
    }

    // ---- card ----
    @Test fun `card`() {
        assertEquals(listOf("Payment" to "\$347.99 a month", "Interest" to "\$2,879"), (one("```card\nPayment: \$347.99 a month\nInterest: \$2,879\n```") as MdBlock.Card).rows)
        assertTrue(one("```card\nno colon here\n```") is MdBlock.Code); assertTrue(one("```card\n```") is MdBlock.Code)
    }

    // ---- calc ----
    private val cabin = "```calc\nServings = slider 1 to 12, start 4\nFlour: {Servings * 60} g\nEggs: {ceil(Servings / 2)}\n```"
    @Test fun `calc parses and evaluates`() {
        val c = one(cabin) as MdBlock.Calc
        assertEquals(4.0, c.inputs[0].start, 0.0); assertFalse(c.inputs[0].stepper)
        val v = (c.lines[0].parts[1] as CalcPart.Value).expr
        assertEquals(240.0, CalcExpr.eval(v, mapOf("Servings" to 4.0))!!, 0.0)
        assertEquals(3.0, CalcExpr.eval((c.lines[1].parts[1] as CalcPart.Value).expr, mapOf("Servings" to 5.0))!!, 0.0)
        assertTrue((one("```calc\nN = stepper 0 to 10, start 2, step 2\nX: {N+1}\n```") as MdBlock.Calc).inputs[0].stepper)
    }
    @Test fun `calc names may be several words and match without case`() {
        val c = one("```calc\nNumber of guests = stepper 2 to 20, start 6\nPizzas: {ceil(number  of GUESTS / 3)}\nCost: {Number of guests * 4.5} dollars\n```") as MdBlock.Calc
        assertEquals("Number of guests", c.inputs[0].name); assertTrue(c.inputs[0].stepper)
        val v = mapOf("Number of guests" to 6.0)
        assertEquals(2.0, CalcExpr.eval((c.lines[0].parts[1] as CalcPart.Value).expr, v)!!, 0.0)
        assertEquals(27.0, CalcExpr.eval((c.lines[1].parts[1] as CalcPart.Value).expr, v)!!, 0.0)
        assertTrue(one("```calc\nA b = slider 1 to 5\nX: {a b + c}\n```") is MdBlock.Calc)                // an unknown word gives a dash on that line
        assertTrue(one("```calc\nA b = slider 1 to 5\nA B = slider 1 to 5\nX: {a b}\n```") is MdBlock.Code)   // the same name twice
    }
    @Test fun `checklist list index counts runs, fences skipped`() {
        val b = Markdown.parse("- [ ] a\n- [x] b\n\n```\n- [ ] in code\n```\n\n- [ ] c").filterIsInstance<MdBlock.Checklist>()
        assertEquals(listOf(0, 1), b.map { it.index }); assertEquals(2, b[0].items.size)
    }
    @Test fun `calc is arithmetic only`() {
        for (bad in listOf("System.exit(0)", "Servings.toString()", "eval(1)", "Servings; 1", "foo", "Servings ** 2 +", "\"a\"", "1 + (2", "round()", "java.lang.Runtime")) {
            // 1.8: a line that cannot be read shows a dash; it never runs anything
            val c = one("```calc\nServings = slider 1 to 12, start 4\nX: {$bad}\n```") as MdBlock.Calc
            assertNull("should refuse: $bad", CalcExpr.eval((c.lines[0].parts.last { it is CalcPart.Value } as CalcPart.Value).expr, mapOf("Servings" to 4.0)))
        }
    }
    @Test fun `calc malformed shows code`() {
        assertTrue(one("```calc\nX = slider 5 to 1\nY: {X}\n```") is MdBlock.Code)        // empty range
        assertTrue(one("```calc\nX = slider 1 to 5\n```") is MdBlock.Code)                  // no output
        assertTrue(one("```calc\nY: {1}\n```") is MdBlock.Code)                             // no input
        assertTrue(one("```calc\nX = slider 1 to 5\nY: {X\n```") is MdBlock.Code)
        assertTrue(one("```calc\nX = slider 1 to 5\nX = slider 1 to 5\nY: {X}\n```") is MdBlock.Code)
    }
    @Test fun `calc functions and format`() {
        val e = { s: String -> CalcExpr.eval(CalcExpr.parse(s, setOf("a"))!!, mapOf("a" to 2.5))!! }
        assertEquals(3.0, e("round(a)"), 0.0); assertEquals(2.0, e("floor(a)"), 0.0); assertEquals(5.0, e("max(a, 5)"), 0.0); assertEquals(-2.5, e("-a"), 0.0); assertEquals(6.25, e("a^2"), 0.0); assertEquals(2.5, e("a × 1 ÷ 1"), 0.0)
        assertNull(CalcExpr.eval(CalcExpr.parse("1/(a-2.5)", setOf("a"))!!, mapOf("a" to 2.5)))
        assertEquals("1,234.5", CalcExpr.format(1234.5)); assertEquals("3", CalcExpr.format(3.0)); assertEquals("0.33", CalcExpr.format(1 / 3.0)); assertEquals("-1,000", CalcExpr.format(-1000.0))
    }

    // ---- artifact ----
    @Test fun `artifact`() {
        val a = one("```artifact Cabin cost splitter\n<!doctype html><p>hi</p>\n```") as MdBlock.Artifact
        assertEquals("Cabin cost splitter", a.title); assertTrue(a.html.contains("<p>hi</p>"))
        assertEquals("Page", (one("```artifact\n<p>x</p>\n```") as MdBlock.Artifact).title)
        assertTrue(one("```artifact T\n\n```") is MdBlock.Code); assertTrue(one("```artifact T\n<p>unclosed") is MdBlock.Code)
    }

    // ---- never lose the reply ----
    @Test fun `unknown tags are code and garbage never throws`() {
        assertTrue(one("```wat\nx\n```") is MdBlock.Code)
        for (s in listOf("", "|", "||\n||", "```", "$$", "\$", "![](", "[](files/", "> [!", "- [ ]", "```calc", "```chart", "\\", "\u0000", "```artifact", "| a |\n|-|\n")) Markdown.parse(s)
    }
    @Test fun `mixed reply keeps order`() {
        val b = Markdown.parse("Night saver wins.\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n```chart bar\n| a | b |\n|-|-|\n| x | 1 |\n| y | 2 |\n```\n\nDone.")
        assertEquals(listOf("Para", "Table", "Chart", "Para"), b.map { it::class.simpleName })
    }
}
