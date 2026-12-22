package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.Ui18
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #27 part 2: the `poll` ui primitive. Invented data only. */
class UiPrimitivesTest {
    private val valid = """{"type":"poll","question":"Which colour should the next release use?","options":["Gold","Teal","Coral"]}"""

    @Test fun `parse accepts a valid poll`() {
        val b = Ui18.parse("x", valid)
        assertNotNull(b)
        assertEquals("poll", b!!.root.type)
        assertEquals("Which colour should the next release use?", b.root.s("question"))
        assertEquals(3, b.root.arr("options")!!.size)
        assertFalse(b.root.b("multi"))
    }

    @Test fun `parse accepts a multi poll with two to eight options`() {
        val b = Ui18.parse("x", """{"type":"poll","question":"Pick any?","options":["A","B"],"multi":true}""")
        assertNotNull(b)
        assertTrue(b!!.root.b("multi"))
        val eight = Ui18.parse("x", """{"type":"poll","question":"Pick one?","options":["1","2","3","4","5","6","7","8"]}""")
        assertNotNull(eight)
    }

    @Test fun `parse rejects a missing or blank question`() {
        assertNull(Ui18.parse("x", """{"type":"poll","options":["A","B"]}"""))
        assertNull(Ui18.parse("x", """{"type":"poll","question":"  ","options":["A","B"]}"""))
    }

    @Test fun `parse rejects one option and nine options`() {
        assertNull(Ui18.parse("x", """{"type":"poll","question":"Q?","options":["A"]}"""))
        assertNull(Ui18.parse("x", """{"type":"poll","question":"Q?","options":["1","2","3","4","5","6","7","8","9"]}"""))
        assertNull(Ui18.parse("x", """{"type":"poll","question":"Q?","options":[]}"""))
    }

    @Test fun `parse rejects blank options and a non-boolean multi`() {
        assertNull(Ui18.parse("x", """{"type":"poll","question":"Q?","options":["A"," "]}"""))
        assertNull(Ui18.parse("x", """{"type":"poll","question":"Q?","options":["A","B"],"multi":"yes"}"""))
    }
}