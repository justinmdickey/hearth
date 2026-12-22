package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.Ui18
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #27 part 3: the `countdown` ui primitive. Invented data only. */
class UiPrimitivesTest {
    @Test fun `parse accepts an endsAt countdown`() {
        val b = Ui18.parse("x", """{"type":"countdown","label":"Example timer","endsAt":1893456000000}""")
        assertNotNull(b)
        assertEquals("countdown", b!!.root.type)
        assertEquals("Example timer", b.root.s("label"))
        assertEquals(1893456000000.0, b.root.n("endsAt")!!, 0.0)
    }

    @Test fun `parse accepts a seconds countdown`() {
        val b = Ui18.parse("x", """{"type":"countdown","label":"Short example","seconds":42}""")
        assertNotNull(b)
        assertEquals(42.0, b!!.root.n("seconds")!!, 0.0)
        assertNotNull(Ui18.parse("x", """{"type":"countdown","seconds":90.5,"unit":"s"}"""))
        assertNotNull(Ui18.parse("x", """{"type":"countdown","seconds":8049}"""))
    }

    @Test fun `parse accepts a countdown inside a stack`() {
        val b = Ui18.parse("x", """{"type":"stack","children":[{"type":"countdown","seconds":42}]}""")
        assertNotNull(b)
        assertEquals("countdown", b!!.root.kids.single().type)
    }

    @Test fun `parse rejects a countdown with neither endsAt nor seconds`() {
        assertNull(Ui18.parse("x", """{"type":"countdown","label":"Timer"}"""))
        assertNull(Ui18.parse("x", """{"type":"countdown"}"""))
    }

    @Test fun `parse rejects a countdown with both endsAt and seconds`() {
        assertNull(Ui18.parse("x", """{"type":"countdown","endsAt":1893456000000,"seconds":42}"""))
    }

    @Test fun `parse rejects seconds at or below zero`() {
        assertNull(Ui18.parse("x", """{"type":"countdown","seconds":0}"""))
        assertNull(Ui18.parse("x", """{"type":"countdown","seconds":-5}"""))
    }

    @Test fun `parse rejects non-numeric endsAt and seconds`() {
        assertNull(Ui18.parse("x", """{"type":"countdown","endsAt":"soon"}"""))
        assertNull(Ui18.parse("x", """{"type":"countdown","seconds":"soon"}"""))
        assertNull(Ui18.parse("x", """{"type":"countdown","seconds":true}"""))
        assertNull(Ui18.parse("x", """{"type":"countdown","endsAt":[1893456000000]}"""))
        assertNull(Ui18.parse("x", """{"type":"countdown","seconds":null}"""))
    }
}