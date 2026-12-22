package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.Ui18
import dev.dickey.hearth.feature.chat.UiBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #27 part 1: sparkline and quote ui nodes. Invented data only. */
class UiPrimitivesTest {
    @Test fun `sparkline accepts valid values with label and unit`() {
        val b = Ui18.parse("x", """{"type":"sparkline","values":[12,18,14,22,19],"label":"Example readings","unit":"°C"}""")
        assertNotNull(b)
        assertEquals("sparkline", b!!.root.type)
        assertEquals(listOf(12.0, 18.0, 14.0, 22.0, 19.0), Ui18.sparklineOf(b.root))
    }

    @Test fun `sparkline accepts two and forty values`() {
        assertNotNull(Ui18.parse("x", """{"type":"sparkline","values":[1,2]}"""))
        assertNotNull(Ui18.parse("x", """{"type":"sparkline","values":${(1..40).joinToString(",", "[", "]")}}"""))
    }

    @Test fun `sparkline rejects bad values`() {
        assertNull(Ui18.parse("x", """{"type":"sparkline","values":[5]}"""))                                   // 1 value
        assertNull(Ui18.parse("x", """{"type":"sparkline","values":[]}"""))                                    // empty
        assertNull(Ui18.parse("x", """{"type":"sparkline","values":${(1..41).joinToString(",", "[", "]")}}""")) // 41 values
        assertNull(Ui18.parse("x", """{"type":"sparkline","values":[1,"two",3]}"""))                          // non-number
        assertNull(Ui18.parse("x", """{"type":"sparkline","values":[1,null,3]}"""))                           // null
        assertNull(Ui18.parse("x", """{"type":"sparkline","values":[1,[2],3]}"""))                            // nested array
        assertNull(Ui18.parse("x", """{"type":"sparkline"}"""))                                              // missing values
        assertNull(Ui18.parse("x", """{"type":"sparkline","values":5}"""))                                    // not an array
    }

    @Test fun `quote accepts text with and without source`() {
        val withSource = Ui18.parse("x", """{"type":"quote","text":"Less, but better.","source":"Dieter Rams"}""")
        assertNotNull(withSource)
        assertEquals("quote", withSource!!.root.type)
        assertEquals("Less, but better.", withSource.root.s("text"))
        assertEquals("Dieter Rams", withSource.root.s("source"))
        assertNotNull(Ui18.parse("x", """{"type":"quote","text":"Less, but better."}"""))
    }

    @Test fun `quote rejects missing or blank text`() {
        assertNull(Ui18.parse("x", """{"type":"quote"}"""))
        assertNull(Ui18.parse("x", """{"type":"quote","text":""}"""))
        assertNull(Ui18.parse("x", """{"type":"quote","text":"   "}"""))
        assertNull(Ui18.parse("x", """{"type":"quote","source":"Dieter Rams"}"""))
    }

    @Test fun `both render inside a stack`() {
        val b = Ui18.parse("x", """{"type":"stack","children":[{"type":"sparkline","values":[3,5,4]},{"type":"quote","text":"Keep it simple."}]}""")
        assertNotNull(b)
        assertEquals(2, (b as UiBlock).root.kids.size)
    }
}