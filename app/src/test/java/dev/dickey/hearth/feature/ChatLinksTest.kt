package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.Links
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.MdBlock
import dev.dickey.hearth.feature.chat.Span
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which pieces of chat text are links and where they lead. The tapping itself is in ChatLinksScreensTest. Invented addresses only. */
class ChatLinksTest {
    private fun links(s: String) = Markdown.inline(s).filter { it.link != null }.map { it.text to it.link }
    private fun one(s: String) = links(s).single()

    @Test fun `a Markdown link leads to its address`() {
        assertEquals("the guide" to "https://example.com/guide", one("Read [the guide](https://example.com/guide) first."))
        assertEquals("Tea" to "https://example.org/wiki/Tea_(drink)", one("See [Tea](https://example.org/wiki/Tea_(drink)) now"))
        assertEquals("docs" to "https://example.com/d", one("[docs](https://example.com/d \"The docs\")"))
        assertEquals("docs" to "https://example.com/d", one("[docs](<https://example.com/d>)"))
    }

    @Test fun `a bare address is a link - before this only the bracket form was even coloured`() {
        assertEquals("https://example.com/a" to "https://example.com/a", one("Look at https://example.com/a now"))
        assertEquals("http://example.com" to "http://example.com", one("http://example.com"))
        assertEquals("www.example.com/x" to "https://www.example.com/x", one("try www.example.com/x today"))
        assertEquals("https://example.com/a" to "https://example.com/a", one("In angle brackets: <https://example.com/a>."))
        assertEquals("mailto:someone@example.com" to "mailto:someone@example.com", one("<mailto:someone@example.com>"))
        // The text around it is untouched.
        assertEquals("Look at https://example.com/a now", Markdown.inline("Look at https://example.com/a now").joinToString("") { it.text })
    }

    @Test fun `underscores, stars and tildes inside an address are part of it, not emphasis`() {
        assertEquals("https://example.com/a_b_c/d*e?x=1&y=_z_#top", one("go https://example.com/a_b_c/d*e?x=1&y=_z_#top ok").second)
        assertTrue(Markdown.inline("go https://example.com/a_b_c ok").none { it.italic })
    }

    @Test fun `closing punctuation and brackets belong to the sentence`() {
        assertEquals("https://example.com/a", one("It is at https://example.com/a.").second)
        assertEquals("https://example.com/a", one("Is it https://example.com/a?").second)
        assertEquals("https://example.com/a", one("(see https://example.com/a)").second)
        assertEquals("https://example.com/a", one("[https://example.com/a]").second)
        assertEquals("https://example.com/a", one("\"https://example.com/a\",").second)
        assertEquals("https://example.com/a", one("https://example.com/a...").second)
        assertEquals("https://example.org/wiki/Tea_(drink)", one("read https://example.org/wiki/Tea_(drink).").second)
        assertEquals("https://example.org/wiki/Tea_(drink)", one("(read https://example.org/wiki/Tea_(drink))").second)
        assertEquals("the full stop stays in the sentence", "It is at https://example.com/a.", Markdown.inline("It is at https://example.com/a.").joinToString("") { it.text })
    }

    @Test fun `links inside bold, italics and bold inside a link`() {
        val b = Markdown.inline("**Read [the guide](https://example.com/g) and https://example.com/h**").filter { it.link != null }
        assertEquals(listOf("https://example.com/g", "https://example.com/h"), b.map { it.link }); assertTrue(b.all { it.bold })
        val i = Markdown.inline("*https://example.com/i*").single(); assertEquals("https://example.com/i", i.link); assertTrue(i.italic)
        val inner = Markdown.inline("[**bold** words](https://example.com/j)")
        assertEquals(listOf("bold", " words"), inner.map { it.text }); assertTrue(inner.all { it.link == "https://example.com/j" }); assertTrue(inner[0].bold)
    }

    @Test fun `links in lists, tables, headings, quotes, checklists and callouts`() {
        fun spansOf(b: MdBlock): List<Span> = when (b) {
            is MdBlock.Para -> b.spans; is MdBlock.Heading -> b.spans; is MdBlock.Item -> b.spans; is MdBlock.Quote -> b.spans; is MdBlock.Callout -> b.spans
            is MdBlock.Table -> b.header.flatten() + b.rows.flatten().flatten(); is MdBlock.Checklist -> b.items.flatMap { it.spans }
            else -> emptyList()
        }
        val src = """
            ## Heading https://example.com/h

            - item [one](https://example.com/1)
            1. item www.example.com/2

            > quoted https://example.com/q

            > [!NOTE]
            > noted https://example.com/n

            - [ ] todo https://example.com/t

            | Name | Where |
            |---|---|
            | Site | https://example.com/c |
            | Other | [here](https://example.com/d) |
        """.trimIndent()
        val found = Markdown.parse(src).flatMap { spansOf(it) }.mapNotNull { it.link }
        assertEquals(listOf("https://example.com/h", "https://example.com/1", "https://www.example.com/2", "https://example.com/q", "https://example.com/n", "https://example.com/t", "https://example.com/c", "https://example.com/d"), found)
    }

    @Test fun `an address in inline code can be tapped, one in a code block is only copied`() {
        val s = Markdown.inline("run `https://example.com/api` and `npm install`")
        val code = s.filter { it.code }
        assertEquals("https://example.com/api", code[0].link); assertNull(code[1].link)
        assertNull("code with an address somewhere inside is still just code", Markdown.inline("`curl https://example.com/api`").single().link)
        assertNull("empty code is not an address", Markdown.inline("a `` b").firstOrNull { it.link != null })
        assertNull(Links.bareAt("", 0)); assertNull(Links.angledAt("", 0))
        val block = Markdown.parse("```\nhttps://example.com/api\n```").single()
        assertTrue(block is MdBlock.Code)
    }

    @Test fun `only http, https, mailto and tel open`() {
        assertEquals("https://example.com/a", Links.safe("https://example.com/a"))
        assertEquals("https://example.com/a", Links.safe("HTTPS://example.com/a"))
        assertEquals("mailto:someone@example.com", Links.safe("mailto:someone@example.com"))
        assertEquals("tel:+15555550100", Links.safe("tel:+15555550100"))
        for (bad in listOf("javascript:alert(1)", "intent://x#Intent;end", "file:///sdcard/x", "content://x/y", "data:text/html,x", "files/report.pdf", "ftp://example.com", "https:", "https://", "https:///x", "", "about:blank", "https://exa mple.com", "market://details?id=x"))
            assertNull(bad, Links.safe(bad))
        // The words of a link that must not open stay, as plain text.
        val s = Markdown.inline("tap [here](javascript:alert(1)) or [there](intent://x)")
        assertTrue(s.none { it.link != null }); assertEquals("tap here or there", s.joinToString("") { it.text })
    }

    @Test fun `words that only look like the start of an address are left alone`() {
        for (plain in listOf("the http protocol", "https:// is a prefix", "www. is old", "awww.example", "see example.com", "user@www.example.com", "a/https://x"))
            assertTrue(plain, links(plain).isEmpty())
        assertEquals("what was a bracket stays a bracket", "a [b] c", Markdown.inline("a [b] c").joinToString("") { it.text })
    }

    @Test fun `a person's own message - addresses are links, nothing else is formatted`() {
        val s = Links.plain("check **this** https://example.com/a_b, and <https://example.com/c> or www.example.com.")
        assertEquals(listOf("https://example.com/a_b", "https://example.com/c", "https://www.example.com"), s.mapNotNull { it.link })
        assertEquals("check **this** https://example.com/a_b, and https://example.com/c or www.example.com.", s.joinToString("") { it.text })
        assertTrue(s.none { it.bold || it.italic || it.code })
        assertEquals(listOf(Span("no address here")), Links.plain("no address here"))
    }

    @Test fun `while a reply streams, the address so far is already a link`() {
        assertEquals("https://example.com/gui", one("Read https://example.com/gui").second)
        // A bracket link that has not closed yet shows its address as a link; once closed it is the words.
        assertEquals("https://example.com/gui", one("Read [the guide](https://example.com/gui").second)
        assertEquals("the guide", one("Read [the guide](https://example.com/guide)").first)
    }
}
