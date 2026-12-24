package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.LenientJson
import dev.dickey.hearth.feature.chat.MdBlock
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.Ui18
import dev.dickey.hearth.feature.chat.UiBlock
import dev.dickey.hearth.feature.chat.UiFailed
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.9.2: a `ui` block with one slip is mended, partly drawn, or shown as a small card; never as raw code. */
class Release192Test {
    // What the model really wrote: the colon after "file" sits inside the quotes and its closing quote is gone.
    private val broken = """{"type":"stack","children":[
      {"type":"text","text":"Here is the page"},
      {"type":"sources","items":[{"title":"Notes","file:"files/x.html"}]},
      {"type":"stat","label":"Items","value":"3"}]}"""

    private fun kinds(b: UiBlock) = b.root.kids.map { it.type }

    @Test fun `the exact broken sample is mended and drawn in full`() {
        val b = Ui18.parse("", broken)
        assertNotNull(b); assertEquals(listOf("text", "sources", "stat"), kinds(b!!)); assertEquals(false, b.partial)
        assertEquals("files/x.html", (b.root.kids[1].arr("items")!![0] as JsonObject)["file"]!!.jsonPrimitive.content)
    }

    @Test fun `the chat gets a drawn block for the broken sample, not code`() {
        val md = Markdown.parse("Look:\n\n```ui\n$broken\n```\n")
        assertTrue(md.any { it is UiBlock }); assertTrue(md.none { it is MdBlock.Code })
    }

    @Test fun `each usual slip is repaired`() {
        fun ok(s: String) = assertNotNull(s, LenientJson.parse(s))
        ok("""{"type":"text","text":"hi",}""")                                 // trailing comma
        ok("""{"type":"stack","children":[{"type":"text","text":"a"},]}""")
        ok("{'type':'text','text':'hi'}")                                      // single quotes
        ok("""{type:"text",text:"hi"}""")                                      // unquoted keys
        ok("{\u201Ctype\u201D:\u201Ctext\u201D,\u201Ctext\u201D:\u201Chi\u201D}") // smart quotes
        ok("""{"type" "text", "text" "hi"}""")                                 // missing colon
        ok("""{"type":"text" "text":"hi"}""")                                  // missing comma
        assertEquals("hi", (LenientJson.parse("""{"type" "text", "text" "hi",}""") as JsonObject)["text"]!!.jsonPrimitive.content)
        assertNull(LenientJson.parse("""{"type":"text","text":"hi" """))       // cut off: still no
        assertNull(LenientJson.parse("just words"))
    }

    @Test fun `a block with one bad child draws the sound children, the words of the bad one, and says so`() {
        // The stat has no value (invalid) and cannot be mended; the text beside it is fine. Its label is still shown, as words.
        val b = Ui18.parse("", """{"type":"stack","children":[{"type":"text","text":"Fine"},{"type":"stat","label":"Broken"}]}""")
        assertNotNull(b); assertEquals(listOf("text", "text"), kinds(b!!)); assertEquals("Broken", b.root.kids[1].s("text")); assertTrue(b.partial)
        // A bad child with no words at all is left out.
        val c = Ui18.parse("", """{"type":"stack","children":[{"type":"text","text":"Fine"},{"type":"image","src":"nowhere"}]}""")
        assertNotNull(c); assertEquals(listOf("text"), kinds(c!!)); assertTrue(c.partial)
    }

    @Test fun `nothing drawable becomes a compact card holding the source`() {
        val md = Markdown.parse("```ui\n{\"type\":\"stat\",\"label\":\"x\"}\n```")
        val f = md.single() as UiFailed
        assertTrue(f.source.contains("\"stat\""))
        assertTrue(md.none { it is MdBlock.Code })
        assertTrue(Markdown.parse("```ui\nnot json at all\n```").single() is UiFailed)
    }

    @Test fun `a valid block is untouched`() {
        val b = Ui18.parse("", """{"type":"stack","children":[{"type":"text","text":"ok"}]}""")!!
        assertEquals(false, b.partial); assertEquals(1, b.root.kids.size)
    }
}
